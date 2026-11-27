package io.github.bunyu.reader.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.bunyu.reader.R
import io.github.bunyu.reader.ReaderApp
import io.github.bunyu.reader.data.OpenBook
import io.github.bunyu.reader.data.Settings
import io.github.bunyu.reader.playback.SummaryListenState
import io.github.bunyu.reader.summary.ChapterSummarizer
import io.github.bunyu.reader.summary.ChapterSummary
import io.github.bunyu.reader.summary.SummaryException
import io.github.bunyu.reader.summary.SummaryPlan
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * The summary of one chapter, at the length the reader chose. It opens on the chapter being read; the chapter
 * buttons move both the summary and the book, so closing the sheet leaves the reader at the chapter last summarised.
 * A summary made once is kept and shown again without asking the service.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SummarySheet(book: OpenBook, startChapter: Int, settings: Settings, style: TextStyle, onChapter: (Int) -> Unit, onSetup: () -> Unit, onDismiss: () -> Unit) {
    val app = ReaderApp.get(LocalContext.current)
    val scope = rememberCoroutineScope()
    val chapters = book.book.chapters
    var chapter by remember { mutableIntStateOf(startChapter.coerceIn(0, (chapters.size - 1).coerceAtLeast(0))) }
    var percent by remember { mutableIntStateOf(settings.summaryPercent) }
    var summary by remember { mutableStateOf<ChapterSummary?>(null) }
    var fromCache by remember { mutableStateOf(false) }
    var partial by remember { mutableStateOf("") }
    var step by remember { mutableStateOf<ChapterSummarizer.Step?>(null) }
    var error by remember { mutableStateOf<SummaryException?>(null) }
    var job by remember { mutableStateOf<Job?>(null) }
    val text = chapters.getOrNull(chapter)?.text.orEmpty()
    val chapterWords = remember(book, chapter) { SummaryPlan.countWords(text) }
    val hasKey = settings.summaryKey().isNotBlank()

    fun run(force: Boolean) {
        job?.cancel()
        val at = chapter
        val length = percent
        summary = null; error = null; partial = ""; step = null; fromCache = false
        job = scope.launch {
            if (!force) app.summaries.cached(book.book.id, at, length)?.let { summary = it; fromCache = true; return@launch }
            if (!hasKey) return@launch
            try {
                summary = app.summaries.obtain(book.book, at, length, force, onStep = { step = it }, onPartial = { partial = it })
            } catch (e: CancellationException) {
                throw e
            } catch (e: SummaryException) {
                error = e
            } catch (e: Exception) {
                error = SummaryException(SummaryException.Kind.OTHER, e.message.orEmpty(), e)
            } finally {
                step = null
            }
        }
    }
    val listening = app.summaryListening
    val listen by listening.state.collectAsState()
    val mine = listen.active && listen.bookId == book.book.id
    fun go(to: Int) {
        if (to !in chapters.indices || to == chapter) return
        chapter = to
        // Also moves the summaries being heard, if any, to that chapter.
        onChapter(to)
        run(force = false)
    }
    LaunchedEffect(Unit) { run(force = false) }
    // Listening: the sheet shows the summary being heard, and picks up one written meanwhile.
    LaunchedEffect(mine, listen.chapter) { if (mine && listen.chapter != chapter) { chapter = listen.chapter; run(force = false) } }
    LaunchedEffect(mine, listen.writtenUntil) { if (mine && summary == null && step == null && listen.writtenUntil >= chapter) run(force = false) }

    val busy = step != null
    ModalBottomSheet(onDismissRequest = { job?.cancel(); onDismiss() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.92f).padding(horizontal = 20.dp).navigationBarsPadding()) {
            Text(chapters.getOrNull(chapter)?.title.orEmpty(), style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(stringResource(R.string.summary_chapter_info, chapter + 1, chapters.size, chapterWords), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(stringResource(R.string.summary_length, percent, SummaryPlan.targetWords(chapterWords, percent)), style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(top = 12.dp))
            Slider(percent.toFloat(), { percent = SummaryPlan.clampPercent(Math.round(it)) },
                onValueChangeFinished = {
                    app.settings.update { it.copy(summaryPercent = percent) }
                    // Another length is another summary: show it if it was made before, otherwise wait for the button.
                    if (summary?.percent != percent) { job?.cancel(); step = null; summary = null; partial = ""; error = null
                        scope.launch { app.summaries.cached(book.book.id, chapter, percent)?.let { summary = it; fromCache = true } } }
                },
                valueRange = SummaryPlan.MIN_PERCENT.toFloat()..SummaryPlan.MAX_PERCENT.toFloat(),
                steps = (SummaryPlan.MAX_PERCENT - SummaryPlan.MIN_PERCENT) / SummaryPlan.STEP - 1)

            Box(Modifier.weight(1f).fillMaxWidth()) {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    when {
                        !hasKey && summary == null -> Card(Modifier.fillMaxWidth()) {
                            Column(Modifier.padding(16.dp)) {
                                Text(stringResource(R.string.summary_no_key))
                                TextButton(onClick = onSetup) { Text(stringResource(R.string.summary_open_settings)) }
                            }
                        }
                        error != null -> Card(Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)) {
                            Column(Modifier.padding(16.dp)) {
                                Text(errorText(error!!), color = MaterialTheme.colorScheme.onErrorContainer)
                                Row {
                                    TextButton(onClick = { run(force = true) }) { Text(stringResource(R.string.summary_retry)) }
                                    if (error!!.kind == SummaryException.Kind.BAD_KEY || error!!.kind == SummaryException.Kind.MODEL_GONE)
                                        TextButton(onClick = onSetup) { Text(stringResource(R.string.summary_open_settings)) }
                                }
                            }
                        }
                    }
                    if (busy) {
                        Text(stringResource(if (step == ChapterSummarizer.Step.ADJUSTING) R.string.summary_adjusting else R.string.summary_writing),
                            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
                    }
                    val shown = summary?.text ?: partial.takeIf { busy }
                    if (!shown.isNullOrEmpty()) Text(shown, style = style, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.padding(vertical = 8.dp))
                    summary?.let {
                        Text(stringResource(R.string.summary_result, it.words, it.actualPercent, it.model) + if (fromCache) " · " + stringResource(R.string.summary_saved) else "",
                            style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 8.dp))
                    }
                }
            }

            if (mine) SummaryPlayer(listen, onToggle = listening::toggle, onStop = { listening.stop() }, onRetry = listening::retry, onSetup = onSetup)
            else FilledTonalButton(onClick = {
                app.settings.update { it.copy(listening = false) }
                listening.start(book, chapter)
            }, enabled = hasKey, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
                Icon(painterResource(R.drawable.ic_headphones), null, Modifier.size(18.dp)); Spacer(Modifier.width(8.dp)); Text(stringResource(R.string.summary_listen))
            }
            Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedButton(onClick = { go(chapter - 1) }, enabled = chapter > 0) {
                    Icon(painterResource(R.drawable.ic_chapter_previous), stringResource(R.string.chapter_previous), Modifier.size(20.dp))
                }
                Button(onClick = { run(force = summary != null) }, enabled = hasKey && !busy, modifier = Modifier.weight(1f)) {
                    Text(stringResource(if (summary != null) R.string.summary_again else R.string.summary_make), maxLines = 1)
                }
                OutlinedButton(onClick = { go(chapter + 1) }, enabled = chapter < chapters.size - 1) {
                    Icon(painterResource(R.drawable.ic_chapter_next), stringResource(R.string.chapter_next), Modifier.size(20.dp))
                }
            }
            TextButton(onClick = { job?.cancel(); onDismiss() }, modifier = Modifier.align(Alignment.CenterHorizontally)) { Text(stringResource(R.string.summary_read_chapter)) }
        }
    }
}

/** The controls of the summaries read aloud, with what they are doing. */
@Composable
fun SummaryPlayer(listen: SummaryListenState, onToggle: () -> Unit, onStop: () -> Unit, onRetry: () -> Unit, onSetup: () -> Unit, modifier: Modifier = Modifier) {
    val summaryError = listen.summaryError
    Column(modifier.fillMaxWidth().padding(top = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            FilledIconButton(onClick = onToggle) {
                Icon(painterResource(if (listen.playing) R.drawable.ic_pause else R.drawable.ic_play), stringResource(if (listen.playing) R.string.pause else R.string.play))
            }
            Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                Text(stringResource(R.string.summary_listen_now, listen.chapter + 1), style = MaterialTheme.typography.labelLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(summaryListenStatus(listen), style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    color = if (summaryError != null || listen.voiceError != null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
            }
            IconButton(onClick = onStop) { Icon(painterResource(R.drawable.ic_stop), stringResource(R.string.stop)) }
        }
        if (listen.waiting && summaryError == null && listen.voiceError == null) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp))
        if (summaryError != null) Row {
            TextButton(onClick = onRetry) { Text(stringResource(R.string.summary_retry)) }
            if (summaryError.kind in setOf(SummaryException.Kind.BAD_KEY, SummaryException.Kind.MODEL_GONE, SummaryException.Kind.NO_KEY))
                TextButton(onClick = onSetup) { Text(stringResource(R.string.summary_open_settings)) }
        }
        if (listen.voiceError != null) TextButton(onClick = onSetup) { Text(stringResource(R.string.fix)) }
    }
}

/** One line on what the summaries read aloud are doing now. */
@Composable
fun summaryListenStatus(s: SummaryListenState): String {
    val summaryError = s.summaryError
    val writing = s.writing
    return when {
        s.voiceError == "voice_missing" -> stringResource(R.string.error_voice_missing)
        s.voiceError == "engine_missing" -> stringResource(R.string.error_engine_missing)
        s.voiceError == "runtime_failed" -> stringResource(R.string.error_runtime)
        s.voiceError != null -> stringResource(R.string.status_problem)
        summaryError != null -> errorText(summaryError)
        s.finished -> stringResource(R.string.summary_listen_finished)
        s.waiting && s.writtenUntil < s.chapter -> stringResource(R.string.summary_listen_writing, s.chapter + 1)
        s.waiting -> stringResource(R.string.summary_listen_voicing)
        s.writtenUntil > s.chapter -> stringResource(R.string.summary_listen_ahead, s.writtenUntil + 1)
        writing != null -> stringResource(R.string.summary_listen_writing, writing + 1)
        else -> stringResource(R.string.summary_listen_last)
    }
}

@Composable
private fun errorText(error: SummaryException): String = when (error.kind) {
    SummaryException.Kind.NO_KEY -> stringResource(R.string.summary_no_key)
    SummaryException.Kind.BAD_KEY -> stringResource(R.string.summary_error_bad_key)
    SummaryException.Kind.RATE_LIMIT -> stringResource(R.string.summary_error_rate_limit)
    SummaryException.Kind.OVERLOADED -> stringResource(R.string.summary_error_overloaded)
    SummaryException.Kind.TIMEOUT -> stringResource(R.string.summary_error_timeout)
    SummaryException.Kind.NETWORK -> stringResource(R.string.summary_error_network)
    SummaryException.Kind.REFUSED -> stringResource(R.string.summary_error_refused)
    SummaryException.Kind.EMPTY -> stringResource(R.string.summary_error_empty)
    SummaryException.Kind.MODEL_GONE -> stringResource(R.string.summary_error_model, error.detail)
    SummaryException.Kind.OTHER -> stringResource(R.string.summary_error_other, error.detail.take(300))
}
