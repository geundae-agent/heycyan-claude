package com.fersaiyan.cyanbridge.codecapture

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.security.KeyPairGenerator
import java.security.spec.MGF1ParameterSpec
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
class PaChatClientTest {
    private val capture = PaChatClient.Capture(
        CapturePurpose.CODE, "auto", "세션 12-10 10:00", "App.kt | kotlin", "+12 val x = 1", imageFallbackNote = null,
    )

    @Test fun payloadMatchesPaProtocol() {
        val p = PaChatClient.buildPayload("pv", capture)
        assertEquals(setOf("protocol", "mode", "project", "message"), p.keys().asSequence().toSet())
        assertEquals("pa-request-v3", p.getString("protocol"))
        assertEquals("project", p.getString("mode"))
        assertEquals("pv", p.getString("project"))
        val m = p.getString("message")
        assertTrue(m.startsWith("#capture/code "))
        assertTrue(m.contains("자동 추천"))
        assertTrue(m.contains("+12 val x = 1"))
        assertTrue(m.contains("App.kt | kotlin"))
        assertTrue(m.contains(CodeCaptureEngine.SYSTEM_PROMPT.lines().first()))
    }

    @Test fun blankProjectFallsBackToPv() = assertEquals("pv", PaChatClient.buildPayload("  ", capture).getString("project"))

    @Test fun purposeChangesTagAndInstructions() {
        val docs = PaChatClient.buildMessage(capture.copy(purpose = CapturePurpose.DOCS, purposeSource = "manual"))
        assertTrue(docs.startsWith("#capture/docs "))
        assertTrue(docs.contains("직접 선택"))
        assertTrue(docs.contains("자료로 정리"))
        assertFalse(docs.contains(CodeCaptureEngine.SYSTEM_PROMPT.lines().first()))
        val memo = PaChatClient.buildMessage(capture.copy(purpose = CapturePurpose.MEMO, full = true))
        assertTrue(memo.startsWith("#capture/memo "))
        assertTrue(memo.contains("[전체 누적 텍스트(OCR)]"))
    }

    @Test fun deviceIdIsUuidV8() {
        repeat(50) {
            val id = PaChatClient.deviceId()
            val u = UUID.fromString(id)
            assertEquals(8, u.version())
            assertEquals(2, u.variant())
            assertEquals(id, u.toString())
        }
    }

    @Test fun aadMatchesPythonCompactJson() {
        assertEquals("[\"pa-chat-v1\",\"owner\",\"abc\",\"request\"]", String(PaChatClient.aad("owner", "abc", "request")))
        assertEquals("[\"pa-chat-v1\",\"주인\\\"/\",\"x\",\"reply\"]", String(PaChatClient.aad("주인\"/", "x", "reply")))
    }

    @Test fun sealRoundTripAndChunks() {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(3072) }.generateKeyPair()
        val spki = Base64.getEncoder().encodeToString(kp.public.encoded)
        val payload = PaChatClient.buildPayload("pv", capture.copy(excerpt = "가".repeat(20_000))).toString()
        val sealed = PaChatClient.seal("owner", PaChatClient.loadPublicKey(spki), payload)
        val body = sealed.body
        assertEquals(setOf("id", "key", "iv", "ciphertext"), body.keys().asSequence().toSet())
        assertEquals(384, Base64.getDecoder().decode(body.getString("key")).size)
        assertEquals(12, Base64.getDecoder().decode(body.getString("iv")).size)

        // Server side: RSA-OAEP SHA-256/MGF1-SHA-256 (python cryptography default for OAEP(SHA256)).
        val rsa = Cipher.getInstance("RSA/ECB/OAEPPadding")
        rsa.init(Cipher.DECRYPT_MODE, kp.private,
            OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
        val keys = rsa.doFinal(Base64.getDecoder().decode(body.getString("key")))
        assertTrue(keys.contentEquals(sealed.keys))
        val aes = Cipher.getInstance("AES/GCM/NoPadding")
        aes.init(Cipher.DECRYPT_MODE, SecretKeySpec(keys, 0, 32, "AES"), GCMParameterSpec(128, Base64.getDecoder().decode(body.getString("iv"))))
        aes.updateAAD(PaChatClient.aad("owner", sealed.id, "request"))
        assertEquals(payload, String(aes.doFinal(Base64.getDecoder().decode(body.getString("ciphertext")))))

        // Reply: encrypted with keys[32:], AAD direction "reply".
        val iv = ByteArray(12) { 7 }
        val enc = Cipher.getInstance("AES/GCM/NoPadding")
        enc.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys, 32, 32, "AES"), GCMParameterSpec(128, iv))
        enc.updateAAD(PaChatClient.aad("owner", sealed.id, "reply"))
        val replyCt = enc.doFinal("{\"ok\":true,\"text\":\"답\"}".toByteArray())
        val opened = PaChatClient.openReply("owner", sealed.id, sealed.keys, JSONObject()
            .put("iv", Base64.getEncoder().encodeToString(iv)).put("ciphertext", Base64.getEncoder().encodeToString(replyCt)))
        assertEquals("답", opened.getString("text"))

        // Chunks: all but last exactly 18000 chars, no padding mid-way, concatenation == ciphertext.
        val parts = PaChatClient.chunks(sealed, 18_000)
        assertTrue(parts.size > 1)
        parts.dropLast(1).forEach { assertEquals(18_000, it.getString("ciphertext").length); assertFalse(it.getString("ciphertext").contains('=')) }
        assertEquals(body.getString("ciphertext"), parts.joinToString("") { it.getString("ciphertext") })
        parts.forEachIndexed { i, part ->
            assertEquals(setOf("id", "key", "iv", "ciphertext", "index", "count"), part.keys().asSequence().toSet())
            assertEquals(i, part.getInt("index")); assertEquals(parts.size, part.getInt("count"))
        }

        // Interop vector for an out-of-band Python check against personal-assistant's crypto (optional).
        System.getenv("PA_VECTOR_OUT")?.let { out ->
            File(out).writeText(JSONObject().put("private_pkcs8", Base64.getEncoder().encodeToString(kp.private.encoded))
                .put("body", body).put("payload", payload).toString())
        }
    }
}
