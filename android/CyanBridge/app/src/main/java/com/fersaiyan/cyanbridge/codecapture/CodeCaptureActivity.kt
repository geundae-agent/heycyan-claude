package com.fersaiyan.cyanbridge.codecapture

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.fersaiyan.cyanbridge.ui.nav.AppRoute
import com.fersaiyan.cyanbridge.localmodels.remote.RemoteOpenAiClient
import com.fersaiyan.cyanbridge.localmodels.remote.RemoteOpenAiPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Main screen of the Claude fork: Hermes server settings ("Claude (Hermes)" preset for the existing
 * remote OpenAI-compatible backend), periodic code capture start/stop, the running transcript and advice,
 * stored sessions with copy/share, and a typed question about the current code. Plain views on purpose:
 * the rest of the app (glasses pairing, other features) stays in MainActivity underneath.
 */
class CodeCaptureActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var status: TextView
    private lateinit var advice: TextView
    private lateinit var transcript: TextView
    private lateinit var startStop: Button
    private lateinit var sessions: LinearLayout
    private lateinit var answer: TextView
    private lateinit var counters: TextView
    private lateinit var galleryToggle: Button
    private lateinit var galleryInfo: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pad = (12 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        val scroll = ScrollView(this).apply { addView(root); clipToPadding = false }
        setContentView(scroll)
        // targetSdk 36: 화면이 상태표시줄·내비게이션바·키보드 밑까지 그려지므로 그만큼 안쪽 여백을 준다.
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        root.addView(header("Claude 코드 캡처 (Hermes)").apply { textSize = 20f })

        // --- glasses ---
        root.addView(header("안경 연결"))
        root.addView(text("블루투스로 안경을 찾아 연결합니다. 안경을 켜고 폰 가까이 두세요. 연결 후 뒤로가기로 이 화면에 돌아오세요."))
        root.addView(button("안경 연결 (블루투스 검색)") { startActivity(AppRoute.DEVICE_BIND.intent(this)) })

        // --- server ---
        root.addView(header("서버 설정"))
        val url = edit("Base URL 예: https://xxxx.trycloudflare.com/v1", RemoteOpenAiPrefs.getBaseUrl(this))
        val key = edit(
            if (RemoteOpenAiPrefs.getApiKey(this).isNotBlank()) "API 키 (저장됨 — 바꿀 때만 입력)" else "API 키 (Bearer)",
            "",
        ).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        val model = edit("모델 (hermes-agent)", RemoteOpenAiPrefs.getModel(this).ifBlank { "hermes-agent" })
        root.addView(url); root.addView(key); root.addView(model)
        root.addView(row(
            button("Hermes 프리셋") {
                model.setText(HERMES_MODEL)
                if (url.text.isBlank()) url.setText(HERMES_URL_HINT)
                toast("모델=hermes-agent. URL·키 확인 후 저장하세요")
            },
            button("저장") {
                RemoteOpenAiPrefs.setBaseUrl(this, url.text.toString())
                if (key.text.isNotBlank()) RemoteOpenAiPrefs.setApiKey(this, key.text.toString())
                RemoteOpenAiPrefs.setModel(this, model.text.toString().ifBlank { HERMES_MODEL })
                RemoteOpenAiPrefs.setEnabled(this, true)
                key.setText("")
                toast("저장됨 (원격 서버 백엔드 활성화)")
            },
            button("연결 확인") {
                status.text = "연결 확인 중…"
                scope.launch {
                    status.text = withContext(Dispatchers.IO) { RemoteOpenAiClient.healthCheck(this@CodeCaptureActivity) }
                }
            },
        ))

        // --- destination ---
        root.addView(header("보낼 곳"))
        root.addView(RadioGroup(this).apply {
            orientation = RadioGroup.HORIZONTAL
            addView(RadioButton(this@CodeCaptureActivity).apply { id = 2000; text = "Hermes(Claude)" })
            addView(RadioButton(this@CodeCaptureActivity).apply { id = 2001; text = "개인비서 PA 채팅" })
            check(if (CodeCaptureEngine.destination(this@CodeCaptureActivity) == CodeCaptureEngine.DEST_PA) 2001 else 2000)
            setOnCheckedChangeListener { _, id ->
                CodeCaptureEngine.setDestination(this@CodeCaptureActivity,
                    if (id == 2001) CodeCaptureEngine.DEST_PA else CodeCaptureEngine.DEST_HERMES)
            }
        })
        root.addView(text("PA: 텍스트(OCR 변경분)만 전송. OCR이 약한 프레임은 Hermes가 설정돼 있으면 Hermes로 이미지 폴백, 없으면 건너뜀."))
        val paUrl = edit("PA 주소 예: https://chat.example.com", PaChatClient.baseUrl(this))
        val paToken = edit(
            if (PaChatClient.token(this).isNotBlank()) "PA 기기 토큰 (저장됨 — 바꿀 때만 입력)" else "PA 기기 토큰 (32자 이상)", "",
        ).apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        val paProject = edit("PA 프로젝트 (기본 pv)", PaChatClient.project(this))
        root.addView(paUrl); root.addView(paToken); root.addView(paProject)
        root.addView(row(
            button("PA 저장") {
                PaChatClient.setBaseUrl(this, paUrl.text.toString())
                if (paToken.text.isNotBlank()) PaChatClient.setToken(this, paToken.text.toString())
                PaChatClient.setProject(this, paProject.text.toString())
                paToken.setText("")
                toast("PA 저장됨 (프로젝트 ${PaChatClient.project(this)})")
            },
            button("PA 연결 확인") {
                status.text = "PA 확인 중…"
                scope.launch { status.text = withContext(Dispatchers.IO) { PaChatClient.healthCheck(this@CodeCaptureActivity) } }
            },
        ))

        // --- purpose ---
        root.addView(header("캡처 목적 (세션별)"))
        root.addView(RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            addView(RadioButton(this@CodeCaptureActivity).apply { id = 3000; text = "자동 추천 (기기 OCR로 판단, 직접 선택하면 그 값 유지)" })
            CapturePurpose.values().forEachIndexed { i, p ->
                addView(RadioButton(this@CodeCaptureActivity).apply { id = 3001 + i; text = "${p.label}  ${p.marker}" })
            }
            val chosen = CodeCaptureEngine.current?.manualPurpose ?: CodeCaptureEngine.defaultPurpose(this@CodeCaptureActivity)
            check(if (chosen == null) 3000 else 3001 + chosen.ordinal)
            setOnCheckedChangeListener { _, id ->
                CodeCaptureEngine.choosePurpose(this@CodeCaptureActivity, if (id == 3000) null else CapturePurpose.values()[id - 3001])
                refresh()
            }
        })

        // --- capture settings ---
        root.addView(header("캡처"))
        val interval = edit("간격(초) 5~600", CodeCaptureEngine.intervalSec(this).toString())
            .apply { inputType = InputType.TYPE_CLASS_NUMBER }
        root.addView(interval)
        root.addView(check("무음 촬영 (셔터음 없음 · BLE 사진, 화질 낮음)", CodeCaptureEngine.silent(this)) { CodeCaptureEngine.setSilent(this, it) })
        root.addView(check("고화질(Wi-Fi 전송, 느림) — 무음 촬영을 끄면 적용", CodeCaptureEngine.highQuality(this)) { CodeCaptureEngine.setHighQuality(this, it) })
        root.addView(check("조언 요약 음성(TTS) 읽기", CodeCaptureEngine.speakAdvice(this)) { CodeCaptureEngine.setSpeakAdvice(this, it) })
        root.addView(check("이미지 모드(항상 사진 전송 — 기본은 기기 OCR 텍스트만 전송)", CodeCaptureEngine.imageMode(this)) { CodeCaptureEngine.setImageMode(this, it) })
        root.addView(text("Claude 분석 주기 (OCR 병합·변화 감지는 매 프레임 기기에서)"))
        val cadenceN = edit("N (2~50)", CodeCaptureEngine.cadenceN(this).toString()).apply { inputType = InputType.TYPE_CLASS_NUMBER }
        val labels = listOf("변경될 때마다", "변경 N프레임마다", "수동만")
        root.addView(RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            labels.forEachIndexed { i, l -> addView(RadioButton(this@CodeCaptureActivity).apply { id = 1000 + i; text = l }) }
            check(1000 + CodeCaptureEngine.cadence(this@CodeCaptureActivity))
            setOnCheckedChangeListener { _, id -> CodeCaptureEngine.setCadence(this@CodeCaptureActivity, id - 1000) }
        })
        root.addView(cadenceN)
        root.addView(check("앱 시작 시 이 화면 열기", CodeCaptureEngine.openOnStart(this)) { CodeCaptureEngine.setOpenOnStart(this, it) })
        startStop = button("") {
            if (CodeCaptureEngine.running) {
                CodeCaptureEngine.stop()
            } else {
                interval.text.toString().toIntOrNull()?.let { CodeCaptureEngine.setIntervalSec(this, it) }
                cadenceN.text.toString().toIntOrNull()?.let { CodeCaptureEngine.setCadenceN(this, it) }
                if (CodeCaptureEngine.destination(this) == CodeCaptureEngine.DEST_PA) {
                    if (!PaChatClient.configured(this)) { toast("먼저 PA 주소·기기 토큰을 저장하세요"); return@button }
                } else if (RemoteOpenAiPrefs.getBaseUrl(this).isBlank()) { toast("먼저 서버 URL을 저장하세요"); return@button }
                CodeCaptureEngine.start(this)
            }
            refresh()
        }
        root.addView(row(startStop, button("지금 1장") { CodeCaptureEngine.captureOnce(this) }, button("기존 앱 화면") { startActivity(Intent(this, com.fersaiyan.cyanbridge.MainActivity::class.java)) }))

        // --- gallery watch (협업모드) ---
        root.addView(header("갤러리 감시 (협업모드)"))
        root.addView(text("공식 HeyCyan 앱의 '폰에 자동 저장'으로 갤러리에 들어오는 새 사진을 감지해 같은 OCR·분석 파이프라인으로 보냅니다. 안경 연결 불필요. 다른 앱에서 '공유 → Claude 캡처'로 보낸 사진도 처리합니다."))
        galleryToggle = button("") { toggleGallery() }
        root.addView(row(galleryToggle, button("감시할 폴더 선택") { pickBuckets() }))
        galleryInfo = text("").apply { textSize = 12f }
        root.addView(galleryInfo)

        status = text("").apply { setTypeface(null, Typeface.ITALIC) }
        root.addView(status)
        root.addView(row(
            button("Claude 분석 요청(변경분)") { CodeCaptureEngine.analyzeNow(this) },
            button("전체 리뷰") { CodeCaptureEngine.fullReview(this) },
        ))
        counters = text("").apply { textSize = 12f }
        root.addView(counters)

        // --- results ---
        root.addView(header("최근 조언"))
        advice = text("").apply { setTextIsSelectable(true) }
        root.addView(advice)
        root.addView(header("누적 코드"))
        transcript = text("").apply { typeface = Typeface.MONOSPACE; textSize = 12f; setTextIsSelectable(true) }
        root.addView(transcript)
        root.addView(row(
            button("코드 복사") { CodeCaptureEngine.current?.let { copy(it.transcript) } },
            button("전체 공유") { CodeCaptureEngine.current?.let { share(CodeCaptureEngine.export(it)) } },
        ))

        // --- question ---
        root.addView(header("이 코드에 대해 질문"))
        val q = edit("예: 이 함수의 버그는?", "")
        root.addView(q)
        answer = text("").apply { setTextIsSelectable(true) }
        root.addView(button("질문하기") { ask(q.text.toString()) })
        root.addView(answer)

        root.addView(header("세션 목록 (탭: 열기, 길게: 삭제)"))
        sessions = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(sessions)
        handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
    }

    private fun handleShare(intent: Intent?) {
        intent ?: return
        val uris: List<android.net.Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM),
            )
            Intent.ACTION_SEND_MULTIPLE -> (if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, android.net.Uri::class.java)
                else @Suppress("DEPRECATION") intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)).orEmpty()
            else -> return
        }
        intent.action = null // do not re-handle on rotation
        if (uris.isEmpty()) return toast("공유된 이미지가 없습니다")
        toast("공유 이미지 ${uris.size}장 처리 시작")
        scope.launch {
            val files = withContext(Dispatchers.IO) { uris.mapNotNull { GalleryWatchService.copyToCache(this@CodeCaptureActivity, it) } }
            files.forEach { CodeCaptureEngine.submitExternalImage(this@CodeCaptureActivity, it, "공유") }
            if (files.size < uris.size) toast("${uris.size - files.size}장은 읽지 못했습니다")
        }
    }

    private fun toggleGallery() {
        if (GalleryWatchService.isRunning) { GalleryWatchService.stop(this); galleryToggle.postDelayed({ refresh() }, 300); return }
        if (!serverReady()) return
        if (!GalleryWatchService.hasReadAccess(this)) {
            val perms = GalleryWatchService.requiredPermissions().toMutableList()
            if (android.os.Build.VERSION.SDK_INT >= 33) perms += android.Manifest.permission.POST_NOTIFICATIONS
            requestPermissions(perms.toTypedArray(), REQ_GALLERY)
            return
        }
        if (GalleryWatchService.partialOnly(this)) toast("'선택한 사진만' 허용 상태라 새 사진이 안 보일 수 있습니다. 설정에서 '모두 허용'을 권장")
        GalleryWatchService.start(this)
        galleryToggle.postDelayed({ refresh() }, 500)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQ_GALLERY) return
        if (GalleryWatchService.hasReadAccess(this)) toggleGallery() else toast("사진 접근 권한이 필요합니다")
    }

    private fun pickBuckets() {
        if (!GalleryWatchService.hasReadAccess(this)) {
            requestPermissions(GalleryWatchService.requiredPermissions(), REQ_BUCKETS); return
        }
        scope.launch {
            val names = withContext(Dispatchers.IO) { runCatching { GalleryWatchService.listBuckets(this@CodeCaptureActivity) }.getOrDefault(emptyList()) }
            if (names.isEmpty()) return@launch toast("갤러리 폴더를 찾지 못했습니다")
            val current = GalleryWatchService.buckets(this@CodeCaptureActivity)
            val chosen = names.map { n -> current.any { it.equals(n, ignoreCase = true) } }.toBooleanArray()
            val labels = names.map { if (GalleryFilter.isSuggested(it)) "★ $it (추천)" else it }.toTypedArray()
            android.app.AlertDialog.Builder(this@CodeCaptureActivity)
                .setTitle("감시할 폴더 (아무것도 안 고르면 전체)")
                .setMultiChoiceItems(labels, chosen) { _, i, v -> chosen[i] = v }
                .setPositiveButton("저장") { _, _ ->
                    GalleryWatchService.setBuckets(this@CodeCaptureActivity, names.filterIndexed { i, _ -> chosen[i] }.toSet())
                    refresh()
                }
                .setNeutralButton("추천만") { _, _ ->
                    GalleryWatchService.setBuckets(this@CodeCaptureActivity, GalleryFilter.suggestBuckets(names).toSet())
                    refresh()
                }
                .setNegativeButton("취소", null)
                .show()
        }
    }

    private fun serverReady(): Boolean {
        if (CodeCaptureEngine.destination(this) == CodeCaptureEngine.DEST_PA) {
            if (!PaChatClient.configured(this)) { toast("먼저 PA 주소·기기 토큰을 저장하세요"); return false }
        } else if (RemoteOpenAiPrefs.getBaseUrl(this).isBlank()) { toast("먼저 서버 URL을 저장하세요"); return false }
        return true
    }

    override fun onResume() {
        super.onResume()
        CodeCaptureEngine.listener = { refresh() }
        refresh()
    }

    override fun onPause() {
        CodeCaptureEngine.listener = null
        super.onPause()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun refresh() {
        startStop.text = if (CodeCaptureEngine.running) "■ 중지" else "▶ 주기 캡처 시작"
        status.text = "상태: " + CodeCaptureEngine.status
        galleryToggle.text = if (GalleryWatchService.isRunning) "■ 갤러리 감시 중지" else "▶ 갤러리 감시 시작"
        galleryInfo.text = "폴더:" + GalleryWatchService.bucketLabel(this) +
            (if (GalleryWatchService.partialOnly(this)) "\n⚠ 사진 접근이 '선택한 사진만'이라 새 사진을 못 볼 수 있음 — 설정에서 모두 허용" else "")
        val s = CodeCaptureEngine.current
        val dest = if (CodeCaptureEngine.destination(this) == CodeCaptureEngine.DEST_PA) "PA(${PaChatClient.project(this)})" else "Hermes"
        counters.text = (s?.let { "목적: ${it.purpose.label} ${it.purpose.marker} (${if (it.manualPurpose != null) "직접 선택" else "자동 추천"}) · 보낼 곳: $dest\n" } ?: "보낼 곳: $dest\n") +
            CodeCaptureEngine.stats.summary()
        advice.text = s?.frames?.lastOrNull()?.advice ?: "(아직 없음)"
        transcript.text = s?.transcript?.ifBlank { null } ?: "(아직 없음)"
        sessions.removeAllViews()
        CodeCaptureEngine.list(this).take(30).forEach { item ->
            sessions.addView(text("• ${item.title}  [${item.purpose.label}]  (${item.frames.size}프레임)").apply {
                setPadding(0, 12, 0, 12)
                setOnClickListener { CodeCaptureEngine.select(item); refresh() }
                setOnLongClickListener { CodeCaptureEngine.delete(this@CodeCaptureActivity, item.id); refresh(); true }
            })
        }
    }

    private fun ask(question: String) {
        if (question.isBlank()) return
        val code = CodeCaptureEngine.current?.transcript.orEmpty()
        answer.text = "Claude에게 묻는 중…"
        scope.launch {
            answer.text = runCatching {
                withContext(Dispatchers.IO) {
                    RemoteOpenAiClient.chatCompletion(
                        this@CodeCaptureActivity,
                        listOf(
                            mapOf("role" to "system", "content" to "너는 개발 도우미다. 항상 한국어로 간결하게 답한다."),
                            mapOf("role" to "user", "content" to "코드:\n```\n$code\n```\n\n질문: $question"),
                        ),
                        temperature = 0.3,
                    )
                }
            }.getOrElse { "오류: ${it.message}" }
        }
    }

    private fun copy(s: String) {
        (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("code", s))
        toast("복사됨")
    }

    private fun share(s: String) {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, s), "공유"))
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun text(s: String) = TextView(this).apply { text = s; textSize = 14f }
    private fun header(s: String) = TextView(this).apply { text = s; textSize = 17f; setTypeface(null, Typeface.BOLD); setPadding(0, 24, 0, 8) }
    private fun edit(hint: String, value: String) = EditText(this).apply { this.hint = hint; setText(value); isSingleLine = true }
    private fun button(label: String, onClick: () -> Unit) = Button(this).apply { text = label; isAllCaps = false; textSize = 13f; maxLines = 2; setOnClickListener { onClick() } }
    private fun check(label: String, value: Boolean, onChange: (Boolean) -> Unit) =
        CheckBox(this).apply { text = label; isChecked = value; setOnCheckedChangeListener { _, v -> onChange(v) } }
    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)) }
    }

    companion object {
        const val HERMES_MODEL = "hermes-agent"
        const val HERMES_URL_HINT = "https://"

        private const val REQ_GALLERY = 7101
        private const val REQ_BUCKETS = 7102
        private var shownThisProcess = false

        /** MainActivity calls this once per process so the code screen is the app's start screen. */
        fun maybeOpenOnStart(activity: Activity) {
            if (shownThisProcess || !CodeCaptureEngine.openOnStart(activity)) return
            shownThisProcess = true
            activity.startActivity(Intent(activity, CodeCaptureActivity::class.java))
        }
    }
}
