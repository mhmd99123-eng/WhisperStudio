package com.whisperstudio

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.withLock
import java.io.*
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

enum class ModelGroup(val title: String, val note: String) {
 Multilingual("متعددة اللغات", "عربي، روسي، إنجليزي و99 لغة. اختر اللغة من الإعدادات أو اتركها تلقائية."),
 Modern("نماذج إضافية محلية", "التحميل اختياري. كل نموذج يقرأ الصوت على الجهاز بعد تثبيت ملفاته."),
 Parakeet("Parakeet · NVIDIA", "محرك مختلف عن Whisper: أسرع بكثير، ويعطي توقيت كل كلمة من النموذج نفسه، وما يكتب كلام من الصمت. للإنجليزي والروسي و23 لغة أوروبية، بدون العربي. ما يترجم وما يستخدم قائمة الأسماء."),
 Tuned("مُحسّنة للغة معيّنة", "نماذج مجتمعية مدرّبة على لغة واحدة. مصدرها مرآة مجتمعية، لذا لا توجد بصمة SHA-256 مثبّتة مسبقاً."),
 English("إنجليزي فقط", "أسرع قليلاً وأدق للإنجليزي، لكنها لا تفهم العربية أو الروسية."),
 Assistant("المساعد الذكي · فهم السياق", "نموذج لغوي يعمل على جهازك: يقرأ الترجمة كاملة فيصحح الكلمات التي سُمعت خطأ من سياق الكلام، ويكتب ملاحظات للمترجم. لا يُستخدم للتفريغ نفسه."),
 Tools("إضافات التفريغ", "ما تفرّغ لحالها: تشتغل بعد التفريغ وتصلح أماكن معيّنة."),
 Imported("نماذج مستوردة", "ملفات GGML ‏.bin استوردتها من جهازك.")
}
/** [sha256] null = community file without a pinned hash; GGML header is still validated.
 * [browser]: the file sits in the app's own (private) GitHub releases, which the app cannot
 * download itself; it opens in the browser and is then imported (recognised by its hash). */
data class ModelSpec(val file: String, val label: String, val size: String, val group: ModelGroup = ModelGroup.Imported,
                     val note: String = "", val url: String? = null, val sha256: String? = null,
                     val language: String? = null, val recommended: Boolean = false, val browser: Boolean = false)
/** Which installed model reads again what the main one was unsure of (no Android needed, unit-tested). */
object SecondReader {
 /** Multilingual Whisper models, the most accurate first; tiny and base read worse than Ultra. */
 private val order = listOf("large-v3-turbo-q8_0","large-v3-turbo-q5_0","large-v3-turbo","large-v3","medium","small","base","tiny")
 fun whispers(installed: List<String>, o: Options): List<String> {
  val all = installed.filter { f -> Models.spec(f)?.let { it.group == ModelGroup.Multilingual && it.language == null } == true }
  return all.sortedBy { f -> if (f == o.smartModel) -1 else order.indexOfFirst { it in f }.let { if (it < 0) order.size else it } }
 }
 /** The languages the run asks for; empty when they are left to the model. */
 fun asked(o: Options): List<String> = if (o.language !in setOf("multi","auto","")) listOf(o.language) else o.languages
 fun pick(installed: List<String>, o: Options, selected: String): String? {
  o.smartModel.takeIf { it.isNotBlank() && it in installed && it != selected }?.let { return it }
  if (ModernCatalog.COHERE in installed && ModernCatalog.COHERE != selected && asked(o).all { it in ModernCatalog.cohereLanguages }) return ModernCatalog.COHERE
  return whispers(installed, o).firstOrNull { it != selected }
 }
 /** Reads stretches where nobody may be talking. Whisper writes a sentence over almost every
  * one of them (measured: music, breaths, steps), Cohere and Qwen stay silent. */
 fun readsSilence(file: String) = file == ModernCatalog.COHERE || file == ModernCatalog.QWEN
 /** Seconds of work per second of sound before the phone has measured its own. */
 fun typicalRate(file: String) = when {
  file == ModernCatalog.COHERE -> 0.4f
  ModernCatalog.get(file) != null -> 0.8f
  Models.isParakeet(file) -> 0.2f
  "turbo" in file || "medium" in file -> 1.5f
  "large" in file -> 5f
  else -> 0.5f
 }
}
data class ModelTransfer(val progress: Float = 0f,val message: String = "",val busy: Boolean = false)
object Models {
 private const val MODEL_REVISION = "5359861c739e955e79d9a303bcbc70fb988958b1"
 private const val ASSISTANT_SHA = "8cdb57cbb880d313736a9bc4e3d3d2485f145b5e19cf33783746e753e82641fc"
 private const val OFFICIAL = "https://huggingface.co/ggerganov/whisper.cpp/resolve/$MODEL_REVISION/"
 private const val COMMUNITY = "https://huggingface.co/linkstar612/polyvox-whisper-ggml/resolve/main/"
 private const val PARAKEET = "https://huggingface.co/ggml-org/parakeet-GGUF/resolve/35156454d1a39de06863303dd209fd2bed6ee079/"
 private fun official(file: String, label: String, size: String, group: ModelGroup, sha: String, note: String = "", recommended: Boolean = false) =
  ModelSpec(file, label, size, group, note, OFFICIAL + file, sha, recommended = recommended)
 val catalog=listOf(
  official("ggml-tiny-q5_1.bin","Tiny · الأسرع","~32 MB",ModelGroup.Multilingual,"818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7","للتجربة السريعة؛ دقته في العربية محدودة."),
  official("ggml-tiny-q8_0.bin","Tiny · Q8","~44 MB",ModelGroup.Multilingual,"c2085835d3f50733e2ff6e4b41ae8a2b8d8110461e18821b09a15c40c42d1cca","Tiny بدقة أرقام أعلى."),
  official("ggml-base-q5_1.bin","Base · سريع","~60 MB",ModelGroup.Multilingual,"422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898","مسودة سريعة للمقاطع الواضحة."),
  official("ggml-base-q8_0.bin","Base · Q8","~82 MB",ModelGroup.Multilingual,"c577b9a86e7e048a0b7eada054f4dd79a56bbfa911fbdacf900ac5b567cbb7d9","Base بدقة أرقام أعلى."),
  official("ggml-small-q5_1.bin","Small · متوازن","~190 MB",ModelGroup.Multilingual,"ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb","توازن جيد بين السرعة والدقة."),
  official("ggml-small.bin","Small كامل · F16","~488 MB",ModelGroup.Multilingual,"1be3a9b2063867b937e64e2ec7483364a79917e157fa98c5d94b5c1fffea987b","Small بدقته الأصلية بلا ضغط.", recommended = true),
  official("ggml-small-q8_0.bin","Small · Q8 · سريع ودقيق","~264 MB",ModelGroup.Multilingual,"49c8fb02b65e6049d5fa6c04f81f53b867b5ec9540406812c643f177317f779f","أفضل خيار للسرعة: عدة أضعاف سرعة Turbo بدقة جيدة.", recommended = true),
  official("ggml-medium-q5_0.bin","Medium · دقيق","~539 MB",ModelGroup.Multilingual,"19fea4b380c3a618ec4723c3eef2eb785ffba0d0538cf43f8f235e7b3b34220f","أبطأ بوضوح من Small. على الجوال Large v3 Turbo أدق منه وبسرعة قريبة، فهو الأفضل غالباً."),
  official("ggml-medium-q8_0.bin","Medium · Q8","~823 MB",ModelGroup.Multilingual,"42a1ffcbe4167d224232443396968db4d02d4e8e87e213d3ee2e03095dea6502","Medium بأقل فقد في الدقة."),
  official("ggml-large-v3-turbo-q5_0.bin","Large v3 Turbo · Q5","~574 MB",ModelGroup.Multilingual,"394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2","دقة Large بسرعة قريبة من Medium.", recommended = true),
  official("ggml-large-v3-turbo-q8_0.bin","Large v3 Turbo · Q8","~874 MB",ModelGroup.Multilingual,"317eb69c11673c9de1e1f0d459b253999804ec71ac4c23c17ecf5fbe24e259a1","أفضل توازن للعربي والروسي على S23 Ultra إن كانت الدقة أهم من السرعة."),
  official("ggml-large-v3-q5_0.bin","Large v3 كامل · Q5 · أعلى دقة","~1.08 GB",ModelGroup.Multilingual,"d75795ecff3f83b5faa89d1900604ad8c780abd5739fae406de19f23ecd98ad1","النموذج الكامل (32 طبقة فك). الأدق للهجات والأسماء، وأبطأ من Turbo بنحو 3 إلى 5 مرات."),
  ModelSpec("ggml-coriollon-ru-turbo-q8_0.bin","Русский · Turbo مخصص للروسية","~874 MB",ModelGroup.Tuned,
   "Large v3 Turbo مدرّب على الروسية (coriollon). يضبط اللغة على الروسية تلقائياً.", COMMUNITY + "ggml-coriollon-ru-turbo-q8_0.bin", language = "ru"),
  ModelSpec("ggml-oddadmix-ar-turbo-q8_0.bin","العربية العامية · Turbo","~874 MB",ModelGroup.Tuned,
   "Large v3 Turbo مدرّب على اللهجات العربية (oddadmix). يضبط اللغة على العربية تلقائياً.", COMMUNITY + "ggml-oddadmix-ar-turbo-q8_0.bin", language = "ar"),
  ModelSpec("ggml-parakeet-tdt-0.6b-v3-q8_0.bin","Parakeet TDT v3 · Q8","~669 MB",ModelGroup.Parakeet,
   "الأفضل للإنجليزي: أدق من Whisper Large v3 فيه، وأسرع من Turbo بكثير، والتوقيت مضبوط على كل كلمة. (CC-BY-4.0)",
   PARAKEET + "ggml-parakeet-tdt-0.6b-v3-q8_0.bin", "4d64e9e96c2792186d072fde0034df0ad670cf680a2f53069052ead827fd600e", recommended = true),
  // Moondream's post-train of v3 (same architecture), converted with whisper.cpp's own Parakeet
  // converter (which reproduces ggml-org's v3 file byte for byte) and quantized to Q8_0.
  ModelSpec("ggml-parakeet-ultra-q8_0.bin","Parakeet Ultra · Q8","~669 MB",ModelGroup.Parakeet,
   "نسخة مطوّرة من Parakeet v3 (Moondream) بنفس السرعة. في اختباري: أخطاء أقل في الكلام الواضح والواطي والبعيد والضجيج والموسيقى، ومثله تقريباً مع الريح. يمكن تنزيله داخل التطبيق. (CC-BY-4.0)",
   "https://github.com/mhmd99123-eng/WhisperStudio/releases/download/models/ggml-parakeet-ultra-q8_0.bin",
   "fa28ec8c6afd9893da9829ec9f2fa908a60bc0fbebd37fd60bbd2f0953076fb2", recommended = true),
  official("ggml-tiny.en-q5_1.bin","Tiny.en","~32 MB",ModelGroup.English,"c77c5766f1cef09b6b7d47f21b546cbddd4157886b3b5d6d4f709e91e66c7c2b"),
  official("ggml-base.en-q5_1.bin","Base.en","~57 MB",ModelGroup.English,"4baf70dd0d7c4247ba2b81fafd9c01005ac77c2f9ef064e00dcf195d0e2fdd2f"),
  official("ggml-small.en-q5_1.bin","Small.en","~190 MB",ModelGroup.English,"bfdff4894dcb76bbf647d56263ea2a96645423f1669176f4844a1bf8e478ad30"),
  official("ggml-medium.en-q5_0.bin","Medium.en","~539 MB",ModelGroup.English,"76733e26ad8fe1c7a5bf7531a9d41917b2adc0f20f2e4f5531688a8c6cd88eb0"),
  ModelSpec(Assistant.MODEL,"Qwen3 4B Instruct · المساعد الذكي","~2.5 GB",ModelGroup.Assistant,
   "يفهم العربية واللهجات و100+ لغة. يحتاج نحو 3.5 GB من الذاكرة أثناء العمل. (Apache-2.0)",
   "https://huggingface.co/lmstudio-community/Qwen3-4B-Instruct-2507-GGUF/resolve/main/Qwen3-4B-Instruct-2507-Q4_K_M.gguf", ASSISTANT_SHA, recommended = true),
 )
 /** Language models (GGUF) for the assistant, never offered as transcription models. */
 fun isAssistant(file: String) = file.endsWith(".gguf")
 fun spec(file: String) = catalog.firstOrNull { it.file == file } ?: ModernCatalog.get(file)?.spec
 fun isEnglishOnly(file: String) = file==ModernCatalog.MOON_EN || Regex("""\.en[-.]""").containsMatchIn(file)
 /** Parakeet (NVIDIA TDT) files run on their own engine. */
 fun isParakeet(file: String) = file.contains("parakeet")
 /** Languages Parakeet TDT v3 understands (it picks among them itself). */
 val parakeetLanguages = setOf("bg","hr","cs","da","nl","en","et","fi","fr","de","el","hu","it","lv","lt","mt","pl","pt","ro","sk","sl","es","sv","ru","uk")
 /** Display name for lists and notifications. */
 fun label(file: String) = spec(file)?.label ?: file.removePrefix("ggml-").removeSuffix(".bin")
 /** Compact technical name for chips, e.g. "large-v3-turbo-q5_0". */
 fun shortLabel(file: String) = file.removePrefix("ggml-").removeSuffix(".bin")
 /** Large v3 Turbo, best first: the default for refinement and smart transcription. */
 val turbo = listOf("ggml-large-v3-turbo-q8_0.bin", "ggml-large-v3-turbo-q5_0.bin", "ggml-large-v3-turbo.bin")
 const val ULTRA = "ggml-parakeet-ultra-q8_0.bin"
 /** The second reader of smart transcription after a run with [selected]: the one the user chose,
  * else Cohere (when it reads every language asked for), else the best multilingual Whisper
  * installed, Turbo first. Never the model of the run itself. One choice for the hint on the
  * screen and for the run (2.32-2.34 said Turbo and ran Small). */
 /** The quick review's reader, when this run gets one: Ultra, a language Cohere knows, and Cohere installed. */
 fun quickReader(o: Options, selected: String): String? = ModernCatalog.COHERE.takeIf {
  o.quickCheck && o.quality > 0 && !o.translate && selected.contains("parakeet-ultra", ignoreCase = true) && it in files.value && SecondReader.asked(o).all { l -> l in ModernCatalog.cohereLanguages } }
 fun smartModel(o: Options, selected: String): String? {
  val pick=SecondReader.pick(files.value, o, selected)
  // Never silently fall back to a large Whisper in full-track mode.
  if(o.readsTrack(selected) && pick!=o.smartModel && pick?.contains("large",ignoreCase=true)==true) return null
  return pick
 }
 /** The best multilingual Whisper installed (a locked language needs one, Parakeet has no lock). */
 fun multilingualWhisper(o: Options): String? = SecondReader.whispers(files.value, o).firstOrNull()
 fun select(file: String) {
  val language = spec(file)?.language
  Sessions.update { it.copy(selectedModel = file, options = if (language != null) it.options.copy(language = language) else it.options) }
 }
 private lateinit var context: Application
 val app: Application get() = context
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
 private val jobs=ConcurrentHashMap<String,Job>()
 private val connections=ConcurrentHashMap<String,HttpURLConnection>()
 private val mutable=MutableStateFlow<Map<String,ModelTransfer>>(emptyMap())
 val transfers=mutable.asStateFlow()
 private val local=MutableStateFlow<List<String>>(emptyList())
 val files=local.asStateFlow()
 private val languageModels=MutableStateFlow<List<String>>(emptyList())
 private val installedTools=MutableStateFlow<List<String>>(emptyList())
 /** Installed helpers ([ModernCatalog.tools]). */
 val tools=installedTools.asStateFlow()
 /** Installed assistant models (.gguf). */
 val assistants=languageModels.asStateFlow()
 val directory get()=File(context.filesDir,"models").apply { mkdirs() }
 private fun partFile(name: String) = File(directory, "$name.part")
 private fun stateFile(name: String) = File(directory, "$name.segments")
 fun init(c: Application) {
  context=c
  // Download parts are kept so an interrupted download resumes; imports restart.
  directory.listFiles()?.filter { it.name.endsWith(".import") || it.name.endsWith(".pack-part") }?.forEach { it.deleteRecursively() }
  refresh()
  if (Sessions.state.value.selectedModel.isBlank() && ULTRA in files.value) select(ULTRA)
 }
 fun refresh() {
  local.value=directory.listFiles()?.filter { (it.isFile && it.extension=="bin") || (!ModernCatalog.isTool(it.name) && ModernCatalog.get(it.name)?.installed(it)==true) }
   ?.map { it.name }?.sorted() ?: emptyList()
  installedTools.value=ModernCatalog.tools.filter { it.installed(File(directory,it.spec.file)) }.map { it.spec.file }
  languageModels.value=directory.listFiles()?.filter { it.extension=="gguf" }?.map { it.name }?.sorted()?:emptyList()
 }
 /** Bytes already on disk from an interrupted download. */
 fun partialBytes(name: String): Long = partFile(name).length()
 private fun state(name: String,t: ModelTransfer) = mutable.update { it+(name to t) }
 fun anyBusy() = transfers.value.values.any { it.busy }
 fun cancel(name: String) {
  jobs[name]?.cancel()
  connections.keys.filter { it == name || it.startsWith("$name#") }.forEach { connections.remove(it)?.disconnect() }
 }
 fun cancelAll() { jobs.keys.toList().forEach(::cancel) }
 fun delete(name: String) {
  if(Sessions.state.value.running) return
  require(File(name).name==name)
  cancel(name)
  if(ModernCatalog.get(name)!=null) File(directory,name).deleteRecursively() else File(directory,name).delete()
  partFile(name).delete(); stateFile(name).delete(); refresh()
  mutable.update { it - name }
  if(Sessions.state.value.selectedModel==name) Sessions.update { it.copy(selectedModel="") }
 }
 private fun validate(file: File, gguf: Boolean = false) {
  require(file.length()>1024) { "الملف فارغ أو ناقص" }
  RandomAccessFile(file,"r").use {
   if(gguf) require(it.readInt()==0x47475546) { "ليس نموذجاً لغوياً بصيغة GGUF" }
   else require(Integer.reverseBytes(it.readInt())==0x67676d6c) { "ليس نموذج whisper.cpp بصيغة GGML ‏(.bin)" }
  }
 }
 private fun launch(name: String, part: File, keepPart: Boolean, target: () -> String = { name }, operation: suspend CoroutineScope.(File)->Unit) {
  if(jobs[name]?.isActive==true || File(directory,name).exists()) return
  state(name,ModelTransfer(message="جارٍ البدء",busy=true))
  // A foreground service keeps the process and network alive with the screen off.
  DownloadService.start(context)
  val job=scope.launch(start=CoroutineStart.LAZY) {
   var cancelled=false
   try {
    operation(part); ensureActive(); validate(part, isAssistant(name))
    val final=target()
    require(!File(directory,final).exists()) { "النموذج موجود مسبقاً" }
    require(part.renameTo(File(directory,final))) { "تعذّر حفظ النموذج" }
    state(name,ModelTransfer(1f,"جاهز",false)); refresh()
    if(Sessions.state.value.selectedModel.isBlank() && !isAssistant(final)) select(final)
   } catch(e: CancellationException) { cancelled=true; state(name,ModelTransfer(message="أُلغي")) }
   catch(e: Exception) {
    cancelled=!isActive
    val kept = if(keepPart && !cancelled && part.length()>0) " · يمكنك المتابعة من ${part.length()/1048576} MB" else ""
    state(name,ModelTransfer(message=if(cancelled) "أُلغي" else (e.message?:"فشل النقل")+kept))
   }
   finally {
    // Keep a partial download for resuming unless the user cancelled it or it is corrupt.
    if(!keepPart || cancelled || File(directory,name).exists()) { part.delete(); stateFile(name).delete() }
    connections.remove(name)?.disconnect(); jobs.remove(name)
   }
  }
  jobs[name]=job; job.start()
 }

 /** Fast, resumable download. Large files are fetched as four parallel HTTP
  * Range segments (a single CDN stream is often capped well below the line
  * speed); each segment resumes on its own after a drop, and progress is
  * persisted so even a killed app continues where it stopped. The whole file is
  * hashed at the end. Servers without Range support fall back to one stream. */
 fun download(spec: ModelSpec) {
  val pack=ModernCatalog.get(spec.file)
  if(pack==null) downloadSingle(spec) else downloadPack(pack)
 }

 /** Shown when the app's page on GitHub is private: the browser, signed in, still opens it. */
 private const val PRIVATE_PAGE = "التطبيق ما قدر ينزّل الملف بنفسه (صفحة التطبيق في GitHub خاصة). استخدم «تنزيل بالمتصفح» ثم «استيراد الملف»."
 private fun CoroutineScope.sha256(file: File): String {
  val digest=java.security.MessageDigest.getInstance("SHA-256")
  file.inputStream().use { input -> val b=ByteArray(1 shl 20); while(true) { ensureActive(); val n=input.read(b); if(n<0) break; digest.update(b,0,n) } }
  return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
 }
 private fun CoroutineScope.copyImport(name: String, uri: Uri, dest: File) {
  stateFile(name).delete()
  context.contentResolver.openInputStream(uri)?.use { input -> dest.outputStream().buffered().use { out ->
   val b=ByteArray(256*1024); var total=0L; var last=0L
   while(true) { ensureActive(); val n=input.read(b); if(n<0) break; out.write(b,0,n); total+=n
    val now=System.currentTimeMillis(); if(now-last>300) { last=now; state(name,ModelTransfer(message="استيراد · ${total/1024/1024} MB",busy=true)) } }
  } } ?: error("تعذّر فتح الملف")
 }

 /** [import]: the pack's one file, already on the phone, instead of a download. */
 private fun downloadPack(pack: ModernCatalog.Pack, import: Uri? = null) {
  val key=pack.spec.file
  val single=pack.single
  val part=partFile(key)
  if(jobs[key]?.isActive==true || pack.installed(File(directory,key))) return
  val staging=File(directory,"$key.pack-part")
  state(key,ModelTransfer(message="جارٍ البدء",busy=true))
  DownloadService.start(context)
  val job=scope.launch(start=CoroutineStart.LAZY) {
   try {
    staging.deleteRecursively()
    check(staging.mkdirs()) { "تعذّر تجهيز مساحة النموذج" }
    val needs=pack.size + if(pack.contents.isNotEmpty()) 1_100_000_000L else 0L
    require(directory.usableSpace+partFile(key).length()>needs) { "المساحة المتاحة غير كافية لتنزيل النموذج وفكّه" }
    if(single!=null) {
     if(import!=null) copyImport(key,import,part) else {
      state(key,ModelTransfer(progressOf(key),"الاتصال بالخادم…",true))
      val total=try { retrying(key) { probe(single.url,key) } } catch(e: IllegalArgumentException) { throw if("404" in e.message.orEmpty()) IllegalStateException(PRIVATE_PAGE) else e }
      if(total>0) segmented(single.url,key,part,total) else sequential(single.url,key,part)
     }
     state(key,ModelTransfer(1f,"التحقق من سلامة الملف…",true))
     if(part.length()!=single.bytes || sha256(part)!=single.sha) { part.delete();stateFile(key).delete();error("الملف ناقص أو تالف (البصمة لا تطابق). نزّله من جديد.") }
     check(part.renameTo(File(staging,single.path))) { "تعذّر تجهيز مساحة النموذج" }
    }
    var downloaded=0L
    if(single==null) for(asset in pack.assets) {
     ensureActive()
     val dest=File(staging,asset.path)
     val digest=java.security.MessageDigest.getInstance("SHA-256")
     var consumed=0L
     var last=-1
     val connection=URI(asset.url).toURL().openConnection() as HttpURLConnection
     connection.connectTimeout=25_000;connection.readTimeout=40_000
     connection.setRequestProperty("User-Agent","WhisperStudio/2.33 Android")
     connections[key]=connection
     try {
      connection.inputStream.buffered().use { input -> dest.outputStream().buffered().use { out ->
       val buffer=ByteArray(256*1024)
       while(true) {
        ensureActive()
        val n=input.read(buffer)
        if(n<0) break
        consumed+=n
        require(consumed<=asset.bytes) { "حجم الملف أكبر من المتوقع" }
        digest.update(buffer,0,n);out.write(buffer,0,n)
        val percent=((downloaded+consumed)*100/pack.size).toInt()
        if(percent!=last) { last=percent;state(key,ModelTransfer(percent/100f,"تنزيل · $percent%",true)) }
       }
      } }
     } finally { connections.remove(key);connection.disconnect() }
     val sha=digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
     require(consumed==asset.bytes && sha==asset.sha) { "تعذّر التحقق من ${asset.path}" }
     downloaded+=consumed
    }
    if(pack.contents.isNotEmpty()) {
     state(key,ModelTransfer(1f,"فك الحزمة والتحقق منها",true))
     val archive=File(staging,pack.assets.single().path)
     val written=mutableSetOf<String>()
     val plain=archive.inputStream().buffered()
     val tar=if(single!=null) plain else org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream(plain)
     org.apache.commons.compress.archivers.tar.TarArchiveInputStream(tar).use { input ->
      while(true) {
       ensureActive()
       val entry=input.nextEntry ?: break
       val name=entry.name.substringAfter('/')
       if(name !in pack.contents || !entry.isFile || !written.add(name)) continue
       val dest=File(staging,name)
       dest.parentFile?.mkdirs()
       dest.outputStream().buffered().use { out ->
        val buffer=ByteArray(256*1024)
        while(true) { ensureActive();val n=input.read(buffer);if(n<0) break;out.write(buffer,0,n) }
       }
      }
     }
     check(written==pack.contents) { "ملفات الحزمة ناقصة" }
     archive.delete()
    }
    state(key,ModelTransfer(1f,"اختبار تشغيل النموذج على جهازك",true))
    TranscriptionService.engineLock.withLock {
     ensureActive()
     val memory=android.app.ActivityManager.MemoryInfo().also {
      context.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it)
     }
     require(!memory.lowMemory) { "الذاكرة منخفضة. أغلق التطبيقات الأخرى وأعد المحاولة." }
     ModernAsr.validate(key,staging,context.assets)
    }
    ensureActive()
    File(staging,".verified").writeText(pack.assets.joinToString("\n"){ it.sha })
    val installed=File(directory,key)
    if(installed.isDirectory && !pack.installed(installed)) installed.deleteRecursively()
    check(staging.renameTo(installed)) { "تعذّر تثبيت ملفات النموذج" }
    refresh()
    state(key,ModelTransfer(1f,"جاهز",false))
   } catch(e: CancellationException) {
    part.delete();stateFile(key).delete()
    state(key,ModelTransfer(message="أُلغي"))
   } catch(e: LinkageError) {
    state(key,ModelTransfer(message="مكتبة النموذج غير متوافقة مع هذا الجهاز"))
   } catch(e: Exception) {
    state(key,ModelTransfer(message=if(isActive) e.message ?: "فشل التنزيل" else "أُلغي"))
   } finally {
    staging.deleteRecursively();jobs.remove(key);connections.remove(key)?.disconnect()
   }
  }
  jobs[key]=job;job.start()
 }

 private fun downloadSingle(spec: ModelSpec) = launch(spec.file, partFile(spec.file), keepPart = true) { part ->
  val url=requireNotNull(spec.url) { "لا يوجد مصدر للتنزيل" }
  state(spec.file,ModelTransfer(progressOf(spec.file),"الاتصال بالخادم…",true))
  val total=retrying(spec.file) { probe(url, spec.file) }
  if(total>0) segmented(url, spec.file, part, total) else sequential(url, spec.file, part)
  spec.sha256?.let { expected ->
   state(spec.file,ModelTransfer(1f,"التحقق من سلامة الملف…",true))
   val digest=java.security.MessageDigest.getInstance("SHA-256")
   part.inputStream().buffered(1 shl 20).use { input -> val b=ByteArray(1 shl 20); while(true) { ensureActive(); val n=input.read(b); if(n<0) break; digest.update(b,0,n) } }
   val actual=digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
   if(actual!=expected) { part.delete(); stateFile(spec.file).delete(); throw IllegalArgumentException("بصمة SHA-256 لا تطابق. حُذف الملف؛ أعد التنزيل.") }
  }
 }

 /** Retries network failures with back-off; HTTP/space/checksum errors are final. */
 private suspend fun <T> CoroutineScope.retrying(name: String, progress: () -> Boolean = { false }, block: () -> T): T {
  var failures=0
  while(true) {
   ensureActive()
   try { return block() }
   catch(e: CancellationException) { throw e }
   catch(e: IllegalArgumentException) { throw e }
   catch(e: java.io.IOException) {
    if(!isActive) throw CancellationException()
    if(progress()) failures=0
    if(++failures>10) throw java.io.IOException("انقطع الاتصال عدة مرات. اضغط «متابعة» عند توفر الإنترنت.", e)
    val wait=minOf(30, 1 shl failures)
    for(second in wait downTo 1) {
     ensureActive()
     state(name,ModelTransfer(progressOf(name),"انقطع الاتصال · إعادة المحاولة بعد $second ث",true))
     delay(1000)
    }
   }
  }
 }

 private fun open(url: String, key: String, range: String?): HttpURLConnection {
  val connection=URL(url).openConnection() as HttpURLConnection
  connections[key]=connection
  connection.connectTimeout=20000; connection.readTimeout=45000; connection.instanceFollowRedirects=true
  connection.setRequestProperty("Accept-Encoding","identity")
  connection.setRequestProperty("User-Agent","WhisperStudio/2 (Android)")
  if(range!=null) connection.setRequestProperty("Range","bytes=$range")
  return connection
 }
 private fun check(code: Int) {
  if(code==429 || code in 500..599) throw java.io.IOException("HTTP $code")
  require(code==200 || code==206) { "فشل التنزيل: HTTP $code" }
 }

 /** Total size if the server honours Range requests, otherwise -1. */
 private fun probe(url: String, name: String): Long {
  val connection=open(url, "$name#probe", "0-0")
  try {
   val code=connection.responseCode
   check(code)
   val total = if(code==206) connection.getHeaderField("Content-Range")?.substringAfter('/')?.toLongOrNull() ?: -1L else -1L
   if(total>0) totals[name]=total
   return total
  } finally { connections.remove("$name#probe")?.disconnect() }
 }

 private class Segment(val start: Long, val end: Long, done: Long) {
  val done=java.util.concurrent.atomic.AtomicLong(done)
  val length get()=end-start+1
 }

 private suspend fun CoroutineScope.segmented(url: String, name: String, part: File, total: Long) {
  val count = if(total < 48L*1024*1024) 1 else 4
  val state=stateFile(name)
  val segments = loadSegments(state, total, count) ?: run {
   // No state file: an older single-stream part holds valid bytes from 0.
   val contiguous = if(part.length() in 1 until total) part.length() else 0L
   val size=(total+count-1)/count
   (0 until count).map { i ->
    val start=i*size; val end=minOf(total, start+size)-1
    Segment(start, end, (contiguous-start).coerceIn(0, end-start+1))
   }
  }
  val missing = total - segments.sumOf { it.done.get() }
  require(directory.usableSpace > missing + 64L*1024*1024) { "المساحة الفارغة لا تكفي" }
  java.io.RandomAccessFile(part,"rw").use { file ->
   if(file.length()!=total) file.setLength(total)
   val channel=file.channel
   try {
    coroutineScope {
     val workers = segments.mapIndexed { index, segment ->
      launch(Dispatchers.IO) {
       if(segment.done.get()>=segment.length) return@launch
       var before=segment.done.get()
       retrying(name, progress = { (segment.done.get()>before).also { before=segment.done.get() } }) {
        fetchSegment(url, "$name#$index", segment, channel)
       }
      }
     }
     // Progress, speed, time left, and a resumable checkpoint once a second.
     val reporter = launch {
      var lastBytes=segments.sumOf { it.done.get() }; var lastTime=System.currentTimeMillis(); var speed=0.0; var tick=0
      while(isActive) {
       delay(500)
       val done=segments.sumOf { it.done.get() }
       val now=System.currentTimeMillis()
       val instant=(done-lastBytes)*1000.0/maxOf(1, now-lastTime)
       speed = if(speed==0.0) instant else speed*0.8+instant*0.2
       lastBytes=done; lastTime=now
       val left = if(speed>1) ((total-done)/speed).toLong() else -1
       state(name,ModelTransfer(done.toFloat()/total, "${done/1048576} من ${total/1048576} MB" +
        (if(speed>1) String.format(java.util.Locale.US," · %.1f MB/ث",speed/1048576) else "") +
        (if(left>=0) " · متبقٍ ${duration(left)}" else ""), true))
       if(++tick%2==0) saveSegments(state, total, segments)
      }
     }
     workers.joinAll()
     reporter.cancel()
    }
   } finally { saveSegments(state, total, segments) }
  }
  state.delete()
 }

 private fun CoroutineScope.fetchSegment(url: String, key: String, segment: Segment, channel: java.nio.channels.FileChannel) {
  val from=segment.start+segment.done.get()
  if(from>segment.end) return
  val connection=open(url, key, "$from-${segment.end}")
  try {
   val code=connection.responseCode
   check(code)
   if(code!=206) throw java.io.IOException("Range ignored")
   connection.inputStream.use { input ->
    val bytes=ByteArray(128*1024)
    while(true) {
     ensureActive()
     val n=input.read(bytes); if(n<0) break
     val buffer=java.nio.ByteBuffer.wrap(bytes,0,minOf(n.toLong(), segment.length-segment.done.get()).toInt())
     var at=segment.start+segment.done.get()
     while(buffer.hasRemaining()) at+=channel.write(buffer, at)
     segment.done.set(at-segment.start)
     if(segment.done.get()>=segment.length) break
    }
   }
   if(segment.done.get()<segment.length) throw java.io.IOException("Connection closed early")
  } finally { connections.remove(key)?.disconnect() }
 }

 private fun loadSegments(file: File, total: Long, count: Int): List<Segment>? = runCatching {
  val lines=file.readLines().filter { it.isNotBlank() }
  if(lines.firstOrNull()?.toLongOrNull()!=total) return null
  val segments=lines.drop(1).map { line -> val (a,b,c)=line.split(',').map(String::toLong); Segment(a,b,c) }
  if(segments.isEmpty() || segments.first().start!=0L || segments.last().end!=total-1) null else segments
 }.getOrNull()?.takeIf { it.size==count }

 private fun saveSegments(file: File, total: Long, segments: List<Segment>) = runCatching {
  val temp=File(file.path+".tmp")
  temp.writeText(buildString { appendLine(total); segments.forEach { appendLine("${it.start},${it.end},${it.done.get()}") } })
  temp.renameTo(file)
 }

 private suspend fun CoroutineScope.sequential(url: String, name: String, part: File) {
  var before=part.length()
  retrying(name, progress = { (part.length()>before).also { before=part.length() } }) { fetch(url, name, part) }
 }

 fun duration(seconds: Long): String = when {
  seconds < 60 -> "$seconds ث"
  seconds < 3600 -> "${(seconds+30)/60} د"
  else -> "${seconds/3600} س ${(seconds%3600)/60} د"
 }

 private val totals=ConcurrentHashMap<String,Long>()
 private fun progressOf(name: String): Float { val t=totals[name]?:return 0f; return if(t>0) partFile(name).length().toFloat()/t else 0f }

 /** One single-stream HTTP attempt. Returns true when the file is complete. */
 private fun CoroutineScope.fetch(url: String, name: String, part: File): Boolean {
  val existing=part.length()
  val connection=open(url, name, if(existing>0) "$existing-" else null)
  try {
   val code=connection.responseCode
   if(code==416 && existing>0) {
    // Already have every byte (or the part is longer than the file): let validation decide.
    return true
   }
   check(code)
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
  ModernCatalog.tools.firstOrNull { display.startsWith(it.spec.file) }?.let { return downloadPack(it,uri) }
  val name=File(display).name.replace(Regex("[^A-Za-z0-9._-]"),"_").let { if(it.endsWith(".bin",true) || it.endsWith(".gguf",true)) it else "$it.bin" }
  var known: String? = null
  launch(name, File(directory, "$name.import"), keepPart = false, target = { known ?: name }) { part ->
   val digest=java.security.MessageDigest.getInstance("SHA-256")
   context.contentResolver.openInputStream(uri)?.use { input -> part.outputStream().buffered().use { out ->
    val b=ByteArray(256*1024); var total=0L; var last=0L
    while(true) { ensureActive(); val n=input.read(b); if(n<0)break; out.write(b,0,n); digest.update(b,0,n); total+=n
     val now=System.currentTimeMillis(); if(now-last>300) { last=now; state(name,ModelTransfer(message="استيراد · ${total/1024/1024} MB",busy=true)) }
    }
   } } ?: error("تعذّر فتح الملف")
   // A catalog file keeps its own name (the browser may have renamed it); a damaged copy of one is refused.
   val actual=digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
   known = catalog.firstOrNull { it.sha256 == actual }?.file
   val expected = catalog.firstOrNull { it.file == name }?.sha256
   require(known != null || expected == null) { "الملف ناقص أو تالف (البصمة لا تطابق). نزّله من جديد." }
  }
 }
}
