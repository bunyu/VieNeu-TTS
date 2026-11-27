package io.github.bunyu.reader.summary

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/** A chapter's summary as kept and shown: its text, how long it came out, and what it was asked for. */
@Serializable
data class ChapterSummary(
    val text: String,
    val words: Int,
    val chapterWords: Int,
    val percent: Int,
    val model: String,
    val madeAt: Long = 0,
) {
    /** The length actually reached, in percent of the chapter. */
    val actualPercent get() = if (chapterWords == 0) 0 else Math.round(words * 100f / chapterWords)
}

/**
 * Summarises a chapter to a share of its words. Models count words loosely, so when the first answer is more than
 * [SummaryPlan.TOLERANCE] off the target the model is asked once to lengthen or shorten it, and the closer of the
 * two is kept.
 */
class ChapterSummarizer(private val model: TextModel) {
    enum class Step { WRITING, ADJUSTING }

    suspend fun summarize(
        bookTitle: String,
        chapterTitle: String,
        chapter: String,
        percent: Int,
        onStep: (Step) -> Unit = {},
        onPartial: (String) -> Unit = {},
    ): ChapterSummary {
        val chapterWords = SummaryPlan.countWords(chapter)
        if (chapterWords == 0) throw SummaryException(SummaryException.Kind.EMPTY)
        val target = SummaryPlan.targetWords(chapterWords, percent)
        onStep(Step.WRITING)
        var best = SummaryPlan.clean(model.complete(SummaryPlan.SYSTEM, SummaryPlan.request(bookTitle, chapterTitle, chapter, chapterWords, percent)) { onPartial(SummaryPlan.clean(it)) })
        var words = SummaryPlan.countWords(best)
        if (!SummaryPlan.closeEnough(words, target)) {
            onStep(Step.ADJUSTING)
            val second = runCatching {
                SummaryPlan.clean(model.complete(SummaryPlan.SYSTEM, SummaryPlan.revision(chapter, best, words, target)) { onPartial(SummaryPlan.clean(it)) })
            }.getOrNull()
            val secondWords = second?.let(SummaryPlan::countWords) ?: 0
            if (second != null && secondWords > 0 && Math.abs(secondWords - target) < Math.abs(words - target)) { best = second; words = secondWords }
            onPartial(best)
        }
        return ChapterSummary(best, words, chapterWords, percent, model.name, System.currentTimeMillis())
    }
}

/** Summaries already made, one file per chapter and length, so going back to a chapter costs nothing. */
class SummaryCache(private val dirOf: (String) -> File) {
    private val json = Json { ignoreUnknownKeys = true }
    private fun file(bookId: String, chapter: Int, percent: Int) = File(dirOf(bookId), "$chapter-$percent.json")

    suspend fun get(bookId: String, chapter: Int, percent: Int): ChapterSummary? = withContext(Dispatchers.IO) {
        runCatching { json.decodeFromString(ChapterSummary.serializer(), file(bookId, chapter, percent).readText()) }.getOrNull()
    }

    suspend fun put(bookId: String, chapter: Int, summary: ChapterSummary) = withContext(Dispatchers.IO) {
        runCatching {
            val target = file(bookId, chapter, summary.percent)
            target.parentFile?.mkdirs()
            val pending = File(target.parentFile, target.name + ".pending")
            pending.writeText(json.encodeToString(ChapterSummary.serializer(), summary))
            if (!pending.renameTo(target)) { target.delete(); pending.renameTo(target) }
        }
    }
}
