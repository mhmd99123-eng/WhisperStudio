package com.whisperstudio

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import kotlin.math.*

/** Decoded audio (16 kHz mono float) is kept for the last few files, so running the
 * same file again (another model, resuming, speakers, the waveform) skips decoding. */
object AudioCache {
 fun file(context: Context, uri: Uri): File {
  val resolver = context.contentResolver
  val size = runCatching { resolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else -1L } }.getOrNull() ?: -1L
  val modified = runCatching { resolver.query(uri, arrayOf(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else -1L } }.getOrNull() ?: -1L
  val key = java.security.MessageDigest.getInstance("SHA-1").digest("v2|${AudioTracks.selected(context,uri)}|$uri|$size|$modified".toByteArray())
   .joinToString("") { "%02x".format(it.toInt() and 255) }
  return File(File(context.cacheDir, "audio").apply { mkdirs() }, "$key.pcm")
 }
 /** Keeps the audio (and its AI-cleaned copy and waveform) of the three most recent files. */
 fun trim(keep: File) {
  val key = keep.name.substringBefore('.')
  keep.parentFile?.listFiles()?.filter { it.extension == "pcm" || it.extension == "peaks" }?.groupBy { it.name.substringBefore('.') }
   ?.filterKeys { it != key }?.values?.sortedByDescending { group -> group.maxOf { it.lastModified() } }
   ?.drop(2)?.flatten()?.forEach { it.delete() }
 }
 /** Removes the decoded audio (and its cleaned copy and waveform) kept for [uri]. */
 fun forget(context: Context, uri: Uri) {
  val key = file(context, uri).name.substringBefore('.')
  File(context.cacheDir, "audio").listFiles()?.filter { it.name.substringBefore('.') == key }?.forEach { it.delete() }
 }
 /** Decodes [uri] into the cache unless it is there already. */
 fun ensure(context: Context, uri: Uri, cancelled: () -> Boolean, progress: (Int) -> Unit): File {
  val cached = file(context, uri)
  if (cached.length() > 0) { cached.setLastModified(System.currentTimeMillis()); return cached }
  val partial = File(cached.path + ".wave.tmp")
  try {
   AudioDecoder.decode(context, uri, partial, cancelled, progress)
   check(partial.renameTo(cached)) { "Cannot store decoded audio" }
   trim(cached)
  } finally { partial.delete() }
  return cached
 }
}

/** Disk-backed absolute media timeline. Never concatenates speech across gaps.
 * Bulk PCM reads, block resampling and positional writes keep decoding fast:
 * no per-sample callbacks or seeks on the hot path. */
object AudioDecoder {
 private const val MAX_BYTES = 64L * 1024 * 1024 * 1024

 /** FFmpeg inside the app first (fast, many formats); Android's MediaCodec if that fails. */
 fun decode(context: Context, uri: Uri, output: File, cancelled: ()->Boolean, progress: (Int)->Unit) {
  NativeMedia.reset()
  val error = runCatching {
   NativeMedia.withFd(context, uri) { fd -> NativeMedia.decodeTrack(fd, output.absolutePath, AudioTracks.selected(context,uri), false) { if (cancelled()) NativeMedia.cancel() else progress(it) } }
  }.getOrElse { it.message ?: "FFmpeg unavailable" }
  if (error == null && output.length() > 0) return
  if (cancelled()) throw CancellationException("Cancelled")
  decodeWithMediaCodec(context, uri, output, cancelled, progress)
 }

 private fun decodeWithMediaCodec(context: Context, uri: Uri, output: File, cancelled: ()->Boolean, progress: (Int)->Unit) {
  val extractor=MediaExtractor()
  var decoder: MediaCodec?=null
  try {
   extractor.setDataSource(context,uri,null)
   val tracks=(0 until extractor.trackCount).filter { extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true }
   val ordinal=AudioTracks.selected(context,uri)
   val track=if(ordinal>=0) tracks.getOrNull(ordinal) else tracks.firstOrNull { extractor.getTrackFormat(it).getInteger(MediaFormat.KEY_IS_DEFAULT,0)==1 } ?: tracks.firstOrNull()
   require(track!=null) { "Selected audio track unavailable" }
   extractor.selectTrack(track)
   val inputFormat=extractor.getTrackFormat(track)
   val duration=if(inputFormat.containsKey(MediaFormat.KEY_DURATION)) inputFormat.getLong(MediaFormat.KEY_DURATION) else 0L
   decoder=MediaCodec.createDecoderByType(inputFormat.getString(MediaFormat.KEY_MIME)!!)
   inputFormat.setInteger(MediaFormat.KEY_PCM_ENCODING,AudioFormat.ENCODING_PCM_FLOAT)
   // Ask decoders that support it (AAC, Opus…) to downmix to stereo themselves:
   // 5.1 tracks then need a third of the copying. Others simply ignore the key.
   inputFormat.setInteger("max-output-channel-count", 2)
   decoder.configure(inputFormat,null,null,0); decoder.start()
   val codec=decoder
   var rate=inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
   var channels=inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
   var encoding=AudioFormat.ENCODING_PCM_16BIT
   var inputEnded=false; var outputEnded=false
   var expectedFrame: Long?=null
   val info=MediaCodec.BufferInfo()
   var lastPercent = -1
   RandomAccessFile(output,"rw").use { file ->
    file.setLength(0)
    val channel=file.channel
    val bytes=ByteBuffer.allocateDirect(8192*4).order(ByteOrder.LITTLE_ENDIAN)
    val floats=bytes.asFloatBuffer()
    var written = 0L
    val sink = TimelineResampler.Sink { start, samples, count ->
     if (start < 0) return@Sink
     val position = start * 4
     // Sparse gaps read as zero; hard cap catches broken container timestamps.
     require(position + count * 4L < MAX_BYTES) { "Invalid media timestamp" }
     floats.clear(); floats.put(samples, 0, count)
     bytes.clear(); bytes.limit(count * 4)
     var at = position
     while (bytes.hasRemaining()) at += channel.write(bytes, at)
     written = max(written, at)
    }
    var resampler=TimelineResampler(rate, sink)
    var mono = FloatArray(4096)
    var interleaved = FloatArray(8192)
    var shorts = ShortArray(8192)
    while(!outputEnded) {
     if(cancelled()) throw CancellationException("Cancelled")
     // Keep the decoder's input queue full without blocking on it.
     var fed = false
     while(!inputEnded) {
      val i=codec.dequeueInputBuffer(0)
      if(i<0) break
      val buffer=codec.getInputBuffer(i)!!
      val size=extractor.readSampleData(buffer,0)
      if(size<0) { codec.queueInputBuffer(i,0,0,0,MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputEnded=true }
      else { codec.queueInputBuffer(i,0,size,extractor.sampleTime,0); extractor.advance() }
      fed = true
     }
     when(val i=codec.dequeueOutputBuffer(info, if (fed) 0 else 5000)) {
      MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
       val format=codec.outputFormat
       rate=format.getInteger(MediaFormat.KEY_SAMPLE_RATE); channels=format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
       encoding=if(format.containsKey(MediaFormat.KEY_PCM_ENCODING)) format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
       require(encoding in listOf(AudioFormat.ENCODING_PCM_FLOAT,AudioFormat.ENCODING_PCM_16BIT)) { "Unsupported decoder PCM encoding: $encoding" }
       resampler.finish()
       resampler=TimelineResampler(rate, sink)
       expectedFrame=null
      }
      else -> if(i>=0) {
       try {
        if(info.size>0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG==0) {
         val buffer=codec.getOutputBuffer(i)!!.duplicate().order(ByteOrder.LITTLE_ENDIAN)
         buffer.position(info.offset); buffer.limit(info.offset+info.size)
         val isFloat = encoding==AudioFormat.ENCODING_PCM_FLOAT
         val frames=info.size / (channels * if(isFloat) 4 else 2)
         val values = frames * channels
         if (mono.size < frames) mono = FloatArray(frames)
         // Bulk copy, then downmix in a tight loop.
         if (isFloat) {
          if (interleaved.size < values) interleaved = FloatArray(values)
          buffer.asFloatBuffer().get(interleaved, 0, values)
          if (channels == 1) System.arraycopy(interleaved, 0, mono, 0, frames)
          else {
           val scale = 1f / channels
           var k = 0
           for (f in 0 until frames) { var sum = 0f; repeat(channels) { sum += interleaved[k++] }; mono[f] = sum * scale }
          }
         } else {
          if (shorts.size < values) shorts = ShortArray(values)
          buffer.asShortBuffer().get(shorts, 0, values)
          val scale = 1f / (32768f * channels)
          var k = 0
          for (f in 0 until frames) { var sum = 0; repeat(channels) { sum += shorts[k++] }; mono[f] = sum * scale }
         }
         if (channels == 2) {
          var mixed = 0.0; var power = 0.0
          for (f in 0 until frames) {
           val left = if (isFloat) interleaved[2*f] else shorts[2*f]/32768f
           val right = if (isFloat) interleaved[2*f+1] else shorts[2*f+1]/32768f
           mixed += (mono[f]*mono[f]).toDouble(); power += 0.5*(left*left+right*right)
          }
          if (power>1e-10 && mixed < power*0.063)
           for (f in 0 until frames) mono[f] = if (isFloat) interleaved[2*f] else shorts[2*f]/32768f
         }
         for (f in 0 until frames) { val v = mono[f]; mono[f] = if (v.isFinite()) v.coerceIn(-1f, 1f) else 0f }
         val ptsFrame=(info.presentationTimeUs*rate/1_000_000.0).roundToLong()
         // PTS rounding can be +/- 1 frame. Larger gaps reset interpolation and
         // remain zeros on the media timeline, rather than shifting later speech.
         val first=expectedFrame?.takeIf { abs(it-ptsFrame)<=2 } ?: ptsFrame
         // Negative timestamps (priming) are dropped, not shifted.
         val skip = if (first < 0) min(frames.toLong(), -first).toInt() else 0
         if (frames > skip) resampler.push(first + skip, mono, skip, frames - skip)
         expectedFrame=first+frames
         if(duration>0) {
          val percent = (info.presentationTimeUs*100/duration).toInt().coerceIn(0,99)
          if (percent != lastPercent) { lastPercent = percent; progress(percent) }
         }
        }
        outputEnded=info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
       } finally { codec.releaseOutputBuffer(i,false) }
      }
     }
    }
    resampler.finish()
    require(written>0 && file.length()>0) { "Decoder produced no audio" }
   }
  } finally { runCatching { decoder?.stop() }; decoder?.release(); extractor.release() }
 }
}
