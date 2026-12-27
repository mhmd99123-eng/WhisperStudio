package com.whisperstudio

import ai.moonshine.voice.JNI
import ai.moonshine.voice.Transcriber
import com.k2fsa.sherpa.onnx.OfflineCohereTranscribeModelConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineOmnilingualAsrCtcModelConfig
import com.k2fsa.sherpa.onnx.OfflineQwen3AsrModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import android.content.res.AssetManager
import android.os.SystemClock
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import kotlin.math.roundToLong

internal object ModernAsr {
 /** [timed]: the model gave the times; otherwise they are just the window's. */
 private data class Reading(val text: String,val lang: String,val from: Long,val end: Long,val timed: Boolean=true)
 private interface Reader: AutoCloseable {
  fun read(samples: FloatArray,timeMs: Long): List<Reading>
 }
 private fun open(model: File,threads: Int,key: String=model.name,language: String=""): Reader {
  fun child(name: String)=File(model,name).path
  if(key in setOf(ModernCatalog.MOON_EN,ModernCatalog.MOON_AR)) {
   val arabic=key==ModernCatalog.MOON_AR
   val native=Transcriber()
   try {
    native.loadFromFiles(model.path,if(arabic) JNI.MOONSHINE_MODEL_ARCH_TINY_STREAMING else JNI.MOONSHINE_MODEL_ARCH_MEDIUM_STREAMING)
   } catch(e: Throwable) { native.close();throw e }
   return object: Reader {
    override fun read(samples: FloatArray,timeMs: Long): List<Reading> =
     native.transcribeWithoutStreaming(samples,16000).lines.orEmpty().map {
      Reading(it.text,if(arabic) "ar" else "en",(it.startTime*1000).toLong(),((it.startTime+it.duration)*1000).toLong())
     }
    override fun close() { native.close() }
   }
  }
  val config=when(key) {
   ModernCatalog.QWEN -> OfflineModelConfig(numThreads=threads,qwen3Asr=OfflineQwen3AsrModelConfig(
       convFrontend=child("conv_frontend.onnx"),encoder=child("encoder.int8.onnx"),
       decoder=child("decoder.int8.onnx"),tokenizer=child("tokenizer"),maxNewTokens=96))
   ModernCatalog.NEMOTRON -> OfflineModelConfig(numThreads=threads,
       tokens=child("tokens.txt"),modelType="nemo_transducer",
       transducer=OfflineTransducerModelConfig(child("encoder.onnx"),child("decoder.onnx"),child("joiner.onnx")))
   ModernCatalog.GIGAAM -> OfflineModelConfig(numThreads=threads,
       tokens=child("tokens.txt"),modelType="nemo_transducer",
       transducer=OfflineTransducerModelConfig(child("encoder.int8.onnx"),child("decoder.onnx"),child("joiner.onnx")))
   // The language is stated when it is known: automatic detection is weak on short stretches.
   ModernCatalog.COHERE -> OfflineModelConfig(numThreads=threads,tokens=child("tokens.txt"),
       cohereTranscribe=OfflineCohereTranscribeModelConfig(child("cohere-encoder.int8.onnx"),child("cohere-decoder.int8.onnx"),
        language.takeIf { it in ModernCatalog.cohereLanguages } ?: "auto"))
   ModernCatalog.OMNI -> OfflineModelConfig(numThreads=threads,tokens=child("tokens.txt"),
       omnilingual=OfflineOmnilingualAsrCtcModelConfig(child("model.int8.onnx")))
   else -> error("Unsupported model")
  }
  val native=OfflineRecognizer(config=OfflineRecognizerConfig(modelConfig=config))
  return object: Reader {
   override fun read(samples: FloatArray,timeMs: Long): List<Reading> {
    val stream=native.createStream()
    return try {
     stream.acceptWaveform(samples,16000)
     native.decode(stream)
     val result=native.getResult(stream)
     val first=result.timestamps.firstOrNull()?.takeIf { it.isFinite() }?.let { (it*1000).roundToLong() } ?: 0L
     val last=result.timestamps.lastOrNull()?.takeIf { it.isFinite() }?.let { (it*1000).roundToLong()+150 } ?: timeMs
     val spoken=if(key==ModernCatalog.GIGAAM) "ru" else if(key==ModernCatalog.COHERE && language in ModernCatalog.cohereLanguages) language else
      result.lang.removeSurrounding("<|","|>").ifBlank { AdaptiveLanguage.detect(result.text) }
     listOf(Reading(result.text,spoken,first,last,result.timestamps.isNotEmpty()))
    } finally { stream.release() }
   }
   override fun close()=native.release()
  }
 }

 /** The downloaded files become selectable only after their Android runtime decodes
  * a short known recording. Do this under the same lock as all recognition jobs. */
 fun validate(key: String,folder: File,assets: AssetManager) {
  val lang=when(key) { ModernCatalog.MOON_AR -> "ar"; ModernCatalog.GIGAAM -> "ru"; else -> "en" }
  val bytes=assets.open("benchmark/smoke/$lang.pcm16").use { it.readBytes() }
  val pcm=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
  val samples=FloatArray(pcm.remaining()) { pcm.get()/32768f }
  if(key==ModernCatalog.NPU) { NpuEncoder.validate(Models.app,File(folder,NpuEncoder.FILE));return }
  if(key==ModernCatalog.OVERLAP) { OverlapModels.validate(folder,samples);return }
  open(folder,3,key).use { reader ->
   require(reader.read(samples,samples.size/16L).any { reading -> reading.text.any { it.isLetter() } }) {
    "فتح المحرك الملفات لكن ما كتب نصاً في اختبار التشغيل."
   }
  }
 }

 fun transcribe(model: File,pcm: File,vad: String,sensitivity: Int,flags: Int,threads: Int,maxChars: Int,lines: Int,language: String,
                resume: Long,ranges: LongArray?,wallMs: Long,trace: File?,cancelled: ()->Boolean,callback: NativeEngine.Callback) {
  var started=SystemClock.elapsedRealtime()
  fun checkCancelled() { if(cancelled()) throw CancellationException("Cancelled") }
  fun timedOut()=wallMs>0 && SystemClock.elapsedRealtime()-started>=wallMs
  val limit=when(model.name) { ModernCatalog.QWEN -> 8; ModernCatalog.OMNI -> 10; else -> 14 }
  callback.onProgress(1,"كشف الكلام · ${Models.label(model.name)}")
  val windows=NativeEngine.modelWindows(pcm.path,vad,sensitivity,resume,limit,ranges)
  checkCancelled()
  if(windows.isEmpty() || timedOut()) { callback.onProgress(100,"اكتمل التفريغ");return }
  val notes=StringBuilder()
  val captured=if(trace!=null) java.io.ByteArrayOutputStream() else null
  val loading=SystemClock.elapsedRealtime()
  callback.onProgress(5,"تحميل النموذج · ${Models.label(model.name)}")
  open(model,Cpu.now(threads).coerceIn(1,8),language=language).use { reader ->
   started=SystemClock.elapsedRealtime() // the time limit is for reading, not for loading
   notes.appendLine("تحميل النموذج · ${SystemClock.elapsedRealtime()-loading} ms")
   RandomAccessFile(pcm,"r").use { file ->
    for(i in windows.indices step 2) {
     checkCancelled()
     if(timedOut()) break
     val start=windows[i];val end=windows[i+1]
     val size=((end-start)*64).toInt()
     val bytes=ByteArray(size)
     file.seek(start*64);file.readFully(bytes)
     val floats=FloatArray(size/4)
     ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(floats)
     val plain=floats.copyOf()
     NativeEngine.prepareModelWindow(floats,flags)
     if(captured!=null) {
      ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().put(floats)
      captured.write(bytes)
      val mean=floats.fold(0.0) { sum,x -> sum+x.toDouble()*x }/floats.size
      notes.appendLine("PCM @${start} ms · ${floats.size} samples · ${10*kotlin.math.log10(mean.coerceAtLeast(1e-14))} dBFS")
     }
     // Digital silence and badly formed signals do not produce decoder text.
     if(floats.none { it.isFinite() && kotlin.math.abs(it)>0.00005f }) continue
     callback.onProgress(5+i*93/windows.size,"التفريغ · ${Models.label(model.name)}")
     val text=reader.read(floats,end-start)
     checkCancelled()
     if(timedOut()) break
     for(read in text) {
      // A text without times is put where the voice is, not at the start of what was read.
      val span=if(read.timed || read.text.isBlank()) null else runCatching { NativeEngine.voiceSpan(plain) }.getOrNull()
      val r=if(span==null) read else read.copy(from=span[0],end=maxOf(span[1],minOf(end-start,span[0]+read.text.length*45L)))
      val a=(start+r.from).coerceIn(start,end-1)
      val z=(start+r.end).coerceIn(a+1,end)
      val line=r.text.replace('\uFFFD',' ').trim()
      if(captured!=null) notes.appendLine("[${r.lang}] @${a}–${z} ms $line")
      if(line.isBlank()) {
       if(ranges==null && flags and 64 != 0) callback.onHole(start,end,0)
       continue
      }
      val cue=Cue(startMs=a,endMs=z,text=line,lang=r.lang)
      val cues=if(maxChars<=0) listOf(cue) else Srt.split(cue,maxChars,lines)
      cues.forEach { c -> callback.onSegment(c.startMs,c.endMs,c.text.toByteArray(),byteArrayOf(),intArrayOf(),r.lang) }
     }
    }
   }
  }
  if(trace!=null && captured!=null) writeCapture(trace,captured,notes.toString())
  callback.onProgress(100,"اكتمل التفريغ")
 }

 /** What [model] hears in each stretch (ms pairs), read once with the usual preparation. */
 fun hear(model: File,pcm: File,stretches: LongArray,threads: Int,language: String,cancelled: ()->Boolean,progress: (Int)->Unit): List<String> {
  val out=ArrayList<String>()
  open(model,Cpu.now(threads).coerceIn(1,8),language=language).use { reader ->
   RandomAccessFile(pcm,"r").use { file ->
    val total=file.length()/64
    for(i in stretches.indices step 2) {
     if(cancelled()) throw CancellationException("Cancelled")
     progress(i/2)
     val start=stretches[i].coerceIn(0,total);val end=stretches[i+1].coerceIn(start,total)
     if(end-start<300) { out+="";continue }
     val bytes=ByteArray(((end-start)*64).toInt());file.seek(start*64);file.readFully(bytes)
     val floats=FloatArray(bytes.size/4);ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(floats)
     NativeEngine.prepareModelWindow(floats,1)
     out+=if(floats.none { it.isFinite() && kotlin.math.abs(it)>0.00005f }) "" else reader.read(floats,end-start).joinToString(" ") { it.text.replace('\uFFFD',' ').trim() }
    }
   }
  }
  return out
 }

 private fun writeCapture(trace: File,data: java.io.ByteArrayOutputStream,notes: String) {
  val header=ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
  header.put("RIFF".toByteArray()).putInt(36+data.size()).put("WAVEfmt ".toByteArray())
  header.putInt(16).putShort(3).putShort(1).putInt(16000).putInt(64000).putShort(4).putShort(32)
  header.put("data".toByteArray()).putInt(data.size())
  File(trace.path+".wav").outputStream().use { it.write(header.array());data.writeTo(it) }
  File(trace.path+".txt").writeText(notes)
 }
}
