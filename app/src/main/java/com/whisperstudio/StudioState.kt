package com.whisperstudio

import android.app.Application
import android.content.Context
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.UUID

data class Cue(val id: String = UUID.randomUUID().toString(), val startMs: Long, val endMs: Long, val text: String)
data class Options(val vad: Boolean = true, val sensitivity: Int = 1, val boost: Boolean = false, val gpu: Boolean = false, val accurate: Boolean = false, val language: String = "auto")
data class StudioState(val uri: String? = null, val name: String = "No media selected", val cues: List<Cue> = emptyList(), val running: Boolean = false, val progress: Int = 0, val status: String = "Ready · all transcription stays on this device", val selectedModel: String = "", val options: Options = Options())

object Srt {
 fun time(ms: Long): String { val v = ms.coerceAtLeast(0); return String.format(Locale.US,"%02d:%02d:%02d,%03d",v/3600000,v/60000%60,v/1000%60,v%1000) }
 fun parse(s: String): Long? {
  val match = Regex("^(\\d{1,3}):(\\d{2}):(\\d{2})[,.](\\d{3})$").matchEntire(s.trim()) ?: return null
  val (h,m,sec,millis)=match.destructured
  if(m.toInt()>59 || sec.toInt()>59) return null
  return h.toLong()*3600000+m.toLong()*60000+sec.toLong()*1000+millis.toLong()
 }
 fun render(cues: List<Cue>): String = cues.sortedBy { it.startMs }.mapIndexed { i,c -> "${i+1}\n${time(c.startMs)} --> ${time(c.endMs)}\n${c.text.trim()}\n" }.joinToString("\n")
 fun validate(cue: Cue): Boolean = cue.startMs >= 0 && cue.endMs > cue.startMs && cue.text.isNotBlank()
}

class StudioApp : Application() { override fun onCreate() { super.onCreate(); Sessions.init(this); Models.init(this) } }
@OptIn(kotlinx.coroutines.FlowPreview::class)
object Sessions {
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
 private lateinit var context: Application
 private val lock=Any()
 private val mutable=MutableStateFlow(StudioState())
 val state=mutable.asStateFlow()
 fun init(c: Application) {
  context=c
  runCatching {
   val j=JSONObject(File(context.filesDir,"session.json").readText())
   val a=j.optJSONArray("cues")?:JSONArray()
   val cues=(0 until a.length()).map { val v=a.getJSONObject(it); Cue(v.getString("id"),v.getLong("start"),v.getLong("end"),v.getString("text")) }
   val o=j.optJSONObject("options")?:JSONObject()
   mutable.value=StudioState(uri=j.optString("uri").ifBlank { null },name=j.optString("name","No media selected"),cues=cues,selectedModel=j.optString("model"),options=Options(o.optBoolean("vad",true),o.optInt("sensitivity",1).coerceIn(0, 2),o.optBoolean("boost"),o.optBoolean("gpu", false) && !j.optBoolean("running"),o.optBoolean("accurate"),o.optString("language","auto")),status=if(j.optBoolean("running")) "Previous run was interrupted; saved cues restored" else "Saved session restored")
  }
  scope.launch {
   state.map { it.copy(progress = 0, status = "") }.distinctUntilChanged()
    .sample(1200).collect { save() }
  }
 }
 fun update(f: (StudioState)->StudioState) { synchronized(lock) { mutable.value=f(mutable.value) } }
 fun addBatch(cues: List<Cue>) {
  val valid = cues.filter(Srt::validate).sortedBy(Cue::startMs)
  if (valid.isEmpty()) return
  update {
   val merged = it.cues + valid
   it.copy(cues = if ((it.cues.lastOrNull()?.startMs ?: 0L) <= valid.first().startMs) merged
                 else merged.sortedBy(Cue::startMs))
  }
 }
 fun edit(cue: Cue) { if(Srt.validate(cue)) update { it.copy(cues=it.cues.map { old -> if(old.id==cue.id) cue else old }.sortedBy(Cue::startMs)) } }
 fun delete(id: String) = update { it.copy(cues=it.cues.filterNot { c -> c.id==id }) }
 fun merge(id: String) { update { s ->
  val cues=s.cues.toMutableList(); val i=cues.indexOfFirst { it.id==id }
  if(i>=0 && i<cues.lastIndex) { val a=cues[i]; val b=cues.removeAt(i+1); cues[i]=a.copy(startMs=minOf(a.startMs,b.startMs),endMs=maxOf(a.endMs,b.endMs),text=a.text.trim()+" "+b.text.trim()) }
  s.copy(cues=cues)
 } }
 @Synchronized fun save() {
  val s = state.value
  val o=s.options
  val j=JSONObject().put("uri",s.uri?:"").put("name",s.name).put("model",s.selectedModel).put("running",s.running)
   .put("options",JSONObject().put("vad",o.vad).put("sensitivity",o.sensitivity).put("boost",o.boost).put("gpu",o.gpu).put("accurate",o.accurate).put("language",o.language))
   .put("cues",JSONArray().apply { s.cues.forEach { put(JSONObject().put("id",it.id).put("start",it.startMs).put("end",it.endMs).put("text",it.text)) } })
  runCatching { val temp=File(context.filesDir,"session.tmp"); temp.writeText(j.toString()); check(temp.renameTo(File(context.filesDir,"session.json"))) }
 }
}
object NativeEngine {
 init { System.loadLibrary("whisperstudio") }
 external fun reset()
 external fun cancel()
 external fun transcribe(model: String, pcm: String, vadModel: String, gpu: Boolean, vad: Boolean, sensitivity: Int, boost: Boolean, accurate: Boolean, language: String, callback: Callback)
 interface Callback {
  fun onSegment(start: Long, end: Long, utf8: ByteArray)
  fun onProgress(percent: Int, message: String)
 }
}
