package io.github.bunyu.reader.summary

import io.github.bunyu.reader.data.ReaderSettings
import io.github.bunyu.reader.data.StoredBook
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async

/**
 * Where every chapter summary comes from: the cache, or the service the reader chose. A chapter already being
 * summarised is not asked for twice (the summary sheet and the summary player may want the same one), and a request
 * runs on in [scope] when the screen that asked for it goes away, so the answer paid for is kept.
 */
class SummaryService(private val cache: SummaryCache, private val settings: ReaderSettings, private val scope: CoroutineScope) {
    private data class Key(val book: String, val chapter: Int, val percent: Int)
    private val running = HashMap<Key, Deferred<ChapterSummary>>()

    val hasKey get() = settings.value.summaryKey().isNotBlank()

    suspend fun cached(bookId: String, chapter: Int, percent: Int): ChapterSummary? = cache.get(bookId, chapter, percent)

    /** The summary of [chapter] at [percent]; made anew when [force], otherwise from the cache when it is there. */
    suspend fun obtain(book: StoredBook, chapter: Int, percent: Int, force: Boolean = false,
        onStep: (ChapterSummarizer.Step) -> Unit = {}, onPartial: (String) -> Unit = {}): ChapterSummary {
        val key = Key(book.id, chapter, percent)
        if (!force) cache.get(book.id, chapter, percent)?.let { return it }
        val deferred = synchronized(running) {
            running[key]?.takeIf { it.isActive && !force } ?: run {
                val s = settings.value
                if (s.summaryKey().isBlank()) throw SummaryException(SummaryException.Kind.NO_KEY)
                val model = s.summaryProvider.create(s.summaryKey(), s.summaryModel())
                val target = book.chapters[chapter]
                var self: Deferred<ChapterSummary>? = null
                val made = scope.async(start = CoroutineStart.LAZY) {
                    try {
                        ChapterSummarizer(model).summarize(book.title, target.title, target.text, percent, onStep, onPartial).also { cache.put(book.id, chapter, it) }
                    } finally { synchronized(running) { if (running[key] === self) running.remove(key) } }
                }
                self = made
                running[key] = made
                made.also { it.start() }
            }
        }
        onStep(ChapterSummarizer.Step.WRITING)
        return deferred.await()
    }
}
