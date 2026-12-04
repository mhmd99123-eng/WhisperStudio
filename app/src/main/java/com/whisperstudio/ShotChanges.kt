package com.whisperstudio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.File
import java.security.MessageDigest

/** Shot changes of the current video, for timing lines to them. The video is decoded once
 * (hardware decoder, every frame, only a few hundred brightness samples read from each) and
 * the result is saved, so a second time is instant. */
object ShotChanges {
 data class Result(val cuts: LongArray, val frameMs: Double)
 data class Progress(val running: Boolean = false, val percent: Int = 0, val error: String = "", val result: Result? = null, val uri: String = "")

 private val mutable = MutableStateFlow(Progress())
 val state = mutable.asStateFlow()
 private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
 private var job: Job? = null
 @Volatile private var cancelled = false

 private fun file(context: Context, uri: String): File {
  val key = MessageDigest.getInstance("SHA-1").digest(uri.toByteArray()).joinToString("") { "%02x".format(it) }.take(20)
  return File(File(context.filesDir, "shots").apply { mkdirs() }, "$key.txt")
 }

 /** The saved result for [uri], if it was analysed before. */
 fun saved(context: Context, uri: String): Result? = runCatching {
  val f = file(context, uri)
  if (!f.isFile) return null
  val lines = f.readLines()
  val cuts = lines.getOrNull(1).orEmpty().split(',').mapNotNull { it.trim().toLongOrNull() }.toLongArray()
  Result(cuts, lines[0].trim().toDouble())
 }.getOrNull()

 fun start(context: Context, uri: String) {
  if (mutable.value.running) return
  val app = context.applicationContext
  saved(app, uri)?.let { mutable.value = Progress(result = it, uri = uri); return }
  cancelled = false
  mutable.value = Progress(running = true, uri = uri)
  job = scope.launch {
   val r = runCatching { detect(app, Uri.parse(uri)) { p -> mutable.value = mutable.value.copy(percent = p) } }
   mutable.value = r.fold(
    onSuccess = { res ->
     if (res == null) Progress(uri = uri)
     else {
      runCatching { file(app, uri).writeText(String.format(java.util.Locale.US, "%.4f", res.frameMs) + "\n" + res.cuts.joinToString(",")) }
      Progress(result = res, uri = uri)
     }
    },
    onFailure = { e -> Progress(error = e.message ?: e.javaClass.simpleName, uri = uri) })
  }
 }

 fun cancel() { cancelled = true }
 fun clear() { if (!mutable.value.running) mutable.value = Progress() }

 /** Cut times of [uri] and the length of one frame; null when cancelled. */
 private fun detect(context: Context, uri: Uri, progress: (Int) -> Unit): Result? {
  val extractor = MediaExtractor()
  var codec: MediaCodec? = null
  try {
   extractor.setDataSource(context, uri, null)
   val track = (0 until extractor.trackCount).firstOrNull { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
    ?: error("الملف ما فيه فيديو")
   extractor.selectTrack(track)
   val format = extractor.getTrackFormat(track)
   val mime = format.getString(MediaFormat.KEY_MIME)!!
   val durationUs = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION) else 0L
   format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
   fun open(fast: Boolean): MediaCodec {
    val c = MediaCodec.createDecoderByType(mime)
    val f = MediaFormat(format)
    // As fast as the decoder goes (nothing is shown on screen).
    if (fast) { f.setInteger(MediaFormat.KEY_PRIORITY, 1); f.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt()) }
    try { c.configure(f, null, null, 0) } catch (e: Exception) { c.release(); throw e }
    return c
   }
   codec = runCatching { open(true) }.getOrElse { open(false) }
   codec.start()
   val finder = ShotFinder()
   val info = MediaCodec.BufferInfo()
   var inputDone = false
   var lastPercent = -1
   val gaps = ArrayList<Long>(); var lastPts = -1L
   while (true) {
    if (cancelled) return null
    if (!inputDone) {
     val i = codec.dequeueInputBuffer(10_000)
     if (i >= 0) {
      val buf = codec.getInputBuffer(i)!!
      val n = extractor.readSampleData(buf, 0)
      if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
      else { codec.queueInputBuffer(i, 0, n, extractor.sampleTime, 0); extractor.advance() }
     }
    }
    val o = codec.dequeueOutputBuffer(info, 10_000)
    if (o >= 0) {
     val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
     if (info.size > 0) {
      val pts = info.presentationTimeUs
      read(codec, o)?.let { (blocks, hist) -> finder.add(pts / 1000, blocks, hist) }
      if (lastPts >= 0 && pts > lastPts && gaps.size < 600) gaps += pts - lastPts
      lastPts = pts
      if (durationUs > 0) { val p = (pts * 100 / durationUs).toInt().coerceIn(0, 99); if (p != lastPercent) { lastPercent = p; progress(p) } }
     }
     codec.releaseOutputBuffer(o, false)
     if (end) break
    }
   }
   val frameUs = gaps.sorted().getOrNull(gaps.size / 2) ?: 33_333L
   return Result(finder.cuts(), frameUs / 1000.0)
  } finally {
   runCatching { codec?.stop() }; runCatching { codec?.release() }; extractor.release()
  }
 }

 /** Brightness samples of output buffer [index]: through its Image when the decoder gives
  * one (any layout, 8 or 10 bits), otherwise from the raw planar buffer. */
 private fun read(codec: MediaCodec, index: Int): Pair<FloatArray, FloatArray>? {
  val image = runCatching { codec.getOutputImage(index) }.getOrNull()
  if (image != null) image.use {
   val plane = it.planes[0]
   val buf = plane.buffer
   val row = plane.rowStride; val px = plane.pixelStride
   // 10-bit pictures (P010): the high byte of each little-endian sample.
   val high = if (px >= 2) 1 else 0
   val crop = it.cropRect
   val limit = buf.limit()
   return ShotFinder.features(crop.width(), crop.height()) { x, y ->
    val at = (crop.top + y) * row + (crop.left + x) * px + high
    if (at < limit) buf.get(at).toInt() and 0xFF else 0
   }
  }
  val buf = codec.getOutputBuffer(index) ?: return null
  val f = codec.outputFormat
  val w = f.getInteger(MediaFormat.KEY_WIDTH); val h = f.getInteger(MediaFormat.KEY_HEIGHT)
  val stride = if (f.containsKey(MediaFormat.KEY_STRIDE)) f.getInteger(MediaFormat.KEY_STRIDE) else w
  val limit = buf.limit()
  return ShotFinder.features(w, h) { x, y -> val at = y * stride + x; if (at < limit) buf.get(at).toInt() and 0xFF else 0 }
 }
}
