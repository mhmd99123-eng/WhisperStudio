package com.whisperstudio

import android.content.Context
import com.k2fsa.sherpa.onnx.FastClusteringConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarization
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerDiarizationSegment
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeakerSegmentationPyannoteModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiser
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserDpdfNetModelConfig
import com.k2fsa.sherpa.onnx.OfflineSpeechDenoiserModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.sqrt

/** On-device speech AI (sherpa-onnx, ONNX Runtime): who spoke when, and neural noise reduction.
 * Models ship inside the APK under assets/speech. */
object SpeechAi {
 private const val SEGMENTATION = "speech/segmentation.onnx"   // pyannote segmentation 3.0
 private const val EMBEDDING = "speech/embedding.onnx"         // WeSpeaker CAM++ (VoxCeleb)
 const val DENOISE_16K = "speech/denoise16k.onnx"              // DPDFNet-2, 16 kHz
 const val DENOISE_48K = "speech/denoise48k.onnx"              // DPDFNet-2 HR, 48 kHz
 private const val RATE = 16000
 /** Up to ~28 minutes are diarized in one go; longer files in 20-minute pieces whose
  * voices are then linked by voiceprint, which keeps memory bounded. */
 private const val SINGLE = 28L * 60 * RATE
 private const val PIECE = 20L * 60 * RATE

 /** Exact JNI shape sherpa-onnx calls back: invoke(IIJ)Ljava/lang/Integer; (a lambda may compile differently). */
 private class ChunkProgress(private val report: (Int, Int) -> Unit) : (Int, Int, Long) -> Int {
  override fun invoke(done: Int, total: Int, arg: Long): Int { report(done, total); return 0 }
 }

 private fun read(file: RandomAccessFile, from: Long, count: Int): FloatArray {
  val buffer = file.channel.map(FileChannel.MapMode.READ_ONLY, from * 4, count * 4L).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
  return FloatArray(count).also { buffer.get(it) }
 }

 private class Voice(val piece: Int, var print: FloatArray?, var talk: Long = 0)

 /** Who spoke when over a 16 kHz mono float PCM file. [speakers] 0 = find the count;
  * [split] 0-2: how readily similar voices are told apart. Speaker ids are numbered
  * in order of first appearance. */
 fun diarize(context: Context, pcm: File, speakers: Int, split: Int, threads: Int, cancelled: () -> Boolean, progress: (Int) -> Unit): List<Turn> {
  val total = pcm.length() / 4
  if (total < RATE) return emptyList()
  val single = total <= SINGLE
  val pieces = if (single) 1 else ((total + PIECE - 1) / PIECE).toInt()
  val step = if (single) total else PIECE
  val config = OfflineSpeakerDiarizationConfig(
   segmentation = OfflineSpeakerSegmentationModelConfig(pyannote = OfflineSpeakerSegmentationPyannoteModelConfig(SEGMENTATION, windowShiftRatio = 0.25f), numThreads = threads),
   embedding = SpeakerEmbeddingExtractorConfig(model = EMBEDDING, numThreads = threads),
   clustering = FastClusteringConfig(numClusters = if (single && speakers > 0) speakers else -1, threshold = floatArrayOf(0.62f, 0.5f, 0.4f)[split.coerceIn(0, 2)]),
   minDurationOn = 0.25f, minDurationOff = 0.4f)
  val engine = OfflineSpeakerDiarization(context.assets, config)
  val extractor = if (single) null else SpeakerEmbeddingExtractor(context.assets, SpeakerEmbeddingExtractorConfig(EMBEDDING, numThreads = threads))
  val voices = ArrayList<Voice>()
  val turns = ArrayList<Turn>()
  try {
   RandomAccessFile(pcm, "r").use { file ->
    for (p in 0 until pieces) {
     if (cancelled()) throw CancellationException("Cancelled")
     val from = p * step
     val samples = read(file, from, (minOf(total, from + step) - from).toInt())
     val segments = engine.processWithCallback(samples, ChunkProgress { done, all ->
      if (all > 0) progress(((p * 100 + done * 100 / all) / pieces).coerceIn(0, 99))
     })
     val local = HashMap<Int, Int>()
     val offset = from * 1000 / RATE
     for (s in segments) {
      val id = local.getOrPut(s.speaker) { voices += Voice(p, null); voices.lastIndex }
      val turn = Turn(offset + (s.start * 1000).toLong(), offset + (s.end * 1000).toLong(), id)
      voices[id].talk += turn.end - turn.start
      turns += turn
     }
     if (extractor != null) for ((speaker, id) in local) voices[id].print = voiceprint(extractor, samples, segments.filter { it.speaker == speaker })
    }
   }
  } finally { engine.release(); extractor?.release() }
  val global = if (single) IntArray(voices.size) { it }
   else link(voices, speakers, floatArrayOf(0.42f, 0.5f, 0.6f)[split.coerceIn(0, 2)])
  return tidy(turns.map { it.copy(speaker = global[it.speaker]) })
 }

 /** Embedding of up to 30 s of one voice (its longest stretches). */
 private fun voiceprint(extractor: SpeakerEmbeddingExtractor, samples: FloatArray, segments: List<OfflineSpeakerDiarizationSegment>): FloatArray? {
  val parts = ArrayList<FloatArray>(); var length = 0
  for (s in segments.sortedByDescending { it.end - it.start }) {
   val a = (s.start * RATE).toInt().coerceIn(0, samples.size); val b = (s.end * RATE).toInt().coerceIn(a, samples.size)
   if (b - a < RATE / 2) continue
   parts += samples.copyOfRange(a, b); length += b - a
   if (length >= 30 * RATE) break
  }
  if (length < RATE) return null
  val stream = extractor.createStream()
  try {
   for (x in parts) stream.acceptWaveform(x, RATE)
   stream.inputFinished()
   if (!extractor.isReady(stream)) return null
   val v = extractor.compute(stream)
   val norm = sqrt(v.fold(0.0) { s, x -> s + x * x }).toFloat().coerceAtLeast(1e-6f)
   return FloatArray(v.size) { v[it] / norm }
  } finally { stream.release() }
 }

 /** Links the voices of different pieces: average-linkage clustering on cosine
  * similarity. Voices of the same piece were already told apart there, so they are
  * never merged (unless a fixed speaker count requires it). */
 private fun link(voices: List<Voice>, count: Int, minSimilarity: Float): IntArray {
  val clusters = voices.indices.map { mutableListOf(it) }.toMutableList()
  fun similarity(a: List<Int>, b: List<Int>): Float {
   var sum = 0f; var n = 0
   for (i in a) for (j in b) { val x = voices[i].print; val y = voices[j].print
    if (x != null && y != null && x.size == y.size) { var d = 0f; for (k in x.indices) d += x[k] * y[k]; sum += d; n++ } }
   return if (n == 0) -1f else sum / n
  }
  fun clash(a: List<Int>, b: List<Int>) = a.any { i -> b.any { j -> voices[i].piece == voices[j].piece } }
  while (clusters.size > 1) {
   var best = -2f; var bi = -1; var bj = -1
   val forced = count > 0 && clusters.size > count
   for (i in clusters.indices) for (j in i + 1 until clusters.size) {
    if (!forced && clash(clusters[i], clusters[j])) continue
    val s = similarity(clusters[i], clusters[j]) - if (clash(clusters[i], clusters[j])) 2f else 0f
    if (s > best) { best = s; bi = i; bj = j }
   }
   if (bi < 0 || (!forced && (best < minSimilarity || (count > 0 && clusters.size <= count)))) break
   clusters[bi].addAll(clusters[bj]); clusters.removeAt(bj)
  }
  val out = IntArray(voices.size)
  clusters.forEachIndexed { c, members -> members.forEach { out[it] = c } }
  return out
 }

 /** Voices with under 1.5 s of speech in total are folded into a neighbour; ids are
  * renumbered by first appearance; same-voice turns closer than 0.2 s are joined. */
 internal fun tidy(input: List<Turn>): List<Turn> {
  var turns = input.filter { it.end > it.start }.sortedBy { it.start }
  if (turns.isEmpty()) return turns
  val talk = turns.groupBy { it.speaker }.mapValues { e -> e.value.sumOf { it.end - it.start } }
  val minor = talk.filter { it.value < 1500 }.keys
  if (minor.isNotEmpty() && minor.size < talk.size) {
   turns = turns.mapIndexed { i, t ->
    if (t.speaker !in minor) t else {
     val before = (i - 1 downTo 0).firstOrNull { turns[it].speaker !in minor }?.let { turns[it] }
     val after = (i + 1 until turns.size).firstOrNull { turns[it].speaker !in minor }?.let { turns[it] }
     val pick = listOfNotNull(before, after).minByOrNull { if (it.end <= t.start) t.start - it.end else it.start - t.end }
     t.copy(speaker = pick?.speaker ?: t.speaker)
    }
   }
  }
  val order = LinkedHashMap<Int, Int>()
  turns.forEach { order.getOrPut(it.speaker) { order.size } }
  val out = ArrayList<Turn>()
  for (t in turns.map { it.copy(speaker = order[it.speaker]!!) }) {
   val same = out.indexOfLast { it.speaker == t.speaker }
   if (same >= 0 && same == out.lastIndex && t.start - out[same].end < 200) out[same] = out[same].copy(end = maxOf(out[same].end, t.end)) else out += t
  }
  return out
 }

 /** Neural noise reduction (DPDFNet) of a mono float PCM file at [rate], in 30 s
  * blocks spread over [workers] threads. Each block starts 1 s early so the model's
  * state has settled; that lead-in is discarded. [attenuation] caps the reduction in dB
  * (0 = no cap): a cap keeps a little room tone and avoids the "underwater" sound. [mix] < 1
  * keeps that share of the cleaned sound and the rest of the original. */
 fun denoise(context: Context, input: File, output: File, model: String, rate: Int, workers: Int, attenuation: Float, cancelled: () -> Boolean,
             mix: Float = 1f, progress: (Int) -> Unit) {
  val total = input.length() / 4
  val block = 30L * rate; val lead = rate.toLong()
  val blocks = ((total + block - 1) / block).toInt()
  val next = AtomicInteger(); val done = AtomicInteger(); val failure = AtomicReference<Throwable?>()
  RandomAccessFile(input, "r").use { source -> RandomAccessFile(output, "rw").use { target ->
   target.setLength(total * 4)
   val jobs = (0 until workers.coerceIn(1, maxOf(1, blocks))).map { w -> thread(name = "denoise-$w") {
    try {
     runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_FOREGROUND) }
     val engine = OfflineSpeechDenoiser(context.assets, OfflineSpeechDenoiserConfig(OfflineSpeechDenoiserModelConfig(
      dpdfnet = OfflineSpeechDenoiserDpdfNetModelConfig(model, attenuation), numThreads = 1)))
     try {
      while (failure.get() == null && !cancelled()) {
       val i = next.getAndIncrement(); if (i >= blocks) break
       val from = i * block; val to = minOf(total, from + block); val start = maxOf(0L, from - lead)
       val original = read(source, start, (to - start).toInt())
       val clean = engine.run(original, rate).samples
       val keep = mix.coerceIn(0f, 1f)
       val skip = (from - start).toInt(); val count = (to - from).toInt()
       val bytes = ByteBuffer.allocate(count * 4).order(ByteOrder.LITTLE_ENDIAN)
       for (k in 0 until count) {
        val c = if (skip + k < clean.size) clean[skip + k] else 0f
        val v = if (keep >= 1f) c else keep * (if (c.isFinite()) c else 0f) + (1f - keep) * original.getOrElse(skip + k) { 0f }
        bytes.putFloat(if (v.isFinite()) v.coerceIn(-1f, 1f) else 0f)
       }
       bytes.flip()
       var at = from * 4
       while (bytes.hasRemaining()) at += target.channel.write(bytes, at)
       progress(done.incrementAndGet() * 100 / blocks)
      }
     } finally { engine.release() }
    } catch (t: Throwable) { failure.compareAndSet(null, t) }
   } }
   jobs.forEach { it.join() }
  } }
  failure.get()?.let { throw if (it is Exception) it else RuntimeException(it) }
  if (cancelled()) throw CancellationException("Cancelled")
 }

 /** 16-bit mono WAV from a float PCM file. */
 fun writeWav(pcm: File, wav: File, rate: Int) {
  val samples = pcm.length() / 4
  val data = samples * 2
  RandomAccessFile(wav, "rw").use { out ->
   out.setLength(0)
   val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
   header.put("RIFF".toByteArray()).putInt((36 + data).toInt()).put("WAVE".toByteArray()).put("fmt ".toByteArray())
    .putInt(16).putShort(1).putShort(1).putInt(rate).putInt(rate * 2).putShort(2).putShort(16)
    .put("data".toByteArray()).putInt(data.toInt())
   out.write(header.array())
   RandomAccessFile(pcm, "r").use { input ->
    var at = 0L
    val chunk = 1 shl 18
    while (at < samples) {
     val n = minOf(chunk.toLong(), samples - at).toInt()
     val floats = read(input, at, n)
     val bytes = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
     for (v in floats) bytes.putShort((v.coerceIn(-1f, 1f) * 32767f).toInt().toShort())
     out.write(bytes.array())
     at += n
    }
   }
  }
 }
}
