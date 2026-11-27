package io.github.bunyu.reader.summary

import kotlin.math.roundToInt

/**
 * How long a chapter summary should be, and the words sent to the model to get it. A word is what the
 * reader counts: a run of letters or digits between spaces, so a Vietnamese word is one syllable.
 */
object SummaryPlan {
    /** The lengths offered, in percent of the chapter's words. */
    const val MIN_PERCENT = 5
    const val MAX_PERCENT = 60
    const val STEP = 5
    const val DEFAULT_PERCENT = 20
    /** A shorter summary says too little to be worth reading, even for a short chapter. */
    const val MIN_WORDS = 40
    /** A summary within this share of the target is accepted; further off, the model is asked once to rewrite it. */
    const val TOLERANCE = 0.2

    private val WORD = Regex("""[\p{L}\p{M}\p{N}]+(?:['’\-][\p{L}\p{M}\p{N}]+)*""")

    fun countWords(text: String): Int = WORD.findAll(text).count()

    fun clampPercent(percent: Int): Int = (Math.round(percent / STEP.toFloat()) * STEP).coerceIn(MIN_PERCENT, MAX_PERCENT)

    /** The number of words to aim for: [percent] of the chapter, never under [MIN_WORDS] nor over the chapter itself. */
    fun targetWords(chapterWords: Int, percent: Int): Int =
        (chapterWords * percent / 100.0).roundToInt().coerceAtLeast(MIN_WORDS).coerceAtMost(chapterWords.coerceAtLeast(1))

    fun range(target: Int): IntRange = (target * (1 - TOLERANCE)).roundToInt()..(target * (1 + TOLERANCE)).roundToInt()

    fun closeEnough(words: Int, target: Int): Boolean = words in range(target)

    val SYSTEM: String = """
        Bạn tóm tắt từng chương truyện cho một người đang đọc truyện trên điện thoại.

        Yêu cầu:
        - Viết bằng ngôn ngữ của chương (thường là tiếng Việt), văn xuôi tự nhiên, dễ đọc.
        - Kể lại diễn biến theo đúng thứ tự trong chương: ai làm gì, vì sao, kết quả ra sao.
        - Giữ nguyên tên nhân vật, địa danh, môn phái, chiêu thức, cảnh giới, vật phẩm và các con số quan trọng.
        - Chỉ dựa vào nội dung chương. Không bịa thêm, không đoán chương sau, không bình luận hay đánh giá.
        - Không mở đầu kiểu "Chương này kể về", không tiêu đề, không gạch đầu dòng, không Markdown.
          Chia đoạn bằng một dòng trống khi bản tóm tắt dài.
        - Độ dài là yêu cầu bắt buộc: viết đúng khoảng số từ được yêu cầu. Một từ là một tiếng
          (các tiếng cách nhau bằng dấu cách). Bản tóm tắt dài thì giữ nhiều chi tiết và lời thoại quan trọng hơn;
          bản ngắn thì chỉ giữ các diễn biến chính.
    """.trimIndent()

    fun request(bookTitle: String, chapterTitle: String, chapter: String, chapterWords: Int, percent: Int): String {
        val target = targetWords(chapterWords, percent)
        val range = range(target)
        return buildString {
            append("Hãy tóm tắt chương sau trong khoảng $target từ (từ ${range.first} đến ${range.last} từ). ")
            append("Chương gốc có $chapterWords từ, nên bản tóm tắt bằng khoảng $percent% chương.\n\n")
            if (bookTitle.isNotBlank()) append("Truyện: ").append(bookTitle).append('\n')
            if (chapterTitle.isNotBlank()) append("Chương: ").append(chapterTitle).append('\n')
            append("\n<chuong>\n").append(chapter.trim()).append("\n</chuong>")
        }
    }

    /** A second request for a summary of [words] words that missed its [target]: the same chapter, asked again with the first try to fix. */
    fun revision(chapter: String, summary: String, words: Int, target: Int): String {
        val range = range(target)
        val how = if (words < target) "dài hơn: thêm các diễn biến, chi tiết và lời thoại quan trọng từ chương" else "ngắn hơn: bỏ các chi tiết phụ, chỉ giữ diễn biến chính"
        return buildString {
            append("Bản tóm tắt dưới đây có $words từ, nhưng cần khoảng $target từ (từ ${range.first} đến ${range.last} từ). ")
            append("Hãy viết lại cho $how, vẫn theo đúng các yêu cầu. Chỉ trả về bản tóm tắt mới.\n\n")
            append("<chuong>\n").append(chapter.trim()).append("\n</chuong>\n\n")
            append("<ban_tom_tat>\n").append(summary.trim()).append("\n</ban_tom_tat>")
        }
    }

    /** The model's answer as the page shows it: stray Markdown and a heading line it was told not to write are taken off. */
    fun clean(answer: String): String = answer.trim()
        .lines().dropWhile { it.isBlank() || it.trimStart().startsWith("#") }
        .joinToString("\n") { it.replace(Regex("""\*\*|__"""), "").trimEnd() }
        .replace(Regex("""\n{3,}"""), "\n\n").trim()
}
