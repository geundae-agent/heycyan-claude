package com.fersaiyan.cyanbridge.codecapture

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.provider.MediaStore
import android.util.Log
import java.io.File

/**
 * 갤러리 감시(협업모드): the official HeyCyan app ("Auto-Save to Phone") or anything else drops photos into the
 * phone gallery; this foreground service notices new images via a MediaStore ContentObserver (+ periodic query
 * fallback) and feeds each one into [CodeCaptureEngine]. Needs no glasses connection.
 */
class GalleryWatchService : Service() {
    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private var observer: ContentObserver? = null
    private val scanRunnable = Runnable { scan() }
    private val periodic = object : Runnable {
        override fun run() { scan(); handler.postDelayed(this, POLL_MS) }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        thread = HandlerThread("GalleryWatch").apply { start() }
        handler = Handler(thread.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        startInForeground()
        if (!hasReadAccess(this)) {
            CodeCaptureEngine.postStatus("갤러리 감시: 사진 읽기 권한 없음 — 중지")
            stopSelf(); return START_NOT_STICKY
        }
        if (observer == null) {
            if (mark(this).dateAddedSec == 0L) {
                val now = System.currentTimeMillis() / 1000
                // First start: nothing that already exists is processed.
                addSeen(this, queryAfter(this, now - GalleryFilter.GRACE_SEC).map { it.id })
                setMark(this, GalleryFilter.Mark(now, Long.MAX_VALUE))
            }
            observer = object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean, uri: Uri?) {
                    handler.removeCallbacks(scanRunnable)
                    handler.postDelayed(scanRunnable, DEBOUNCE_MS)
                }
            }.also { contentResolver.registerContentObserver(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, it) }
            handler.post(periodic)
            isRunning = true
            CodeCaptureEngine.postStatus("갤러리 감시 시작" + bucketLabel(this) + (if (partialOnly(this)) " · ⚠ 일부 사진만 허용됨" else ""))
        }
        return START_STICKY
    }

    override fun onDestroy() {
        observer?.let { contentResolver.unregisterContentObserver(it) }
        observer = null
        handler.removeCallbacksAndMessages(null)
        thread.quitSafely()
        isRunning = false
        CodeCaptureEngine.postStatus("갤러리 감시 중지")
        super.onDestroy()
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "갤러리 감시(협업모드)", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, CodeCaptureActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, GalleryWatchService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentTitle("갤러리 감시 중" + bucketLabel(this))
            .setContentText("새 사진을 OCR해 " + (if (CodeCaptureEngine.destination(this) == CodeCaptureEngine.DEST_PA) "PA" else "Hermes") + "로 보냅니다")
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "중지", stop).build())
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(NOTIF_ID, n)
    }

    private fun scan() {
        try {
            val start = mark(this)
            val items = queryAfter(this, start.dateAddedSec - GalleryFilter.GRACE_SEC)
            val selected = buckets(this)
            val seen = seen(this)
            val fresh = GalleryFilter.selectNew(items, start, selected, seen)
            addSeen(this, items.filter { !it.pending && it.dateAddedSec >= start.dateAddedSec - GalleryFilter.GRACE_SEC }.map { it.id })
            fresh.forEach { item ->
                val uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, item.id)
                val f = copyToCache(this, uri) ?: return@forEach
                CodeCaptureEngine.submitExternalImage(this, f, "갤러리(${item.bucket ?: "?"})")
            }
            val next = GalleryFilter.advance(start, items)
            if (next != start) setMark(this, next)
        } catch (e: Exception) {
            Log.w(TAG, "gallery scan failed", e)
            CodeCaptureEngine.postStatus("갤러리 스캔 오류: ${e.message?.take(120)}")
        }
    }

    companion object {
        private const val TAG = "GalleryWatch"
        private const val CHANNEL = "gallery_watch"
        private const val NOTIF_ID = 4711
        private const val ACTION_STOP = "stop"
        private const val DEBOUNCE_MS = 1500L
        private const val POLL_MS = 60_000L
        private const val PREFS = "code_capture_gallery"

        @Volatile var isRunning = false
            private set

        private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        fun mark(c: Context) = GalleryFilter.Mark(prefs(c).getLong("last_added_sec", 0), prefs(c).getLong("last_id", 0))
        fun setMark(c: Context, m: GalleryFilter.Mark) = prefs(c).edit().putLong("last_added_sec", m.dateAddedSec).putLong("last_id", m.id).apply()
        fun seen(c: Context): Set<Long> = prefs(c).getString("seen", "").orEmpty().split(',').mapNotNull { it.toLongOrNull() }.toSet()
        fun addSeen(c: Context, ids: List<Long>) {
            val all = (prefs(c).getString("seen", "").orEmpty().split(',').mapNotNull { it.toLongOrNull() } + ids).distinct().takeLast(400)
            prefs(c).edit().putString("seen", all.joinToString(",")).apply()
        }
        fun buckets(c: Context): Set<String> = prefs(c).getStringSet("buckets", emptySet()).orEmpty()
        fun setBuckets(c: Context, s: Set<String>) = prefs(c).edit().putStringSet("buckets", s).apply()
        fun bucketLabel(c: Context) = buckets(c).let { if (it.isEmpty()) " (모든 폴더)" else " (" + it.joinToString(", ") + ")" }

        fun start(c: Context) = c.startForegroundService(Intent(c, GalleryWatchService::class.java))
        fun stop(c: Context) { c.stopService(Intent(c, GalleryWatchService::class.java)) }

        fun requiredPermissions(): Array<String> = when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

        private fun granted(c: Context, p: String) = c.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        fun fullAccess(c: Context) = granted(c, if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE)
        /** Android 14+ "선택한 사진만 허용": only user-picked items are visible, new photos will NOT show up. */
        fun partialOnly(c: Context) = Build.VERSION.SDK_INT >= 34 && !fullAccess(c) && granted(c, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        fun hasReadAccess(c: Context) = fullAccess(c) || partialOnly(c)

        fun queryAfter(c: Context, sinceSec: Long): List<GalleryFilter.MediaItem> {
            val proj = arrayOf(
                MediaStore.Images.Media._ID, MediaStore.Images.Media.DATE_ADDED, MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
                MediaStore.Images.Media.MIME_TYPE, MediaStore.Images.Media.IS_PENDING, MediaStore.Images.Media.SIZE,
            )
            val out = ArrayList<GalleryFilter.MediaItem>()
            c.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, proj,
                "${MediaStore.Images.Media.DATE_ADDED} >= ?", arrayOf(sinceSec.toString()),
                "${MediaStore.Images.Media.DATE_ADDED} ASC",
            )?.use { cur ->
                while (cur.moveToNext() && out.size < 500) {
                    out += GalleryFilter.MediaItem(cur.getLong(0), cur.getLong(1), cur.getString(2), cur.getString(3), cur.getInt(4) != 0, cur.getLong(5))
                }
            }
            return out
        }

        /** Bucket names of recent images (for the picker), suggested (HeyCyan/glasses/Cyan) first. */
        fun listBuckets(c: Context): List<String> {
            val names = HashSet<String?>()
            c.contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.Images.Media.BUCKET_DISPLAY_NAME),
                null, null, "${MediaStore.Images.Media.DATE_ADDED} DESC",
            )?.use { cur -> var n = 0; while (cur.moveToNext() && n++ < 5000) names += cur.getString(0) }
            return GalleryFilter.orderBuckets(names)
        }

        fun copyToCache(c: Context, uri: Uri): File? = runCatching {
            val f = File(c.cacheDir, "codecap_ext_${System.nanoTime()}.jpg")
            c.contentResolver.openInputStream(uri)!!.use { input -> f.outputStream().use { input.copyTo(it) } }
            if (f.length() == 0L) { f.delete(); null } else f
        }.onFailure { Log.w(TAG, "copy failed $uri", it) }.getOrNull()
    }
}
