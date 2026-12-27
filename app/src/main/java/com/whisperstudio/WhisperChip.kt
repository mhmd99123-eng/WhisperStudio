package com.whisperstudio

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.system.Os
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/** Optional SM8550 encoder; the native Whisper graph remains available on every call. */
internal class WhisperChip private constructor(val env: Environment) : AutoCloseable {
 private class Stage(val model: CompiledModel): AutoCloseable {
  private val input = model.createInputBuffer("features", "serving_default")
  private val output = model.createOutputBuffer("enc", "serving_default")
  fun run(x: FloatArray): FloatArray {
   input.writeFloat(x)
   model.run(mapOf("features" to input),mapOf("enc" to output),"serving_default")
   return output.readFloat()
  }
  override fun close() { runCatching { input.close() };runCatching { output.close() };runCatching { model.close() } }
 }
 private val stages=mutableListOf<Stage>()
 private var windows=0
 private var elapsed=0L
 private var failed=false
 @Suppress("unused") fun encode(features: FloatArray,length: Int): FloatArray? {
  if(failed || length!=3000 || features.size!=384000) return null
  return try {
   val start=SystemClock.elapsedRealtime()
   var x=features
   for((index,stage) in stages.withIndex()) {
    CrashLog.chipPhase("window ${windows+1}, stage ${index+1}")
    x=stage.run(x)
   }
   CrashLog.chipPhase("window ${windows+1}, returning to Whisper")
   check(x.size==1920000 && x.all { it.isFinite() } && x.any { kotlin.math.abs(it)>0.001f })
   windows++
   elapsed+=SystemClock.elapsedRealtime()-start
   x
  } catch(e:Exception){ failed=true;null }
 }
 fun report() = when {
  failed -> "تعذّر إكمال تسريع Whisper بعد $windows نافذة. أكمل المعالج التفريغ."
  windows==0 -> "لم تُستخدم شريحة Whisper في هذا التفريغ."
  else -> "Whisper · مسار NPU · $windows نافذة · متوسط ${elapsed/windows} ملّي ثانية للترميز"
 }
 override fun close() { CrashLog.chipPhase("closing"); stages.asReversed().forEach { it.close() };runCatching { env.close() }; CrashLog.finishChip() }
 companion object {
  private val turbo=listOf<String>("74545759c7022022c7a4a3d1ed28deab1316bb7de875309c5ca3d254f1eb24a2",
"517d9032e0234c006677099811fab4bc8f5389166943bf8bc06bb55dd43870c4",
"3701fefb36cc4b42b70c994003928c615f476226ff9f1706840efe25f4d6caff",
"ac8f2987671dca638d3ace6c14e2ada2ada8017de4a13aa00c7795fdfe54f065",
"a1f8850256d18bfe945e4dcceaa0c0cbfda1770a3ea3efa4209aa30adbe57060",
"dc8e8a3e2ff1d8df1d05f7277f1a2d13d9f3774a3a5b83146490f5a844669ee7",
"4c5aa6b775656c9a4547a71d5fe2a8a62556600e3f1e8d65f4c38ad8a650a6d0",
"22d223e80c18ec3c726a3db5279987ea92f317d5357b761d07085f69dd9c3f7d")
  private val large=listOf<String>("1a481367904bcdf9f97e2484e4ddc0deb15892d6e85abad6dcc8da4bbdf92717",
"a6b1ee13fd38a8d6bc53c0a6820d6030df4ddfb8d24c11edbafe488b611532a0",
"81f6daa2738c893cdf5c84b097717beee2729bf322580d0deab7cf49312fa9e2",
"be179d9397dfd5714070639916df3375ffd32676fcc12c8e44e62cb31c41f6bd",
"34aaa9a23dc8aa3517c0b2feccd0bf8aa70c88876ccd9fa484e9fc69bc7eeaa6",
"ccc614933b750dca854c4665096dd5c9bf7cad42b605ce4048975c987fe1ce4e",
"e9e9f217c70457306f403d0a6fcfd64a94e4cb2188263798784b3c9aa66cb984",
"a7c7de17c54d77557bf0c45488c9547c16a9153c5e1d002ba0ea8cd6b30e61d5")
  private fun hashes(full:Boolean)=if(full) large else turbo
  private fun root(c:Context,full:Boolean)=File(c.noBackupFilesDir,if(full) "full-sm8550-239" else "turbo-sm8550-239")
  fun ready(c:Context,full:Boolean)=File(root(c,full),"verified").isFile
  @Synchronized fun remove(c:Context,full:Boolean)=root(c,full).deleteRecursively()
  fun enabled(c:Context)=c.getSharedPreferences("chip239",0).getBoolean("active",false)
  fun enable(c:Context,v:Boolean){c.getSharedPreferences("chip239",0).edit().putBoolean("active",v).apply()}
  fun full(name:String)=name=="ggml-large-v3-q5_0.bin" || name=="ggml-large-v3.bin"
  fun fits(name:String)=hashes(full(name)).size==8 && (name in Models.turbo || full(name))
  @Synchronized fun install(c:Context,uri:Uri,full:Boolean) {
   val hashes=hashes(full)
   val prefix=if(full) "large" else "turbo"
   check(hashes.size==8)
   val base=root(c,full)
   check(!ready(c,full))
   val tmp=File(c.noBackupFilesDir,"turbo-import")
   tmp.deleteRecursively()
   check(tmp.mkdirs())
   try {
    val seen=mutableSetOf<Int>()
    ZipInputStream(requireNotNull(c.contentResolver.openInputStream(uri)).buffered()).use { zip ->
     while(true){
      val entry=zip.nextEntry ?: break
      val i=hashes.indices.firstOrNull { entry.name=="$prefix$it.tflite" } ?: error("اختر حزمة النموذج المطابقة")
      check(seen.add(i))
      val digest=MessageDigest.getInstance("SHA-256")
      File(tmp,"$i").outputStream().buffered().use { out ->
       var size=0L
       val buffer=ByteArray(262144)
       while(true){
        val n=zip.read(buffer)
        if(n<0) break
        size+=n
        check(size<480000000L)
        digest.update(buffer,0,n);out.write(buffer,0,n)
       }
      }
      check(digest.digest().joinToString(""){"%02x".format(it)}==hashes[i]){"ملف غير مطابق"}
     }
    }
    check(seen.size==hashes.size)
    File(tmp,"verified").writeText("239")
    check(tmp.renameTo(base))
   } finally { tmp.deleteRecursively() }
  }
  fun open(c:Context,full:Boolean):WhisperChip {
   val hashes=hashes(full)
   check(hashes.size==8)
   val memory=android.app.ActivityManager.MemoryInfo()
   c.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(memory)
   val bytes=hashes.indices.sumOf { File(root(c,full),"$it").length() }
   check(!memory.lowMemory && memory.availMem>bytes+memory.threshold+268435456L) { "الذاكرة المتاحة قليلة" }
   val libs=c.applicationInfo.nativeLibraryDir
   Os.setenv("ADSP_LIBRARY_PATH","$libs;/odm/lib/rfsa/adsp;/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/vendor/dsp;/system/lib/rfsa/adsp",true)
   val chip=WhisperChip(Environment.create(mapOf(Environment.Option.DispatchLibraryDir to libs, Environment.Option.CompilerPluginLibraryDir to libs)))
   try {
    for(i in hashes.indices) {
     CrashLog.chipPhase("load stage ${i+1}")
     val options=CompiledModel.Options(Accelerator.NPU)
     val m=CompiledModel.create(File(root(c,full),"$i").path,options,chip.env)
     try {chip.stages.add(Stage(m))}catch(e:Throwable){m.close();throw e}
    }
    CrashLog.chipPhase("ready, waiting for first window")
    return chip
   }catch(e:Throwable){chip.close();throw e}
  }
 }
}
