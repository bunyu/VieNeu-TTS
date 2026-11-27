package io.github.bunyu.reader.summary

import com.anthropic.client.AnthropicClient
import com.anthropic.client.okhttp.AnthropicOkHttpClient
import com.anthropic.core.JsonValue
import com.anthropic.errors.AnthropicServiceException
import com.anthropic.errors.RateLimitException
import com.anthropic.errors.UnauthorizedException
import com.anthropic.models.beta.messages.BetaOutputConfig
import com.anthropic.models.beta.messages.BetaStopReason
import com.anthropic.models.beta.messages.MessageCreateParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.InterruptedIOException
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext

/** Why a summary failed, for the message the page shows; [retryable] when trying again later may work. */
class SummaryException(val kind: Kind, val detail: String = "", cause: Throwable? = null) : Exception(detail.ifEmpty { kind.name }, cause) {
    enum class Kind { NO_KEY, BAD_KEY, RATE_LIMIT, OVERLOADED, TIMEOUT, NETWORK, REFUSED, EMPTY, MODEL_GONE, OTHER }
    val retryable get() = kind in setOf(Kind.RATE_LIMIT, Kind.OVERLOADED, Kind.TIMEOUT, Kind.NETWORK)
}

/** One call to a language model: a system prompt and one user message in, the answer's text out, streamed into [onPartial]. */
interface TextModel {
    val name: String
    suspend fun complete(system: String, user: String, onPartial: (String) -> Unit = {}): String
}

/** The AI services a summary can come from, each with the reader's own key. The ids are what settings store. */
enum class Provider(val label: String, val defaultModel: String, val models: List<String>) {
    GEMINI("Gemini (Google)", "gemini-3.5-flash-lite", listOf("gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-flash-latest")),
    CLAUDE("Claude (Anthropic)", "claude-opus-5-5", listOf("claude-opus-5-5", "claude-sonnet-5-5", "claude-haiku-5-5"));

    fun resolveModel(saved: String?): String = saved?.trim()?.takeIf { it.isNotEmpty() } ?: defaultModel

    fun create(apiKey: String, model: String): TextModel = when (this) {
        CLAUDE -> ClaudeModel(apiKey, model)
        GEMINI -> GeminiModel(apiKey, model)
    }

    companion object {
        fun parse(value: String?) = entries.firstOrNull { it.name == value } ?: GEMINI
    }
}

/** Claude through the Anthropic Java SDK, streamed. The same calls as the TLDR app's summaries. */
class ClaudeModel(apiKey: String, private val model: String) : TextModel {
    override val name get() = model
    private val client: AnthropicClient = AnthropicOkHttpClient.builder()
        .apiKey(apiKey)
        .timeout(Duration.ofSeconds(180))
        .maxRetries(3) // the SDK backs off and retries 429, 5xx and overloaded itself
        .build()

    override suspend fun complete(system: String, user: String, onPartial: (String) -> Unit): String = withContext(Dispatchers.IO) {
        val builder = MessageCreateParams.builder()
            .model(model)
            .maxTokens(32_000L)
            .system(system)
            .addUserMessage(user)
            // A summary is a plain task; low effort keeps it quick and cheap.
            .outputConfig(BetaOutputConfig.builder().effort(BetaOutputConfig.Effort.LOW).build())
        if (!model.contains("haiku")) {
            // If a safety classifier declines (fights in a martial-arts novel, say), the API retries on a fallback model.
            builder.addBeta("server-side-fallback-2026-07-01")
            builder.putAdditionalBodyProperty("fallbacks", JsonValue.from("default"))
        }
        val text = StringBuilder()
        var refused = false
        try {
            client.beta().messages().createStreaming(builder.build()).use { stream ->
                stream.stream().forEach { event ->
                    coroutineContext.ensureActive()
                    event.contentBlockDelta().ifPresent { delta ->
                        delta.delta().text().ifPresent { text.append(it.text()); onPartial(text.toString()) }
                    }
                    event.messageDelta().ifPresent { delta ->
                        if (delta.delta().stopReason().orElse(null) == BetaStopReason.REFUSAL) refused = true
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: UnauthorizedException) {
            throw SummaryException(SummaryException.Kind.BAD_KEY, cause = e)
        } catch (e: RateLimitException) {
            throw SummaryException(SummaryException.Kind.RATE_LIMIT, cause = e)
        } catch (e: AnthropicServiceException) {
            throw when {
                e.statusCode() >= 500 -> SummaryException(SummaryException.Kind.OVERLOADED, cause = e)
                e.statusCode() == 404 -> SummaryException(SummaryException.Kind.MODEL_GONE, model, e)
                else -> SummaryException(SummaryException.Kind.OTHER, "Claude ${e.statusCode()}: ${e.message}", e)
            }
        } catch (e: Exception) {
            throw SummaryException(SummaryException.Kind.NETWORK, e.message.orEmpty(), e)
        }
        if (refused) throw SummaryException(SummaryException.Kind.REFUSED)
        text.toString().trim().ifEmpty { throw SummaryException(SummaryException.Kind.EMPTY) }
    }
}

/** Google Gemini through its REST API, streamed with streamGenerateContent; falls back to other models when one is overloaded. */
class GeminiModel(
    private val apiKey: String,
    private val model: String,
    private val baseUrl: String = "https://generativelanguage.googleapis.com/v1beta",
    private val http: OkHttpClient = defaultClient,
    private val backoffMs: Long = 2_000,
) : TextModel {
    @Volatile private var used = model
    override val name get() = used

    override suspend fun complete(system: String, user: String, onPartial: (String) -> Unit): String = withContext(Dispatchers.IO) {
        val models = listOf(model) + FALLBACK_MODELS.filter { it != model }
        var last: SummaryException? = null
        for ((index, current) in models.withIndex()) {
            var thinking = usesThinkingLevel(current)
            var attempt = 0
            while (attempt < ATTEMPTS_PER_MODEL) {
                val failure = try {
                    return@withContext stream(current, system, user, thinking, onPartial).also { used = current }
                } catch (e: HttpError) { e }
                when {
                    // Some models take no thinking level; ask once more without it.
                    failure.code == 400 && thinking && failure.body.contains("thinking", ignoreCase = true) -> thinking = false
                    failure.code in TRANSIENT -> {
                        last = errorFor(failure.code, failure.body, current)
                        attempt++
                        if (attempt < ATTEMPTS_PER_MODEL) delay(backoffMs * attempt)
                    }
                    // A backup model this key cannot use: try the next one.
                    failure.code == 404 && index > 0 -> break
                    else -> throw errorFor(failure.code, failure.body, current)
                }
            }
        }
        throw last ?: SummaryException(SummaryException.Kind.OVERLOADED)
    }

    private class HttpError(val code: Int, val body: String) : Exception()

    private suspend fun stream(model: String, system: String, user: String, thinking: Boolean, onPartial: (String) -> Unit): String {
        val body = buildJsonObject {
            putJsonObject("systemInstruction") { putJsonArray("parts") { addJsonObject { put("text", system) } } }
            putJsonArray("contents") {
                addJsonObject { put("role", "user"); putJsonArray("parts") { addJsonObject { put("text", user) } } }
            }
            // Gemini 3 models think at "medium" by default, which makes a summary take far longer.
            if (thinking) putJsonObject("generationConfig") { putJsonObject("thinkingConfig") { put("thinkingLevel", "low") } }
        }
        val request = Request.Builder()
            .url("$baseUrl/models/$model:streamGenerateContent?alt=sse")
            .header("x-goog-api-key", apiKey)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        val text = StringBuilder()
        try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw HttpError(response.code, response.body?.string().orEmpty())
                val source = response.body?.source() ?: throw HttpError(502, "")
                while (true) {
                    coroutineContext.ensureActive()
                    val line = source.readUtf8Line() ?: break
                    if (!line.startsWith("data:")) continue
                    val chunk = parseText(line.removePrefix("data:").trim())
                    if (chunk.isNotEmpty()) { text.append(chunk); onPartial(text.toString()) }
                }
            }
        } catch (e: HttpError) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: InterruptedIOException) {
            throw SummaryException(SummaryException.Kind.TIMEOUT, cause = e)
        } catch (e: Exception) {
            throw SummaryException(SummaryException.Kind.NETWORK, e.message.orEmpty(), e)
        }
        return text.toString().trim().ifEmpty { throw SummaryException(SummaryException.Kind.EMPTY) }
    }

    private fun errorFor(code: Int, raw: String, model: String): SummaryException = when {
        code == 400 && raw.contains("API_KEY_INVALID") -> SummaryException(SummaryException.Kind.BAD_KEY)
        code == 401 || code == 403 -> SummaryException(SummaryException.Kind.BAD_KEY, errorMessage(raw))
        code == 404 -> SummaryException(SummaryException.Kind.MODEL_GONE, model)
        code == 429 -> SummaryException(SummaryException.Kind.RATE_LIMIT)
        code >= 500 -> SummaryException(SummaryException.Kind.OVERLOADED)
        else -> SummaryException(SummaryException.Kind.OTHER, "Gemini $code: ${errorMessage(raw)}")
    }

    private fun errorMessage(raw: String): String = runCatching {
        Json.parseToJsonElement(raw).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
    }.getOrNull() ?: raw.take(300)

    /** The text parts of one streamed chunk, without the model's thought summaries. */
    internal fun parseText(raw: String): String {
        val root = runCatching { Json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return ""
        val first = root["candidates"]?.jsonArray?.firstOrNull()?.jsonObject ?: return ""
        val parts = (first["content"] as? JsonObject)?.get("parts")?.jsonArray ?: return ""
        return parts.mapNotNull { part ->
            val obj = part as? JsonObject ?: return@mapNotNull null
            if (obj["thought"]?.jsonPrimitive?.contentOrNull == "true") null else obj["text"]?.jsonPrimitive?.contentOrNull
        }.joinToString("")
    }

    companion object {
        private const val ATTEMPTS_PER_MODEL = 2
        private val TRANSIENT = setOf(429, 500, 502, 503, 504)
        val FALLBACK_MODELS = listOf("gemini-3.8-flash", "gemini-3.6-flash", "gemini-3.5-flash-lite")
        fun usesThinkingLevel(model: String) = model.startsWith("gemini-3") || model.startsWith("gemini-4") || model.endsWith("-latest")
        private val defaultClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .callTimeout(240, TimeUnit.SECONDS)
            .build()
    }
}
