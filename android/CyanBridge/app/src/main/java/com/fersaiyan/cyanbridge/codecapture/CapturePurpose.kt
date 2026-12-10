package com.fersaiyan.cyanbridge.codecapture

/**
 * Why a capture session exists. Chosen per session (manual) or suggested on-device from OCR text.
 * Each purpose has its own tag (sent to Hermes / PA) and its own prompt.
 */
enum class CapturePurpose(val tag: String, val label: String) {
    CODE("code", "코드 개발도움"),
    DOCS("docs", "문서/자료 수집"),
    MEMO("memo", "메모/기타");

    /** Hashtag-style marker placed at the top of every message so the receiver can route/filter. */
    val marker: String get() = "#capture/$tag"

    fun systemPrompt(): String = when (this) {
        CODE -> CodeCaptureEngine.SYSTEM_PROMPT
        DOCS -> DOCS_SYSTEM_PROMPT
        MEMO -> MEMO_SYSTEM_PROMPT
    }

    fun fullReviewSystemPrompt(): String = when (this) {
        CODE -> CodeCaptureEngine.REVIEW_SYSTEM_PROMPT
        DOCS -> DOCS_REVIEW_PROMPT
        MEMO -> MEMO_REVIEW_PROMPT
    }

    /** What the changed text is called in the user prompt. */
    val excerptLabel: String get() = when (this) {
        CODE -> "변경된 부분(OCR)"
        DOCS -> "새로 찍힌 문서 부분(OCR)"
        MEMO -> "새로 찍힌 내용(OCR)"
    }

    companion object {
        fun fromTag(tag: String?): CapturePurpose? = values().firstOrNull { it.tag == tag }

        const val DOCS_SYSTEM_PROMPT = """너는 스마트 안경으로 찍은 문서·자료(웹 페이지, 논문, 슬라이드, 책 등)의 OCR 텍스트를 받아 자료로 정리하는 어시스턴트다.
입력은 기기 OCR의 '새로 찍힌 줄'만이다(+ 표시 = 새/바뀐 줄, 숫자 = 누적 줄 번호).
규칙:
- OCR 오인식만 바로잡고 내용을 지어내지 말 것.
- 의미 없는 변화(잡음)면 ===DUPLICATE=== 한 줄만 출력.
- 그 외에는 아래 형식만 출력(한국어):
===FILE===
<자료 제목/출처 추정> | <종류(웹/논문/슬라이드/책 등)>
===NEW_CODE===
```text
<이번 부분 원문을 OCR 오류만 고쳐서>
```
===ADVICE===
<핵심 요약 3~5줄, 키워드, 나중에 찾아볼 거리>
===SPOKEN===
<한 문장 요약>"""

        const val DOCS_REVIEW_PROMPT = """너는 자료 정리 담당이다. 기기 OCR로 병합한 전체 문서를 정리한다.
아래 형식만 출력(한국어):
===FILE===
<자료 제목/출처 추정> | <종류>
===ADVICE===
<전체 요약, 목차, 핵심 인용, 후속 조사 항목>
===SPOKEN===
<한두 문장 요약>"""

        const val MEMO_SYSTEM_PROMPT = """너는 스마트 안경으로 찍은 화면/종이의 OCR 텍스트를 메모로 남기는 어시스턴트다.
입력은 기기 OCR의 '새로 찍힌 줄'만이다.
규칙:
- OCR 오인식만 바로잡을 것. 의미 없는 변화면 ===DUPLICATE=== 한 줄만 출력.
- 그 외에는 아래 형식만 출력(한국어, 매우 짧게):
===FILE===
<메모 제목> | memo
===NEW_CODE===
```text
<정리된 원문>
```
===ADVICE===
<할 일·날짜·연락처 등 눈에 띄는 항목 목록. 없으면 한 줄 요약>
===SPOKEN===
<한 문장>"""

        const val MEMO_REVIEW_PROMPT = """너는 메모 정리 담당이다. 누적된 메모 전체를 정리한다.
아래 형식만 출력(한국어):
===FILE===
<메모 제목> | memo
===ADVICE===
<요약과 할 일 목록>
===SPOKEN===
<한 문장>"""
    }
}

/**
 * Cheap on-device purpose suggestion from OCR text. Pure heuristics (no network, no model):
 * code-like symbols/keywords → CODE; long prose lines → DOCS; otherwise MEMO.
 * It only *suggests*: [resolve] never lets a suggestion override a manual choice.
 */
object CapturePurposeClassifier {
    data class Suggestion(val purpose: CapturePurpose, val confidence: Double, val codeScore: Double)

    private val KEYWORDS = Regex(
        "\\b(fun|val|var|def|class|import|return|public|private|protected|static|void|const|let|function|" +
            "if|else|for|while|switch|case|try|catch|throw|new|null|true|false|package|struct|interface|" +
            "override|async|await|lambda|self|this|elif|println|printf)\\b",
    )
    private val SQL = Regex("\\b(SELECT|FROM|WHERE|JOIN|INSERT|UPDATE|DELETE|GROUP BY|ORDER BY)\\b", RegexOption.IGNORE_CASE)
    private val CODE_LINE_END = Regex("[;{}):,]\\s*$")
    private val OPERATORS = Regex("(==|!=|=>|->|::|&&|\\|\\||\\+=|<=|>=|\\w\\(|\\)\\s*\\{|\\[\\d*\\]|//|/\\*|#include)")
    private val CALL_OR_ASSIGN = Regex("^\\s*[A-Za-z_][\\w.]*\\s*(\\(|=[^=])")
    private val INDENTED = Regex("^( {2,}|\\t)\\S")
    private val SENTENCE_END = Regex("([.!?。]|다\\.?|요\\.?|니다\\.?)\\s*$")

    /** Minimum OCR characters before we dare to suggest anything. */
    const val MIN_CHARS = 30

    fun suggest(text: String): Suggestion? {
        val lines = text.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
        val chars = lines.sumOf { it.length }
        if (chars < MIN_CHARS || lines.isEmpty()) return null
        var codeHits = 0.0
        var proseHits = 0.0
        for (line in lines) {
            var s = 0.0
            if (KEYWORDS.containsMatchIn(line) || SQL.containsMatchIn(line)) s += 1.0
            if (CODE_LINE_END.containsMatchIn(line)) s += 0.8
            if (OPERATORS.containsMatchIn(line)) s += 0.8
            if (CALL_OR_ASSIGN.containsMatchIn(line)) s += 0.6
            if (INDENTED.containsMatchIn(line)) s += 0.4
            codeHits += minOf(s, 2.0) / 2.0
            val words = line.trim().split(Regex("\\s+")).size
            if (words >= 6 && SENTENCE_END.containsMatchIn(line) && !CODE_LINE_END.containsMatchIn(line)) proseHits += 1.0
            else if (words >= 8 && s < 0.8) proseHits += 0.6
        }
        val codeScore = codeHits / lines.size
        val proseScore = proseHits / lines.size
        return when {
            codeScore >= 0.45 -> Suggestion(CapturePurpose.CODE, minOf(1.0, codeScore + 0.2), codeScore)
            proseScore >= 0.4 && chars >= 150 -> Suggestion(CapturePurpose.DOCS, minOf(1.0, proseScore + 0.2), codeScore)
            else -> Suggestion(CapturePurpose.MEMO, 0.5, codeScore)
        }
    }

    /**
     * Effective purpose: a manual choice always wins; otherwise the suggestion (if any), else [fallback].
     */
    fun resolve(manual: CapturePurpose?, suggestion: Suggestion?, fallback: CapturePurpose = CapturePurpose.CODE): CapturePurpose =
        manual ?: suggestion?.purpose ?: fallback
}
