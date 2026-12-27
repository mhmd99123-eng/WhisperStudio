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
        /** Share of the AI-cleaned sound mixed with the original (the rest). */
        const val AI_MIX = 0.5f
        const val ACTION_CANCEL = "com.whisperstudio.CANCEL_TRANSCRIPTION"
        /** Continue an interrupted run from [StudioState.resumeMs] and keep its cues. */
        const val EXTRA_RESUME = "resume"
        /** Re-transcribe only these ranges (ms pairs) with [EXTRA_MODEL]; each changed stretch
         * becomes a suggestion to accept or reject. */
        const val EXTRA_RANGES = "ranges"
        const val EXTRA_MODEL = "model"
        /** Quick review: the id of the one line read again, and the stretch whose words are taken. */
        const val EXTRA_FOCUS = "focus"
        const val EXTRA_KEEP = "keep"
        /** Only identify speakers for the current cues (no transcription). */
        const val EXTRA_SPEAKERS = "speakers"
        /** Only read again the places of the current cues where two voices talk at once ([Overlap]). */
        const val EXTRA_VOICES = "voices"
        /** [EXTRA_RANGES] is one stretch the user picked on the timeline because speech there
         * was missed: decoded with care, with its own [EXTRA_BOOST] / [EXTRA_NOISE]. */
        const val EXTRA_REGION = "region"
        const val EXTRA_BOOST = "boost"
        const val EXTRA_MISSED_BATCH = "missed_batch"
        const val MISSED_BATCH_LABEL = "تفريغ الكلام المحتمل"
        const val EXTRA_NOISE = "noise"
        /** Speed test: every installed model on the same 30 s of the open file. */
        const val EXTRA_BENCH = "bench"
        /** Diagnosis of the stretch in [EXTRA_RANGES]: numbers only (speech detection, level,
         * what each model hears there), nothing is changed. */
        const val EXTRA_DIAGNOSE = "diagnose"
        /** Words below this token probability (percent) are marked for review. */
        private const val DOUBT_PERCENT = 40
        private const val DIALOGUE_NOTE = "عزل الحوار: مفعّل لهذا الملف (القناة المركزية في 5.1، ومنتصف الصوت في الستيريو)."
        private const val NO_CENTRE_NOTE = "عزل الحوار: الملف قناة وحدة (أحادي)، فما فيه شي يتفصل واستُخدم الصوت العادي."
        private const val CHANNEL = "transcription"
        private const val DONE_CHANNEL = "transcription_done"
        private const val NOTIFICATION_ID = 1
        internal val engineLock = Mutex()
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
    private var emitted = BooleanArray(0)
    private var suggested = 0
    private var refineModel = ""
    private var focus: String? = null
    private var keep: LongArray? = null
    private var runStarted = 0L
    private var benchmarkSuite=false
    /** One pass over the finished cues: the speakers, or with [voicesOnly] the overlapping voices. */
    private var speakersOnly = false
    private var voicesOnly = false
    @Volatile private var overlapNote: String? = null
    @Volatile private var overlapFixed = 0
    /** What the NPU did in this run (null: it was not used). */
    @Volatile private var npuNote: String? = null
    private val passName get() = if (voicesOnly) "قراءة الأصوات المتداخلة" else "تمييز المتحدثين"
    @Volatile private var speakerNote: String? = null
    /** Gap fill: words the engine heard in speech that got none (main run), and what was offered. */
    private val gapsFound = ArrayList<Gap>()
    @Volatile private var gapNote: String? = null
    @Volatile private var dialogueNote: String? = null
    /** Speech that got no words in this run (from the engine), for «كلام ممكن ضايع». */
    private val holesFound = java.util.Collections.synchronizedList(mutableListOf<Missed>())
    @Volatile private var gapAdded = 0
    /** Full track: what comparing the readings changed in this run. */
    @Volatile private var trackNote: String? = null
    private var diagnose: LongArray? = null
    @Volatile private var diagnosisReport: String? = null
    /** The run was started for [ranges] (refinement or a picked stretch), not a whole file. */
    private var refineRun = false
    private var region = false
    private var missedBatch = false
    private var regionBoost = false
    private var regionNoise = 0
    private var bench = false
    /** Smart transcription: the doubtful cues are re-run with a larger model after the main pass. */
    private var smartModel: String? = null
    private var smartPhase = false
    /** Quick review: the light model that reads the doubtful places of this run (null: none), and
     * how sure Ultra was of each word of a line (by cue id). */
    private var quickReader: String? = null
    private val sureness = HashMap<String, List<Int>>()
    @Volatile private var reviewNote: String? = null
    private var smartNote: String? = null
    private var mainDone = false
    /** Added to every time the engine reports (the engine ran on a clip cut from here). */
    private var offsetMs = 0L
    /** Share of the progress bar for the current phase. */
    private var lo = 0
    private var hi = 100

    override fun onBind(intent: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        notificationManager.createNotificationChannel(
            NotificationChannel(CHANNEL, "التفريغ", NotificationManager.IMPORTANCE_LOW)
        )
        // Finished jobs get their own channel with a sound (the progress one stays quiet).
        notificationManager.createNotificationChannel(NotificationChannel(DONE_CHANNEL, "انتهاء التفريغ", NotificationManager.IMPORTANCE_DEFAULT))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            if (worker == null) stopSelf() else requestCancellation()
            return START_NOT_STICKY
        }
        if (worker != null) return if (missedBatch) START_NOT_STICKY else START_STICKY

        // A null intent means Android killed the process mid-run and restarted this
        // sticky service: continue automatically from the last saved cue (limited,
        // so a file that crashes the engine cannot loop forever).
        val prefs = getSharedPreferences("service", MODE_PRIVATE)
        val autoResume = intent == null
        // Android 17 closed the app over its memory limit: starting again in the background
        // would hit the same limit, so stop and say so (the user resumes with the app open).
        if (autoResume && MemoryWatch.closedForMemory) {
            MemoryWatch.closedForMemory = false
            notifyMemoryStop()
            stopSelf(); return START_NOT_STICKY
        }
        if (autoResume) {
            val attempts = prefs.getInt("auto_resume", 0)
            if (Sessions.state.value.resumeMs == null || attempts >= 3) { stopSelf(); return START_NOT_STICKY }
            prefs.edit().putInt("auto_resume", attempts + 1).apply()
        } else prefs.edit().putInt("auto_resume", 0).apply()

        val session = Sessions.state.value
        val source = session.uri
        ranges = intent?.getLongArrayExtra(EXTRA_RANGES)?.takeIf { it.size >= 2 }
        refineRun = ranges != null
        region = refineRun && intent?.getBooleanExtra(EXTRA_REGION, false) == true
        missedBatch = region && intent?.getBooleanExtra(EXTRA_MISSED_BATCH, false) == true
        regionBoost = intent?.getBooleanExtra(EXTRA_BOOST, true) == true
        focus = intent?.getStringExtra(EXTRA_FOCUS)?.takeIf { refineRun && !region }
        keep = intent?.getLongArrayExtra(EXTRA_KEEP)?.takeIf { focus != null && it.size == 2 }
        regionNoise = intent?.getIntExtra(EXTRA_NOISE, 0)?.coerceIn(0, 2) ?: 0
        voicesOnly = intent?.getBooleanExtra(EXTRA_VOICES, false) == true && !autoResume
        speakersOnly = (voicesOnly || intent?.getBooleanExtra(EXTRA_SPEAKERS, false) == true) && !autoResume
        overlapNote = null; overlapFixed = 0; npuNote = null
        bench = intent?.getBooleanExtra(EXTRA_BENCH, false) == true && !autoResume && !refineRun
        benchmarkSuite=bench && intent?.getBooleanExtra("benchmarkSuite",false)==true
        diagnose = intent?.getLongArrayExtra(EXTRA_RANGES)?.takeIf { it.size >= 2 && intent.getBooleanExtra(EXTRA_DIAGNOSE, false) && !autoResume }
        if (diagnose != null) { ranges = null; refineRun = false; region = false }
        diagnosisReport = null
        speakerNote = null; smartNote = null; smartPhase = false; mainDone = false; offsetMs = 0L
        gapsFound.clear(); gapNote = null; gapAdded = 0; trackNote = null; dialogueNote = null
        refined.clear()
        emitted = BooleanArray((ranges?.size ?: 0) / 2)
        suggested = 0
        val modelName = intent?.getStringExtra(EXTRA_MODEL)?.takeIf { ranges != null } ?: session.selectedModel
        refineModel = Models.label(modelName)
        val model = File(Models.directory, modelName)
        smartModel = if (refineRun || speakersOnly || bench || diagnose != null || !session.options.smart || session.options.quality==0 || session.options.recoverySeconds==0) null
        else Models.smartModel(session.options, modelName)
        sureness.clear(); reviewNote = null
        quickReader = if (refineRun || speakersOnly || bench || diagnose != null) null else Models.quickReader(session.options, modelName)
        // The quick review has already read the doubtful places with the same model.
        if (quickReader != null && smartModel == quickReader) smartModel = null
        lo = 0; hi = if (smartModel != null) 75 else 100
        if (quickReader != null) hi -= 25
        if (!refineRun && !speakersOnly && !bench && diagnose == null && readsOverlap(session.options, modelName)) hi -= 10
        if (speakersOnly && (source == null || session.cues.isEmpty())) {
            Sessions.update { it.copy(status = if (voicesOnly) "فرّغ الملف أولاً ثم اقرأ الأصوات المتداخلة" else "فرّغ الملف أولاً ثم ميّز المتحدثين") }
            stopSelf()
            return START_NOT_STICKY
        }
        if (voicesOnly && ModernCatalog.OVERLAP !in Models.tools.value) {
            Sessions.update { it.copy(status = "نزّل «الأصوات المتداخلة» من تبويب النماذج أولاً") }
            stopSelf()
            return START_NOT_STICKY
        }
        if (bench && ((!benchmarkSuite && source == null) || Models.files.value.isEmpty())) {
            Sessions.update { it.copy(status = "افتح ملفاً ونزّل نموذجاً أولاً ثم اختبر السرعة") }
            stopSelf()
            return START_NOT_STICKY
        }
        if (!speakersOnly && !bench && (source == null || modelName.isBlank() || modelName !in Models.files.value)) {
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
        etaPhase = 0
        val resumeFrom = if (autoResume || intent?.getBooleanExtra(EXTRA_RESUME, false) == true) session.resumeMs ?: 0L else 0L
        resumeMs = resumeFrom
        val previousResume = session.resumeMs
        Sessions.update {
            when {
                speakersOnly -> it.copy(running = true, progress = 0, report = null, status = passName)
                bench -> it.copy(running = true, progress = 0, report = null, status = "اختبار السرعة · تجهيز المقطع")
                diagnose != null -> it.copy(running = true, progress = 0, report = null, status = "تشخيص الجزء ${Srt.time(diagnose!![0])}")
                missedBatch -> it.copy(running = true, progress = 0, status = "$MISSED_BATCH_LABEL · تجهيز المقاطع")
                region -> it.copy(running = true, progress = 0, report = null, status = "تفريغ الجزء ${Srt.time(ranges!![0])} · ${Models.label(modelName)}")
                focus != null -> it.copy(running = true, progress = 0, status = "${Models.label(modelName)} يقرأ السطر")
                ranges != null -> it.copy(running = true, progress = 0, report = null, status = "تحسين ${ranges!!.size / 2} جزء · ${Models.label(modelName)}")
                resumeFrom > 0 -> it.copy(running = true, progress = 0, report = null, status = (if (autoResume) "استئناف تلقائي من " else "متابعة من ") + Srt.time(resumeFrom), resumeMs = null)
                else -> it.copy(running = true, cues = emptyList(), suggestions = emptyList(), progress = 0, report = null, status = "تجهيز الصوت", resumeMs = null)
            }
        }
        // Memory the run really uses (what Android 17's limit counts), sampled every 2 s.
        MemoryWatch.reset()
        val sampler = scope.launch(Dispatchers.IO) { while (true) { MemoryWatch.sample(); kotlinx.coroutines.delay(2000) } }
        worker = scope.launch {
            var failure: Exception? = null
            try {
                withContext(Dispatchers.IO) {
                    if(benchmarkSuite) {
                        val fixture=File(cacheDir,"reference-suite.ogg")
                        val pcm=File(cacheDir,"reference-suite.pcm")
                        try {
                            assets.open("benchmark/suite.ogg").use { input -> fixture.outputStream().use { input.copyTo(it) } }
                            AudioDecoder.decode(this@TranscriptionService,Uri.fromFile(fixture),pcm,cancelled::get) { }
                            runBench(session,pcm)
                        } finally { fixture.delete();pcm.delete() }
                    } else transcribe(session.copy(selectedModel=modelName),Uri.parse(source!!),model)
                }
            } catch (e: CancellationException) {
                if (!cancelled.get()) failure = e
            } catch (e: Exception) {
                failure = e
            } catch (e: LinkageError) {
                failure = IllegalStateException("Native engine unavailable", e)
            } finally {
                if (!destroyed) {
                    val error = failure
                    val refine = ranges.takeIf { refineRun }
                    // Stretches that finished become suggestions (all of them when the run completed).
                    if (ranges != null) emitRefined(final = error == null && !cancelled.get())
                    focus?.let { id -> if (error != null || cancelled.get()) QuickAsk.state.value = QuickAsk.Ask(id, refineModel, running = false,
                        note = if (cancelled.get()) "أُلغيت القراءة" else "ما زبطت القراءة: ${error?.message.orEmpty()}") }
                    if (refine != null && !region && error == null && !cancelled.get()) rememberRefineRate(modelName, refine)
                    val smartAdded = if (smartPhase) suggested else 0
                    sampler.cancel(); MemoryWatch.sample()
                    val memoryNote = MemoryWatch.reportLine(this@TranscriptionService)
                    Sessions.update {
                        val resume = when { refine != null || bench || diagnose != null -> previousResume; mainDone -> null; else -> it.cues.lastOrNull()?.endMs }
                        val voices = Speakers.summary(it.cues, it.speakers)
                        when {
                            speakersOnly && cancelled.get() -> it.copy(running = false, status = "أُلغي $passName", resumeMs = previousResume)
                            speakersOnly && error != null -> it.copy(running = false, status = "تعذّر $passName: ${error.message.orEmpty()}", resumeMs = previousResume)
                            voicesOnly -> it.copy(running = false, progress = 100, resumeMs = previousResume, report = overlapNote,
                                status = (if (overlapFixed > 0) "انكتبت الأصوات المتداخلة في $overlapFixed مكان" else "ما فيه أصوات متداخلة تحتاج تعديل") + " · ${elapsed()}")
                            speakersOnly -> it.copy(running = false, progress = 100, resumeMs = previousResume, status = "مُيّز ${it.speakers.size} متحدث · ${elapsed()}", report = voices ?: "لم يُعثر على كلام واضح لتمييز المتحدثين.")
                            bench && cancelled.get() -> it.copy(running = false, status = "أُلغي اختبار السرعة", resumeMs = previousResume)
                            bench && error != null -> it.copy(running = false, status = "تعذّر اختبار السرعة: ${error.message.orEmpty()}", resumeMs = previousResume)
                            bench -> it.copy(running = false, progress = 100, resumeMs = previousResume, status = "انتهى اختبار السرعة · النتائج في تبويب النماذج")
                            diagnose != null && cancelled.get() -> it.copy(running = false, status = "أُلغي التشخيص", resumeMs = resume)
                            diagnose != null && error != null -> it.copy(running = false, status = "تعذّر التشخيص: ${error.message.orEmpty()}", resumeMs = resume)
                            diagnose != null -> it.copy(running = false, progress = 100, resumeMs = resume, status = "التشخيص جاهز", report = diagnosisReport)
                            missedBatch -> it.copy(running = false, resumeMs = resume, progress = if (error == null && !cancelled.get()) 100 else it.progress,
                                status = "$MISSED_BATCH_LABEL · " + when {
                                    cancelled.get() -> "أُوقف · $suggested اقتراح للمراجعة"
                                    error != null -> "تعذّر الإكمال · ${error.message.orEmpty()}"
                                    suggested > 0 -> "$suggested اقتراح للمراجعة"
                                    else -> "ما ظهر اقتراح جديد"
                                })
                            region && cancelled.get() -> it.copy(running = false, status = "أُلغي تفريغ الجزء", resumeMs = resume)
                            region && error != null -> it.copy(running = false, status = "فشل تفريغ الجزء: ${error.message.orEmpty()}", resumeMs = resume)
                            region -> it.copy(running = false, progress = 100, resumeMs = resume, status = when {
                                suggested > 0 -> "تفريغ الجزء جاهز · راجع الاقتراح"
                                refined.isEmpty() -> "لم يُسمع كلام واضح في الجزء · جرّب تقوية الهمس أو نموذجاً أكبر"
                                else -> "النتيجة مطابقة للموجود" } + " · ${elapsed()}")
                            focus != null -> it.copy(running = false, progress = if (error == null && !cancelled.get()) 100 else it.progress, resumeMs = resume,
                                status = QuickAsk.state.value?.takeIf { a -> a.cueId == focus }?.let { a -> a.note.ifEmpty { "رد ${a.model} جاهز في بطاقة المراجعة" } } ?: "انتهت القراءة")
                            refine != null && cancelled.get() -> it.copy(running = false, status = "أُلغي التحسين", resumeMs = resume)
                            refine != null && error != null -> it.copy(running = false, status = "فشل التحسين: ${error.message.orEmpty()}", resumeMs = resume)
                            refine != null -> it.copy(running = false, progress = 100, resumeMs = resume,
                                status = (if (suggested > 0) "$suggested اقتراح تحسين بانتظار مراجعتك" else "لم يغيّر النموذج الأكبر شيئاً") + " · ${elapsed()}")
                            cancelled.get() -> it.copy(running = false, status = if (mainDone) "أُلغي التفريغ الذكي · التفريغ نفسه مكتمل" else "أُلغي · احتُفظ بالمقاطع المكتملة", resumeMs = resume)
                            error != null && error.message.orEmpty().startsWith("No speech found") -> it.copy(running = false, resumeMs = resume,
                                status = "ما لقيت كلام في الملف. إذا فيه كلام واطي: ارفع الحساسية أو فعّل «لا تتخطَّ أي جزء» وأعد التفريغ.")
                            error != null -> it.copy(running = false, status = "فشل التفريغ: ${error.message.orEmpty()}", resumeMs = resume)
                            else -> it.copy(running = false, progress = 100, status = "اكتمل · ${it.cues.size} مقطع" + (if (gapAdded > 0) " · $gapAdded اقتراح لسد الثغرات" else "") + (if (smartAdded > 0) " · $smartAdded اقتراح من التفريغ الذكي" else "") + " · ${elapsed()}",
                                report = listOfNotNull(Reports.of(it.cues, lastNativeStatus, it.options), AdaptiveLanguage.summary(it.cues), trackNote, reviewNote, voices, npuNote, dialogueNote, overlapNote, speakerNote, gapNote, smartNote, memoryNote).joinToString("\n"))
                        }
                    }
                    // Queue: each file's result is kept for the list; a failed file does not stop the
                    // others (only cancelling does); the next one starts in this same service.
                    val queued = refine == null && !speakersOnly && !bench && diagnose == null && Sessions.state.value.queueActive
                    if (queued) Sessions.update {
                        val note = when {
                            cancelled.get() -> "أُلغي"
                            error != null && error.message.orEmpty().startsWith("No speech found") -> "ما فيه كلام"
                            error != null -> "فشل"
                            else -> "${it.cues.size} سطر"
                        }
                        it.copy(queueDone = it.queueDone + QueueDone(it.name, it.project, error == null && !cancelled.get(), note))
                    }
                    val continueQueue = queued && !cancelled.get()
                    // A single full transcription that ended on its own: say so (the user may be away).
                    if (!queued && refine == null && !region && !speakersOnly && !bench && diagnose == null && !cancelled.get()) notifyDone(error)
                    try {
                        withContext(Dispatchers.IO) { Sessions.save() }
                    } finally {
                        if (continueQueue && Sessions.nextFromQueue() != null) {
                            worker = null
                            wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
                            onStartCommand(Intent(this@TranscriptionService, TranscriptionService::class.java), 0, 0)
                        } else {
                            if (Sessions.state.value.queueActive) {
                                Sessions.stopQueue()
                                if (queued && !cancelled.get()) notifyQueueDone()
                            }
                            finishService()
                        }
                    }
                }
            }
        }
        return if (missedBatch) START_NOT_STICKY else START_STICKY
    }

    /** Suggestions for re-transcribed stretches that are done: those before the newest cue
     * (windows run in time order), or every stretch at the end of a completed run. */
    private fun emitRefined(final: Boolean) {
        val r = ranges ?: return
        focus?.let { id -> if (final) finishFocus(id); return }
        val newest = refined.maxOfOrNull { it.startMs } ?: if (final) Long.MAX_VALUE else return
        val found = ArrayList<Suggestion>()
        var i = 0
        while (i + 1 < r.size) {
            val k = i / 2
            if (k < emitted.size && !emitted[k] && (final || r[i + 1] < newest)) {
                emitted[k] = true
                Refine.suggestion(Refine.inside(Sessions.state.value.cues, r[i], r[i + 1]), Refine.inside(refined, r[i], r[i + 1]), r[i], r[i + 1], refineModel, strict = !region, maxChars = Sessions.state.value.options.maxChars, lines = Sessions.state.value.options.lines)?.let { found += it }
            }
            i += 2
        }
        suggested += found.size
        Sessions.addSuggestions(found)
    }

    /** Seconds of work per second of re-transcribed audio, per model, for the next estimate. */
    private fun rememberRefineRate(model: String, r: LongArray, from: Long = runStarted + (decodeSeconds * 1000).toLong()) {
        var audio = 0L; var i = 0
        while (i + 1 < r.size) { audio += r[i + 1] - r[i]; i += 2 }
        val work = SystemClock.elapsedRealtime() - from
        if (audio > 2000 && work > 0) getSharedPreferences("service", MODE_PRIVATE).edit().putFloat("refine_rate_$model", work.toFloat() / audio).apply()
    }

    private fun cachedAudio(uri: Uri): File = AudioCache.file(this, uri)
    private fun trimAudioCache(keep: File) = AudioCache.trim(keep)

    /** The dialogue mix of [uri] (5.1: centre channel first; stereo: the middle kept, the sides
     * lowered), cached beside its decoded audio [cached]; null for a one-channel file or when
     * FFmpeg cannot read it (the plain mix is used). */
    private fun dialogueAudio(uri: Uri, cached: File): File? {
        val base = cached.name.removeSuffix(".pcm")
        val file = File(cached.parentFile, "$base.dialog2.pcm")
        val none = File(cached.parentFile, "$base.mono2.pcm") // empty marker: one channel, nothing to separate
        if (none.exists()) { dialogueNote = NO_CENTRE_NOTE; return null }
        if (file.length() > 0) { file.setLastModified(System.currentTimeMillis()); dialogueNote = DIALOGUE_NOTE; return file }
        val temporary = File(file.path + ".tmp")
        try {
            NativeMedia.reset()
            val error = runCatching {
                NativeMedia.withFd(this, uri) { fd -> NativeMedia.decodeTrack(fd, temporary.absolutePath, AudioTracks.selected(this,uri), true) { p -> if (cancelled.get()) NativeMedia.cancel() else report(9, "عزل الحوار · $p%") } }
            }.getOrElse { it.message ?: "FFmpeg unavailable" }
            checkCancellation()
            if (error == NativeMedia.NO_CENTRE) { none.createNewFile(); dialogueNote = NO_CENTRE_NOTE; return null }
            if (error != null || temporary.length() == 0L) { dialogueNote = "عزل الحوار: تعذّر (${error.orEmpty()})، فاستُخدم الصوت العادي."; return null }
            check(temporary.renameTo(file)) { "Cannot store dialogue audio" }
        } finally { temporary.delete() }
        dialogueNote = DIALOGUE_NOTE
        return file
    }

    /** DPDFNet-cleaned copy of the decoded audio, half cleaned and half the original (the full
     * clean-up took whispers for noise: Quality lab, Nov 2026, whispered recordings 7 -> 41 %
     * wrong words; half mixed keeps them, and under music and noise reads better than the
     * original: mean WER 14.14 -> 12.64 %, no words over wordless sounds). Cached beside it. */
    private fun aiCleaned(pcm: File, threads: Int): File {
        val clean = cleanedFile(pcm)
        if (clean.length() == pcm.length()) { clean.setLastModified(System.currentTimeMillis()); return clean }
        val temporary = File(clean.path + ".tmp")
        try {
            val started = SystemClock.elapsedRealtime()
            SpeechAi.denoise(this, pcm, temporary, SpeechAi.DENOISE_16K, 16000, threads, 24f, cancelled::get, AI_MIX) { p ->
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
        val turns = SpeechAi.diarize(this, pcm, o.speakerCount, o.speakerSplit, Cpu.now(o.threads), cancelled::get) { p ->
            val elapsed = (SystemClock.elapsedRealtime() - started) / 1000
            val left = if (p in 5..99) elapsed * (100 - p) / p else -1
            report(base + (100 - base) * p / 100, "تمييز المتحدثين · $p%" + if (left >= 0) " · متبقٍ ${Models.duration(left)}" else "")
        }
        checkCancellation()
        Sessions.applySpeakers(turns)
    }

    /** Overlapping voices are read after a run when their model is installed and knows the language. */
    private fun readsOverlap(o: Options, model: String) = o.overlap && ModernCatalog.OVERLAP in Models.tools.value && !o.translate &&
        (Models.isParakeet(model) || o.language in Models.parakeetLanguages)

    /** Two people talking at once: the places are found, each voice is read on its own, and the
     * lines there are written again as one undo step. */
    private suspend fun readOverlaps(speech: File) = engineLock.withLock {
        checkCancellation()
        val folder = File(Models.directory, ModernCatalog.OVERLAP)
        val s = Sessions.state.value
        val threads = Cpu.threads(s.options.threads)
        val found = Overlap.review(speech, s.cues, s.options.maxChars, s.options.lines, { OverlapModels.Finder(folder, threads) }, { OverlapModels.Reader(folder, threads) },
            SystemClock::elapsedRealtime, cancelled::get) { p, message -> report(p, message) }
        checkCancellation()
        overlapFixed = Sessions.applyOverlap(found.fixes)
        // What was heard in a pause there is written now.
        gapsFound.removeAll { g -> found.fixes.any { it.from < g.end && it.to > g.start } }
        overlapNote = "أصوات متداخلة: ${found.places} مكان، تعدّل منها $overlapFixed. البحث ${Models.duration(found.findMs / 1000)} والقراءة ${Models.duration(found.readMs / 1000)}."
    }

    /** With the quick review, gap fill's own suggestions (nearly all wrong when nobody else heard
     * them) are asked for only with the recovery of short words. */
    private fun gapFillRuns(o: Options) = quickReader == null || o.deepRecovery

    /** Quick review: the light model reads the doubtful places; one undo step. */
    private suspend fun quickReview(reader: File, speech: File, o: Options) {
        val started = SystemClock.elapsedRealtime()
        val cues = Sessions.state.value.cues.sortedBy { it.startMs }
        val from = resumeMs
        fun sure(c: Cue): List<Int> = sureness[c.id]?.takeIf { it.size == c.wordList().size } ?: c.wordList().indices.map { if (it in c.doubt) 30 else 95 }
        val places = VoiceCheck.stretches(cues, ::sure, holesFound.toList(), speech.length() / 64).filter { it.from >= from }
        if (places.isEmpty()) { reviewNote = "المراجعة السريعة: Ultra واثق من النص كله."; return }
        val spoken = o.language.takeIf { it in ModernCatalog.cohereLanguages } ?: o.languages.singleOrNull() ?: mainLanguage()
        val heard = ArrayList<String>()
        report(0, "مراجعة سريعة · تجهيز ${Models.label(reader.name)}")
        withEngine {
            heard += ModernAsr.hear(reader, speech, places.flatMap { listOf(it.from, it.to) }.toLongArray(), o.threads, spoken, cancelled::get) { i ->
                report(100 * i / places.size, "مراجعة سريعة · ${i + 1}/${places.size}") }
        }
        checkCancellation()
        var changed = 0
        val fixes = places.zip(heard).mapNotNull { (place, text) ->
            val old = place.cues.map { cues[it] }
            val words = old.flatMap { c -> c.wordList().zip(sure(c)) { w, p -> VoiceCheck.Word(w, p) } }
            val raw = Cleanup.apply(text, o)
            val fixed = VoiceCheck.compare(words, Speakers.words(raw), place.to - place.from) ?: return@mapNotNull null
            val said = Cue(startMs = place.from, endMs = place.to, text = fixed.joinToString(" "), lang = old.firstOrNull()?.lang ?: spoken)
            val lines = if (old.isEmpty()) Srt.split(said, o.maxChars, o.lines) else Weave.into(old, listOf(said), place.from, place.to, o.maxChars, o.lines)
            if (lines.map { it.text } == old.map { it.text }) return@mapNotNull null
            changed++; old to lines
        }
        Sessions.applyReview(fixes)
        val ms = SystemClock.elapsedRealtime() - started; val audio = places.sumOf { it.to - it.from }
        reviewNote = "المراجعة السريعة: ${Models.label(reader.name)} راجع ${Models.duration(audio / 1000)} من الصوت في ${Models.duration(ms / 1000)}، وتعدّل $changed مكان. زر ↶ يرجّع نص Ultra."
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
            if (speakersOnly) {
                if (voicesOnly) readOverlaps(if (session.options.dialogue || AudioTracks.surround(this, uri)) dialogueAudio(uri, cached) ?: cached else cached)
                else identifySpeakers(cached)
                return
            }
            if (bench) { runBench(session, cached); return }
            diagnose?.let { runDiagnosis(session, cached, it); return }
            // A picked stretch uses its own audio preparation.
            val run = if (region) session.copy(options = session.options.copy(boost = regionBoost, noise = regionNoise,
                vad = session.options.vad && !missedBatch)) else session
            val o = run.options
            // Dialogue from the centre channel first (same timeline), then the noise choice on it.
            val voice = if (o.dialogue || AudioTracks.surround(this, uri)) dialogueAudio(uri, cached) ?: cached else cached
            val speech = when {
                o.noise != 2 -> voice
                // AI clean-up of one stretch: only that piece (unless the whole file is already cleaned).
                region && !missedBatch && cleanedFile(voice).length() != voice.length() -> regionClip(voice, ranges!!, Cpu.now(o.threads))
                else -> aiCleaned(voice, Cpu.now(o.threads))
            }
            holesFound.clear()

            val inputFd=if (!refineRun && Models.isParakeet(model.name) && o.quality==2)
                runCatching { contentResolver.openFileDescriptor(uri,"r") }.getOrNull() else null
            try {
                withEngine {
                    if(ModernCatalog.get(model.name)==null) NativeEngine.recoverySource(cached.absolutePath,inputFd?.fd ?: -1,AudioTracks.selected(this,uri))
                    val from=SystemClock.elapsedRealtime()
                    infer(run,model,speech)
                    mainMs=SystemClock.elapsedRealtime()-from
                }
            } finally { inputFd?.close() }

            mainDone = !cancelled.get() && !refineRun
            if (mainDone && ranges == null) Sessions.setMissed(holesFound.toList(), append = resumeMs > 0)
            // With the full track, gap fill runs only when the recovery of short words is on too.
            val hotNow=getSystemService(PowerManager::class.java).currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
            quickReader?.takeIf { mainDone }?.let { reader ->
                lo = hi; hi += 25; etaOrigin = -1L
                if (hotNow) reviewNote = "المراجعة السريعة: تأجلت بسبب حرارة الجهاز."
                else try { quickReview(File(Models.directory, reader), speech, o) } catch (e: CancellationException) { throw e }
                catch (e: Exception) { reviewNote = "تعذّرت المراجعة السريعة، وبقي تفريغ Ultra كما هو: ${e.message.orEmpty().take(120)}" }
                catch (e: LinkageError) { reviewNote = "المراجعة السريعة غير متاحة على هذا الجهاز" }
            }
            if (mainDone && gapFillRuns(o) && o.quality>0 && o.gapFill && Models.isParakeet(session.selectedModel) && (!o.readsTrack(session.selectedModel) || o.deepRecovery)) offerGaps(o)
            val hot=getSystemService(PowerManager::class.java).currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
            if (mainDone && Models.isParakeet(model.name) &&
                ((o.smart && smartModel == null && holesFound.isNotEmpty()) || o.languages.any { it !in Models.parakeetLanguages } && smartModel == null))
                smartNote="العربية ولغات أخرى خارج تغطية Ultra. تفريغها يحتاج Whisper متعدد اللغات."
            // Never fails the transcription itself; before the second reader, which then has less to ask.
            if (mainDone && !refineRun && readsOverlap(o, model.name) && Sessions.state.value.cues.isNotEmpty()) {
                val end = if (smartModel != null) 75 else 100
                lo = hi; hi = end; etaOrigin = -1L
                if (hot) overlapNote = "الأصوات المتداخلة: تأجلت بسبب حرارة الجهاز. شغّلها من «حفظ ومشاركة»."
                else try { readOverlaps(voice) } catch (e: CancellationException) { throw e }
                catch (e: Exception) { overlapNote = "تعذّرت قراءة الأصوات المتداخلة: ${e.message.orEmpty()}" }
                catch (e: LinkageError) { overlapNote = "الأصوات المتداخلة غير متاحة على هذا الجهاز" }
            }
            // The second reader gets the separated dialogue too (2.32-2.34 gave it the plain mix,
            // where a 5.1 film's voice sits under its music).
            if (!hot) smartModel?.takeIf { mainDone }?.let { smart(session,it,voice) }
            else if (mainDone && o.smart) smartNote="توقفت المراجعة الإضافية بسبب حرارة الجهاز."
            // Speakers right after a full run (never fails the transcription itself).
            if (!refineRun && o.speakersAuto && !cancelled.get() && Sessions.state.value.cues.isNotEmpty()) {
                try { identifySpeakers(cached) } catch (e: CancellationException) { throw e } catch (e: Exception) { speakerNote = "تعذّر تمييز المتحدثين: ${e.message.orEmpty()}" } catch (e: LinkageError) { speakerNote = "تمييز المتحدثين غير متاح على هذا الجهاز" }
            }
        } finally {
            File(cached.path + ".tmp").delete()
            File(cacheDir, "region.clean.pcm").delete()
            runCatching { android.os.Process.setThreadPriority(previousPriority) }
        }
    }

    /** The engine uses process-wide cancellation. The mutex keeps runs isolated if the OS
     * tears down and recreates the service during a native call. */
    private suspend fun withEngine(block: () -> Unit) = engineLock.withLock {
        checkCancellation()
        synchronized(engineCancellationLock) {
            NativeEngine.reset()
            ownsEngine.set(true)
        }
        try {
            checkCancellation()
            block()
        } finally {
            synchronized(engineCancellationLock) { ownsEngine.set(false) }
        }
    }

    /** Smart transcription: the cues the main model was unsure about, re-run with [file]; the
     * changed ones come back as suggestions (never fails the transcription itself). */
    private suspend fun smart(session: StudioState, file: String, speech: File) {
        val doubtful = Sessions.state.value.cues.filter { it.doubt.isNotEmpty() }
            .sortedByDescending { it.doubt.size.toDouble()/it.wordList().size.coerceAtLeast(1) }
        val totalMs=speech.length()/64
        // Time for the second reader: a share of what the main pass took, at least the seconds
        // chosen in the settings (they alone were the limit before: 20 s for a whole film).
        val deep=!session.options.readsTrack(session.selectedModel) && session.options.deepRecovery && session.options.vad && session.options.secondPass && session.options.gapFill && Models.isParakeet(session.selectedModel)
        val track=session.options.readsTrack(session.selectedModel)
        val wallMs=when {
            deep -> 0L
            track -> minOf(session.options.recoverySeconds*1000L, maxOf(3000L,mainMs/4))
            else -> maxOf(session.options.recoverySeconds*1000L, mainMs*(if(session.options.quality==2) 50 else 20)/100)
        }
        val rate=getSharedPreferences("service",MODE_PRIVATE).getFloat("refine_rate_$file",0f).takeIf { it>0f } ?: SecondReader.typicalRate(file)
        var audioLeft=minOf(totalMs*(if(session.options.quality==2) 25 else 12)/100, (wallMs/rate).toLong())
        if(totalMs<60000) audioLeft=minOf(totalMs/2,(wallMs/rate).toLong())
        if(deep) audioLeft=totalMs
        if(track) audioLeft=minOf(audioLeft,maxOf(4000L,totalMs/8))
        val readsSilence=SecondReader.readsSilence(file)
        val intervals=ArrayList<Pair<Long,Long>>()
        val cues=Sessions.state.value.cues
        // Stretches without any words go only to a reader that stays silent where nobody talks.
        val holes=if(readsSilence) holesFound.sortedByDescending { it.sure } else emptyList()
        val offered=if(readsSilence) gapsFound.toList() else emptyList()
        val candidates=buildList {
            // What gap fill heard is checked first: short, and it settles the suggestion.
            offered.forEach { add(it.start-300 to it.end+300) }
            // Give both dropped audio and suspect existing text a chance within the same budget.
            val count=maxOf(holes.size,doubtful.size)
            for(i in 0 until count) {
                holes.getOrNull(i)?.let { add(it.startMs to it.endMs) }
                doubtful.getOrNull(i)?.let { add(it.startMs to it.endMs) }
            }
            if(deep) cues.forEach { add(it.startMs to it.endMs) }
        }
        for ((start,end) in candidates) {
            if(audioLeft<500) break
            val a=(start-200).coerceAtLeast(0)
            val b=minOf(end+200,a+8000,totalMs)
            if(b-a>audioLeft || b-a<350 || intervals.any { it.second>a && it.first<b }) continue
            // A suggestion may replace complete cues only. Do not cut an existing line.
            val (lo,hi)=Refine.cover(cues,a,b)
            if(hi-lo>audioLeft || hi-lo>10000 || intervals.any { it.second>lo && it.first<hi }) continue
            intervals+=lo to hi; audioLeft-=hi-lo
        }
        if(intervals.isEmpty()) { smartNote="لا توجد مقاطع مؤهلة للمراجعة ضمن الميزانية."; return }
        ranges=intervals.sortedBy { it.first }.flatMap { listOf(it.first,it.second) }.toLongArray()
        emitted = BooleanArray(ranges!!.size / 2)
        refined.clear(); suggested = 0
        refineModel = Models.label(file)
        smartPhase = true
        resumeMs = 0L // a resumed run: its stretches start anywhere
        lo = hi; hi = 100
        etaOrigin = -1L
        val smartStarted = SystemClock.elapsedRealtime()
        try {
            withEngine {
                infer(Sessions.state.value.copy(selectedModel=file, options=session.options.copy(translate=false)), File(Models.directory,file),speech,wallMs)
            }
            // Out of time: only what comes before its last line was read for certain.
            val complete = deep || SystemClock.elapsedRealtime() - smartStarted < wallMs
            val read = if (complete) intervals else refined.maxOfOrNull { it.startMs }.let { last -> intervals.filter { last != null && it.second <= last } }
            if (!cancelled.get() && read.isNotEmpty()) rememberRefineRate(file, read.flatMap { listOf(it.first, it.second) }.toLongArray(), smartStarted)
            emitRefined(final = !cancelled.get())
            val checked = if (offered.isEmpty() || cancelled.get()) "" else settleGaps(session.options, offered, read)
            smartNote = if(deep) "استعادة موسّعة · ${Models.label(file)} · ${read.size} نطاق · $suggested اقتراح.$checked" else "المراجعة · ${Models.label(file)} · $suggested اقتراح ضمن الميزانية.$checked"
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emitted.fill(true) // a half-done stretch is not offered
            smartNote = "تعذّر التفريغ الذكي: ${e.message.orEmpty()}"
        }
    }

    /** Gap fill: the words heard in speech that got none become suggestions (Watch tab). */
    private fun offerGaps(o: Options, gaps: List<Gap> = gapsFound) {
        val found = Gaps.suggestions(Sessions.state.value.cues, gaps, o.maxChars, o.lines, DOUBT_PERCENT)
        gapAdded = found.size
        Sessions.addSuggestions(found)
        gapNote = if (found.isEmpty()) "سد الثغرات: ما لقى كلام ناقص." else "سد الثغرات: ${found.size} اقتراح بانتظار مراجعتك في «مشاهدة»."
    }

    /** Gap fill after the second reader read the same stretches: words it heard too are written
     * (one undo step), stretches where it heard nobody are dropped, the rest stay suggestions. */
    private fun settleGaps(o: Options, offered: List<Gap>, read: List<Pair<Long, Long>>): String {
        val verdicts = offered.associateWith { g ->
            if (read.none { it.first <= g.start && it.second >= g.end }) Agreement.Verdict.Unsure
            else Agreement.of(g.words, refined.filter { it.endMs > g.start - 300 && it.startMs < g.end + 300 }.sortedBy { it.startMs }.flatMap { Speakers.words(it.text) })
        }
        Sessions.rejectSuggestions(Sessions.state.value.suggestions.filter { it.cueId.startsWith("gap:") }.map { it.cueId }.toSet())
        val sure = verdicts.filterValues { it == Agreement.Verdict.Confirmed }.keys.toList()
        val unheard = verdicts.count { it.value == Agreement.Verdict.Unheard }
        if (sure.isNotEmpty()) {
            val found = Gaps.suggestions(Sessions.state.value.cues, sure, o.maxChars, o.lines, DOUBT_PERCENT)
            Sessions.addSuggestions(found)
            Sessions.acceptSuggestions(found.map { it.cueId }.toSet())
            // The second reader's own version of a line that just got its words is settled too.
            Sessions.rejectSuggestions(Sessions.state.value.suggestions.filter { s -> s.isRange && s.cueId.startsWith("range:") && found.any { it.start < s.end && it.end > s.start } }.map { it.cueId }.toSet())
        }
        offerGaps(o, verdicts.filterValues { it == Agreement.Verdict.Unsure }.keys.toList())
        return (if (sure.isNotEmpty()) " كلام سمعه النموذجان وانكتب: ${sure.size}." else "") + (if (unheard > 0) " استُبعد لأن النموذج الثاني ما سمع أحدًا: $unheard." else "")
    }

    /** The half-mixed clean-up has its own name: an older full clean-up is not reused. */
    private fun cleanedFile(pcm: File) = File(pcm.parentFile, pcm.name.removeSuffix(".pcm") + ".dpdf2h.pcm")

    /** AI clean-up of the picked stretch only (with a second of context each side); the engine
     * then runs on that clip and its times are shifted back by [offsetMs]. */
    private fun regionClip(pcm: File, r: LongArray, threads: Int): File {
        val totalMs = pcm.length() / 4 / 16
        val from = (r.first() - 1000).coerceAtLeast(0L)
        val to = (r.last() + 1000).coerceAtMost(totalMs)
        val clip = File(cacheDir, "region.pcm"); val clean = File(cacheDir, "region.clean.pcm")
        try {
            java.io.RandomAccessFile(pcm, "r").use { input ->
                input.seek(from * 16 * 4)
                val bytes = ByteArray(((to - from) * 16 * 4).toInt())
                input.readFully(bytes)
                clip.writeBytes(bytes)
            }
            SpeechAi.denoise(this, clip, clean, SpeechAi.DENOISE_16K, 16000, threads, 24f, cancelled::get, AI_MIX) { p -> report(10, "تنقية الجزء بالذكاء الاصطناعي · $p%") }
        } finally { clip.delete() }
        offsetMs = from
        return clean
    }

    /** Diagnosis of one stretch where speech was missed: numbers only (no words), so the
     * report can be shared. Speech detection and level come from the engine; each reading is
     * the stretch transcribed on its own: the main model as the run hears it, with the whisper
     * boost, and the smart-transcription model. */
    private suspend fun runDiagnosis(session: StudioState, pcm: File, r: LongArray) {
        val from = minOf(r[0],r.last()).coerceIn(0L,pcm.length()/64)
        val to = minOf(maxOf(r[0],r.last()),pcm.length()/64)
        require(to-from in 101L..120_000L) { "حدّد جزءاً داخل الصوت بين 0.1 و120 ثانية للتشخيص" }
        val o = session.options
        val main = session.selectedModel
        val other = Models.smartModel(o, main)
        val folder=DiagnosticAudio.folder(this)
        folder.listFiles()?.forEach { it.delete() }
        val measures=mutableListOf<String>()
        val uri=Uri.parse(session.uri)
        val voice=if(o.dialogue || AudioTracks.surround(this,uri)) dialogueAudio(uri,pcm) ?: pcm else pcm
        val prepared=if(o.noise==2) regionClip(voice,longArrayOf(from,to),Cpu.now(o.threads)) else voice
        val shift=offsetMs
        report(10, "تشخيص · كشف الكلام ومستوى الصوت")
        val detector = runCatching { provisionDetector() }.getOrDefault("")
        var stats: FloatArray? = null
        withEngine { stats = NativeEngine.speechStats(pcm.absolutePath, detector, from, to) }
        val readings = buildList {
            add(Triple("الإعداد الحالي", main, o.engineFlags()))
            add(Triple(Models.label(main) + " + تقوية الهمس", main, o.audioFlags() or 2))
            // Plain, like the main model's first reading: the boost can hurt loud speech, so
            // a boosted reading here would not say whether the other model hears more.
            if (other != null) add(Triple(Models.label(other), other, 0))
            add(Triple("الصوت الخام",main,0))
        }
        val heard = IntArray(readings.size); val sure = IntArray(readings.size) { -1 }
        for ((i, reading) in readings.withIndex()) {
            checkCancellation()
            val (label, file, flags) = reading
            report(25 + i * 70 / readings.size, "تشخيص · $label")
            var words = 0; var total = 0; var count = 0
            val base=File(folder,"${i}_${label.replace('/','_')}")
            val started=SystemClock.elapsedRealtime()
            val input=if(flags==0) pcm else prepared
            val offset=if(flags==0) 0 else shift
            withEngine {
                runRecognizer(File(Models.directory,file).absolutePath,input.absolutePath,detector,o.gpu,false,o.sensitivity,flags,o.quality,
                    if(Models.isEnglishOnly(file)) "en" else o.language,o.threads,o.maxChars,o.lines,o.snap,false,0L,false,o.prompt,
                    o.languages.joinToString(","),longArrayOf(from-offset,to-offset),
                    trace=base,callback=object : NativeEngine.Callback {
                        override fun onSegment(start: Long, end: Long, utf8: ByteArray, confidence: ByteArray, wordTimes: IntArray, language: String) {
                            words += Speakers.words(utf8.toString(Charsets.UTF_8)).size
                            confidence.forEach { total += it; count++ }
                        }
                        override fun onGap(start: Long, end: Long, utf8: ByteArray, confidence: ByteArray, wordTimes: IntArray, language: String) {}
                        override fun onProgress(percent: Int, message: String) {}
                        override fun onNotice(kind: Int) {}
                    })
            }
            val details=File(base.path+".txt").takeIf { it.isFile }?.bufferedReader()?.use { it.readText().take(6000) }.orEmpty()
            measures += "$label · ${SystemClock.elapsedRealtime()-started} ms\n$details"
            heard[i] = words; if (count > 0) sure[i] = total / count
        }
        val written = Sessions.state.value.cues.filter { it.endMs > from && it.startMs < to }.sumOf { Speakers.words(it.text).size }
        diagnosisReport = Diagnosis.report(from, to, stats, written, readings.map { it.first }, heard.toList(), sure.toList())
        MemoryWatch.sample()
        val reported= session.missed.filter { it.endMs>from && it.startMs<to }
        diagnosisReport += "\n" + listOfNotNull("فجوات مسجّلة في هذا الجزء · ${reported.size}",
            "زمن فك الترميز ${(decodeSeconds*1000).toLong()} ms",
            "Silero خام · متوسط ${stats?.getOrNull(7)?.takeIf { it>=0 }} · قمة ${stats?.getOrNull(8)?.takeIf { it>=0 }}",
            "نشاط طيفي مستقل ${((stats?.getOrNull(9) ?: 0f)*100).toInt()}%",
            MemoryWatch.reportLine(this),"حالة الحرارة (Android) ${getSystemService(PowerManager::class.java).currentThermalStatus}",
            "قراءات التحديد · النص الخام قبل تنسيق الترجمة").plus(measures).joinToString("\n")
        DiagnosisResult.text.value = diagnosisReport
    }

    /** Every installed model on the same 30 s: getting ready, transcribing, and what it wrote. */
    private suspend fun runBench(session: StudioState, pcm: File) {
        val totalMs = pcm.length() / 4 / 16
        val from = if(benchmarkSuite) 0L else Bench.clipStart(session.cues, totalMs)
        val audioMs = if(benchmarkSuite) totalMs else minOf(Bench.CLIP_MS,totalMs-from)
        val clip = File(cacheDir, "bench.pcm")
        java.io.RandomAccessFile(pcm, "r").use { input ->
            input.seek(from * 16 * 4)
            val bytes = ByteArray((audioMs * 16 * 4).toInt())
            input.readFully(bytes)
            clip.writeBytes(bytes)
        }
        val models = Models.files.value.sortedBy { ModernCatalog.get(it)?.size ?: File(Models.directory,it).length() }
        val parts=if(benchmarkSuite) assets.open("benchmark/reference.json").bufferedReader().use { reader ->
            val refs=org.json.JSONArray(reader.readText())
            (0 until refs.length()).map { k -> refs.getJSONObject(k).let { RecognitionScore.Part(it.getString("label"),it.getLong("start"),it.getLong("end"),it.getString("text")) } }
        } else emptyList()
        Bench.start(this,if(benchmarkSuite) "العينة المرجعية 1" else "${session.name} · ${Srt.time(from)}")
        val o = session.options
        val detector = if (o.vad) runCatching { provisionDetector() }.getOrDefault("") else ""
        try {
            for ((i, name) in models.withIndex()) {
                checkCancellation()
                lo = i * 100 / models.size; hi = (i + 1) * 100 / models.size
                etaOrigin = -1L
                val label = "اختبار السرعة ${i + 1}/${models.size} · ${Models.label(name)}"
                val started = SystemClock.elapsedRealtime()
                var running = -1L
                val timed=ArrayList<RecognitionScore.Word>()
                val primary=ArrayList<Cue>()
                val extra=ArrayList<Gap>()
                var recovery=-1L
                var peak=MemoryWatch.usedBytes()
                var failure = ""
                try {
                    withEngine {
                        runRecognizer(File(Models.directory, name).absolutePath, clip.absolutePath, detector, o.gpu, o.vad, o.sensitivity, o.engineFlags(gaps=Models.isParakeet(name)), o.quality,
                            if (Models.isEnglishOnly(name)) "en" else o.language, o.threads, o.maxChars, o.lines, o.snap, o.quality>0 && o.vad && o.secondPass, 0L, false, o.prompt,
                            if (Models.isEnglishOnly(name)) "" else o.languages.joinToString(","), null,
                            callback=object : NativeEngine.Callback {
                                override fun onSegment(start: Long, end: Long, utf8: ByteArray, confidence: ByteArray, wordTimes: IntArray, language: String) {
                                    val line=utf8.toString(Charsets.UTF_8).trim()
                                    val tokens=Speakers.words(line)
                                    primary+=Cue(startMs=start,endMs=end,text=line,words=if(wordTimes.size==tokens.size*2) wordTimes.map { (it-start).toInt().coerceAtLeast(0) } else emptyList())
                                    if(wordTimes.size==tokens.size*2) tokens.forEachIndexed { k,w -> timed+=RecognitionScore.Word(wordTimes[k*2].toLong(),wordTimes[k*2+1].toLong(),w) }
                                }
                                override fun onRewrite(from: Long, changed: Int) { primary.clear(); timed.clear() }
                                override fun onGap(start: Long,end: Long,utf8: ByteArray,confidence: ByteArray,wordTimes: IntArray,language:String) {
                                    extra+=Gap(start,end,Speakers.words(utf8.toString(Charsets.UTF_8)),wordTimes.map { it.toLong() },confidence.map { it.toInt() })
                                }
                                override fun onProgress(percent: Int, message: String) {
                                    peak=maxOf(peak,MemoryWatch.usedBytes())
                                    if(recovery<0 && message.startsWith("سد الثغرات")) recovery=SystemClock.elapsedRealtime()
                                    if (running < 0 && message.startsWith("التفريغ")) running = SystemClock.elapsedRealtime()
                                    report(percent, "$label · $message")
                                }
                                override fun onNotice(kind: Int) {}
                            })
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    failure = e.message.orEmpty().ifBlank { "تعذّر" }
                }
                checkCancellation()
                val ended = SystemClock.elapsedRealtime()
                if (running < 0) running = ended
                val chronological=primary.sortedBy { it.startMs }.joinToString(" ") { it.text }
                val details=buildList {
                    add("RTF شامل التجهيز "+String.format(java.util.Locale.US,"%.3f",(ended-started).toDouble()/audioMs.coerceAtLeast(1)))
                    add("التجهيز ${running-started} ms · القراءة ${ended-running} ms · منها الاستعادة ${if(recovery>=0) ended-recovery else 0} ms")
                    npuNote?.let { add(it);npuNote=null }
                    add("ذاكرة مرصودة ${peak/1048576} MiB · حالة الحرارة ${getSystemService(PowerManager::class.java).currentThermalStatus}")
                    if(parts.isNotEmpty()) {
                        val ref=parts.joinToString(" "){it.reference}
                        add("النص الأساسي · "+RecognitionScore.report(ref,chronological))
                        val accepted=primary.toMutableList()
                        for(g in Gaps.suggestions(primary,extra,o.maxChars,o.lines)) {
                            accepted.removeAll(Refine.inside(accepted,g.start,g.end).toSet()); accepted.addAll(g.cues)
                        }
                        add("مع كل اقتراحات الاستعادة · "+RecognitionScore.report(ref,accepted.sortedBy { it.startMs }.joinToString(" ") { it.text }))
                        if(timed.isNotEmpty()) add(RecognitionScore.suite(parts,timed))
                        else add("هذا المحرك يعطي توقيت المقطع. القياس لكل كلمة غير متاح لهذا التشغيل.")
                    }
                }.joinToString("\n")
                Bench.add(this,BenchResult(name,running-started,ended-running,audioMs,chronological,failure,details))
            }
        } finally { clip.delete() }
    }

    /** The NPU for Parakeet Ultra when it is installed, wanted and worth loading; never a reason to fail. */
    private fun openNpu(model: String,ms: Long,callback: NativeEngine.Callback): NpuEncoder? {
        if(!Sessions.state.value.options.npu || !NpuEncoder.supported || !NpuEncoder.fits(model) || ModernCatalog.NPU !in Models.tools.value || (ms<NpuEncoder.WORTH_MS && !bench)) return null
        callback.onProgress(5,"تحميل النموذج · NPU")
        return try { NpuEncoder.open(this,File(File(Models.directory,ModernCatalog.NPU),NpuEncoder.FILE)) }
        catch(e: Exception) { npuNote="NPU ما اشتغلت، والتفريغ تم على المعالج (${e.message.orEmpty().take(120)}).";null }
        catch(e: LinkageError) { npuNote="NPU ما اشتغلت، والتفريغ تم على المعالج.";null }
    }

    private fun runRecognizer(model: String,pcm: String,detector: String,gpu: Boolean,vad: Boolean,sensitivity: Int,
                              flags: Int,quality: Int,language: String,threads: Int,maxChars: Int,lines: Int,snap: Boolean,
                              second: Boolean,resume: Long,translate: Boolean,prompt: String,languages: String,ranges: LongArray?,
                              wallMs: Long=0,trace: File?=null,callback: NativeEngine.Callback) {
        val file=File(model)
        if(ModernCatalog.get(file.name)!=null) {
            // A fixed language, or the one most lines are in: the second reader is told it.
            val spoken=language.takeIf { it !in setOf("multi","auto","") } ?: languages.split(',').singleOrNull()?.takeIf { it.isNotBlank() } ?: mainLanguage()
            ModernAsr.transcribe(file,File(pcm),if(vad) detector else "",sensitivity,flags,threads,maxChars,lines,spoken,
                resume,ranges,wallMs,trace,cancelled::get,callback)
        } else {
            if(trace!=null) NativeEngine.captureNext(trace.path)
            if(wallMs>0) NativeEngine.limitNext(wallMs)
            val npu=openNpu(file.name,ranges?.let { r -> (1 until r.size step 2).sumOf { r[it]-r[it-1] } } ?: (File(pcm).length()/64-resume),callback)
            try {
                NativeEngine.encoder(npu)
                NativeEngine.transcribe(model,pcm,detector,gpu,vad,sensitivity,flags,quality,language,threads,maxChars,lines,snap,
                    second,resume,translate,prompt,languages,ranges,callback)
            } finally { NativeEngine.encoder(null); npu?.let { it.report()?.let { note -> npuNote=note }; it.close() } }
        }
    }

    /** How long the main pass took, for the second reader's share. */
    private var mainMs=0L
    /** The language most of the transcript is in ("" when it is mixed or unknown). */
    private fun mainLanguage(): String {
        val time=HashMap<String,Long>()
        for(c in Sessions.state.value.cues) if(c.lang.isNotBlank()) time.merge(c.lang,c.endMs-c.startMs,Long::plus)
        val top=time.maxByOrNull { it.value } ?: return ""
        return if(top.key!="mul" && top.value*10>=time.values.sum()*8) top.key else ""
    }
    private fun infer(session: StudioState, model: File, pcm: File, wallMs: Long=0) {
        val settings = session.options.let { if (ranges == null && !gapFillRuns(it)) it.copy(gapFill = false) else it }
        val detector = if (settings.vad) {
            runCatching { provisionDetector() }.getOrDefault("")
        } else ""
        val batch = mutableListOf<Cue>()
        fun flush() {
            if (batch.isEmpty() || destroyed) return
            Sessions.addBatch(batch)
            batch.clear()
        }
        // Full track: the cues of the compared readings wait here until all of them are in.
        var rewriteFrom = -1L; var rewriteWords = 0
        val rewritten = mutableListOf<Cue>()
        try {
            runRecognizer(
                model.absolutePath, pcm.absolutePath, detector, settings.gpu, settings.vad,
                settings.sensitivity, settings.engineFlags(forced = region, gaps = ranges == null && Models.isParakeet(session.selectedModel), holes = ranges == null), settings.quality,
                if (Models.isEnglishOnly(session.selectedModel)) "en" else if(settings.language in setOf("multi","auto")) "multi" else settings.language,
                settings.threads, settings.maxChars, settings.lines, settings.snap, settings.quality>0 && settings.vad && settings.secondPass, resumeMs,
                settings.translate && !Models.isEnglishOnly(session.selectedModel), settings.prompt,
                if (Models.isEnglishOnly(session.selectedModel)) "" else settings.languages.joinToString(","),
                ranges?.let { r -> LongArray(r.size) { r[it] - offsetMs } },
                wallMs=wallMs,callback=object : NativeEngine.Callback {
                    override fun onSegment(clipStart: Long, clipEnd: Long, utf8: ByteArray, confidence: ByteArray, wordTimes: IntArray, language: String) {
                        val start = clipStart + offsetMs; val end = clipEnd + offsetMs
                        val raw = utf8.toString(Charsets.UTF_8).trim()
                        // Netflix line-break rules (optional): only where a two-line cue breaks moves.
                        val text = Cleanup.apply(raw, settings).let { if (settings.netflixLines && settings.lines >= 2) LineBreaks.rebreak(it, settings.maxChars, language) else it }
                        if (text.isBlank()) return
                        // Each remaining word's source word (removed filler sounds take only their own
                        // timing and marks with them); null when a rule changed the word count.
                        val map = Cleanup.wordMap(raw, text, settings)
                        val rawCount = Speakers.words(raw).size
                        // Words the model was unsure about, for review in the editor.
                        val doubt = if (map != null && confidence.size == rawCount) map.indices.filter { confidence[map[it]] < DOUBT_PERCENT } else emptyList()
                        // Word timing, relative to the cue.
                        val span = (end - start).toInt()
                        val timing = if (map != null && wordTimes.size == rawCount * 2) map.flatMap { listOf(wordTimes[2 * it], wordTimes[2 * it + 1]) }.map { (it - clipStart).toInt().coerceIn(0, span) } else emptyList()
                        val localLang = if (Models.isParakeet(session.selectedModel)) AdaptiveLanguage.detect(raw) else language
                        val cue = Cue(startMs = start, endMs = end, text = text, doubt = doubt, lang = localLang, words = timing)
                        if (quickReader != null && ranges == null && map != null && confidence.size == rawCount) sureness[cue.id] = map.map { confidence[it].toInt() }
                        if (ranges != null) refined += cue else if (rewriteFrom >= 0) rewritten += cue else batch += cue
                    }
                    override fun onGap(clipStart: Long, clipEnd: Long, utf8: ByteArray, confidence: ByteArray, wordTimes: IntArray, language: String) {
                        val raw = utf8.toString(Charsets.UTF_8).trim()
                        val cleaned = Cleanup.apply(raw, settings)
                        val words = Speakers.words(cleaned)
                        if (words.isEmpty()) return
                        // Timing and confidence follow the words that remain after clean-up.
                        val map = Cleanup.wordMap(raw, cleaned, settings)
                        val rawCount = Speakers.words(raw).size
                        gapsFound += Gap(clipStart + offsetMs, clipEnd + offsetMs, words,
                            if (map != null && wordTimes.size == rawCount * 2) map.flatMap { listOf(wordTimes[2 * it] + offsetMs, wordTimes[2 * it + 1] + offsetMs) } else emptyList(),
                            if (map != null && confidence.size == rawCount) map.map { confidence[it].toInt() } else emptyList())
                    }
                    override fun onRewrite(from: Long, changed: Int) {
                        flush()
                        rewriteFrom = from + offsetMs; rewriteWords = changed; rewritten.clear()
                    }
                    override fun onHole(start: Long, end: Long, sure: Int) {
                        if (ranges == null) holesFound += Missed(start + offsetMs, end + offsetMs, sure.coerceIn(0, 100))
                    }
                    override fun onProgress(percent: Int, message: String) {
                        flush()
                        if (ranges != null) emitRefined(false)
                        if (!smartPhase) lastNativeStatus = message
                        report(10 + percent * 9 / 10, if (smartPhase) "تفريغ ذكي · ${Models.label(session.selectedModel)} · $message" else message)
                    }
                    override fun onNotice(kind: Int) {
                        // Remember it: Vulkan will not be tried again on this device.
                        if (kind == 1) Sessions.update { it.copy(options = it.options.copy(gpu = false)) }
                    }
                }
            )
            if (ranges == null && settings.readsTrack(session.selectedModel) && !cancelled.get() && !destroyed) {
                flush()
                trackNote = if (rewriteFrom >= 0 && Sessions.rewrite(rewriteFrom, rewritten)) "قراءة المسار كاملًا: قورنت القراءات وتعدّل $rewriteWords كلمة. زر ↶ يرجّع القراءة الأولى."
                    else "قراءة المسار كاملًا: قورنت القراءات وما احتاج النص تعديلًا."
            }
        } finally {
            flush()
        }
    }

    private fun provisionDetector(): String {
        val destination = File(filesDir, "silero-v6.2.0.bin")
        File(filesDir, "silero-v5.1.2.bin").delete()
        if (destination.length() != 885098L) {
            val temporary = File(filesDir, "silero-v6.2.0.tmp")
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
    private var etaPhase = 0
    private var etaPercent = 0

    private fun report(percent: Int, rawMessage: String) {
        if (cancelled.get()) return
        // Time left, from the transcription rate so far (decode/detection excluded).
        var message = rawMessage
        // Time left per phase (main pass, then the second pass at its own pace).
        val phase = when { rawMessage.startsWith("التفريغ") -> 1; rawMessage.startsWith("مرور ثانٍ") -> 2; rawMessage.startsWith("تفريغ ذكي") -> 3; rawMessage.startsWith("أصوات متداخلة") -> 4; rawMessage.startsWith("مراجعة سريعة") -> 5; else -> 0 }
        if (phase != 0 && phase != etaPhase) { etaPhase = phase; etaOrigin = -1L }
        if (phase != 0) {
            val now = SystemClock.elapsedRealtime()
            if (etaOrigin < 0) { etaOrigin = now; etaPercent = percent }
            else if (percent > etaPercent + 1 && now - etaOrigin > 15000) {
                val end = if (phase == 2) 96 else 100 // the second pass ends near 96%
                val left = (now - etaOrigin) * (end - percent).coerceAtLeast(0) / (percent - etaPercent) / 1000
                message = "$rawMessage · متبقٍ ${Models.duration(left)}"
            }
        }
        // Several phases share the bar (main pass, then smart transcription; one model after another).
        val shown = lo + percent.coerceIn(0, 100) * (hi - lo) / 100
        Sessions.update {
            val progress = maxOf(it.progress, shown)
            val status = if (missedBatch) "$MISSED_BATCH_LABEL · $message" else message
            if (it.progress == progress && it.status == status) it else it.copy(progress = progress, status = status)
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

    /** The whole queue is done: how many files worked and how many did not. */
    private fun notifyQueueDone() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val done = Sessions.state.value.queueDone
        val ok = done.count { it.ok }; val failed = done.size - ok
        val open = PendingIntent.getActivity(this, 6, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        notificationManager.notify(NOTIFICATION_ID + 20, NotificationCompat.Builder(this, DONE_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("خلصت قائمة الانتظار")
            .setContentText("$ok جاهز" + if (failed > 0) " · $failed ما زبط" else "")
            .setContentIntent(open).setAutoCancel(true).build())
    }

    /** Quick review: the words heard inside the line (and any seconds the user added) become the
     * answer in the review card; the second of context on each side only helps the model. */
    private fun finishFocus(id: String) {
        val state = Sessions.state.value
        val sorted = state.cues.sortedBy { it.startMs }
        val cue = sorted.firstOrNull { it.id == id }
        fun answer(a: QuickAsk.Ask) { QuickAsk.state.value = a }
        if (cue == null) { answer(QuickAsk.Ask(id, refineModel, running = false, note = "السطر تغيّر أو انحذف")); return }
        val k = keep ?: longArrayOf(cue.startMs, cue.endMs)
        // The line found in the new reading by its words and their times together.
        val i = sorted.indexOf(cue)
        val heard = Refine.match(cue, refined, k[0], k[1], sorted.getOrNull(i - 1)?.let { Speakers.words(it.text) }.orEmpty(), sorted.getOrNull(i + 1)?.let { Speakers.words(it.text) }.orEmpty())
        if (heard == null) { answer(QuickAsk.Ask(id, refineModel, running = false, note = "$refineModel ما سمع كلام واضح هنا")); return }
        if (Refine.segments(Speakers.words(cue.text), Speakers.words(heard.text)).all { it.same }) {
            answer(QuickAsk.Ask(id, refineModel, running = false, note = "$refineModel قال نفس الكلام")); return
        }
        // Only a side the user widened may move, and never into the neighbouring line.
        val previousEnd = sorted.getOrNull(i - 1)?.endMs ?: 0L
        val nextStart = sorted.getOrNull(i + 1)?.startMs ?: Long.MAX_VALUE
        val start = if (k[0] < cue.startMs) maxOf(minOf(previousEnd, cue.startMs), minOf(cue.startMs, heard.times.first())) else cue.startMs
        val end = if (k[1] > cue.endMs) minOf(maxOf(nextStart, cue.endMs), maxOf(cue.endMs, heard.times.last())) else cue.endMs
        val o = state.options
        answer(QuickAsk.Ask(id, refineModel, running = false, before = cue.text, after = Proofread.layout(cue.text, heard.text, o.lines, o.maxChars),
            start = start, end = maxOf(end, start + 1), times = heard.times))
    }

    private fun notifyMemoryStop() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val open = PendingIntent.getActivity(this, 8, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        notificationManager.notify(NOTIFICATION_ID + 22, NotificationCompat.Builder(this, DONE_CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("وقف التفريغ · الذاكرة")
            .setContentText("تعدّى حد أندرويد للذاكرة · افتح التطبيق واضغط «متابعة»")
            .setStyle(NotificationCompat.BigTextStyle().bigText(MemoryWatch.CLOSED_MESSAGE))
            .setContentIntent(open).setAutoCancel(true).build())
    }

    private fun notifyDone(error: Throwable?) {
        if (Navigation.onScreen) return
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        val s = Sessions.state.value
        val noSpeech = error != null && error.message.orEmpty().startsWith("No speech found")
        val open = PendingIntent.getActivity(this, 7, Intent(this, MainActivity::class.java).putExtra(Navigation.OPEN_WATCH, error == null)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val doubtful = s.cues.count { it.doubt.isNotEmpty() }
        notificationManager.notify(NOTIFICATION_ID + 21, NotificationCompat.Builder(this, DONE_CHANNEL)
            .setSmallIcon(if (error == null) android.R.drawable.stat_sys_download_done else android.R.drawable.stat_notify_error)
            .setContentTitle(when { error == null -> "خلص التفريغ · راجع"; noSpeech -> "ما لقيت كلام في الملف"; else -> "ما زبط التفريغ" })
            .setContentText(s.name + if (error == null) " · ${s.cues.size} سطر" + (if (doubtful > 0) " · $doubtful للمراجعة" else "") else "")
            .setContentIntent(open).setAutoCancel(true).build())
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
