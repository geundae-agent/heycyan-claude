package com.fersaiyan.cyanbridge.codecapture

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.util.Log
import com.fersaiyan.cyanbridge.ai.image.ImageQuestionSource
import com.fersaiyan.cyanbridge.ai.image.ImageThumbnailQuality
import com.fersaiyan.cyanbridge.ai.questions.GlassesQuestions
import com.fersaiyan.cyanbridge.localmodels.remote.RemoteOpenAiClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * "Code capture" mode: the glasses photograph a code screen every N seconds, each new (non-duplicate)
 * frame goes to the OpenAI-compatible remote server (Claude through Hermes' api_server), which returns
 * the merged code transcript plus Korean development advice. Sessions are stored as JSON in filesDir.
 *
 * Photos come through the existing HeyCyan image-question pipeline; [consumePhoto] is called from
 * ImageQuestionFlow.onImageReadyForQuestion and swallows the photo while a session is running.
 */
object CodeCaptureEngine {
    private const val TAG = "CodeCapture"
    private const val PREFS = "code_capture"
    const val SOURCE_TAG = "code_capture"
    private const val MAX_TRANSCRIPT_CHARS = 24_000

    data class Frame(val atMs: Long, val code: String, val advice: String)

    data class Session(val id: Long, var title: String, var transcript: String, val frames: MutableList<Frame>)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val sendMutex = Mutex()
    private var loopJob: Job? = null
    private var tts: TextToSpeech? = null
    @Volatile private var lastHash: Long? = null
    @Volatile private var oneShotPending = false
    @Volatile private var awaitingSince = 0L

    @Volatile var current: Session? = null
        private set
    @Volatile var status: String = "대기 중"
        private set
    val running: Boolean get() = loopJob?.isActive == true

    /** UI refresh hook (called on the main thread). */
    var listener: (() -> Unit)? = null

    // ---- settings ----
    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    fun intervalSec(c: Context) = prefs(c).getInt("interval_sec", 20).coerceIn(5, 600)
    fun setIntervalSec(c: Context, v: Int) = prefs(c).edit().putInt("interval_sec", v.coerceIn(5, 600)).apply()
    fun highQuality(c: Context) = prefs(c).getBoolean("high_quality", true)
    fun setHighQuality(c: Context, v: Boolean) = prefs(c).edit().putBoolean("high_quality", v).apply()
    fun speakAdvice(c: Context) = prefs(c).getBoolean("speak", true)
    fun setSpeakAdvice(c: Context, v: Boolean) = prefs(c).edit().putBoolean("speak", v).apply()
    fun dedupeThreshold(c: Context) = prefs(c).getInt("dedupe_bits", 6)
    fun openOnStart(c: Context) = prefs(c).getBoolean("open_on_start", true)
    fun setOpenOnStart(c: Context, v: Boolean) = prefs(c).edit().putBoolean("open_on_start", v).apply()

    private fun newSession(prefix: String) = Session(
        System.currentTimeMillis(),
        prefix + " " + java.text.SimpleDateFormat("MM-dd HH:mm", Locale.KOREA).format(java.util.Date()),
        "",
        mutableListOf(),
    )

    // ---- lifecycle ----
    fun start(context: Context) {
        if (running) return
        val app = context.applicationContext
        val s = newSession("세션")
        current = s
        lastHash = null
        save(app, s)
        setStatus("캡처 시작")
        loopJob = scope.launch {
            while (isActive) {
                triggerCapture(app)
                delay(intervalSec(app) * 1000L)
            }
        }
    }

    fun stop() {
        loopJob?.cancel()
        loopJob = null
        setStatus("중지됨")
    }

    /** Takes one photo now; without a session it starts a one-shot session. */
    fun captureOnce(context: Context) {
        val app = context.applicationContext
        if (current == null) {
            val s = newSession("단발")
            current = s
            save(app, s)
        }
        oneShotPending = true
        triggerCapture(app)
    }

    fun select(s: Session) {
        if (!running) { current = s; lastHash = null }
    }

    private fun triggerCapture(app: Context) {
        if (sendMutex.isLocked) {
            setStatus("이전 프레임 분석 중 — 이번 캡처 건너뜀")
            return
        }
        awaitingSince = System.currentTimeMillis()
        setStatus("안경 셔터 요청…")
        val hq = highQuality(app)
        Handler(Looper.getMainLooper()).post {
            runCatching {
                GlassesQuestions.get(app).imageCapture.handleGlassesImageButtonPressed(
                    triggerCapture = true,
                    sourceTag = SOURCE_TAG,
                    source = if (hq) ImageQuestionSource.HIGH_QUALITY else ImageQuestionSource.FAST_PREVIEW,
                    thumbnailQuality = ImageThumbnailQuality.DETAILED,
                    offerSpokenQuestion = false,
                )
            }.onFailure { setStatus("캡처 실패: ${it.message}") }
        }
    }

    /** Called for every glasses photo. Returns true when code capture took it. */
    fun consumePhoto(context: Context, imagePath: String): Boolean {
        if (!(running || oneShotPending)) return false
        oneShotPending = false
        val app = context.applicationContext
        val latency = if (awaitingSince > 0) System.currentTimeMillis() - awaitingSince else -1
        scope.launch(Dispatchers.IO) { process(app, File(imagePath), latency) }
        return true
    }

    private suspend fun process(app: Context, file: File, captureLatencyMs: Long) {
        val session = current ?: return
        val hash = runCatching { dHash(file) }.getOrNull()
        val prev = lastHash
        if (hash != null && prev != null && java.lang.Long.bitCount(hash xor prev) <= dedupeThreshold(app)) {
            setStatus("중복 프레임 건너뜀 (사진 ${captureLatencyMs}ms)")
            file.delete()
            return
        }
        if (!sendMutex.tryLock()) {
            setStatus("분석 중이라 프레임 건너뜀")
            return
        }
        try {
            setStatus("Claude 분석 중… (사진 수신 ${captureLatencyMs}ms)")
            val started = System.currentTimeMillis()
            val messages = listOf(
                mapOf("role" to "system", "content" to SYSTEM_PROMPT),
                mapOf("role" to "user", "content" to buildUserPrompt(session.transcript)),
            )
            val reply = RemoteOpenAiClient.chatCompletion(
                app, messages, maxTokens = 4096, temperature = 0.2, imagePaths = listOf(file.absolutePath),
            )
            val parsed = parseReply(reply)
            lastHash = hash
            if (parsed.duplicate) {
                setStatus("변경 없음 (Claude ${System.currentTimeMillis() - started}ms)")
            } else {
                if (parsed.transcript.isNotBlank()) session.transcript = parsed.transcript.takeLast(MAX_TRANSCRIPT_CHARS)
                session.frames.add(Frame(System.currentTimeMillis(), parsed.newCode, parsed.advice))
                save(app, session)
                setStatus("완료 (사진 ${captureLatencyMs}ms + Claude ${System.currentTimeMillis() - started}ms)")
                if (speakAdvice(app) && parsed.spoken.isNotBlank()) speak(app, parsed.spoken)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Code capture request failed", e)
            setStatus("서버 오류: ${e.message?.take(200)}")
        } finally {
            sendMutex.unlock()
            file.delete()
        }
    }

    // ---- prompt / parsing ----
    internal const val SYSTEM_PROMPT = """너는 스마트 안경 카메라로 찍은 컴퓨터 화면 사진에서 소스 코드를 정확히 받아 적고 개발을 돕는 어시스턴트다.
규칙:
- 사진 속 코드를 글자 그대로 추출한다(들여쓰기 유지, 추측으로 고치지 말 것, 안 보이는 부분은 /* 판독 불가 */ 로 표시).
- 파일명과 언어를 추정한다.
- 이전 누적 코드와 합쳐 하나의 최신 코드 기록(transcript)을 만든다. 같은 부분이 다시 찍혔으면 중복 없이 병합하고, 화면이 스크롤되었으면 이어 붙인다.
- 화면 내용이 이전과 사실상 같으면 ===DUPLICATE=== 한 줄만 출력한다.
- 그 외에는 반드시 아래 형식만 출력한다(설명은 한국어):
===FILE===
<파일명 추정> | <언어>
===NEW_CODE===
```<언어>
<이번 사진에서 추출한 코드>
```
===TRANSCRIPT===
```<언어>
<누적 병합된 전체 코드>
```
===ADVICE===
<버그, 설명, 개선 제안을 한국어로 간결하게. 줄 번호나 식별자를 인용>
===SPOKEN===
<안경 스피커로 읽어줄 한두 문장 한국어 요약. 코드는 읽지 말 것>"""

    internal fun buildUserPrompt(transcript: String): String =
        if (transcript.isBlank()) "첫 번째 사진이다. 코드를 추출하고 조언해줘."
        else "지금까지의 누적 코드:\n```\n${transcript.takeLast(MAX_TRANSCRIPT_CHARS)}\n```\n새 사진을 추출해서 병합하고 조언해줘."

    internal data class Parsed(
        val duplicate: Boolean,
        val file: String,
        val newCode: String,
        val transcript: String,
        val advice: String,
        val spoken: String,
    )

    internal fun parseReply(reply: String): Parsed {
        if (reply.trim().startsWith("===DUPLICATE===")) return Parsed(true, "", "", "", "", "")
        fun section(name: String): String {
            val marker = "===$name==="
            val start = reply.indexOf(marker)
            if (start < 0) return ""
            val from = start + marker.length
            val next = Regex("===[A-Z_]+===").find(reply, from)?.range?.first ?: reply.length
            return reply.substring(from, next).trim()
        }
        val file = section("FILE")
        val newCode = section("NEW_CODE")
        val transcript = stripFence(section("TRANSCRIPT"))
        val advice = section("ADVICE")
        val spoken = section("SPOKEN")
        return if (newCode.isEmpty() && advice.isEmpty()) {
            // The model ignored the format: keep the whole answer as advice.
            Parsed(false, "", "", "", reply.trim(), "")
        } else {
            Parsed(false, file, (if (file.isNotEmpty()) "// $file\n" else "") + newCode, transcript, advice, spoken)
        }
    }

    internal fun stripFence(s: String): String {
        val t = s.trim()
        if (!t.startsWith("```")) return t
        return t.substringAfter('\n', "").trimEnd().removeSuffix("```").trimEnd()
    }

    /** 64-bit difference hash of a 9x8 grayscale downscale; null when the image cannot be decoded. */
    private fun dHash(file: File): Long? {
        val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
        val bmp = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        val small = android.graphics.Bitmap.createScaledBitmap(bmp, 9, 8, true)
        fun g(px: Int) = (px shr 16 and 0xFF) * 299 + (px shr 8 and 0xFF) * 587 + (px and 0xFF) * 114
        var h = 0L
        for (y in 0 until 8) for (x in 0 until 8) {
            h = (h shl 1) or (if (g(small.getPixel(x, y)) > g(small.getPixel(x + 1, y))) 1L else 0L)
        }
        if (small !== bmp) small.recycle()
        bmp.recycle()
        return h
    }

    // ---- TTS (Korean) ----
    private fun speak(app: Context, text: String) {
        Handler(Looper.getMainLooper()).post {
            val engine = tts
            if (engine != null) {
                engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "code_${System.currentTimeMillis()}")
                return@post
            }
            var created: TextToSpeech? = null
            created = TextToSpeech(app) { ok ->
                val e = created ?: return@TextToSpeech
                if (ok == TextToSpeech.SUCCESS) {
                    e.language = Locale.KOREAN
                    tts = e
                    e.speak(text, TextToSpeech.QUEUE_FLUSH, null, "code_${System.currentTimeMillis()}")
                }
            }
        }
    }

    // ---- storage ----
    private fun dir(c: Context) = File(c.applicationContext.filesDir, "code_capture").apply { mkdirs() }

    @Synchronized
    fun save(c: Context, s: Session) {
        val frames = JSONArray()
        s.frames.forEach { frames.put(JSONObject().put("at", it.atMs).put("code", it.code).put("advice", it.advice)) }
        File(dir(c), "${s.id}.json").writeText(
            JSONObject().put("id", s.id).put("title", s.title).put("transcript", s.transcript).put("frames", frames).toString(),
        )
    }

    fun list(c: Context): List<Session> = dir(c).listFiles { f -> f.name.endsWith(".json") }.orEmpty()
        .mapNotNull { f -> runCatching { load(JSONObject(f.readText())) }.getOrNull() }
        .sortedByDescending { it.id }

    fun delete(c: Context, id: Long) {
        File(dir(c), "$id.json").delete()
        if (current?.id == id && !running) current = null
    }

    private fun load(o: JSONObject): Session {
        val arr = o.optJSONArray("frames") ?: JSONArray()
        val frames = MutableList(arr.length()) { i ->
            val f = arr.getJSONObject(i)
            Frame(f.optLong("at"), f.optString("code"), f.optString("advice"))
        }
        return Session(o.getLong("id"), o.optString("title"), o.optString("transcript"), frames)
    }

    fun export(s: Session): String = buildString {
        append("# ").append(s.title).append("\n\n## 누적 코드\n```\n").append(s.transcript).append("\n```\n")
        s.frames.forEachIndexed { i, f ->
            append("\n## 프레임 ").append(i + 1).append(" (")
                .append(java.text.SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(java.util.Date(f.atMs))).append(")\n")
            append(f.code).append("\n\n### 조언\n").append(f.advice).append('\n')
        }
    }

    private fun setStatus(s: String) {
        status = s
        Log.i(TAG, s)
        Handler(Looper.getMainLooper()).post { listener?.invoke() }
    }
}
