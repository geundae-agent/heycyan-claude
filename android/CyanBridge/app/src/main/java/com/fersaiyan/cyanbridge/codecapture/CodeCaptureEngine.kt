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
import com.fersaiyan.cyanbridge.localmodels.remote.RemoteOpenAiPrefs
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
    /** OCR text this similar to the previous frame's counts as "unchanged" → no Claude call. */
    internal const val OCR_SAME_THRESHOLD = 0.92
    /** Below these the OCR is not trusted and the (downscaled, cropped) image goes to Claude instead. */
    internal const val MIN_OCR_CHARS = 40
    internal const val MIN_OCR_CONFIDENCE = 0.6f
    private const val IMAGE_CONTEXT_LINES = 15
    const val CADENCE_EVERY = 0
    const val CADENCE_EVERY_N = 1
    const val CADENCE_MANUAL = 2

    /** Per-session counters shown in the UI. */
    class Stats {
        var frames = 0
        var hashSkips = 0
        var ocrSkips = 0
        var cadenceDeferred = 0
        var claudeCalls = 0
        var imageCalls = 0
        var charsSent = 0L
        var imageBytesSent = 0L
        var legacyChars = 0L
        var legacyImages = 0
        var paCalls = 0
        var paDeferred = 0
        fun summary(): String = "프레임 $frames · 이미지중복 $hashSkips · OCR변화없음 $ocrSkips · 대기(주기) $cadenceDeferred\n" +
            (if (paCalls + paDeferred > 0) "PA 전송 $paCalls · PA 간격대기 $paDeferred\n" else "") +
            "Claude 호출 $claudeCalls (이미지 $imageCalls, ${imageBytesSent / 1024}KB) · 보낸 글자 $charsSent\n" +
            "이전 방식 추정: 호출 $legacyImages(모두 이미지) · 글자 $legacyChars"
    }

    data class Frame(val atMs: Long, val code: String, val advice: String)

    data class Session(
        val id: Long,
        var title: String,
        var transcript: String,
        val frames: MutableList<Frame>,
        /** User's explicit choice for this session; null = 자동. Never overwritten by the classifier. */
        var manualPurpose: CapturePurpose? = null,
        /** Last on-device suggestion (only used while [manualPurpose] is null). */
        var autoPurpose: CapturePurpose? = null,
    ) {
        val purpose: CapturePurpose get() = CapturePurposeClassifier.resolve(manualPurpose, autoPurpose?.let {
            CapturePurposeClassifier.Suggestion(it, 1.0, 0.0) })
        val purposeSource: String get() = if (manualPurpose != null) "manual" else "auto"
    }

    const val DEST_HERMES = "hermes"
    const val DEST_PA = "pa"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val sendMutex = Mutex()
    private var loopJob: Job? = null
    private var tts: TextToSpeech? = null
    @Volatile private var lastHash: Long? = null
    @Volatile private var oneShotPending = false
    @Volatile private var awaitingSince = 0L
    @Volatile private var lastOcrText = ""
    /** Transcript as of the last Claude call: only the diff against it is sent next time. */
    @Volatile private var analyzedTranscript = ""
    @Volatile private var changedSinceCall = 0
    @Volatile private var fileHint = ""
    @Volatile var stats = Stats()
        private set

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
    fun imageMode(c: Context) = prefs(c).getBoolean("image_mode", false)
    /** 무음 촬영: 셔터 명령 없이 비전 모드 설정 + BLE 썸네일로 받는다(보행 보조와 같은 경로). */
    fun silent(c: Context) = prefs(c).getBoolean("silent", true)
    fun setSilent(c: Context, v: Boolean) = prefs(c).edit().putBoolean("silent", v).apply()
    fun setImageMode(c: Context, v: Boolean) = prefs(c).edit().putBoolean("image_mode", v).apply()
    fun cadence(c: Context) = prefs(c).getInt("cadence", CADENCE_EVERY)
    fun setCadence(c: Context, v: Int) = prefs(c).edit().putInt("cadence", v).apply()
    fun cadenceN(c: Context) = prefs(c).getInt("cadence_n", 3).coerceIn(2, 50)
    fun setCadenceN(c: Context, v: Int) = prefs(c).edit().putInt("cadence_n", v.coerceIn(2, 50)).apply()
    fun openOnStart(c: Context) = prefs(c).getBoolean("open_on_start", true)
    fun setOpenOnStart(c: Context, v: Boolean) = prefs(c).edit().putBoolean("open_on_start", v).apply()
    fun destination(c: Context) = prefs(c).getString("destination", DEST_HERMES) ?: DEST_HERMES
    fun setDestination(c: Context, v: String) = prefs(c).edit().putString("destination", v).apply()
    /** Purpose for new sessions: null = 자동(on-device suggestion). */
    fun defaultPurpose(c: Context): CapturePurpose? = CapturePurpose.fromTag(prefs(c).getString("purpose", null))
    fun setDefaultPurpose(c: Context, p: CapturePurpose?) = prefs(c).edit().putString("purpose", p?.tag ?: "auto").apply()

    /** Manual per-session choice (also remembered for the next session). null = back to 자동. */
    fun choosePurpose(c: Context, p: CapturePurpose?) {
        val app = c.applicationContext
        setDefaultPurpose(app, p)
        current?.let { it.manualPurpose = p; save(app, it) }
        setStatus("목적: " + (p?.label ?: "자동(" + (current?.purpose?.label ?: "-") + ")"))
    }
    @Volatile private var lastPaSubmit = 0L

    private fun newSession(c: Context, prefix: String) = Session(
        System.currentTimeMillis(),
        prefix + " " + java.text.SimpleDateFormat("MM-dd HH:mm", Locale.KOREA).format(java.util.Date()),
        "",
        mutableListOf(),
        manualPurpose = defaultPurpose(c),
    )

    // ---- lifecycle ----
    fun start(context: Context) {
        if (running) return
        val app = context.applicationContext
        val s = newSession(app, "세션")
        current = s
        resetState(s)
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
            val s = newSession(app, "단발")
            current = s
            resetState(s)
            save(app, s)
        }
        oneShotPending = true
        triggerCapture(app)
    }

    fun select(s: Session) {
        if (!running) { current = s; resetState(s) }
    }

    private fun resetState(s: Session) {
        lastHash = null
        lastOcrText = ""
        analyzedTranscript = s.transcript
        changedSinceCall = 0
        fileHint = ""
        stats = Stats()
    }

    private fun triggerCapture(app: Context) {
        if (sendMutex.isLocked) {
            setStatus("이전 프레임 분석 중 — 이번 캡처 건너뜀")
            return
        }
        awaitingSince = System.currentTimeMillis()
        if (silent(app)) {
            setStatus("안경 무음 촬영 요청…")
            scope.launch(Dispatchers.IO) {
                runCatching {
                    com.fersaiyan.cyanbridge.glasses.GlassesAiPhotoCapture(app)
                        .capture(quality = 5, settleMs = 250, heyCyanShutter = false)
                }.onSuccess { photo ->
                    if (!(running || oneShotPending)) return@onSuccess
                    oneShotPending = false
                    val f = File(app.cacheDir, "codecap_${System.currentTimeMillis()}.jpg").apply { writeBytes(photo.jpeg) }
                    android.util.Log.i("CodeCapture", "무음 촬영 ${photo.jpeg.size}B")
                    process(app, f, System.currentTimeMillis() - awaitingSince)
                }.onFailure {
                    android.util.Log.w("CodeCapture", "무음 촬영 실패", it)
                    setStatus("무음 촬영 실패: ${it.javaClass.simpleName} ${it.message ?: ""}")
                }
            }
            return
        }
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
        val session = current ?: run { file.delete(); return }
        stats.frames++
        var keepFile = false
        try {
            val hash = runCatching { dHash(file) }.getOrNull()
            val prev = lastHash
            if (hash != null && prev != null && java.lang.Long.bitCount(hash xor prev) <= dedupeThreshold(app)) {
                stats.hashSkips++
                setStatus("중복 프레임 건너뜀(이미지 해시, 사진 ${captureLatencyMs}ms)")
                return
            }
            lastHash = hash
            // What the previous version would have sent for this frame (system + full transcript + image).
            stats.legacyChars += LEGACY_SYSTEM_PROMPT.length + legacyUserPrompt(session.transcript).length
            stats.legacyImages++

            val ocr = runCatching { CodeOcr.recognize(file) }
                .onFailure { Log.w(TAG, "OCR failed", it) }.getOrNull()
            val ocrText = ocr?.text.orEmpty()
            val lowConfidence = ocr == null || ocrText.trim().length < MIN_OCR_CHARS ||
                (ocr.confidence in 0f..MIN_OCR_CONFIDENCE)
            val useImage = imageMode(app) || lowConfidence

            if (!useImage) {
                val sim = CodeText.frameSimilarity(lastOcrText, ocrText)
                if (CodeText.isSameFrame(lastOcrText, ocrText, OCR_SAME_THRESHOLD)) {
                    stats.ocrSkips++
                    setStatus("화면 변화 없음(OCR 유사도 ${"%.2f".format(sim)}) — Claude 호출 생략")
                    return
                }
                lastOcrText = ocrText
                session.transcript = CodeText.stitch(session.transcript, ocrText).takeLast(MAX_TRANSCRIPT_CHARS)
                if (session.manualPurpose == null) {
                    CapturePurposeClassifier.suggest(session.transcript)?.let { session.autoPurpose = it.purpose }
                }
                changedSinceCall++
                save(app, session)
                if (!cadenceDue(app)) {
                    stats.cadenceDeferred++
                    setStatus("OCR로 병합됨 — Claude 분석 대기(${pendingLabel(app)})")
                    return
                }
                analyze(app, session, imageFile = null, crop = null, reason = "변경 ${changedSinceCall}프레임")
            } else {
                // Image fallback: never cadence-deferred (the local transcript cannot absorb it without Claude).
                keepFile = true
                analyze(app, session, imageFile = file, crop = ocr?.textBounds,
                    reason = if (imageMode(app)) "이미지 모드" else "OCR 신뢰도 낮음")
            }
        } finally {
            if (!keepFile) file.delete()
        }
    }

    private val externalMutex = Mutex()

    /**
     * Gallery watch / share target: an image file (already copied into cacheDir, deleted after use) goes through
     * the same OCR → dedupe → purpose → Hermes/PA pipeline. No glasses needed; images are processed one by one.
     */
    fun submitExternalImage(context: Context, file: File, label: String) {
        val app = context.applicationContext
        scope.launch(Dispatchers.IO) {
            externalMutex.lock()
            try {
                if (current == null) {
                    val s = newSession(app, "갤러리")
                    current = s
                    resetState(s)
                    save(app, s)
                }
                setStatus("$label 사진 처리 중…")
                process(app, file, -1)
            } catch (e: Exception) {
                Log.w(TAG, "external image failed", e)
                setStatus("$label 처리 실패: ${e.message?.take(120)}")
            } finally {
                externalMutex.unlock()
            }
        }
    }

    fun postStatus(s: String) = setStatus(s)

    /** Manual trigger: analyze whatever changed since the last Claude call. */
    fun analyzeNow(context: Context) {
        val app = context.applicationContext
        val s = current ?: return setStatus("세션 없음")
        scope.launch(Dispatchers.IO) { analyze(app, s, null, null, "수동 요청") }
    }

    /** On-demand full review of the whole locally merged transcript (the only path that sends it all). */
    fun fullReview(context: Context) {
        val app = context.applicationContext
        val s = current ?: return setStatus("세션 없음")
        if (s.transcript.isBlank()) return setStatus("누적 코드가 없습니다")
        scope.launch(Dispatchers.IO) { analyze(app, s, null, null, "전체 리뷰", full = true) }
    }

    private suspend fun analyze(
        app: Context,
        session: Session,
        imageFile: File?,
        crop: android.graphics.Rect?,
        reason: String,
        full: Boolean = false,
    ) {
        if (!sendMutex.tryLock()) {
            setStatus("분석 중이라 이번 요청은 보류(로컬 병합은 유지)")
            imageFile?.delete()
            return
        }
        var upload: File? = null
        val purpose = session.purpose
        val toPa = destination(app) == DEST_PA
        try {
            if (toPa && imageFile == null) {
                analyzeViaPa(app, session, purpose, reason, full)
                return
            }
            if (toPa && RemoteOpenAiPrefs.getBaseUrl(app).isBlank()) {
                // PA chat-device is text-only; without a Hermes server there is nowhere to send the image.
                setStatus("OCR 신뢰도 낮음 — PA는 이미지 미지원, Hermes 미설정이라 이 프레임 건너뜀")
                return
            }
            val userPrompt: String
            if (imageFile != null) {
                upload = runCatching { CodeOcr.prepareForUpload(app, imageFile, crop) }.getOrElse { imageFile }
                userPrompt = "[목적: ${purpose.marker} ${purpose.label}]\n" + buildImagePrompt(session.transcript)
            } else {
                val excerpt = if (full) "" else CodeText.changedExcerpt(analyzedTranscript, session.transcript)
                if (!full && excerpt.isBlank()) {
                    changedSinceCall = 0
                    setStatus("분석할 새 변경 없음")
                    return
                }
                userPrompt = "[목적: ${purpose.marker} ${purpose.label}]\n" +
                    (if (full) buildFullReviewPrompt(fileHint, session.transcript) else buildTextPrompt(fileHint, excerpt, purpose))
            }
            val system = if (full) purpose.fullReviewSystemPrompt() else purpose.systemPrompt()
            setStatus("Claude 분석 중… ($reason${if (upload != null) ", 이미지" else ", 텍스트만"}${if (toPa) ", PA 대신 Hermes 이미지 폴백" else ""})")
            val started = System.currentTimeMillis()
            stats.claudeCalls++
            if (upload != null) stats.imageCalls++
            stats.charsSent += system.length + userPrompt.length
            upload?.let { stats.imageBytesSent += it.length() }
            val reply = RemoteOpenAiClient.chatCompletion(
                app,
                listOf(mapOf("role" to "system", "content" to system), mapOf("role" to "user", "content" to userPrompt)),
                maxTokens = if (full) 4096 else 2048,
                temperature = 0.2,
                imagePaths = upload?.let { listOf(it.absolutePath) } ?: emptyList(),
            )
            val analyzedBefore = analyzedTranscript
            applyReply(app, session, reply, upload != null, full, reason, started)
            // PA destination: code read from the image by Hermes still has to reach PA → keep it as "unsent".
            if (toPa) analyzedTranscript = analyzedBefore
        } catch (e: Exception) {
            Log.w(TAG, "Code capture request failed", e)
            setStatus("서버 오류: ${e.message?.take(200)}")
        } finally {
            sendMutex.unlock()
            if (upload != null && upload != imageFile) upload.delete()
            imageFile?.delete()
        }
    }

    @Volatile private var paInFlight = false

    /**
     * Text-only path to the personal-assistant chat-device (project, default pv). Caller holds [sendMutex] only
     * for the submit decision; the (slow, up to minutes) PA answer is awaited in the background so glasses
     * capture + on-device OCR merging keep running. PA allows one job in flight → later changes wait and are
     * sent together next time.
     */
    private fun analyzeViaPa(app: Context, session: Session, purpose: CapturePurpose, reason: String, full: Boolean) {
        if (!PaChatClient.configured(app)) return setStatus("PA 설정(URL·기기 토큰 32자 이상) 필요")
        if (paInFlight) {
            stats.paDeferred++
            return setStatus("PA 응답 대기 중 — 새 변경분은 다음 전송에 포함")
        }
        val before = analyzedTranscript
        val snapshot = session.transcript
        val excerpt = if (full) snapshot else CodeText.changedExcerpt(before, snapshot)
        if (excerpt.isBlank()) {
            changedSinceCall = 0
            return setStatus("분석할 새 변경 없음")
        }
        val wait = PaChatClient.MIN_SUBMIT_INTERVAL_MS - (System.currentTimeMillis() - lastPaSubmit)
        if (wait > 0) {
            stats.paDeferred++
            return setStatus("PA 전송 간격 대기(${wait / 1000 + 1}초) — 변경분은 다음에 함께 전송")
        }
        val payload = PaChatClient.buildPayload(PaChatClient.project(app), PaChatClient.Capture(
            purpose, session.purposeSource, session.title, fileHint, excerpt, full,
        ))
        val project = payload.getString("project")
        val started = System.currentTimeMillis()
        lastPaSubmit = started
        paInFlight = true
        analyzedTranscript = snapshot
        changedSinceCall = 0
        stats.paCalls++
        stats.charsSent += payload.getString("message").length
        setStatus("PA($project) 전송 중… ($reason, ${purpose.label}, 텍스트만)")
        scope.launch(Dispatchers.IO) {
            try {
                val result = PaChatClient.send(app, payload)
                if (!result.ok) {
                    analyzedTranscript = before
                    setStatus("PA 거절: ${result.errorCode ?: ""} ${result.text.take(160)}")
                } else {
                    val parsed = parseReply(result.text)
                    if (parsed.file.isNotBlank()) fileHint = parsed.file
                    if (!parsed.duplicate) {
                        session.frames.add(Frame(System.currentTimeMillis(), parsed.newCode,
                            "[PA $project · ${purpose.marker}]" + (if (full) "[전체 리뷰]" else "") + "\n" + parsed.advice))
                        save(app, session)
                        if (speakAdvice(app) && parsed.spoken.isNotBlank()) speak(app, parsed.spoken)
                    }
                    setStatus("PA 완료 ($reason, ${System.currentTimeMillis() - started}ms)")
                }
            } catch (e: Exception) {
                Log.w(TAG, "PA request failed", e)
                analyzedTranscript = before
                setStatus("PA 오류: ${e.message?.take(200)} — 변경분은 다음에 재전송")
            } finally {
                paInFlight = false
            }
        }
    }

    private fun applyReply(app: Context, session: Session, reply: String, imageUsed: Boolean, full: Boolean, reason: String, started: Long) {
        run {
            val parsed = parseReply(reply)
            if (parsed.duplicate) {
                setStatus("변경 없음 (Claude ${System.currentTimeMillis() - started}ms)")
                return
            }
            if (parsed.file.isNotBlank()) fileHint = parsed.file
            val code = stripFence(parsed.newCode)
            if (code.isNotBlank()) {
                session.transcript = (if (imageUsed) CodeText.stitch(session.transcript, code)
                else CodeText.applyLineCorrections(session.transcript, code)).takeLast(MAX_TRANSCRIPT_CHARS)
            }
            analyzedTranscript = session.transcript
            changedSinceCall = 0
            if (imageUsed) lastOcrText = ""
            session.frames.add(Frame(System.currentTimeMillis(), parsed.newCode, (if (full) "[전체 리뷰]\n" else "") + parsed.advice))
            save(app, session)
            setStatus("완료 ($reason, Claude ${System.currentTimeMillis() - started}ms)")
            if (speakAdvice(app) && parsed.spoken.isNotBlank()) speak(app, parsed.spoken)
        }
    }

    private fun cadenceDue(app: Context): Boolean = when (cadence(app)) {
        CADENCE_EVERY -> true
        CADENCE_EVERY_N -> changedSinceCall >= cadenceN(app)
        else -> false
    }

    private fun pendingLabel(app: Context) = when (cadence(app)) {
        CADENCE_EVERY_N -> "$changedSinceCall/${cadenceN(app)}"
        else -> "수동, 변경 ${changedSinceCall}프레임 대기"
    }

    // ---- prompt / parsing ----
    internal const val SYSTEM_PROMPT = """너는 스마트 안경으로 찍은 화면의 소스 코드를 받아 개발을 돕는 어시스턴트다.
입력은 보통 기기 OCR 텍스트의 '변경된 줄'만이다(+ 표시 = 새/바뀐 줄, 숫자 = 누적 코드 줄 번호, 나머지는 문맥). 이미지가 오면 이미지에서 코드를 읽는다.
규칙:
- OCR 오인식(l/1, O/0, 따옴표, 괄호 등)만 바로잡고, 추측으로 로직을 고치지 말 것.
- 변경 부분이 의미 없으면(오인식 잡음 등) ===DUPLICATE=== 한 줄만 출력.
- 그 외에는 아래 형식만 출력(설명은 한국어, 짧게):
===FILE===
<파일명 추정> | <언어>
===NEW_CODE===
```<언어>
<변경 구간 코드를 OCR 오류만 고쳐서. 줄 번호/+ 표시 없이>
```
===ADVICE===
<이 변경 부분에 대한 버그·설명·개선 제안. 줄 번호 인용>
===SPOKEN===
<안경 스피커용 한두 문장 요약. 코드는 읽지 말 것>"""

    internal const val REVIEW_SYSTEM_PROMPT = """너는 시니어 코드 리뷰어다. 기기 OCR로 병합한 전체 코드(오인식이 섞일 수 있음)를 리뷰한다.
아래 형식만 출력(한국어):
===FILE===
<파일명 추정> | <언어>
===ADVICE===
<전체 구조, 버그, 보안, 개선 제안. 줄 번호 인용. OCR 오류로 보이는 부분은 따로 표시>
===SPOKEN===
<한두 문장 요약>"""

    internal fun buildTextPrompt(fileHint: String, excerpt: String, purpose: CapturePurpose = CapturePurpose.CODE): String = buildString {
        if (fileHint.isNotBlank()) append("파일: ").append(fileHint).append('\n')
        append(purpose.excerptLabel).append(":\n").append(excerpt)
    }

    internal fun buildFullReviewPrompt(fileHint: String, transcript: String): String = buildString {
        if (fileHint.isNotBlank()) append("파일: ").append(fileHint).append('\n')
        append("전체 코드:\n```\n").append(transcript).append("\n```")
    }

    /** Image fallback: only a short tail of the local transcript as context, never the whole thing. */
    internal fun buildImagePrompt(transcript: String): String {
        val tail = transcript.lines().takeLast(IMAGE_CONTEXT_LINES).joinToString("\n")
        return if (tail.isBlank()) "사진 속 코드를 추출하고 조언해줘."
        else "직전까지 코드의 마지막 부분(문맥용):\n```\n$tail\n```\n사진 속 코드를 추출해 NEW_CODE에 넣고 조언해줘."
    }

    /** Previous version's prompt (full transcript every call) — kept only to report the saving. */
    internal const val LEGACY_SYSTEM_PROMPT = """너는 스마트 안경 카메라로 찍은 컴퓨터 화면 사진에서 소스 코드를 정확히 받아 적고 개발을 돕는 어시스턴트다.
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

    internal fun legacyUserPrompt(transcript: String): String =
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
            Parsed(false, "", "", "", reply.trim(), "")
        } else {
            Parsed(false, file, newCode, transcript, advice, spoken)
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
            JSONObject().put("id", s.id).put("title", s.title).put("transcript", s.transcript).put("frames", frames)
                .put("purpose", s.manualPurpose?.tag ?: "auto").put("auto_purpose", s.autoPurpose?.tag ?: "").toString(),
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
        return Session(o.getLong("id"), o.optString("title"), o.optString("transcript"), frames,
            CapturePurpose.fromTag(o.optString("purpose")), CapturePurpose.fromTag(o.optString("auto_purpose")))
    }

    fun export(s: Session): String = buildString {
        append("# ").append(s.title).append("  ").append(s.purpose.marker).append(" (").append(s.purpose.label).append(")\n\n## 누적 코드\n```\n").append(s.transcript).append("\n```\n")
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
