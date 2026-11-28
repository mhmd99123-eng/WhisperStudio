package com.whisperstudio

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.abs

/** Waveform of the current file: the loudest sample in every 10 ms. */
class WaveData(val uri: String, val peaks: FloatArray?, val progress: Int = 0, val message: String? = null)

object Waves {
 /** One peak per 10 ms (160 samples at 16 kHz). */
 const val STEP_MS = 10
 private const val STEP = 160
 private val mutable = MutableStateFlow<WaveData?>(null)
 val state = mutable.asStateFlow()
 private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
 private var job: Job? = null

 /** Loads (or builds) the waveform for [uri]. Decoding is skipped while other media
  * work runs, because FFmpeg cancellation in the app is shared. */
 @Synchronized fun invalidate() {
  job?.cancel()
  job=null
  mutable.value=null
 }

 @Synchronized fun load(context: Context, uri: String, busy: Boolean) {
  val current = mutable.value
  if (current?.uri == uri && (current.peaks != null || job?.isActive == true)) return
  job?.cancel()
  val app = context.applicationContext
  mutable.value = WaveData(uri, null, 0, "تجهيز موجة الصوت…")
  job = scope.launch {
   try {
    val pcm = AudioCache.file(app, Uri.parse(uri))
    val stored = File(pcm.path.removeSuffix(".pcm") + ".peaks")
    val peaks = if (pcm.length() > 0 && stored.length() == (pcm.length() / 4 + STEP - 1) / STEP * 4) read(stored)
     else {
      if (pcm.length() <= 0 && busy) { mutable.value = WaveData(uri, null, 0, "تظهر موجة الصوت بعد انتهاء العمل الجاري"); return@launch }
      val audio = AudioCache.ensure(app, Uri.parse(uri), { !isActive }) { p -> mutable.value = WaveData(uri, null, p, "تجهيز موجة الصوت · $p%") }
      compute(audio).also { runCatching { write(stored, it) } }
     }
    if (isActive) mutable.value = WaveData(uri, peaks, 100)
   } catch (e: Exception) {
    if (isActive) mutable.value = WaveData(uri, null, 0, "تعذّر رسم موجة الصوت: ${e.message.orEmpty()}")
   }
  }
 }

 private fun compute(pcm: File): FloatArray {
  val samples = pcm.length() / 4
  val out = FloatArray(((samples + STEP - 1) / STEP).toInt())
  RandomAccessFile(pcm, "r").use { file ->
   val chunk = STEP.toLong() * 8192
   var at = 0L
   while (at < samples) {
    val n = minOf(chunk, samples - at).toInt()
    val buffer = file.channel.map(FileChannel.MapMode.READ_ONLY, at * 4, n * 4L).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    for (i in 0 until n) { val k = ((at + i) / STEP).toInt(); val v = abs(buffer.get(i)); if (v > out[k]) out[k] = v }
    at += n
   }
  }
  return out
 }
 private fun read(file: File): FloatArray = RandomAccessFile(file, "r").use { f ->
  val buffer = f.channel.map(FileChannel.MapMode.READ_ONLY, 0, f.length()).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
  FloatArray(buffer.remaining()).also { buffer.get(it) }
 }
 private fun write(file: File, peaks: FloatArray) {
  val bytes = ByteBuffer.allocate(peaks.size * 4).order(ByteOrder.LITTLE_ENDIAN)
  bytes.asFloatBuffer().put(peaks)
  val temporary = File(file.path + ".tmp")
  temporary.writeBytes(bytes.array()); check(temporary.renameTo(file))
 }
}
