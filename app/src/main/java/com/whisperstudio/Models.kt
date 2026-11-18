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

data class ModelSpec(val file: String,val label: String,val size: String)
data class ModelTransfer(val progress: Float = 0f,val message: String = "",val busy: Boolean = false)
object Models {
 private const val MODEL_REVISION = "5359861c739e955e79d9a303bcbc70fb988958b1"
 private val sha256=mapOf(
  "ggml-base-q5_1.bin" to "422f1ae452ade6f30a004d7e5c6a43195e4433bc370bf23fac9cc591f01a8898",
  "ggml-small-q5_1.bin" to "ae85e4a935d7a567bd102fe55afc16bb595bdb618e11b2fc7591bc08120411bb",
  "ggml-tiny-q5_1.bin" to "818710568da3ca15689e31a743197b520007872ff9576237bda97bd1b469c3d7",
  "ggml-tiny.en-q5_1.bin" to "c77c5766f1cef09b6b7d47f21b546cbddd4157886b3b5d6d4f709e91e66c7c2b",
  "ggml-base.en-q5_1.bin" to "4baf70dd0d7c4247ba2b81fafd9c01005ac77c2f9ef064e00dcf195d0e2fdd2f",
  "ggml-small.en-q5_1.bin" to "bfdff4894dcb76bbf647d56263ea2a96645423f1669176f4844a1bf8e478ad30",
  "ggml-medium.en-q5_0.bin" to "76733e26ad8fe1c7a5bf7531a9d41917b2adc0f20f2e4f5531688a8c6cd88eb0",
  "ggml-large-v3-turbo-q5_0.bin" to "394221709cd5ad1f40c46e6031ca61bce88931e6e088c188294c6d5a55ffa7e2",
 )
 val catalog=listOf(
  ModelSpec("ggml-base-q5_1.bin","Arabic / Multilingual · Fast","~60 MB"),
  ModelSpec("ggml-small-q5_1.bin","Arabic / Multilingual · Balanced","~190 MB"),
  ModelSpec("ggml-tiny-q5_1.bin","Arabic / Multilingual · Fastest","~32 MB"),
  ModelSpec("ggml-large-v3-turbo-q5_0.bin","Arabic / Multilingual · Higher quality","~574 MB"),
  ModelSpec("ggml-tiny.en-q5_1.bin","Ultra Fast English","~32 MB"),
  ModelSpec("ggml-base.en-q5_1.bin","Very Fast English","~57 MB"),
  ModelSpec("ggml-small.en-q5_1.bin","Recommended English","~190 MB"),
  ModelSpec("ggml-medium.en-q5_0.bin","High Accuracy English","~539 MB")
 )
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
  require(file.length()>1024) { "Model is empty or incomplete" }
  RandomAccessFile(file,"r").use { require(Integer.reverseBytes(it.readInt())==0x67676d6c) { "Not a whisper.cpp GGML .bin model" } }
 }
 private fun launch(name: String, operation: suspend CoroutineScope.(File)->Unit) {
  if(jobs[name]?.isActive==true || File(directory,name).exists()) return
  state(name,ModelTransfer(message="Starting",busy=true))
  val job=scope.launch(start=CoroutineStart.LAZY) {
   val part=File(directory,"$name.part")
   try {
    operation(part); ensureActive(); validate(part)
    require(part.renameTo(File(directory,name))) { "Cannot save model" }
    state(name,ModelTransfer(1f,"Ready",false)); refresh()
    if(Sessions.state.value.selectedModel.isBlank()) Sessions.update { it.copy(selectedModel=name) }
   } catch(e: CancellationException) { state(name,ModelTransfer(message="Cancelled")) }
   catch(e: Exception) { state(name,ModelTransfer(message=if(!isActive) "Cancelled" else e.message?:"Transfer failed")) }
   finally { part.delete(); connections.remove(name)?.disconnect(); jobs.remove(name) }
  }
  jobs[name]=job; job.start()
 }
 fun download(spec: ModelSpec) = launch(spec.file) { part ->
  val connection=URL("https://huggingface.co/ggerganov/whisper.cpp/resolve/$MODEL_REVISION/${spec.file}").openConnection() as HttpURLConnection
  connections[spec.file]=connection
  connection.connectTimeout=30000; connection.readTimeout=30000; connection.instanceFollowRedirects=true
  connection.connect()
  require(connection.responseCode==200) { "Download failed: HTTP ${connection.responseCode}" }
  val length=connection.contentLengthLong
  require(length<0 || directory.usableSpace>length+32L*1024*1024) { "Not enough free storage" }
  val digest=java.security.MessageDigest.getInstance("SHA-256")
  var total=0L; var last=0L
  connection.inputStream.use { input -> part.outputStream().buffered().use { output ->
   val bytes=ByteArray(256*1024)
   while(true) { ensureActive(); val n=input.read(bytes); if(n<0) break; output.write(bytes,0,n); digest.update(bytes,0,n); total+=n
    val now=System.currentTimeMillis()
    if(now-last>150) { last=now; state(spec.file,ModelTransfer(if(length>0)total.toFloat()/length else 0f,"${total/1024/1024} MB downloaded",true)) }
   }
  } }
  require(length<=0 || total==length) { "Download was truncated" }
  val actual=digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
  require(actual==sha256[spec.file]) { "Model checksum mismatch. The upstream file may have changed; do not use this download." }
 }
 fun importLocal(uri: Uri) {
  var display="imported-${System.currentTimeMillis()}.bin"
  context.contentResolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)?.use { if(it.moveToFirst()) display=it.getString(0) }
  val name=File(display).name.replace(Regex("[^A-Za-z0-9._-]"),"_").let { if(it.endsWith(".bin",true)) it else "$it.bin" }
  launch(name) { part ->
   context.contentResolver.openInputStream(uri)?.use { input -> part.outputStream().buffered().use { out ->
    val b=ByteArray(256*1024); var total=0L
    while(true) { ensureActive(); val n=input.read(b); if(n<0)break; out.write(b,0,n); total+=n
     state(name,ModelTransfer(message="Importing · ${total/1024/1024} MB",busy=true))
    }
   } } ?: error("Cannot open selected model")
  }
 }
}
