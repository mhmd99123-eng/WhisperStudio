package com.whisperstudio

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

class TranscriptionService : Service() {
    companion object {
        const val ACTION_CANCEL = "com.whisperstudio.CANCEL_TRANSCRIPTION"
        /** Continue an interrupted run from [StudioState.resumeMs] and keep its cues. */
        const val EXTRA_RESUME = "resume"
        /** Re-transcribe only these ranges (ms pairs) with [EXTRA_MODEL]; results replace the cues there. */
        const val EXTRA_RANGES = "ranges"
        const val EXTRA_MODEL = "model"
        /** Only identify speakers for the current cues (no transcription). */
        const val EXTRA_SPEAKERS = "speakers"
        /** Words below this token probability (percent) are marked for review. */
        private const val DOUBT_PERCENT = 40
        private const val CHANNEL = "transcription"
        private const val NOTIFICATION_ID = 1
        private val engineLock = Mutex()
        private val engineCancellationLock = Any()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val cancelled = AtomicBoolean(false)
    private val ownsEngine = AtomicBoolean(false)
    private var worker: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var destroyed = false
    private var lastNotificationMs = 0L
    private var decodeSeconds = 0.0
    private var resumeMs = 0L
    private var ranges: LongArray? = null
    @Volatile private var lastNativeStatus = ""
    private val refined = mutableListOf<Cue>()
    private var runStarted = 0L
    private var speakersOnly = false
    @Volatile private var speakerNote: String? = null

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        notificationManager.createNotificationChannel(
            NotificationChannel(CHANNEL, "التفريغ", NotificationManager.IMPORTANCE_LOW)
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            if (worker == null) stopSelf() else requestCancellation()
            return START_NOT_STICKY
        }
        if (worker != null) return START_STICKY

        // A null intent means Android killed the process mid-run and restarted this
        // sticky service: continue automatically from the last saved cue (limited,
        // so a file that crashes the engine cannot loop forever).
        val prefs = getSharedPreferences("service", MODE_PRIVATE)
        val autoResume = intent == null
        if (autoResume) {
            val attempts = prefs.getInt("auto_resume", 0)
            if (Sessions.state.value.resumeMs == null || attempts >= 3) { stopSelf(); return START_NOT_STICKY }
            prefs.edit().putInt("auto_resume", attempts + 1).apply()
        } else prefs.edit().putInt("auto_resume", 0).apply()

        val session = Sessions.state.value
        val source = session.uri
        ranges = intent?.getLongArrayExtra(EXTRA_RANGES)?.takeIf { it.size >= 2 }
        speakersOnly = intent?.getBooleanExtra(EXTRA_SPEAKERS, false) == true && !autoResume
        speakerNote = null
        refined.clear()
        val modelName = intent?.getStringExtra(EXTRA_MODEL)?.takeIf { ranges != null } ?: session.selectedModel
        val model = File(Models.directory, modelName)
        if (speakersOnly && (source == null || session.cues.isEmpty())) {
            Sessions.update { it.copy(status = "فرّغ الملف أولاً ثم ميّز المتحدثين") }
            stopSelf()
            return START_NOT_STICKY
        }
        if (!speakersOnly && (source == null || modelName.isBlank() || !model.isFile)) {
            Sessions.update { it.copy(status = "اختر ملفاً ونموذجاً مثبتاً أولاً") }
            stopSelf()
            return START_NOT_STICKY
        }

        val serviceType = if (Build.VERSION.SDK_INT >= 35) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        try {
            startForeground(NOTIFICATION_ID, notification("تجهيز التفريغ", 0), serviceType)
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WhisperStudio:transcribe")
                .apply { acquire(6 * 60 * 60 * 1000L) }
        } catch (e: RuntimeException) {
            Sessions.update { it.copy(status = "تعذّر بدء التفريغ: ${e.message.orEmpty()}") }
            finishService()
            return START_NOT_STICKY
        }

        runStarted = SystemClock.elapsedRealtime()
        etaOrigin = -1L
        val resumeFrom = if (autoResume || intent?.getBooleanExtra(EXTRA_RESUME, false) == true) session.resumeMs ?: 0L else 0L
        resumeMs = resumeFrom
        val previousResume = session.resumeMs
        Sessions.update {
            when {
                speakersOnly -> it.copy(running = true, progress = 0, report = null, status = "تمييز المتحدثين")
                ranges != null -> it.copy(running = true, progress = 0, report = null, status = "تحسين ${ranges!!.size / 2} مقطع · ${Models.label(modelName)}")
                resumeFrom > 0 -> it.copy(running = true, progress = 0, report = null, status = (if (autoResume) "استئناف تلقائي من " else "متابعة من ") + Srt.time(resumeFrom), resumeMs = null)
                else -> it.copy(running = true, cues = emptyList(), progress = 0, report = null, status = "تجهيز الصوت", resumeMs = null)
            }
        }
        worker = scope.launch {
            var failure: Exception? = null
            try {
                withContext(Dispatchers.IO) { transcribe(session.copy(selectedModel = modelName), Uri.parse(source!!), model) }
            } catch (e: CancellationException) {
                if (!cancelled.get()) failure = e
            } catch (e: Exception) {
                failure = e
            } catch (e: LinkageError) {
                failure = IllegalStateException("Native engine unavailable", e)
            } finally {
                if (!destroyed) {
                    val error = failure
                    val refine = ranges
                    if (refine != null && error == null && !cancelled.get()) Sessions.replaceRanges(refine, refined.toList())
                    Sessions.update {
                        val resume = if (refine != null) previousResume else it.cues.lastOrNull()?.endMs
                        val voices = Speakers.summary(it.cues, it.speakers)
                        when {
                            speakersOnly && cancelled.get() -> it.copy(running = false, status = "أُلغي تمييز المتحدثين", resumeMs = previousResume)
                            speakersOnly && error != null -> it.copy(running = false, status = "تعذّر تمييز المتحدثين: ${error.message.orEmpty()}", resumeMs = previousResume)
                            speakersOnly -> it.copy(running = false, progress = 100, resumeMs = previousResume, status = "مُيّز ${it.speakers.size} متحدث · ${elapsed()}", report = voices ?: "لم يُعثر على كلام واضح لتمييز المتحدثين.")
                            refine != null && cancelled.get() -> it.copy(running = false, status = "أُلغي التحسين", resumeMs = resume)
                            refine != null && error != null -> it.copy(running = false, status = "فشل التحسين: ${error.message.orEmpty()}", resumeMs = resume)
                            refine != null -> it.copy(running = false, progress = 100, status = "حُسّن ${refined.size} مقطع · ${elapsed()}", resumeMs = resume)
                            cancelled.get() -> it.copy(running = false, status = "أُلغي · احتُفظ بالمقاطع المكتملة", resumeMs = resume)
                            error != null -> it.copy(running = false, status = "فشل التفريغ: ${error.message.orEmpty()}", resumeMs = resume)
                            else -> it.copy(running = false, progress = 100, status = "اكتمل · ${it.cues.size} مقطع · ${elapsed()}",
                                report = listOfNotNull(Reports.of(it.cues, lastNativeStatus), voices, speakerNote).joinToString("\n"))
                        }
                    }
                    // Queue: start the next file in this same service, keeping it in the foreground.
                    val continueQueue = refine == null && !speakersOnly && error == null && !cancelled.get() && Sessions.state.value.queueActive
                    try {
                        withContext(Dispatchers.IO) { Sessions.save() }
                    } finally {
                        if (continueQueue && Sessions.nextFromQueue() != null) {
                            worker = null
                            wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
                            onStartCommand(Intent(this@TranscriptionService, TranscriptionService::class.java), 0, 0)
                        } else {
                            if (Sessions.state.value.queueActive) Sessions.stopQueue()
                            finishService()
                        }
                    }
                }
            }
        }
        return START_STICKY
    }

    /** Decoded audio is kept for the last few files, so running the same file again
     * (another model or setting, or resuming) skips decoding entirely. */
    private fun cachedAudio(uri: Uri): File {
        val size = runCatching { contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else -1L } }.getOrNull() ?: -1L
        val modified = runCatching { contentResolver.query(uri, arrayOf(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else -1L } }.getOrNull() ?: -1L
        val key = java.security.MessageDigest.getInstance("SHA-1").digest("v1|$uri|$size|$modified".toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        return File(File(cacheDir, "audio").apply { mkdirs() }, "$key.pcm")
    }
    /** Keeps the audio (and its AI-cleaned copy) of the three most recent files. */
    private fun trimAudioCache(keep: File) {
        val key = keep.name.substringBefore('.')
        File(cacheDir, "audio").listFiles()?.filter { it.extension == "pcm" }?.groupBy { it.name.substringBefore('.') }
            ?.filterKeys { it != key }?.values?.sortedByDescending { group -> group.maxOf { it.lastModified() } }
            ?.drop(2)?.flatten()?.forEach { it.delete() }
    }

    /** DPDFNet-cleaned copy of the decoded audio, cached beside it. */
    private fun aiCleaned(pcm: File, threads: Int): File {
        val clean = File(pcm.parentFile, pcm.name.substringBefore('.') + ".dpdf2.pcm")
        if (clean.length() == pcm.length()) { clean.setLastModified(System.currentTimeMillis()); return clean }
        val temporary = File(clean.path + ".tmp")
        try {
            val started = SystemClock.elapsedRealtime()
            SpeechAi.denoise(this, pcm, temporary, SpeechAi.DENOISE_16K, 16000, threads, 24f, cancelled::get) { p ->
                val elapsed = (SystemClock.elapsedRealtime() - started) / 1000
                val left = if (p in 3..99) elapsed * (100 - p) / p else -1
                report(10, "تنقية الصوت بالذكاء الاصطناعي · $p%" + if (left >= 0) " · متبقٍ ${Models.duration(left)}" else "")
            }
            check(temporary.renameTo(clean)) { "Cannot store cleaned audio" }
        } finally { temporary.delete() }
        return clean
    }

    /** Who spoke when, then every cue gets its voice. */
    private fun identifySpeakers(pcm: File) {
        val o = Sessions.state.value.options
        val base = if (speakersOnly) 10 else Sessions.state.value.progress
        val started = SystemClock.elapsedRealtime()
        val turns = SpeechAi.diarize(this, pcm, o.speakerCount, o.speakerSplit, Cpu.threads(o.threads), cancelled::get) { p ->
            val elapsed = (SystemClock.elapsedRealtime() - started) / 1000
            val left = if (p in 5..99) elapsed * (100 - p) / p else -1
            report(base + (100 - base) * p / 100, "تمييز المتحدثين · $p%" + if (left >= 0) " · متبقٍ ${Models.duration(left)}" else "")
        }
        checkCancellation()
        Sessions.applySpeakers(turns)
    }

    private suspend fun transcribe(session: StudioState, uri: Uri, model: File) {
        val cached = cachedAudio(uri)
        val pcm = if (cached.length() > 0) cached else File(cached.path + ".tmp")
        // Decoding, speech detection and inference (whose threads inherit this
        // priority) should not be starved when the app is in the background.
        val previousPriority = android.os.Process.getThreadPriority(android.os.Process.myTid())
        runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_FOREGROUND) }
        try {
            Sessions.save()
            val started = SystemClock.elapsedRealtime()
            if (pcm == cached) {
                report(9, "الصوت مفكوك مسبقاً · نتخطى فك الترميز")
                cached.setLastModified(System.currentTimeMillis())
            } else {
                AudioDecoder.decode(this, uri, pcm, cancelled::get) { percent ->
                    report(percent / 10, "فك ترميز الصوت · $percent%")
                }
                check(pcm.renameTo(cached)) { "Cannot store decoded audio" }
                trimAudioCache(cached)
            }
            decodeSeconds = (SystemClock.elapsedRealtime() - started) / 1000.0
            if (speakersOnly) { identifySpeakers(cached); return }
            val o = session.options
            val speech = if (o.enhance == 4) aiCleaned(cached, Cpu.threads(o.threads)) else cached
            // The engine uses process-wide cancellation. The mutex keeps runs isolated
            // if the OS tears down and recreates the service during a native call.
            engineLock.withLock {
                checkCancellation()
                synchronized(engineCancellationLock) {
                    NativeEngine.reset()
                    ownsEngine.set(true)
                }
                try {
                    checkCancellation()
                    infer(session, model, speech)
                } finally {
                    synchronized(engineCancellationLock) { ownsEngine.set(false) }
                }
            }
            // Speakers right after a full run (never fails the transcription itself).
            if (ranges == null && o.speakersAuto && !cancelled.get() && Sessions.state.value.cues.isNotEmpty()) {
                try { identifySpeakers(cached) } catch (e: CancellationException) { throw e } catch (e: Exception) { speakerNote = "تعذّر تمييز المتحدثين: ${e.message.orEmpty()}" } catch (e: LinkageError) { speakerNote = "تمييز المتحدثين غير متاح على هذا الجهاز" }
            }
        } finally {
            File(cached.path + ".tmp").delete()
            runCatching { android.os.Process.setThreadPriority(previousPriority) }
        }
    }

    private fun infer(session: StudioState, model: File, pcm: File) {
        val settings = session.options
        val detector = if (settings.vad) {
            runCatching { provisionDetector() }.getOrDefault("")
        } else ""
        val batch = mutableListOf<Cue>()
        fun flush() {
            if (batch.isEmpty() || destroyed) return
            Sessions.addBatch(batch)
            batch.clear()
        }
        try {
            NativeEngine.transcribe(
                model.absolutePath, pcm.absolutePath, detector, settings.gpu, settings.vad,
                settings.sensitivity, if (settings.enhance == 4) 1 else settings.enhance, settings.quality,
                if (Models.isEnglishOnly(session.selectedModel)) "en" else settings.language,
                settings.threads, settings.maxChars, settings.lines, settings.snap, settings.vad && settings.secondPass, resumeMs,
                settings.translate && !Models.isEnglishOnly(session.selectedModel), settings.prompt,
                if (Models.isEnglishOnly(session.selectedModel)) "" else settings.languages.joinToString(","),
                ranges,
                object : NativeEngine.Callback {
                    override fun onSegment(start: Long, end: Long, utf8: ByteArray, confidence: ByteArray, wordTimes: IntArray, language: String) {
                        val raw = utf8.toString(Charsets.UTF_8).trim()
                        val text = Cleanup.apply(raw, settings)
                        if (text.isBlank()) return
                        // Words the model was unsure about, for review in the editor.
                        val words = Speakers.words(text).size
                        val aligned = Speakers.words(raw).size == words
                        val doubt = if (aligned && confidence.size == words) confidence.indices.filter { confidence[it] < DOUBT_PERCENT } else emptyList()
                        // Word timing, relative to the cue (kept only while the words still line up).
                        val span = (end - start).toInt()
                        val timing = if (aligned && wordTimes.size == words * 2) wordTimes.map { (it - start).toInt().coerceIn(0, span) } else emptyList()
                        val cue = Cue(startMs = start, endMs = end, text = text, doubt = doubt, lang = language, words = timing)
                        if (ranges != null) refined += cue else batch += cue
                    }
                    override fun onProgress(percent: Int, message: String) {
                        flush()
                        lastNativeStatus = message
                        report(10 + percent * 9 / 10, message)
                    }
                    override fun onNotice(kind: Int) {
                        // Remember it: Vulkan will not be tried again on this device.
                        if (kind == 1) Sessions.update { it.copy(options = it.options.copy(gpu = false)) }
                    }
                }
            )
        } finally {
            flush()
        }
    }

    private fun provisionDetector(): String {
        val destination = File(filesDir, "silero-v5.1.2.bin")
        if (destination.length() != 885098L) {
            val temporary = File(filesDir, "silero-v5.1.2.tmp")
            try {
                assets.open(destination.name).use { input ->
                    temporary.outputStream().use { output -> input.copyTo(output) }
                }
                check(temporary.length() == 885098L && temporary.renameTo(destination))
            } finally {
                temporary.delete()
            }
        }
        return destination.absolutePath
    }

    private fun elapsed(): String {
        val total = (SystemClock.elapsedRealtime() - runStarted) / 1000
        return String.format(java.util.Locale.US, "%d:%02d (فك الترميز %.1f ث)", total / 60, total % 60, decodeSeconds)
    }

    private fun checkCancellation() {
        if (cancelled.get()) throw CancellationException("Transcription cancelled")
    }

    private var etaOrigin = -1L
    private var etaPercent = 0

    private fun report(percent: Int, rawMessage: String) {
        if (cancelled.get()) return
        // Time left, from the transcription rate so far (decode/detection excluded).
        var message = rawMessage
        if (rawMessage.startsWith("التفريغ")) {
            val now = SystemClock.elapsedRealtime()
            if (etaOrigin < 0) { etaOrigin = now; etaPercent = percent }
            else if (percent > etaPercent + 1 && now - etaOrigin > 15000) {
                val left = (now - etaOrigin) * (100 - percent) / (percent - etaPercent) / 1000
                message = "$rawMessage · متبقٍ ${Models.duration(left)}"
            }
        }
        Sessions.update {
            val progress = maxOf(it.progress, percent)
            if (it.progress == progress && it.status == message) it else it.copy(progress = progress, status = message)
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastNotificationMs >= 1000 &&
            (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
        ) {
            lastNotificationMs = now
            notificationManager.notify(NOTIFICATION_ID, notification(message, Sessions.state.value.progress))
        }
    }

    private val notificationManager get() = getSystemService(NotificationManager::class.java)

    private fun notification(text: String, progress: Int): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(
            this, 1, Intent(this, TranscriptionService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("WhisperStudio")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(100, progress, false)
            .addAction(0, "إلغاء", cancel)
            .build()
    }

    private fun requestCancellation() {
        cancelled.set(true)
        synchronized(engineCancellationLock) { if (ownsEngine.get()) NativeEngine.cancel() }
        Sessions.update { it.copy(status = "جارٍ الإيقاف · مع الاحتفاظ بالمقاطع المكتملة") }
    }

    private fun finishService() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        requestCancellation()
        Sessions.update { it.copy(running = false, status = "بلغ أندرويد حدّ وقت الخلفية · اضغط «متابعة»", resumeMs = it.cues.lastOrNull()?.endMs) }
        finishService()
    }

    override fun onDestroy() {
        // The system stopped us mid-run: never leave the UI stuck on "running".
        if (worker?.isActive == true) {
            Sessions.update { it.copy(running = false, status = "توقف التفريغ · اضغط «متابعة» لإكماله", resumeMs = it.cues.lastOrNull()?.endMs) }
            runCatching { Sessions.save() }
        }
        destroyed = true
        cancelled.set(true)
        synchronized(engineCancellationLock) { if (ownsEngine.get()) NativeEngine.cancel() }
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }
}
