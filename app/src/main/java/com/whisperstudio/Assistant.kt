package com.whisperstudio

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONObject
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** llama.cpp bindings (libstudiollm.so). One model at a time; calls are blocking. */
object Llm {
 init { System.loadLibrary("studiollm") }
 fun interface Progress { /** phase 0 reading the request, 1 writing; false stops. */ fun onProgress(phase: Int, done: Int, total: Int): Boolean }
 external fun load(path: String, threads: Int, contextSize: Int): Long
 external fun free(handle: Long)
 external fun cancel()
 external fun reset()
 external fun count(handle: Long, utf8: ByteArray): Int
 external fun chat(handle: Long, system: ByteArray, user: ByteArray, maxTokens: Int, callback: Progress): ByteArray?
}

data class AssistantState(val running: Boolean = false, val progress: Int = 0, val message: String = "",
                          /** Last translator brief and where it was saved. */
                          val notes: String? = null, val notesName: String = "", val notesUri: Uri? = null)

/** Context assistant: an on-device language model reads the transcript as a whole to
 * fix recognition mistakes in context and to brief a translator. Nothing leaves the phone. */
object Assistant {
 const val MODEL = "qwen3-4b-instruct-2507-q4_k_m.gguf"
 private const val CONTEXT = 4096
 private val mutable = MutableStateFlow(AssistantState())
 val state = mutable.asStateFlow()
 internal fun update(f: (AssistantState) -> AssistantState) = mutable.update(f)
 /** The bundled-catalog model, or any imported GGUF model. */
 fun modelFile(): File? = File(Models.directory, MODEL).takeIf { it.isFile } ?: Models.directory.listFiles()?.firstOrNull { it.extension == "gguf" }
 fun installed(): Boolean = modelFile() != null

 private var prompts: JSONObject? = null
 private fun prompt(context: Context, key: String): String {
  val p = prompts ?: JSONObject(context.assets.open("assistant/prompts.json").bufferedReader().use { it.readText() }).also { prompts = it }
  return p.getString(key)
 }

 private fun ask(handle: Long, system: String, user: String, maxTokens: Int, report: (Int, Int, Int) -> Unit, cancelled: () -> Boolean): String {
  val out = Llm.chat(handle, system.toByteArray(), user.toByteArray(), maxTokens) { phase, done, total -> report(phase, done, total); !cancelled() }
  if (cancelled()) throw java.util.concurrent.CancellationException("Cancelled")
  return out?.toString(Charsets.UTF_8)?.trim() ?: ""
 }
 private fun tokens(handle: Long, text: String) = Llm.count(handle, text.toByteArray())

 // ---------------------------------------------------------------- proofreading

 private val numbered = Regex("""^\s*(\d+)\s*[|｜:]\s?(.*)$""")
 private val marks = Regex("[⟦⟧]")

 /** Words of [c] on one line, uncertain words inside ⟦ ⟧. */
 private fun marked(c: Cue): String {
  val doubt = c.doubt.toHashSet()
  return Speakers.words(c.text).mapIndexed { i, w -> if (i in doubt) "⟦$w⟧" else w }.joinToString(" ")
 }

 private fun wordDistance(a: List<String>, b: List<String>): Int {
  val d = IntArray(b.size + 1) { it }
  for (i in 1..a.size) {
   var previous = d[0]; d[0] = i
   for (j in 1..b.size) { val t = d[j]; d[j] = minOf(d[j] + 1, d[j - 1] + 1, previous + if (a[i - 1] == b[j - 1]) 0 else 1); previous = t }
  }
  return d[b.size]
 }

 /** A correction is kept only when it is plausibly the same sentence: at most about
  * half of the words changed and the length stays close. Anything else is treated as
  * a rewrite (or a model mistake) and ignored. */
 internal fun acceptable(before: String, after: String): Boolean {
  val a = Speakers.words(before); val b = Speakers.words(after)
  if (b.isEmpty() || a.isEmpty()) return false
  if (b.size > a.size * 3 / 2 + 2 || b.size < a.size / 2) return false
  return wordDistance(a, b) <= maxOf(2, (a.size + 1) / 2)
 }

 /** The corrected words laid out like the original cue (same line break when the word count is unchanged). */
 private fun layout(original: Cue, corrected: String, o: Options): String {
  val words = Speakers.words(corrected)
  val lines = original.text.trim().split('\n')
  if (lines.size == 2) {
   val first = Speakers.words(lines[0]).size
   if (words.size == Speakers.words(original.text).size && first in 1 until words.size)
    return words.subList(0, first).joinToString(" ") + "\n" + words.subList(first, words.size).joinToString(" ")
   if (o.lines >= 2 && o.maxChars > 0) return Srt.twoLines(words, o.maxChars)
  }
  return words.joinToString(" ")
 }

 /** Proofreads [cues] (all, or only those with uncertain words) and returns the cues
  * that changed, each keeping its timing and its text before the change. */
 fun proofread(context: Context, handle: Long, cues: List<Cue>, o: Options, doubtfulOnly: Boolean, cancelled: () -> Boolean, progress: (Int, String) -> Unit): List<Cue> {
  val targets = cues.indices.filter { !doubtfulOnly || cues[it].doubt.isNotEmpty() }
  if (targets.isEmpty()) return emptyList()
  val system = prompt(context, "fix_system")
  val names = o.prompt.trim().let { if (it.isEmpty()) "" else prompt(context, "fix_names").replace("{names}", it) }
  // Batches of nearby target lines, each with a few surrounding lines as context.
  val batches = ArrayList<List<Int>>()
  var current = ArrayList<Int>()
  for (i in targets) {
   if (current.isNotEmpty() && (current.size >= 18 || i - current.last() > 6)) { batches += current; current = ArrayList() }
   current += i
  }
  if (current.isNotEmpty()) batches += current
  val changed = ArrayList<Cue>()
  val started = SystemClock.elapsedRealtime()
  for ((b, batch) in batches.withIndex()) {
   if (cancelled()) break
   val wanted = batch.toHashSet()
   val around = ((batch.first() - 3).coerceAtLeast(0)..(batch.last() + 2).coerceAtMost(cues.lastIndex)).filter { it !in wanted }
   val contextLines = around.joinToString("\n") { "${it + 1}| ${cues[it].text.replace('\n', ' ')}" }
   val lines = batch.joinToString("\n") { "${it + 1}| ${marked(cues[it])}" }
   val user = prompt(context, "fix_user").replace("{names}", names)
    .replace("{context}", if (contextLines.isEmpty()) "" else prompt(context, "fix_context").replace("{context}", contextLines))
    .replace("{lines}", lines)
   val budget = (tokens(handle, lines) * 3 / 2 + 48).coerceAtMost(CONTEXT / 2)
   val reply = ask(handle, system, user, budget, { phase, done, total ->
    val share = if (phase == 0) 0.3 * done / total.coerceAtLeast(1) else 0.3 + 0.7 * done / total.coerceAtLeast(1)
    val percent = ((b + share) * 100 / batches.size).toInt().coerceIn(0, 99)
    val elapsed = (SystemClock.elapsedRealtime() - started) / 1000
    val left = if (percent >= 3) elapsed * (100 - percent) / percent else -1
    progress(percent, "تصحيح بالسياق · ${b + 1}/${batches.size}" + if (left >= 0) " · متبقٍ ${Models.duration(left)}" else "")
   }, cancelled)
   for (line in reply.lines()) {
    val m = numbered.matchEntire(line.trim()) ?: continue
    val index = m.groupValues[1].toInt() - 1
    if (index !in wanted) continue
    val fixed = marks.replace(m.groupValues[2], "").replace(Regex("\\s+"), " ").trim()
    val c = cues[index]
    val before = c.text.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
    if (fixed == before || !acceptable(before, fixed)) continue
    val text = layout(c, fixed, o)
    changed += c.revised(text, c.startMs, c.endMs, reviewed = false).copy(ai = true, before = c.before.ifEmpty { c.text })
    wanted -= index
   }
  }
  return changed
 }

 // ---------------------------------------------------------------- translator brief

 /** A brief for the translator: topic, speakers, names and terms, phrases to watch. */
 fun brief(context: Context, handle: Long, transcript: String, cancelled: () -> Boolean, progress: (Int, String) -> Unit): String {
  val system = prompt(context, "notes_system")
  val limit = CONTEXT - 1100
  // Pieces of whole paragraphs/lines that fit the context with room for the answer.
  val pieces = ArrayList<String>()
  val piece = StringBuilder()
  for (line in transcript.lines()) {
   val candidate = if (piece.isEmpty()) line else piece.toString() + "\n" + line
   if (piece.isNotEmpty() && tokens(handle, candidate) > limit) { pieces += piece.toString(); piece.setLength(0); piece.append(line) }
   else { piece.setLength(0); piece.append(candidate) }
  }
  if (piece.isNotBlank()) pieces += piece.toString()
  val steps = pieces.size + if (pieces.size > 1) 1 else 0
  val parts = pieces.mapIndexed { i, text ->
   ask(handle, system, prompt(context, "notes_user").replace("{text}", text), 900, { phase, done, total ->
    progress(((i + if (phase == 0) 0.3 * done / total.coerceAtLeast(1) else 0.3 + 0.7 * done / total.coerceAtLeast(1)) * 100 / steps).toInt().coerceIn(0, 99), "ملاحظات للمترجم · ${i + 1}/$steps")
   }, cancelled)
  }
  if (parts.size == 1) return parts[0]
  var joined = parts.joinToString("\n\n")
  while (parts.isNotEmpty() && tokens(handle, joined) > limit) joined = joined.substring(0, joined.length * 4 / 5)
  return ask(handle, prompt(context, "merge_system"), prompt(context, "merge_user").replace("{text}", joined), 1000, { _, _, _ ->
   progress(99, "ملاحظات للمترجم · الدمج")
  }, cancelled)
 }

 /** Saves the brief next to exported subtitles (Downloads/WhisperStudio). */
 fun save(context: Context, source: String, text: String): Pair<String, Uri> {
  val base = source.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N}._-]"), "_").take(80).ifBlank { "subtitles" }
  val name = "$base-notes-${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}.txt"
  val resolver = context.contentResolver
  val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
   put(MediaStore.Downloads.DISPLAY_NAME, name); put(MediaStore.Downloads.MIME_TYPE, "text/plain"); put(MediaStore.Downloads.RELATIVE_PATH, "Download/WhisperStudio"); put(MediaStore.Downloads.IS_PENDING, 1)
  }) ?: error("Cannot create the notes file")
  resolver.openOutputStream(uri)!!.use { it.write(text.toByteArray()) }
  resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
  return name to uri
 }

 fun start(context: Context, mode: String, doubtfulOnly: Boolean = true) = runCatching {
  ContextCompat.startForegroundService(context, Intent(context, AssistantService::class.java)
   .putExtra(AssistantService.EXTRA_MODE, mode).putExtra(AssistantService.EXTRA_DOUBTFUL, doubtfulOnly))
 }
 fun cancel(context: Context) { context.startService(Intent(context, AssistantService::class.java).setAction(AssistantService.ACTION_CANCEL)) }
}

/** Runs the assistant in the foreground so it keeps going with the screen off. */
class AssistantService : Service() {
 companion object {
  const val ACTION_CANCEL = "com.whisperstudio.CANCEL_ASSISTANT"
  const val EXTRA_MODE = "mode"; const val EXTRA_DOUBTFUL = "doubtful"
  const val MODE_FIX = "fix"; const val MODE_NOTES = "notes"
  private const val CHANNEL = "assistant"
  private const val NOTIFICATION_ID = 5
 }
 private var worker: Thread? = null
 private var wakeLock: PowerManager.WakeLock? = null
 @Volatile private var cancelled = false
 private var lastNotice = 0L

 override fun onBind(intent: Intent?) = null

 override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
  if (intent?.action == ACTION_CANCEL) { cancelled = true; runCatching { Llm.cancel() }; if (worker == null) stopSelf(); return START_NOT_STICKY }
  if (worker != null || intent == null) return START_NOT_STICKY
  val session = Sessions.state.value
  val model = Assistant.modelFile()
  if (model == null || session.cues.isEmpty() || session.running) {
   Assistant.update { it.copy(running = false, message = if (model == null) "نزّل نموذج المساعد من تبويب النماذج" else "لا توجد ترجمة جاهزة") }
   stopSelf(); return START_NOT_STICKY
  }
  getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "المساعد الذكي", NotificationManager.IMPORTANCE_LOW))
  try {
   startForeground(NOTIFICATION_ID, notification("تحميل النموذج", 0),
    if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
   wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WhisperStudio:assistant").apply { acquire(4 * 60 * 60 * 1000L) }
  } catch (e: RuntimeException) {
   Assistant.update { it.copy(running = false, message = "تعذّر البدء: ${e.message.orEmpty()}") }; stopSelf(); return START_NOT_STICKY
  }
  val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_FIX
  val doubtful = intent.getBooleanExtra(EXTRA_DOUBTFUL, true)
  cancelled = false
  Assistant.update { it.copy(running = true, progress = 0, message = "تحميل النموذج اللغوي…") }
  val started = SystemClock.elapsedRealtime()
  worker = Thread {
   var handle = 0L
   var outcome: String
   try {
    runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_FOREGROUND) }
    Llm.reset()
    handle = Llm.load(model.absolutePath, Cpu.threads(session.options.threads), 4096)
    if (handle == 0L) error("تعذّر تحميل النموذج")
    val onProgress = { p: Int, text: String -> report(p, text) }
    outcome = if (mode == MODE_NOTES) {
     val transcript = if (session.cues.any { it.speaker >= 0 }) Speakers.transcript(session.cues, session.speakers) else Srt.renderText(session.cues)
     val notes = Assistant.brief(this, handle, transcript, { cancelled }, onProgress)
     val (name, uri) = Assistant.save(this, session.name, notes)
     Assistant.update { it.copy(notes = notes, notesName = name, notesUri = uri) }
     "حُفظت الملاحظات في التنزيلات/WhisperStudio: $name"
    } else {
     val changed = Assistant.proofread(this, handle, session.cues, session.options, doubtful, { cancelled }, onProgress)
     if (!cancelled) Sessions.applyCorrections(changed, session.cues.associateBy { it.id })
     if (cancelled) "أُلغي التصحيح" else if (changed.isEmpty()) "لم يجد المساعد ما يحتاج تصحيحاً" else "صُحّح ${changed.size} مقطع · فلتر «مصحّح» يعرضها · ↶ للتراجع"
    }
   } catch (e: java.util.concurrent.CancellationException) {
    outcome = "أُلغي"
   } catch (e: Throwable) {
    outcome = if (cancelled) "أُلغي" else "تعذّر: ${e.message.orEmpty()}"
   } finally {
    if (handle != 0L) runCatching { Llm.free(handle) }
   }
   val seconds = (SystemClock.elapsedRealtime() - started) / 1000
   Assistant.update { it.copy(running = false, progress = 100, message = "$outcome · ${Models.duration(seconds)}") }
   android.os.Handler(mainLooper).post { worker = null; finish() }
  }.apply { start() }
  return START_NOT_STICKY
 }

 private fun report(percent: Int, text: String) {
  Assistant.update { it.copy(progress = percent, message = text) }
  val now = SystemClock.elapsedRealtime()
  if (now - lastNotice > 1000 && (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)) {
   lastNotice = now
   getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text, percent))
  }
 }

 private fun notification(text: String, progress: Int): Notification {
  val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
  val cancel = PendingIntent.getService(this, 6, Intent(this, AssistantService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE)
  return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(android.R.drawable.ic_menu_edit).setContentTitle("WhisperStudio · المساعد الذكي")
   .setContentText(text).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setProgress(100, progress, progress <= 0)
   .addAction(0, "إلغاء", cancel).build()
 }

 private fun finish() {
  wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
  stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
 }

 override fun onTimeout(startId: Int, fgsType: Int) { cancelled = true; runCatching { Llm.cancel() } }

 override fun onDestroy() {
  if (worker != null) { cancelled = true; runCatching { Llm.cancel() } }
  wakeLock?.let { if (it.isHeld) it.release() }
  super.onDestroy()
 }
}
