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
  official("ggml-base-q5_1.bin","Base · سريع","~60 MB",ModelGroup.Multilingual,"422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898","مسودة سريعة للمقاطع الواضحة."),
  official("ggml-small-q5_1.bin","Small · متوازن","~190 MB",ModelGroup.Multilingual,"ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb","توازن جيد بين السرعة والدقة."),
  official("ggml-medium-q5_0.bin","Medium · دقيق","~539 MB",ModelGroup.Multilingual,"19fea4b380c3a618ec4723c3eef2eb785ffba0d0538cf43f8f235e7b3b34220f","أدق من Small وأبطأ بوضوح."),
  official("ggml-large-v3-turbo-q5_0.bin","Large v3 Turbo · Q5","~574 MB",ModelGroup.Multilingual,"394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2","دقة Large بسرعة قريبة من Medium.", recommended = true),
  official("ggml-large-v3-turbo-q8_0.bin","Large v3 Turbo · Q8 · أعلى دقة","~874 MB",ModelGroup.Multilingual,"317eb69c11673c9de1e1f0d459b253999804ec71ac4c23c17ecf5fbe24e259a1","أفضل خيار للعربي والروسي على S23 Ultra إن كانت الدقة أهم من السرعة."),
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
 fun init(c: Application) { context=c; directory.listFiles()?.filter { it.extension=="part" }?.forEach { it.delete() }; refresh() }
 fun refresh() { local.value=directory.listFiles()?.filter { it.extension=="bin" }?.map { it.name }?.sorted()?:emptyList() }
 private fun state(name: String,t: ModelTransfer) = mutable.update { it+(name to t) }
 fun cancel(name: String) { jobs[name]?.cancel(); connections.remove(name)?.disconnect() }
 fun delete(name: String) {
  if(Sessions.state.value.running) return
  require(File(name).name==name)
  cancel(name); File(directory,name).delete(); refresh()
  if(Sessions.state.value.selectedModel==name) Sessions.update { it.copy(selectedModel="") }
 }
 private fun validate(file: File) {
  require(file.length()>1024) { "الملف فارغ أو ناقص" }
  RandomAccessFile(file,"r").use { require(Integer.reverseBytes(it.readInt())==0x67676d6c) { "ليس نموذج whisper.cpp بصيغة GGML ‏(.bin)" } }
 }
 private fun launch(name: String, operation: suspend CoroutineScope.(File)->Unit) {
  if(jobs[name]?.isActive==true || File(directory,name).exists()) return
  state(name,ModelTransfer(message="جارٍ البدء",busy=true))
  val job=scope.launch(start=CoroutineStart.LAZY) {
   val part=File(directory,"$name.part")
   try {
    operation(part); ensureActive(); validate(part)
    require(part.renameTo(File(directory,name))) { "تعذّر حفظ النموذج" }
    state(name,ModelTransfer(1f,"جاهز",false)); refresh()
    if(Sessions.state.value.selectedModel.isBlank()) select(name)
   } catch(e: CancellationException) { state(name,ModelTransfer(message="أُلغي")) }
   catch(e: Exception) { state(name,ModelTransfer(message=if(!isActive) "أُلغي" else e.message?:"فشل النقل")) }
   finally { part.delete(); connections.remove(name)?.disconnect(); jobs.remove(name) }
  }
  jobs[name]=job; job.start()
 }
 fun download(spec: ModelSpec) = launch(spec.file) { part ->
  val connection=URL(requireNotNull(spec.url) { "No download source" }).openConnection() as HttpURLConnection
  connections[spec.file]=connection
  connection.connectTimeout=30000; connection.readTimeout=30000; connection.instanceFollowRedirects=true
  connection.connect()
  require(connection.responseCode==200) { "فشل التنزيل: HTTP ${connection.responseCode}" }
  val length=connection.contentLengthLong
  require(length<0 || directory.usableSpace>length+32L*1024*1024) { "المساحة الفارغة لا تكفي" }
  val digest=java.security.MessageDigest.getInstance("SHA-256")
  var total=0L; var last=0L
  connection.inputStream.use { input -> part.outputStream().buffered().use { output ->
   val bytes=ByteArray(256*1024)
   while(true) { ensureActive(); val n=input.read(bytes); if(n<0) break; output.write(bytes,0,n); digest.update(bytes,0,n); total+=n
    val now=System.currentTimeMillis()
    if(now-last>150) { last=now; state(spec.file,ModelTransfer(if(length>0)total.toFloat()/length else 0f,"${total/1024/1024} MB" + (if(length>0) " من ${length/1024/1024} MB" else ""),true)) }
   }
  } }
  require(length<=0 || total==length) { "انقطع التنزيل قبل اكتماله" }
  val actual=digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
  spec.sha256?.let { expected -> require(actual==expected) { "بصمة SHA-256 لا تطابق. ربما تغيّر الملف في المصدر؛ لا تستخدم هذا التنزيل." } }
 }
 fun importLocal(uri: Uri) {
  var display="imported-${System.currentTimeMillis()}.bin"
  context.contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use { if(it.moveToFirst()) display=it.getString(0) }
  val name=File(display).name.replace(Regex("[^A-Za-z0-9._-]"),"_").let { if(it.endsWith(".bin",true)) it else "$it.bin" }
  launch(name) { part ->
   context.contentResolver.openInputStream(uri)?.use { input -> part.outputStream().buffered().use { out ->
    val b=ByteArray(256*1024); var total=0L
    while(true) { ensureActive(); val n=input.read(b); if(n<0)break; out.write(b,0,n); total+=n
     state(name,ModelTransfer(message="استيراد · ${total/1024/1024} MB",busy=true))
    }
   } } ?: error("تعذّر فتح الملف")
  }
 }
}
