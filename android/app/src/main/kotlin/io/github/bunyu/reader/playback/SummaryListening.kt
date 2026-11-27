package io.github.bunyu.reader.playback

import android.content.Context
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import io.github.bunyu.reader.data.BookPiece
import io.github.bunyu.reader.data.Library
import io.github.bunyu.reader.data.OpenBook
import io.github.bunyu.reader.data.ReaderSettings
import io.github.bunyu.reader.summary.ChapterSummary
import io.github.bunyu.reader.summary.SummaryException
import io.github.bunyu.reader.summary.SummaryPlan
import io.github.bunyu.reader.summary.SummaryService
import io.github.bunyu.reader.text.Chunker
import io.github.bunyu.reader.text.Pause
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class SummaryListenState(
    val bookId: String? = null,
    val bookTitle: String = "",
    /** A run of summaries is under way (playing, paused or waiting); off once stopped. */
    val active: Boolean = false,
    val playing: Boolean = false,
    /** The chapter whose summary is heard, or about to be. */
    val chapter: Int = 0,
    val chapterTitle: String = "",
    /** Playback caught up with what is ready and waits for the next words. */
    val waiting: Boolean = false,
    /** The chapter whose summary is being written by the service, if any. */
    val writing: Int? = null,
    /** The last chapter whose summary is written, and the last one whose summary is spoken and queued. */
    val writtenUntil: Int = -1,
    val voicedUntil: Int = -1,
    /** Why the next summary could not be written; playback stops where the ready summaries end. */
    val summaryError: SummaryException? = null,
    /** Why the voice could not speak (as in [NarrationState.error]). */
    val voiceError: String? = null,
    val finished: Boolean = false,
)

/**
 * Reads chapter summaries aloud with the app's voice, chapter after chapter. While one summary plays, the next
 * ones are already being written by the service ([WRITE_AHEAD] chapters ahead) and spoken by the phone
 * ([VOICE_AHEAD] chapter ahead), so one chapter's summary follows the last without a wait. The book itself is held
 * meanwhile ([Narration.hold]) and its place follows the summaries, so stopping leaves the reader at the chapter
 * last heard.
 */
class SummaryListening(
    private val context: Context,
    private val library: Library,
    private val settings: ReaderSettings,
    private val summaries: SummaryService,
    private val renderer: Renderer,
    private val narration: Narration,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mutable = MutableStateFlow(SummaryListenState())
    val state: StateFlow<SummaryListenState> = mutable.asStateFlow()

    val player: ExoPlayer = ExoPlayer.Builder(context)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_SPEECH).build(), true)
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(C.WAKE_MODE_LOCAL)
        .build()

    private var book: OpenBook? = null
    private var job: Job? = null
    private var writeJob: Job? = null
    /** Written summaries by chapter; null marks a chapter without text, which is passed over. */
    private val written = MutableStateFlow<Map<Int, ChapterSummary?>>(emptyMap())
    private val heard = MutableStateFlow(0)
    /** Every chapter to the end of the book is queued in the player. */
    private var allQueued = false
    /** Early parts handed to the player while a piece was still being spoken; deleted when the run stops. */
    private val earlyDir = File(context.cacheDir, "summary-parts")

    init {
        player.addListener(object : Player.Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val chapter = mediaItem?.mediaId?.substringBefore(':')?.toIntOrNull() ?: return
                if (chapter != mutable.value.chapter) moved(chapter)
                val current = player.currentMediaItemIndex
                if (current > 3) player.removeMediaItems(0, current - 3)
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                when (playbackState) {
                    Player.STATE_ENDED -> if (allQueued) finish() else mutable.value = mutable.value.copy(waiting = true)
                    Player.STATE_READY -> mutable.value = mutable.value.copy(waiting = false)
                }
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                mutable.value = mutable.value.copy(playing = playWhenReady)
                if (playWhenReady) ReaderService.start(context)
            }
            override fun onPlayerError(error: PlaybackException) {
                // A damaged part: drop it and go on with the next one.
                val at = player.currentMediaItemIndex
                if (at in 0 until player.mediaItemCount) player.removeMediaItem(at)
                player.prepare()
            }
        })
        scope.launch { settings.flow.map { it.speed }.distinctUntilChanged().collect { player.setPlaybackSpeed(it) } }
        // The book was started from its own player: the summaries give way.
        scope.launch { narration.state.map { it.playing }.distinctUntilChanged().collect { if (it && mutable.value.active) stop() } }
    }

    fun isFor(bookId: String) = mutable.value.active && mutable.value.bookId == bookId

    /** Reads summaries aloud from [chapter] of [open] to the end of the book. */
    fun start(open: OpenBook, chapter: Int) {
        val first = firstWithText(open, chapter) ?: return
        stop(release = false)
        narration.hold(true)
        book = open
        written.value = emptyMap(); heard.value = first; allQueued = false
        mutable.value = SummaryListenState(bookId = open.book.id, bookTitle = open.book.title, active = true, playing = true,
            chapter = first, chapterTitle = open.book.chapters[first].title, waiting = true)
        narration.showChapter(first)
        player.playWhenReady = true
        ReaderService.start(context)
        job = scope.launch {
            val voice = try { renderer.resolve(settings.value) } catch (e: VoiceUnavailable) {
                mutable.value = mutable.value.copy(voiceError = e.reason, playing = false, waiting = false); player.playWhenReady = false; return@launch
            }
            writeFrom(first)
            voiceLoop(open, first, voice)
        }
    }

    fun toggle() {
        if (!mutable.value.active) return
        if (mutable.value.finished) { book?.let { start(it, mutable.value.chapter) }; return }
        player.playWhenReady = !player.playWhenReady
        if (player.playWhenReady && player.playbackState == Player.STATE_IDLE) player.prepare()
    }

    /** Tries again to write the summary that failed, and carries on from there. */
    fun retry() {
        val failed = mutable.value.writtenUntil + 1
        if (!mutable.value.active || mutable.value.summaryError == null) return
        mutable.value = mutable.value.copy(summaryError = null)
        if (!player.playWhenReady) player.playWhenReady = true
        writeFrom(failed)
    }

    /** Ends the run. With [release] the book may play and prepare its own audio again. */
    fun stop(release: Boolean = true) {
        job?.cancel(); writeJob?.cancel(); job = null; writeJob = null
        player.stop(); player.clearMediaItems()
        earlyDir.listFiles()?.forEach { it.delete() }
        val was = mutable.value.active
        mutable.value = SummaryListenState()
        book = null
        if (release && was) narration.hold(false)
    }

    private fun finish() {
        player.playWhenReady = false
        mutable.value = mutable.value.copy(finished = true, playing = false, waiting = false)
    }

    private fun moved(chapter: Int) {
        val open = book ?: return
        heard.value = chapter
        mutable.value = mutable.value.copy(chapter = chapter, chapterTitle = open.book.chapters.getOrNull(chapter)?.title.orEmpty())
        narration.showChapter(chapter)
    }

    private fun firstWithText(open: OpenBook, from: Int): Int? =
        (from.coerceAtLeast(0) until open.book.chapters.size).firstOrNull { SummaryPlan.countWords(open.book.chapters[it].text) > 0 }

    /** Writes summaries from [from] on, staying [WRITE_AHEAD] chapters ahead of the one heard. Passing failures are tried again a few times. */
    private fun writeFrom(from: Int) {
        val open = book ?: return
        writeJob?.cancel()
        writeJob = scope.launch {
            var c = from
            while (c < open.book.chapters.size) {
                heard.first { c <= it + WRITE_AHEAD }
                if (SummaryPlan.countWords(open.book.chapters[c].text) == 0) { written.value = written.value + (c to null); c++; continue }
                mutable.value = mutable.value.copy(writing = c)
                val summary = write(open, c) ?: return@launch
                written.value = written.value + (c to summary)
                mutable.value = mutable.value.copy(writing = null, writtenUntil = c)
                c++
            }
            mutable.value = mutable.value.copy(writing = null)
        }
    }

    /** The summary of [chapter], trying again a few times after a passing failure; null after a lasting one, which is shown. */
    private suspend fun write(open: OpenBook, chapter: Int): ChapterSummary? {
        var attempt = 0
        while (true) {
            try { return summaries.obtain(open.book, chapter, settings.value.summaryPercent) }
            catch (e: CancellationException) { throw e }
            catch (e: SummaryException) {
                if (!e.retryable || ++attempt >= RETRIES) { mutable.value = mutable.value.copy(writing = null, summaryError = e); return null }
                delay(RETRY_MS * attempt)
            } catch (e: Exception) {
                mutable.value = mutable.value.copy(writing = null, summaryError = SummaryException(SummaryException.Kind.OTHER, e.message.orEmpty(), e)); return null
            }
        }
    }

    /** Speaks each written summary in order, [VOICE_AHEAD] chapter ahead of the one heard, and queues it in the player. */
    private suspend fun voiceLoop(open: OpenBook, from: Int, voice: ResolvedVoice) {
        val folder = File(library.summaryDir(open.book.id), "audio")
        var c = from
        while (c < open.book.chapters.size) {
            heard.first { c <= it + VOICE_AHEAD }
            val summary = written.first { c in it }[c]
            if (summary != null) {
                for ((i, piece) in pieces(open, c, summary).withIndex()) {
                    // Nothing left to play: hand the first words over as they are spoken instead of waiting for the whole piece.
                    val starving = player.playWhenReady && (player.mediaItemCount == 0 || player.playbackState == Player.STATE_ENDED)
                    var parts = 0
                    val early = if (starving) EarlyParts(earlyDir, hurry = true) { part -> withContext(Dispatchers.Main) { add(open, c, i, part); parts++ } } else null
                    val file = try { renderer.render(folder, voice, piece, early) } catch (e: CancellationException) { throw e }
                        catch (e: VoiceUnavailable) { mutable.value = mutable.value.copy(voiceError = e.reason, playing = false); player.playWhenReady = false; return }
                        catch (e: Exception) { continue }
                    if (parts == 0 && file.isFile) add(open, c, i, file)
                }
            }
            mutable.value = mutable.value.copy(voicedUntil = c)
            c++
        }
        allQueued = true
        if (player.playbackState == Player.STATE_ENDED) finish()
    }

    /** The summary as spoken pieces: the chapter title first, then the summary in pieces of a few sentences like the book's. */
    private fun pieces(open: OpenBook, chapter: Int, summary: ChapterSummary): List<BookPiece> {
        val title = open.book.chapters[chapter].title.trim()
        val parts = buildList {
            if (title.any(Char::isLetterOrDigit)) add(title to Pause.PARAGRAPH)
            Chunker.split(summary.text).forEach { add(it.text to it.pause) }
        }
        return parts.mapIndexed { i, (text, pause) -> BookPiece(i, chapter, text, pause) }
    }

    private fun add(open: OpenBook, chapter: Int, index: Int, file: File) {
        val meta = MediaMetadata.Builder().setTitle(open.book.chapters[chapter].title).setArtist(open.book.title).build()
        val count = player.mediaItemCount
        player.addMediaItem(MediaItem.Builder().setMediaId("$chapter:$index").setUri(Uri.fromFile(file)).setMediaMetadata(meta).build())
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
        if (player.playbackState == Player.STATE_ENDED) player.seekTo(count, 0)
    }

    companion object {
        /** Summaries written ahead of the one heard: the service may take half a minute, so two are kept ready. */
        const val WRITE_AHEAD = 2
        /** Summaries spoken ahead of the one heard. The phone speaks faster than it plays, so one is enough. */
        const val VOICE_AHEAD = 1
        private const val RETRIES = 4
        private const val RETRY_MS = 8_000L
    }
}
