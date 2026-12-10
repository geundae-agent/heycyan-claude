package com.fersaiyan.cyanbridge.codecapture

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CapturePurposeClassifierTest {
    private val kotlin = """
        class Foo(private val repo: Repo) {
            fun load(id: Long): User? {
                val user = repo.find(id) ?: return null
                if (user.active && id > 0) println(user.name)
                return user
            }
        }
    """.trimIndent()

    private val sql = """
        SELECT a.id, b.name FROM vp_main a
        INNER JOIN vp_bulk b ON a.id = b.main_id
        WHERE a.status = 'Y' AND b.del_yn = 'N';
    """.trimIndent()

    private val prose = """
        스마트 안경은 사용자가 보는 화면을 주기적으로 촬영해 기록을 남길 수 있습니다.
        이 문서는 캡처한 자료를 개인비서 시스템으로 보내는 방법을 설명합니다.
        먼저 기기에서 문자 인식을 하고 바뀐 줄만 서버로 보내 비용을 줄입니다.
        이미지는 문자 인식이 실패했을 때만 보조 수단으로 사용합니다.
    """.trimIndent()

    private val memo = "우유 2개 사기\n세탁소 금요일 오후\n김대리 010-1234-5678\n회의 3시"

    @Test fun codeIsCode() = assertEquals(CapturePurpose.CODE, CapturePurposeClassifier.suggest(kotlin)!!.purpose)
    @Test fun sqlIsCode() = assertEquals(CapturePurpose.CODE, CapturePurposeClassifier.suggest(sql)!!.purpose)
    @Test fun proseIsDocs() = assertEquals(CapturePurpose.DOCS, CapturePurposeClassifier.suggest(prose)!!.purpose)
    @Test fun shortListIsMemo() = assertEquals(CapturePurpose.MEMO, CapturePurposeClassifier.suggest(memo)!!.purpose)
    @Test fun tooShortGivesNoSuggestion() = assertNull(CapturePurposeClassifier.suggest("x = 1"))

    @Test fun codeScoreSeparates() {
        assertTrue(CapturePurposeClassifier.suggest(kotlin)!!.codeScore > CapturePurposeClassifier.suggest(prose)!!.codeScore)
    }

    @Test fun manualChoiceIsNeverOverridden() {
        val s = CapturePurposeClassifier.suggest(kotlin)
        assertEquals(CapturePurpose.MEMO, CapturePurposeClassifier.resolve(CapturePurpose.MEMO, s))
        assertEquals(CapturePurpose.DOCS, CapturePurposeClassifier.resolve(CapturePurpose.DOCS, s))
        assertEquals(CapturePurpose.CODE, CapturePurposeClassifier.resolve(null, s))
        assertEquals(CapturePurpose.CODE, CapturePurposeClassifier.resolve(null, null))
    }

    @Test fun sessionPurposeKeepsManualOverAuto() {
        val s = CodeCaptureEngine.Session(1, "t", "", mutableListOf(), manualPurpose = CapturePurpose.DOCS,
            autoPurpose = CapturePurpose.CODE)
        assertEquals(CapturePurpose.DOCS, s.purpose)
        assertEquals("manual", s.purposeSource)
        s.manualPurpose = null
        assertEquals(CapturePurpose.CODE, s.purpose)
        assertEquals("auto", s.purposeSource)
    }

    @Test fun eachPurposeHasOwnTagAndPrompt() {
        val tags = CapturePurpose.values().map { it.tag }.toSet()
        val prompts = CapturePurpose.values().map { it.systemPrompt() }.toSet()
        assertEquals(3, tags.size)
        assertEquals(3, prompts.size)
        assertEquals(CapturePurpose.DOCS, CapturePurpose.fromTag("docs"))
        assertNull(CapturePurpose.fromTag("auto"))
    }
}
