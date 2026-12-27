package com.whisperstudio

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** When the app crashes (or Android closes it for not responding), what happened is kept and
 * shown at the next start, so the user can copy it and send it: the phone gives no other way to
 * see it without a computer. */
object CrashLog {
 private const val MARK = "whisper_chip_phase"
 private var interrupted: String? = null
 @Volatile private var marker: File? = null
 fun beginChip(c: Context, full: Boolean) {
  marker=File(c.filesDir,MARK)
  chipPhase(if(full) "Large V3 load" else "Turbo load")
 }
 fun chipPhase(phase:String) { runCatching { marker?.writeText(phase) } }
 fun finishChip() { runCatching { marker?.delete() }; marker=null }
 private const val FILE = "last_crash.txt"

 private fun header(context: Context, kind: String, time: Long) = buildString {
  val version = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() ?: "?"
  append("WhisperStudio ").append(version).append(" · ").append(kind).append('\n')
  append("Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(") · ").append(Build.MODEL).append('\n')
  append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(time))).append('\n')
 }

 /** Keeps the stack trace of any uncaught exception, then lets Android close the app as usual. */
 fun install(context: Context) {
  val app = context.applicationContext
  val last=File(app.filesDir,MARK)
  if(last.exists()) {
   interrupted=runCatching { last.readText().take(100) }.getOrDefault("unknown")
   WhisperChip.enable(app,false)
   last.delete()
  }
  val previous = Thread.getDefaultUncaughtExceptionHandler()
  Thread.setDefaultUncaughtExceptionHandler { thread, error ->
   runCatching {
    File(app.filesDir, FILE).writeText(header(app, "crash in ${thread.name}", System.currentTimeMillis()) + Log.getStackTraceString(error).take(60_000))
   }
   previous?.uncaughtException(thread, error)
  }
 }

 /** The report of the last crash (or of Android closing the app for not responding), once. */
 fun take(context: Context): String? = runCatching {
  val file = File(context.filesDir, FILE)
  val prefs = context.getSharedPreferences("service", Context.MODE_PRIVATE)
  val exit = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(context.packageName, 0, 12).firstOrNull { it.processName == context.packageName }
  // Only a recent one (not an old exit found the first time this runs).
  val fresh = exit != null && exit.timestamp > prefs.getLong("exit_seen", 0L) && exit.timestamp > System.currentTimeMillis() - 86_400_000L
  if (exit != null) prefs.edit().putLong("exit_seen", maxOf(exit.timestamp, prefs.getLong("exit_seen", 0L))).apply()
  if (file.exists()) return@runCatching file.readText().also { file.delete() }
  if (!fresh || exit == null) return@runCatching null
  when (exit.reason) {
   ApplicationExitInfo.REASON_ANR -> header(context, "not responding (ANR)", exit.timestamp) + (exit.description ?: "") + "\n" +
    (exit.traceInputStream?.use { it.readBytes().decodeToString().take(40_000) } ?: "")
   ApplicationExitInfo.REASON_CRASH_NATIVE -> header(context, "native crash", exit.timestamp) + (exit.description ?: "") +
    "\nstatus=" + exit.status + " pid=" + exit.pid + " pssKiB=" + exit.pss + " rssKiB=" + exit.rss +
    (interrupted?.let { "\nWhisper NPU last stage: $it (disabled on restart)" } ?: "")
   else -> null
  }
 }.getOrNull()
}
