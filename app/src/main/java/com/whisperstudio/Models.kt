package com.whisperstudio

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

enum class ModelGroup(val title: String, val note: String) {
 Multilingual("متعددة اللغات", "عربي، روسي، إنجليزي و99 لغة. اختر اللغة من الإعدادات أو اتركها تلقائية."),
 Tuned("مُحسّنة للغة معيّنة", "نماذج مجتمعية مدرّبة على لغة واحدة. مصدرها مرآة مجتمعية، لذا لا توجد بصمة SHA-256 مثبّتة مسبقاً."),
 English("إنجليزي فقط", "أسرع قليلاً وأدق للإنجليزي، لكنها لا تفهم العربية أو الروسية."),
 Imported("نماذج مستوردة", "ملفات GGML ‏.bin استوردتها من جهازك.")
}
/** [sha256] null = community file without a pinned hash; GGML header is still validated. */
data class ModelSpec(val file: String, val label: String, val size: String, val group: ModelGroup = ModelGroup.Imported,
                     val note: String = "", val url: String? = null, val sha256: String? = null,
                     val language: String? = null, val recommended: Boolean = false)
data class ModelTransfer(val progress: Float = 0f,val message: String = "",val busy: Boolean = false)
object Models {
 private const val MODEL_REVISION = "5359861c739e955e79d9a303bcbc70fb988958b1"
 private const val OFFICIAL = "https://huggingface.co/ggerganov/whisper.cpp/resolve/$MODEL_REVISION/"
 private const val COMMUNITY = "https://huggingface.co/linkstar612/polyvox-whisper-ggml/resolve/main/"
 private fun official(file: String, label: String, size: String, group: ModelGroup, sha: String, note: String = "", recommended: Boolean = false) =
  ModelSpec(file, label, size, group, note, OFFICIAL + file, sha, recommended = recommended)
 val catalog=listOf(
  official("ggml-tiny-q5_1.bin","Tiny · الأسرع","~32 MB",ModelGroup.Multilingual,"818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7","للتجربة السريعة؛ دقته في العربية محدودة."),
  official("ggml-tiny-q8_0.bin","Tiny · Q8","~44 MB",ModelGroup.Multilingual,"c2085835d3f50733e2ff6e4b41ae8a2b8d8110461e18821b09a15c40c42d1cca","Tiny بدقة أرقام أعلى."),
  official("ggml-base-q5_1.bin","Base · سريع","~60 MB",ModelGroup.Multilingual,"422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898","مسودة سريعة للمقاطع الواضحة."),
  official("ggml-base-q8_0.bin","Base · Q8","~82 MB",ModelGroup.Multilingual,"c577b9a86e7e048a0b7eada054f4dd79a56bbfa911fbdacf900ac5b567cbb7d9","Base بدقة أرقام أعلى."),
  official("ggml-small-q5_1.bin","Small · متوازن","~190 MB",ModelGroup.Multilingual,"ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb","توازن جيد بين السرعة والدقة."),
  official("ggml-small-q8_0.bin","Small · Q8 · أدق قليلاً","~264 MB",ModelGroup.Multilingual,"49c8fb02b65e6049d5fa6c04f81f53b867b5ec9540406812c643f177317f779f","نفس Small بدقة أرقام أعلى؛ فرق صغير في السرعة."),
  official("ggml-medium-q5_0.bin","Medium · دقيق","~539 MB",ModelGroup.Multilingual,"19fea4b380c3a618ec4723c3eef2eb785ffba0d0538cf43f8f235e7b3b34220f","أدق من Small وأبطأ بوضوح."),
  official("ggml-medium-q8_0.bin","Medium · Q8","~823 MB",ModelGroup.Multilingual,"42a1ffcbe4167d224232443396968db4d02d4e8e87e213d3ee2e03095dea6502","Medium بأقل فقد في الدقة."),
  official("ggml-large-v3-turbo-q5_0.bin","Large v3 Turbo · Q5","~574 MB",ModelGroup.Multilingual,"394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2","دقة Large بسرعة قريبة من Medium.", recommended = true),
  official("ggml-large-v3-turbo-q8_0.bin","Large v3 Turbo · Q8","~874 MB",ModelGroup.Multilingual,"317eb69c11673c9de1e1f0d459b253999804ec71ac4c23c17ecf5fbe24e259a1","أفضل توازن للعربي والروسي على S23 Ultra إن كانت الدقة أهم من السرعة."),
  official("ggml-large-v3-q5_0.bin","Large v3 كامل · Q5 · أعلى دقة","~1.08 GB",ModelGroup.Multilingual,"d75795ecff3f83b5faa89d1900604ad8c780abd5739fae406de19f23ecd98ad1","النموذج الكامل (32 طبقة فك). الأدق للهجات والأسماء، وأبطأ من Turbo بنحو 3 إلى 5 مرات."),
  ModelSpec("ggml-coriollon-ru-turbo-q8_0.bin","Русский · Turbo مخصص للروسية","~874 MB",ModelGroup.Tuned,
   "Large v3 Turbo مدرّب على الروسية (coriollon). يضبط اللغة على الروسية تلقائياً.", COMMUNITY + "ggml-coriollon-ru-turbo-q8_0.bin", language = "ru"),
  ModelSpec("ggml-oddadmix-ar-turbo-q8_0.bin","العربية العامية · Turbo","~874 MB",ModelGroup.Tuned,
   "Large v3 Turbo مدرّب على اللهجات العربية (oddadmix). يضبط اللغة على العربية تلقائياً.", COMMUNITY + "ggml-oddadmix-ar-turbo-q8_0.bin", language = "ar"),
  official("ggml-tiny.en-q5_1.bin","Tiny.en","~32 MB",ModelGroup.English,"c77c5766f1cef09b6b7d47f21b546cbddd4157886b3b5d6d4f709e91e66c7c2b"),
  official("ggml-base.en-q5_1.bin","Base.en","~57 MB",ModelGroup.English,"4baf70dd0d7c4247ba2b81fafd9c01005ac77c2f9ef064e00dcf195d0e2fdd2f"),
  official("ggml-small.en-q5_1.bin","Small.en","~190 MB",ModelGroup.English,"bfdff4894dcb76bbf647d56263ea2a96645423f1669176f4844a1bf8e478ad30"),
  official("ggml-medium.en-q5_0.bin","Medium.en","~539 MB",ModelGroup.English,"76733e26ad8fe1c7a5bf7531a9d41917b2adc0f20f2e4f5531688a8c6cd88eb0"),
 )
 fun spec(file: String) = catalog.firstOrNull { it.file == file }
 fun isEnglishOnly(file: String) = Regex("""\.en[-.]""").containsMatchIn(file)
 /** Short display name for chips and summaries. */
 fun label(file: String) = spec(file)?.label ?: file.removePrefix("ggml-").removeSuffix(".bin")
 fun select(file: String) {
  val language = spec(file)?.language
  Sessions.update { it.copy(selectedModel = file, options = if (language != null) it.options.copy(language = language) else it.options) }
 }
 private lateinit var context: Application
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
 private val jobs=ConcurrentHashMap<String,Job>()
 private val connections=ConcurrentHashMap<String,HttpURLConnection>()
 private val mutable=MutableStateFlow<Map<String,ModelTransfer>>(emptyMap())
 val transfers=mutable.asStateFlow()
 private val local=MutableStateFlow<List<String>>(emptyList())
 val files=local.asStateFlow()
 val directory get()=File(context.filesDir,"models").apply { mkdirs() }
 private fun partFile(name: String) = File(directory, "$name.part")
 fun init(c: Application) {
  context=c
  // Download parts are kept so an interrupted download resumes; imports restart.
  directory.listFiles()?.filter { it.name.endsWith(".import") }?.forEach { it.delete() }
  refresh()
 }
 fun refresh() { local.value=directory.listFiles()?.filter { it.extension=="bin" }?.map { it.name }?.sorted()?:emptyList() }
 /** Bytes already on disk from an interrupted download. */
 fun partialBytes(name: String): Long = partFile(name).length()
 private fun state(name: String,t: ModelTransfer) = mutable.update { it+(name to t) }
 fun anyBusy() = transfers.value.values.any { it.busy }
 fun cancel(name: String) { jobs[name]?.cancel(); connections.remove(name)?.disconnect() }
 fun cancelAll() { jobs.keys.toList().forEach(::cancel) }
 fun delete(name: String) {
  if(Sessions.state.value.running) return
  require(File(name).name==name)
  cancel(name); File(directory,name).delete(); partFile(name).delete(); refresh()
  mutable.update { it - name }
  if(Sessions.state.value.selectedModel==name) Sessions.update { it.copy(selectedModel="") }
 }
 private fun validate(file: File) {
  require(file.length()>1024) { "الملف فارغ أو ناقص" }
  RandomAccessFile(file,"r").use { require(Integer.reverseBytes(it.readInt())==0x67676d6c) { "ليس نموذج whisper.cpp بصيغة GGML ‏(.bin)" } }
 }
 private fun launch(name: String, part: File, keepPart: Boolean, operation: suspend CoroutineScope.(File)->Unit) {
  if(jobs[name]?.isActive==true || File(directory,name).exists()) return
  state(name,ModelTransfer(message="جارٍ البدء",busy=true))
  // A foreground service keeps the process and network alive with the screen off.
  DownloadService.start(context)
  val job=scope.launch(start=CoroutineStart.LAZY) {
   var cancelled=false
   try {
    operation(part); ensureActive(); validate(part)
    require(part.renameTo(File(directory,name))) { "تعذّر حفظ النموذج" }
    state(name,ModelTransfer(1f,"جاهز",false)); refresh()
    if(Sessions.state.value.selectedModel.isBlank()) select(name)
   } catch(e: CancellationException) { cancelled=true; state(name,ModelTransfer(message="أُلغي")) }
   catch(e: Exception) {
    cancelled=!isActive
    val kept = if(keepPart && !cancelled && part.length()>0) " · يمكنك المتابعة من ${part.length()/1048576} MB" else ""
    state(name,ModelTransfer(message=if(cancelled) "أُلغي" else (e.message?:"فشل النقل")+kept))
   }
   finally {
    // Keep a partial download for resuming unless the user cancelled it or it is corrupt.
    if(!keepPart || cancelled || File(directory,name).exists()) part.delete()
    connections.remove(name)?.disconnect(); jobs.remove(name)
   }
  }
  jobs[name]=job; job.start()
 }

 /** Resumable download: HTTP Range continues from the bytes on disk, network
  * drops are retried with back-off, and the whole file is hashed at the end. */
 fun download(spec: ModelSpec) = launch(spec.file, partFile(spec.file), keepPart = true) { part ->
  val url=requireNotNull(spec.url) { "لا يوجد مصدر للتنزيل" }
  var failures=0
  while(true) {
   ensureActive()
   val before=part.length()
   try {
    if(fetch(url, spec.file, part)) break
   } catch(e: CancellationException) { throw e }
   catch(e: IllegalArgumentException) { throw e } // HTTP / space / checksum errors are final
   catch(e: java.io.IOException) {
    if(part.length()>before) failures=0 // progress was made; this is a fresh outage
    if(++failures>8) throw java.io.IOException("انقطع الاتصال عدة مرات. اضغط «متابعة» عند توفر الإنترنت.", e)
    val wait=minOf(30, 2 shl failures)
    for(second in wait downTo 1) {
     ensureActive()
     state(spec.file,ModelTransfer(progressOf(spec.file),"انقطع الاتصال · إعادة المحاولة بعد $second ث",true))
     delay(1000)
    }
   }
  }
  spec.sha256?.let { expected ->
   state(spec.file,ModelTransfer(1f,"التحقق من سلامة الملف…",true))
   val digest=java.security.MessageDigest.getInstance("SHA-256")
   part.inputStream().buffered(1 shl 20).use { input -> val b=ByteArray(1 shl 20); while(true) { ensureActive(); val n=input.read(b); if(n<0) break; digest.update(b,0,n) } }
   val actual=digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
   if(actual!=expected) { part.delete(); throw IllegalArgumentException("بصمة SHA-256 لا تطابق. حُذف الملف؛ أعد التنزيل.") }
  }
 }
 private val totals=ConcurrentHashMap<String,Long>()
 private fun progressOf(name: String): Float { val t=totals[name]?:return 0f; return if(t>0) partFile(name).length().toFloat()/t else 0f }

 /** One HTTP attempt. Returns true when the file is complete. */
 private fun CoroutineScope.fetch(url: String, name: String, part: File): Boolean {
  val existing=part.length()
  val connection=URL(url).openConnection() as HttpURLConnection
  connections[name]=connection
  try {
   connection.connectTimeout=20000; connection.readTimeout=45000; connection.instanceFollowRedirects=true
   connection.setRequestProperty("Accept-Encoding","identity")
   connection.setRequestProperty("User-Agent","WhisperStudio/2 (Android)")
   if(existing>0) connection.setRequestProperty("Range","bytes=$existing-")
   val code=connection.responseCode
   if(code==416 && existing>0) {
    // Already have every byte (or the part is longer than the file): let validation decide.
    return true
   }
   // Server hiccups and rate limits are retried; other HTTP errors are final.
   if(code==429 || code in 500..599) throw java.io.IOException("HTTP $code")
   require(code==200 || code==206) { "فشل التنزيل: HTTP $code" }
   val append = code==206
   val remaining=connection.contentLengthLong
   val total = when {
    append -> connection.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: (if(remaining>0) existing+remaining else -1L)
    else -> remaining
   }
   if(total>0) totals[name]=total
   val start = if(append) existing else 0L
   require(total<0 || directory.usableSpace > (total-start)+64L*1024*1024) { "المساحة الفارغة لا تكفي" }
   var done=start; var last=0L; var lastBytes=done; var lastTime=System.currentTimeMillis(); var speed=0.0
   connection.inputStream.use { input -> java.io.FileOutputStream(part, append).use { file -> file.buffered(1 shl 20).use { output ->
    val bytes=ByteArray(256*1024)
    while(true) {
     ensureActive(); val n=input.read(bytes); if(n<0) break
     output.write(bytes,0,n); done+=n
     val now=System.currentTimeMillis()
     if(now-last>300) {
      if(now-lastTime>=1000) { speed=(done-lastBytes)*1000.0/(now-lastTime); lastBytes=done; lastTime=now }
      last=now
      val mb="${done/1048576} MB" + (if(total>0) " من ${total/1048576} MB" else "") + (if(speed>0) String.format(java.util.Locale.US," · %.1f MB/ث",speed/1048576) else "")
      state(name,ModelTransfer(if(total>0) done.toFloat()/total else 0f,mb,true))
     }
    }
   } } }
   if(total>0 && done<total) throw java.io.IOException("Connection closed early")
   return true
  } finally { connections.remove(name)?.disconnect() }
 }

 fun importLocal(uri: Uri) {
  var display="imported-${System.currentTimeMillis()}.bin"
  context.contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use { if(it.moveToFirst()) display=it.getString(0) }
  val name=File(display).name.replace(Regex("[^A-Za-z0-9._-]"),"_").let { if(it.endsWith(".bin",true)) it else "$it.bin" }
  launch(name, File(directory, "$name.import"), keepPart = false) { part ->
   context.contentResolver.openInputStream(uri)?.use { input -> part.outputStream().buffered().use { out ->
    val b=ByteArray(256*1024); var total=0L; var last=0L
    while(true) { ensureActive(); val n=input.read(b); if(n<0)break; out.write(b,0,n); total+=n
     val now=System.currentTimeMillis(); if(now-last>300) { last=now; state(name,ModelTransfer(message="استيراد · ${total/1024/1024} MB",busy=true)) }
    }
   } } ?: error("تعذّر فتح الملف")
  }
 }
}
