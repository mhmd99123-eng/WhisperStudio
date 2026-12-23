package com.whisperstudio

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.system.Os
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import java.io.File

/** Parakeet Ultra's sound encoder on the phone's NPU (Hexagon v73, Snapdragon 8 Gen 2): the heavy
 * part of the model, about a third of a second for up to 30 s of sound whatever the length. The words
 * are still written by the engine, which calls [encode] for every window (NativeEngine.encoder) and
 * does a window itself when it gets null: a chip that stops answering costs speed, never words. */
internal class NpuEncoder private constructor(private val environment: Environment, private val model: CompiledModel) : AutoCloseable {
 private val inputs = listOf("features", "mel_mask").associateWith { model.createInputBuffer(it, KEY) }
 private val outputs = mapOf("enc" to model.createOutputBuffer("enc", KEY))
 private val mask = FloatArray(FRAMES)
 var windows = 0; private set
 var spentMs = 0L; private set
 var failure: String? = null; private set

 /** [features]: 128 rows of 3000 normalized log-mel frames, the first [length] real. Called from
  * native code, on the thread of the run. */
 @Suppress("unused") fun encode(features: FloatArray, length: Int): FloatArray? {
  if (failure != null) return null
  return try {
   val from = SystemClock.elapsedRealtime()
   mask.fill(1f, 0, length); mask.fill(0f, length)
   inputs.getValue("features").writeFloat(features); inputs.getValue("mel_mask").writeFloat(mask)
   model.run(inputs, outputs, KEY)
   val out = outputs.getValue("enc").readFloat()
   check(out.size == 375 * 640 && out.all { it.isFinite() }) { "أرقام غير صالحة" }
   windows++; spentMs += SystemClock.elapsedRealtime() - from
   out
  } catch (e: Exception) { failure = e.message ?: e.javaClass.simpleName; null }
 }
 fun report() = when {
  failure != null -> "NPU: وقفت بعد $windows مقطع وكمّل المعالج ($failure)."
  windows > 0 -> "NPU: $windows مقطع، ${spentMs / windows} ms لكل مقطع."
  else -> null
 }
 override fun close() {
  (inputs.values + outputs.values).forEach { runCatching { it.close() } }
  runCatching { model.close() }; runCatching { environment.close() }
 }

 companion object {
  private const val KEY = "serving_default"
  private const val FRAMES = 3000
  const val FILE = "encoder.tflite"
  /** Loading takes about two seconds: not worth it for less sound than this. */
  const val WORTH_MS = 60_000L
  /** The one chip the model file was compiled for. */
  val supported get() = Build.SOC_MODEL.uppercase().startsWith("SM8550")
  /** The encoder's weights are Ultra's; another Parakeet needs its own. */
  fun fits(model: String) = "parakeet-ultra" in model.lowercase()

  fun open(context: Context, file: File): NpuEncoder {
   val libs = context.applicationInfo.nativeLibraryDir
   // Where the chip looks for its own half of the library, before it is first used.
   Os.setenv("ADSP_LIBRARY_PATH", "$libs;/odm/lib/rfsa/adsp;/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/vendor/dsp;/system/lib/rfsa/adsp", true)
   val environment = Environment.create(mapOf(Environment.Option.DispatchLibraryDir to libs, Environment.Option.CompilerPluginLibraryDir to libs))
   try {
    val options = CompiledModel.Options(Accelerator.NPU).apply { qualcommOptions = CompiledModel.QualcommOptions(htpPerformanceMode = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST) }
    val model = CompiledModel.create(file.path, options, environment)
    return try { NpuEncoder(environment, model) } catch (e: Throwable) { model.close(); throw e }
   } catch (e: Throwable) { environment.close(); throw e }
  }

  /** The file opens on this chip and answers with numbers that follow the sound. */
  fun validate(context: Context, file: File) = open(context, file).use { npu ->
   val sound = FloatArray(128 * FRAMES) { i -> val t = i % FRAMES; if (t < 1000) kotlin.math.sin(t * 0.07f + i / FRAMES * 0.3f) else 0f }
   val out = npu.encode(sound, 1000) ?: error("الشريحة ما ردّت: ${npu.failure}")
   check((0 until 125 * 640).any { kotlin.math.abs(out[it] - out[it % 640]) > 0.01f }) { "الشريحة ترد نفس الجواب دائماً." }
  }
 }
}
