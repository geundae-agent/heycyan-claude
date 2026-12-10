package com.fersaiyan.cyanbridge.codecapture

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/**
 * Client for the personal-assistant (개인비서) device channel `/api/chat-device` (protocol pa-request-v3).
 *
 * Wire format (personal-assistant web/pa_web/chat.py + runtime/pa_chat/crypto.py):
 *  - Bearer device token (server stores only its SHA-256; token must be >= 32 chars).
 *  - Request id = UUID version 8 (device ids; browser ids are v4).
 *  - 64 random bytes wrapped with RSA-OAEP(SHA-256, MGF1-SHA-256) using the server's SPKI public key:
 *    bytes[0..32) = AES-256-GCM request key, bytes[32..64) = reply key.
 *  - AAD = compact JSON ["pa-chat-v1", owner, id, "request"|"reply"].
 *  - Plaintext = {"protocol":"pa-request-v3","mode":"project","project":"pv","message":"..."} — text only.
 *  - Large ciphertext: base64 split into max_upload_chunk_chars parts → /chunks then /commit.
 *  - Poll GET /api/chat-device/{id} until state=done, decrypt reply, then DELETE.
 * Server limits: one job in flight, >= 15 s between submits, only projects whitelisted for devices.
 */
object PaChatClient {
    const val PROTOCOL = "pa-request-v3"
    const val DEFAULT_PROJECT = "pv"
    const val MIN_SUBMIT_INTERVAL_MS = 16_000L
    private const val PREFS = "code_capture_pa"
    private val random = SecureRandom()

    // ---- settings ----
    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun baseUrl(c: Context) = prefs(c).getString("base_url", "").orEmpty()
    fun setBaseUrl(c: Context, v: String) = prefs(c).edit().putString("base_url", v.trim().trimEnd('/')).apply()
    fun token(c: Context) = prefs(c).getString("token", "").orEmpty()
    fun setToken(c: Context, v: String) = prefs(c).edit().putString("token", v.trim()).apply()
    fun project(c: Context) = prefs(c).getString("project", DEFAULT_PROJECT).orEmpty().ifBlank { DEFAULT_PROJECT }
    fun setProject(c: Context, v: String) = prefs(c).edit().putString("project", v.trim().ifBlank { DEFAULT_PROJECT }).apply()
    fun configured(c: Context) = baseUrl(c).isNotBlank() && token(c).length >= 32

    // ---- payload (pure, unit-tested) ----
    data class Capture(
        val purpose: CapturePurpose,
        val purposeSource: String,     // "manual" | "auto"
        val sessionTitle: String,
        val fileHint: String,
        val excerpt: String,           // OCR changed lines (or full transcript for a review)
        val full: Boolean = false,
        val imageFallbackNote: String? = null,
    )

    /** The user-visible message body: purpose tag first, then purpose instructions, then OCR text. */
    fun buildMessage(c: Capture): String = buildString {
        append(c.purpose.marker).append(" [HeyCyan 안경 캡처 · 목적: ").append(c.purpose.label)
            .append(if (c.purposeSource == "manual") " (직접 선택)" else " (자동 추천)").append("]\n")
        append("세션: ").append(c.sessionTitle).append('\n')
        if (c.fileHint.isNotBlank()) append("파일/자료: ").append(c.fileHint).append('\n')
        c.imageFallbackNote?.let { append("참고: ").append(it).append('\n') }
        append("\n[처리 지침]\n")
        append(if (c.full) c.purpose.fullReviewSystemPrompt() else c.purpose.systemPrompt()).append("\n\n")
        append(if (c.full) "[전체 누적 텍스트(OCR)]\n```\n" + c.excerpt + "\n```" else "[${c.purpose.excerptLabel}]\n" + c.excerpt)
    }

    fun buildPayload(project: String, c: Capture): JSONObject = JSONObject()
        .put("protocol", PROTOCOL)
        .put("mode", "project")
        .put("project", project.trim().ifBlank { DEFAULT_PROJECT })
        .put("message", buildMessage(c))

    // ---- crypto (pure, unit-tested) ----
    fun deviceId(rnd: SecureRandom = random): String {
        val b = ByteArray(16).also { rnd.nextBytes(it) }
        b[6] = ((b[6].toInt() and 0x0f) or 0x80).toByte()
        b[8] = ((b[8].toInt() and 0x3f) or 0x80).toByte()
        var msb = 0L; var lsb = 0L
        for (i in 0 until 8) msb = (msb shl 8) or (b[i].toLong() and 0xff)
        for (i in 8 until 16) lsb = (lsb shl 8) or (b[i].toLong() and 0xff)
        return UUID(msb, lsb).toString()
    }

    /** Same bytes as Python json.dumps([...], ensure_ascii=False, separators=(',', ':')). */
    fun aad(owner: String, id: String, direction: String): ByteArray =
        listOf("pa-chat-v1", owner, id, direction).joinToString(",", "[", "]") { jsonString(it) }.toByteArray(Charsets.UTF_8)

    internal fun jsonString(s: String): String = buildString {
        append('"')
        for (ch in s) when {
            ch == '"' -> append("\\\"")
            ch == '\\' -> append("\\\\")
            ch == '\n' -> append("\\n")
            ch == '\r' -> append("\\r")
            ch == '\t' -> append("\\t")
            ch == '\b' -> append("\\b")
            ch == '\u000c' -> append("\\f")
            ch < ' ' -> append(String.format("\\u%04x", ch.code))
            else -> append(ch)
        }
        append('"')
    }

    fun loadPublicKey(spkiB64: String): PublicKey =
        KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(spkiB64)))

    private val OAEP = OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT)

    data class Sealed(val id: String, val keys: ByteArray, val body: JSONObject)

    fun seal(owner: String, publicKey: PublicKey, plaintext: String, id: String = deviceId()): Sealed {
        val keys = ByteArray(64).also { random.nextBytes(it) }
        val iv = ByteArray(12).also { random.nextBytes(it) }
        val aes = Cipher.getInstance("AES/GCM/NoPadding")
        aes.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keys, 0, 32, "AES"), GCMParameterSpec(128, iv))
        aes.updateAAD(aad(owner, id, "request"))
        val ct = aes.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        val rsa = Cipher.getInstance("RSA/ECB/OAEPPadding")
        rsa.init(Cipher.ENCRYPT_MODE, publicKey, OAEP)
        val wrapped = rsa.doFinal(keys)
        val enc = Base64.getEncoder()
        return Sealed(id, keys, JSONObject().put("id", id).put("key", enc.encodeToString(wrapped))
            .put("iv", enc.encodeToString(iv)).put("ciphertext", enc.encodeToString(ct)))
    }

    fun openReply(owner: String, id: String, keys: ByteArray, reply: JSONObject): JSONObject {
        val dec = Base64.getDecoder()
        val aes = Cipher.getInstance("AES/GCM/NoPadding")
        aes.init(Cipher.DECRYPT_MODE, SecretKeySpec(keys, 32, 32, "AES"), GCMParameterSpec(128, dec.decode(reply.getString("iv"))))
        aes.updateAAD(aad(owner, id, "reply"))
        return JSONObject(String(aes.doFinal(dec.decode(reply.getString("ciphertext"))), Charsets.UTF_8))
    }

    /** Splits base64 ciphertext into upload parts (all but the last exactly [size] chars, no padding mid-way). */
    fun chunks(sealed: Sealed, size: Int): List<JSONObject> {
        val text = sealed.body.getString("ciphertext")
        val count = (text.length + size - 1) / size
        return (0 until count).map { i ->
            JSONObject(sealed.body.toString())
                .put("ciphertext", text.substring(i * size, minOf(text.length, (i + 1) * size)))
                .put("index", i).put("count", count)
        }
    }

    // ---- network ----
    data class Config(val owner: String, val publicKey: String, val online: Boolean, val chunkChars: Int)

    data class Result(val ok: Boolean, val text: String, val errorCode: String?)

    class PaException(val code: Int, msg: String) : Exception(msg)

    private fun http(c: Context, method: String, path: String, body: JSONObject? = null, timeoutMs: Int = 30_000): JSONObject {
        val conn = URL(baseUrl(c) + path).openConnection() as HttpURLConnection
        try {
            conn.requestMethod = method
            conn.connectTimeout = 15_000
            conn.readTimeout = timeoutMs
            conn.setRequestProperty("Authorization", "Bearer " + token(c))
            conn.setRequestProperty("Accept", "application/json")
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream else conn.errorStream)?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                val detail = runCatching { JSONObject(text).optString("detail") }.getOrNull().orEmpty()
                throw PaException(code, "PA HTTP $code ${detail.ifBlank { text.take(120) }}".trim())
            }
            return if (text.isBlank() || text == "null") JSONObject() else JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    fun config(c: Context): Config {
        val o = http(c, "GET", "/api/chat-device/config")
        if (o.optString("protocol") != PROTOCOL) throw PaException(0, "PA 프로토콜 불일치: ${o.optString("protocol")}")
        return Config(o.getString("owner"), o.getString("public_key"), o.optBoolean("online"),
            o.optInt("max_upload_chunk_chars", 18_000).takeIf { it > 0 } ?: 18_000)
    }

    fun healthCheck(c: Context): String = runCatching {
        val cfg = config(c)
        "PA 연결됨 · Mac worker ${if (cfg.online) "온라인" else "오프라인"} · 프로젝트 ${project(c)}"
    }.getOrElse { "PA 연결 실패: ${it.message}" }

    /** Sends one capture and blocks (IO thread) until the PA worker answers or [timeoutMs] passes. */
    fun send(c: Context, payload: JSONObject, timeoutMs: Long = 300_000): Result {
        val cfg = config(c)
        if (!cfg.online) throw PaException(503, "Mac worker 오프라인")
        val sealed = seal(cfg.owner, loadPublicKey(cfg.publicKey), payload.toString())
        val id = sealed.id
        if (sealed.body.getString("ciphertext").length <= cfg.chunkChars) {
            http(c, "POST", "/api/chat-device", sealed.body)
        } else {
            chunks(sealed, cfg.chunkChars).forEach { http(c, "POST", "/api/chat-device/$id/chunks", it) }
            http(c, "POST", "/api/chat-device/$id/commit")
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        try {
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(2_000)
                val st = http(c, "GET", "/api/chat-device/$id")
                if (st.optString("state") == "done") {
                    val reply = st.optJSONObject("reply") ?: throw PaException(0, "PA 응답 없음")
                    val o = openReply(cfg.owner, id, sealed.keys, reply)
                    return Result(o.optBoolean("ok"), o.optString("text"), o.optString("error_code").ifBlank { null })
                }
            }
            throw PaException(504, "PA 응답 시간 초과")
        } finally {
            runCatching { http(c, "DELETE", "/api/chat-device/$id") }
        }
    }
}
