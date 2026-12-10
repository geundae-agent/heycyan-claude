package com.fersaiyan.cyanbridge.codecapture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodeTextTest {
    private val code = (1..120).joinToString("\n") { i ->
        if (i % 10 == 1) "fun block$i(x: Int): Int {" else if (i % 10 == 0) "}" else "    val v$i = compute(x, $i) + offset$i"
    }.lines()

    private fun window(from: Int, size: Int = 30) = code.subList(from, minOf(code.size, from + size)).joinToString("\n")

    @Test
    fun ocrJitterCountsAsSame() {
        val a = window(0)
        val b = a.replace("    val", "  val").replace("compute(", "compute (")
        assertTrue(CodeText.isSameFrame(a, b, CodeCaptureEngine.OCR_SAME_THRESHOLD))
        assertTrue(!CodeText.isSameFrame(window(0), window(10), CodeCaptureEngine.OCR_SAME_THRESHOLD))
        assertTrue(!CodeText.isSameFrame(a, a.replace("offset5", "offset5 * 2"), CodeCaptureEngine.OCR_SAME_THRESHOLD))
    }

    @Test
    fun stitchesScrolledWindowsIntoWholeFile() {
        var t = ""
        for (start in listOf(0, 10, 20, 20, 40, 30, 60, 80, 90)) t = CodeText.stitch(t, window(start))
        assertEquals(code.joinToString("\n"), t)
    }

    @Test
    fun excerptHasOnlyChangedLines() {
        val prev = window(0)
        val cur = prev.replace("offset5", "offset5 * 2")
        val ex = CodeText.changedExcerpt(prev, cur, context = 1)
        assertEquals(3, ex.lines().size)
        assertTrue(ex.lines()[1].startsWith("+5: "))
    }

    @Test
    fun lineCorrectionsReplaceOcrErrors() {
        val t = "val total = items.sum()\nprintln(tota1)"
        assertEquals("val total = items.sum()\nprintln(total)", CodeText.applyLineCorrections(t, "println(total)"))
    }

    /** Simulated session: scrolls + repeats + one edit. Prints chars sent before vs after. */
    @Test
    fun measuresSaving() {
        val frames = mutableListOf<String>()
        for (s in listOf(0, 0, 10, 10, 20, 30, 30, 40, 50, 60, 60, 70, 80, 90, 90)) frames.add(window(s))
        frames.add(window(90).replace("offset95", "offset95 - 1"))
        frames.add(window(90).replace("offset95", "offset95 - 1"))
        var legacyT = ""
        var legacyChars = 0L
        var t = ""
        var analyzed = ""
        var last = ""
        var calls = 0
        var newChars = 0L
        for (f in frames) {
            legacyChars += CodeCaptureEngine.LEGACY_SYSTEM_PROMPT.length + CodeCaptureEngine.legacyUserPrompt(legacyT).length
            legacyT = CodeText.stitch(legacyT, f)
            if (CodeText.isSameFrame(last, f, CodeCaptureEngine.OCR_SAME_THRESHOLD)) continue
            last = f
            t = CodeText.stitch(t, f)
            val ex = CodeText.changedExcerpt(analyzed, t)
            if (ex.isBlank()) continue
            calls++
            newChars += CodeCaptureEngine.SYSTEM_PROMPT.length + CodeCaptureEngine.buildTextPrompt("Main.kt | kotlin", ex).length
            analyzed = t
        }
        println("SIM frames=${frames.size} legacyCalls=${frames.size}(+${frames.size} images) legacyChars=$legacyChars " +
            "newCalls=$calls(0 images) newChars=$newChars ratio=${"%.1f".format(100.0 * newChars / legacyChars)}%")
        assertTrue(calls < frames.size)
        assertTrue(newChars < legacyChars)
    }
}
