package com.fersaiyan.cyanbridge.codecapture

/**
 * Pure-Kotlin text helpers for code capture (no Android deps, unit-tested):
 * OCR text normalization/similarity, line-overlap stitching of scrolled screens, and line diffs.
 */
object CodeText {
    /** Collapses whitespace and case so OCR jitter (spacing, quotes) does not count as a change. */
    fun normLine(s: String): String = s.trim().lowercase()
        .replace('‘', '\'').replace('’', '\'').replace('“', '"').replace('”', '"')
        .replace(Regex("\\s+"), " ")

    fun normLines(text: String): List<String> = text.lines().map { normLine(it) }.filter { it.isNotEmpty() }

    /** Levenshtein-based similarity 0..1 (1 = identical). */
    fun similarity(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        return 1.0 - levenshtein(a, b).toDouble() / maxOf(a.length, b.length)
    }

    /** Whole-frame similarity of normalized OCR text (0..1). */
    fun frameSimilarity(prev: String, cur: String): Double {
        val a = normLines(prev)
        val b = normLines(cur)
        if (a.isEmpty() && b.isEmpty()) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val ja = a.joinToString("\n")
        val jb = b.joinToString("\n")
        if (ja.length + jb.length <= 6000) return similarity(ja, jb)
        val matched = b.count { l -> a.any { lineEq(it, l) } }
        return matched.toDouble() / maxOf(a.size, b.size)
    }

    /**
     * "Unchanged screen" test used to skip Claude: high whole-text similarity AND almost no changed lines
     * (similarity alone misses a scroll through repetitive code or a one-token edit in a long file).
     */
    fun isSameFrame(prev: String, cur: String, threshold: Double): Boolean {
        if (prev.isEmpty()) return false
        if (frameSimilarity(prev, cur) < threshold) return false
        return changedLines(prev, cur).isEmpty()
    }

    fun lineEq(a: String, b: String): Boolean = lineEq(a, b, fuzzy = true)

    /** Exact after normalization, or (fuzzy) ≥ 0.9 similar for lines of 4+ chars (OCR jitter). */
    fun lineEq(a: String, b: String, fuzzy: Boolean): Boolean {
        val x = normLine(a)
        val y = normLine(b)
        if (x == y) return true
        if (!fuzzy || x.length < 4 || y.length < 4) return false
        return similarity(x, y) >= 0.9
    }

    /**
     * Merges [frame] into [transcript] by line overlap (fuzzy): frame already inside → refreshed in place;
     * transcript suffix == frame prefix (scrolled down) → overlap replaced by newer lines + rest appended;
     * frame suffix == transcript prefix (scrolled up) → prepended; no overlap → appended after a blank line.
     */
    fun stitch(transcript: String, frame: String): String {
        val t = transcript.lines().dropLastWhile { it.isBlank() }
        val f = frame.lines().dropWhile { it.isBlank() }.dropLastWhile { it.isBlank() }
        if (f.isEmpty()) return transcript
        if (t.isEmpty()) return f.joinToString("\n")
        // Exact (normalized) matches first, so repetitive code cannot fuzzy-match the wrong region.
        for (fuzzy in listOf(false, true)) {
            val inside = findBlock(t, f, fuzzy)
            if (inside >= 0) return (t.take(inside) + f + t.drop(inside + f.size)).joinToString("\n")
            val maxK = minOf(t.size, f.size)
            for (k in maxK downTo 1) {
                if (k < 2 && f.size > 1) break
                if ((0 until k).all { i -> lineEq(t[t.size - k + i], f[i], fuzzy) }) return (t.dropLast(k) + f).joinToString("\n")
            }
            for (k in maxK downTo 2) {
                if ((0 until k).all { i -> lineEq(f[f.size - k + i], t[i], fuzzy) }) return (f + t.drop(k)).joinToString("\n")
            }
        }
        return (t + "" + f).joinToString("\n")
    }

    private fun findBlock(t: List<String>, f: List<String>, fuzzy: Boolean): Int {
        if (f.size > t.size || f.size < 2) return -1
        for (s in 0..t.size - f.size) if (f.indices.all { i -> lineEq(t[s + i], f[i], fuzzy) }) return s
        return -1
    }

    /** Indices of [cur] lines not matched (fuzzy LCS) in [prev]: the new/changed portion. */
    fun changedLines(prev: String, cur: String): List<Int> {
        val a = if (prev.isEmpty()) emptyList() else prev.lines()
        val b = cur.lines()
        val n = a.size
        val m = b.size
        if (n.toLong() * m > 1_000_000) return b.indices.filter { i -> b[i].isNotBlank() && a.none { lineEq(it, b[i]) } }
        val na = a.map { normLine(it) }
        val nb = b.map { normLine(it) }
        // Stricter than lineEq: tiny OCR jitter (≤ ~1 char/20) is "same", a real one-token edit is "changed".
        val eq = Array(n) { i -> BooleanArray(m) { j -> na[i] == nb[j] || (na[i].length >= 20 && similarity(na[i], nb[j]) >= 0.95) } }
        val dp = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) for (j in m - 1 downTo 0) {
            dp[i][j] = if (eq[i][j]) dp[i + 1][j + 1] + 1 else maxOf(dp[i + 1][j], dp[i][j + 1])
        }
        val kept = BooleanArray(m)
        var i = 0
        var j = 0
        while (i < n && j < m) {
            when {
                eq[i][j] -> { kept[j] = true; i++; j++ }
                dp[i + 1][j] >= dp[i][j + 1] -> i++
                else -> j++
            }
        }
        return (0 until m).filter { !kept[it] && b[it].isNotBlank() }
    }

    /**
     * Only the changed lines of [cur] vs [prev] plus [context] neighbours, numbered as in [cur];
     * "+" marks new/changed lines, "…" separates hunks. Empty when nothing changed.
     */
    fun changedExcerpt(prev: String, cur: String, context: Int = 2): String {
        val lines = cur.lines()
        val changed = changedLines(prev, cur).toSet()
        if (changed.isEmpty()) return ""
        val show = BooleanArray(lines.size)
        changed.forEach { c -> for (k in maxOf(0, c - context)..minOf(lines.size - 1, c + context)) show[k] = true }
        return buildString {
            var last = -2
            for (idx in lines.indices) {
                if (!show[idx]) continue
                if (last >= 0 && idx != last + 1) append("…\n")
                append(if (idx in changed) "+" else " ").append(idx + 1).append(": ").append(lines[idx]).append('\n')
                last = idx
            }
        }.trimEnd()
    }

    /**
     * Applies a model-corrected snippet line by line: each corrected line replaces its closest transcript
     * line (normalized similarity ≥ 0.8, not already identical). Lines without a counterpart are ignored,
     * so a partial/hunked correction can never scramble the locally stitched transcript.
     */
    fun applyLineCorrections(transcript: String, corrected: String): String {
        val t = transcript.lines().toMutableList()
        val norm = t.map { normLine(it) }.toMutableList()
        for (c in corrected.lines()) {
            val nc = normLine(c)
            if (nc.length < 4) continue
            var best = -1
            var bestSim = 0.8
            for (i in t.indices) {
                if (norm[i].length < 4) continue
                val sim = similarity(norm[i], nc)
                if (sim == 1.0) { best = -1; break }
                if (sim >= bestSim) { bestSim = sim; best = i }
            }
            if (best >= 0) {
                val indent = t[best].takeWhile { it == ' ' || it == '\t' }
                t[best] = indent + c.trimStart()
                norm[best] = nc
            }
        }
        return t.joinToString("\n")
    }

    private fun levenshtein(a: String, b: String): Int {
        var prev = IntArray(b.length + 1) { it }
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            cur[0] = i
            for (j in 1..b.length) {
                val cost = if (a[i - 1] == b[j - 1]) 0 else 1
                cur[j] = minOf(cur[j - 1] + 1, prev[j] + 1, prev[j - 1] + cost)
            }
            val t = prev; prev = cur; cur = t
        }
        return prev[b.length]
    }
}
