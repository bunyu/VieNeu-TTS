package io.github.bunyu.reader

import io.github.bunyu.reader.summary.ChapterSummarizer
import io.github.bunyu.reader.summary.SummaryPlan
import io.github.bunyu.reader.summary.TextModel
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterSummaryTest {
    @Test fun countsVietnameseSyllablesAsWords() {
        assertEquals(11, SummaryPlan.countWords("Lâm Phong rút kiếm, chém một nhát — trời đất rung chuyển!"))
        assertEquals(3, SummaryPlan.countWords("  Hà-Nội 2026 \n\n đẹp "))
        // Decomposed accents (a base letter followed by a combining mark) are still one word.
        assertEquals(2, SummaryPlan.countWords("Tiếng Việt"))
        assertEquals(0, SummaryPlan.countWords(" … — ! "))
    }

    @Test fun targetIsAShareOfTheChapterWithAFloor() {
        assertEquals(800, SummaryPlan.targetWords(4000, 20))
        assertEquals(SummaryPlan.MIN_WORDS, SummaryPlan.targetWords(100, 5))
        assertEquals(30, SummaryPlan.targetWords(30, 20))
        assertEquals(20, SummaryPlan.clampPercent(22))
        assertEquals(SummaryPlan.MAX_PERCENT, SummaryPlan.clampPercent(95))
        assertEquals(SummaryPlan.MIN_PERCENT, SummaryPlan.clampPercent(0))
        assertTrue(SummaryPlan.closeEnough(850, 800))
        assertFalse(SummaryPlan.closeEnough(500, 800))
    }

    @Test fun requestNamesTheLengthAndCarriesTheChapter() {
        val message = SummaryPlan.request("Đạo Dịch", "Chương 3", "chữ của chương", 4000, 20)
        assertTrue(message.contains("khoảng 800 từ (từ 640 đến 960 từ)"))
        assertTrue(message.contains("<chuong>\nchữ của chương\n</chuong>"))
    }

    @Test fun cleanTakesOffHeadingsAndBold() {
        assertEquals("Lâm Phong thắng.", SummaryPlan.clean("## Tóm tắt\n\nLâm Phong **thắng**."))
        assertEquals("Một.\n\nHai.", SummaryPlan.clean("Một.\n\n\n\nHai."))
    }

    private class Fake(vararg answers: String) : TextModel {
        val asked = mutableListOf<String>()
        private val queue = ArrayDeque(answers.toList())
        override val name = "fake"
        override suspend fun complete(system: String, user: String, onPartial: (String) -> Unit): String { asked += user; return queue.removeFirst().also(onPartial) }
    }

    private fun words(n: Int) = List(n) { "chữ" }.joinToString(" ")
    private val chapter = words(1000)

    @Test fun keepsAnAnswerOfTheRightLength() = runTest {
        val model = Fake(words(210))
        val summary = ChapterSummarizer(model).summarize("", "", chapter, 20)
        assertEquals(1, model.asked.size)
        assertEquals(210, summary.words)
        assertEquals(21, summary.actualPercent)
    }

    @Test fun asksOnceMoreWhenFarOffAndKeepsTheCloserAnswer() = runTest {
        val model = Fake(words(60), words(190))
        val summary = ChapterSummarizer(model).summarize("", "", chapter, 20)
        assertEquals(2, model.asked.size)
        assertTrue(model.asked[1].contains("có 60 từ, nhưng cần khoảng 200 từ"))
        assertEquals(190, summary.words)
    }

    @Test fun keepsTheFirstAnswerWhenTheRewriteIsWorse() = runTest {
        val model = Fake(words(300), words(500))
        assertEquals(300, ChapterSummarizer(model).summarize("", "", chapter, 20).words)
    }
}
