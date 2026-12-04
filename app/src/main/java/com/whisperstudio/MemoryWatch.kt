package com.whisperstudio

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File
import java.util.Locale

/** Android 17 gives every app a memory limit from the phone's total RAM: lower while the app
 * is not on screen (a transcription running in the background), where it is first slowed down
 * (at about 90 %) and then closed. This measures what a run really used, tells the limit, and
 * notices when the system closed the app for it (so it is not restarted into the same wall). */
object MemoryWatch {
 private const val ANDROID_17 = 37

 /** Memory the limit counts: private (anonymous) memory plus what was swapped out, in bytes.
  * Model files and the decoded audio that are mapped from disk are not part of it. */
 fun usedBytes(): Long = runCatching {
  var anon = 0L; var swap = 0L
  File("/proc/self/status").forEachLine { line ->
   if (line.startsWith("RssAnon:")) anon = kb(line)
   else if (line.startsWith("VmSwap:")) swap = kb(line)
  }
  (anon + swap) * 1024
 }.getOrDefault(0L)

 private fun kb(line: String) = line.filter { it.isDigit() }.toLongOrNull() ?: 0L

 @Volatile private var peak = 0L
 fun reset() { peak = usedBytes() }
 fun sample() { val now = usedBytes(); if (now > peak) peak = now }
 val peakBytes get() = peak

 /** The background limit (bytes) Android 17 sets by default for this phone's RAM; null before
  * Android 17 or for a phone with less than 4 GB. (The maker can change it; whether it is on at
  * all is [limited].) */
 fun backgroundLimit(context: Context): Long? {
  if (Build.VERSION.SDK_INT < ANDROID_17) return null
  val total = ActivityManager.MemoryInfo().also { context.getSystemService(ActivityManager::class.java).getMemoryInfo(it) }.totalMem
  val mib = total / (1024 * 1024)
  // AOSP defaults (MiB of MemTotal → not-visible memory.max): 4, 6, 8, 12 and 16 GB phones.
  val limitMib = when {
   mib >= 14336 -> 5120
   mib >= 9216 -> 4096
   mib >= 6800 -> 3072
   mib >= 4800 -> 2048
   mib >= 3200 -> 1024
   else -> return null
  }
  return limitMib * 1024L * 1024L
 }

 /** Whether this app's memory group has a limit: true / false when the system lets the app
  * read it, null when it does not. */
 fun limited(): Boolean? = runCatching {
  val path = File("/proc/self/cgroup").readLines().firstOrNull { it.startsWith("0::") }?.substringAfter("0::") ?: return null
  var dir: File? = File("/sys/fs/cgroup$path")
  var readable = false
  while (dir != null && dir.path.startsWith("/sys/fs/cgroup/")) {
   val value = File(dir, "memory.max").takeIf { it.canRead() }?.readText()?.trim()
   if (value != null) { readable = true; if (value != "max") return true }
   dir = dir.parentFile
  }
  if (readable) false else null
 }.getOrNull()

 private fun gb(bytes: Long) = String.format(Locale.US, "%.1f", bytes / 1_073_741_824.0)

 /** One line for the transcription report. */
 fun reportLine(context: Context): String? {
  val used = peak.takeIf { it > 0 } ?: return null
  val limit = backgroundLimit(context) ?: return "الذاكرة: أعلى استهلاك ${gb(used)} GB"
  if (limited() == false) return "الذاكرة: أعلى استهلاك ${gb(used)} GB · حد أندرويد 17 للذاكرة مو مفعّل في جوالك"
  val soft = limit * 9 / 10
  return "الذاكرة: أعلى استهلاك ${gb(used)} GB من حد ${gb(limit)} GB تقريباً لما يكون التطبيق بالخلفية" + when {
   used >= soft -> " · وصل حد الإبطاء: خلّ التطبيق مفتوح قدامك أثناء التفريغ"
   used >= soft * 8 / 10 -> " · قريب من الحد"
   else -> " · بعيد عن الحد"
  }
 }

 /** The last time Android closed the app over its memory limit, if that is newer than what
  * was already reported; marks it reported. */
 fun newLimiterExit(context: Context): Long? = runCatching {
  if (Build.VERSION.SDK_INT < ANDROID_17) return null
  val exit = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull() ?: return null
  if (exit.reason != ApplicationExitInfo.REASON_OTHER || exit.description?.contains("MemoryLimiter") != true) return null
  val prefs = context.getSharedPreferences("service", Context.MODE_PRIVATE)
  if (exit.timestamp <= prefs.getLong("limiter_seen", 0L)) return null
  prefs.edit().putLong("limiter_seen", exit.timestamp).apply()
  exit.timestamp
 }.getOrNull()

 /** Set at start-up when the previous process was closed over memory: no automatic resume. */
 @Volatile var closedForMemory = false

 const val CLOSED_MESSAGE = "أندرويد وقف التفريغ لأن التطبيق تعدّى حد الذاكرة وهو بالخلفية. اضغط «متابعة» والتطبيق مفتوح قدامك (حده أعلى)، أو اختر نموذج أصغر."
}
