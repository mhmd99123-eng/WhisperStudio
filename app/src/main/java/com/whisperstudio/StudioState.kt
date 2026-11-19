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
/** quality: 0 fast, 1 balanced (default), 2 accurate (beam 5).
 * threads = 0 means automatic (fast cores currently available). maxChars = 0 keeps Whisper's sentence-length cues.
 * prompt: names and terms that bias recognition. translate: output English. */
/** enhance: 0 none, 1 light, 2 whisper, 3 noisy. lines: 1 or 2 per cue. secondPass: re-check quiet sounds that produced no text. */
data class Options(val vad: Boolean = true, val sensitivity: Int = 1, val enhance: Int = 1, val gpu: Boolean = false, val quality: Int = 1, val language: String = "auto", val threads: Int = 0, val maxChars: Int = 42, val snap: Boolean = true, val translate: Boolean = false, val prompt: String = "", val lines: Int = 2, val secondPass: Boolean = true) {
 val accurate get() = quality == 2
}
data class StudioState(val uri: String? = null, val name: String = "لم يُختر ملف بعد", val cues: List<Cue> = emptyList(), val running: Boolean = false, val progress: Int = 0, val status: String = "جاهز · التفريغ يتم بالكامل على جهازك", val selectedModel: String = "", val options: Options = Options(),
 /** Set when a run stopped early: the next run can continue from here instead of restarting. */
 val resumeMs: Long? = null)

object Srt {
 fun time(ms: Long): String { val v = ms.coerceAtLeast(0); return String.format(Locale.US,"%02d:%02d:%02d,%03d",v/3600000,v/60000%60,v/1000%60,v%1000) }
 fun parse(s: String): Long? {
  val match = Regex("^(\\d{1,3}):(\\d{2}):(\\d{2})[,.](\\d{3})$").matchEntire(s.trim()) ?: return null
  val (h,m,sec,millis)=match.destructured
  if(m.toInt()>59 || sec.toInt()>59) return null
  return h.toLong()*3600000+m.toLong()*60000+sec.toLong()*1000+millis.toLong()
 }
 /** WebVTT for web players and YouTube. */
 fun renderVtt(cues: List<Cue>): String = "WEBVTT\n\n" + cues.sortedBy { it.startMs }.joinToString("\n") { c ->
  "${time(c.startMs).replace(',', '.')} --> ${time(c.endMs).replace(',', '.')}\n${c.text.trim()}\n"
 }
 /** Plain transcript; a blank line marks pauses longer than two seconds. */
 fun renderText(cues: List<Cue>): String = buildString {
  var lastEnd = -1L
  cues.sortedBy { it.startMs }.forEach { c ->
   if (lastEnd >= 0) append(if (c.startMs - lastEnd > 2000) "\n\n" else " ")
   append(c.text.trim().replace('\n', ' ')); lastEnd = c.endMs
  }
  append('\n')
 }
 fun render(cues: List<Cue>): String = cues.sortedBy { it.startMs }.mapIndexed { i,c -> "${i+1}\n${time(c.startMs)} --> ${time(c.endMs)}\n${c.text.trim()}\n" }.joinToString("\n")
 fun validate(cue: Cue): Boolean = cue.startMs >= 0 && cue.endMs > cue.startMs && cue.text.isNotBlank()

 private fun letters(s: String) = s.codePointCount(0, s.length)
 private val clauseEnd = Regex("[.,!?:;،؛؟…]$")

 /** Re-lays out an already transcribed cue: at most [lines] lines of [maxChars]
  * letters per cue, balanced lines, breaks preferred at punctuation, no lone last
  * word. Time is shared by letter count. Cues that already fit are returned as is. */
 fun split(cue: Cue, maxChars: Int, lines: Int = 1): List<Cue> {
  val words = cue.text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
  val total = letters(words.joinToString(" "))
  val capacity = maxChars * lines.coerceIn(1, 2)
  if (maxChars <= 0 || words.size < 2 || (total <= capacity && cue.text.lines().all { letters(it) <= maxChars } && cue.text.lines().size <= lines)) return listOf(cue)
  val n = words.size
  val target = total.toDouble() / ((total + capacity - 1) / capacity)
  val best = DoubleArray(n + 1) { 1e18 }; val from = IntArray(n + 1); best[0] = 0.0
  for (i in 1..n) {
   var length = -1
   for (j in i - 1 downTo 0) {
    length += letters(words[j]) + 1
    if (length > capacity && j < i - 1) break
    var cost = (length - target) * (length - target) + 60.0
    if (i - j == 1) cost += 500.0
    if (i < n && clauseEnd.containsMatchIn(words[i - 1])) cost -= 250.0
    if (best[j] + cost < best[i]) { best[i] = best[j] + cost; from[i] = j }
   }
  }
  val groups = mutableListOf<List<String>>()
  var i = n
  while (i > 0) { groups.add(0, words.subList(from[i], i)); i = from[i] }
  val span = cue.endMs - cue.startMs
  var before = 0
  var start = cue.startMs
  return groups.mapIndexed { index, group ->
   val flat = group.joinToString(" ")
   before += letters(flat) + 1
   val end = if (index == groups.lastIndex) cue.endMs else cue.startMs + span * before / (total + 1)
   Cue(startMs = start, endMs = maxOf(end, start + 1), text = if (lines >= 2) twoLines(group, maxChars) else flat).also { start = it.endMs }
  }
 }

 /** Balanced break into two lines when one line is too long. */
 fun twoLines(words: List<String>, maxChars: Int): String {
  val flat = words.joinToString(" ")
  if (letters(flat) <= maxChars || words.size < 2) return flat
  val total = letters(flat)
  var bestCut = 1; var bestCost = Double.MAX_VALUE; var left = -1
  for (k in 0 until words.size - 1) {
   left += letters(words[k]) + 1
   val right = total - left - 1
   var cost = kotlin.math.abs(left - right).toDouble()
   if (left > maxChars) cost += 1000.0 * (left - maxChars)
   if (right > maxChars) cost += 1000.0 * (right - maxChars)
   if (clauseEnd.containsMatchIn(words[k])) cost -= 12.0
   if (k == 0 || k == words.size - 2) cost += 25.0
   if (cost < bestCost) { bestCost = cost; bestCut = k + 1 }
  }
  return words.subList(0, bestCut).joinToString(" ") + "\n" + words.subList(bestCut, words.size).joinToString(" ")
 }
 fun render(cues: List<Cue>): String = cues.sortedBy { it.startMs }.mapIndexed { i,c -> "${i+1}\n${time(c.startMs)} --> ${time(c.endMs)}\n${c.text.trim()}\n" }.joinToString("\n")
 fun validate(cue: Cue): Boolean = cue.startMs >= 0 && cue.endMs > cue.startMs && cue.text.isNotBlank()

 private fun letters(s: String) = s.codePointCount(0, s.length)
 private val clauseEnd = Regex("[.,!?:;،؛؟…]$")

 /** Splits a cue longer than [maxChars] letters into balanced lines at word
  * boundaries (punctuation preferred, no lone last word). Time is shared by
  * letter count, so it suits cues that are already transcribed. */
 fun split(cue: Cue, maxChars: Int): List<Cue> {
  val words = cue.text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
  val total = letters(words.joinToString(" "))
  if (maxChars <= 0 || total <= maxChars || words.size < 2) return listOf(cue)
  val n = words.size
  val target = total.toDouble() / ((total + maxChars - 1) / maxChars)
  val best = DoubleArray(n + 1) { 1e18 }; val from = IntArray(n + 1); best[0] = 0.0
  for (i in 1..n) {
   var length = -1
   for (j in i - 1 downTo 0) {
    length += letters(words[j]) + 1
    if (length > maxChars && j < i - 1) break
    var cost = (length - target) * (length - target) + 60.0
    if (i - j == 1) cost += 500.0
    if (i < n && clauseEnd.containsMatchIn(words[i - 1])) cost -= 250.0
    if (best[j] + cost < best[i]) { best[i] = best[j] + cost; from[i] = j }
   }
  }
  val groups = mutableListOf<List<String>>()
  var i = n
  while (i > 0) { groups.add(0, words.subList(from[i], i)); i = from[i] }
  val span = cue.endMs - cue.startMs
  var before = 0
  var start = cue.startMs
  return groups.mapIndexed { index, group ->
   val text = group.joinToString(" ")
   before += letters(text) + 1
   val end = if (index == groups.lastIndex) cue.endMs else cue.startMs + span * before / (total + 1)
   Cue(startMs = start, endMs = maxOf(end, start + 1), text = text).also { start = it.endMs }
  }
 }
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
   mutable.value=StudioState(uri=j.optString("uri").ifBlank { null },name=j.optString("name","لم يُختر ملف بعد"),cues=cues,selectedModel=j.optString("model"),options=Options(o.optBoolean("vad",true),o.optInt("sensitivity",1).coerceIn(0, 2),(if(o.has("enhance")) o.optInt("enhance",1) else if(o.optBoolean("boost")) 2 else 1).coerceIn(0,3),o.optBoolean("gpu", false) && !j.optBoolean("running"),(if(o.has("quality")) o.optInt("quality",1) else if(o.optBoolean("accurate")) 2 else 1).coerceIn(0,2),o.optString("language","auto"),o.optInt("threads",0).coerceIn(0,8),o.optInt("maxChars",42).coerceIn(0,120),o.optBoolean("snap",true),o.optBoolean("translate"),o.optString("prompt",""),o.optInt("lines",2).coerceIn(1,2),o.optBoolean("secondPass",true)),
    resumeMs=(if(j.optBoolean("running")) cues.lastOrNull()?.endMs else j.optLong("resume",-1L).takeIf { it>=0 })?.takeIf { cues.isNotEmpty() },
    status=if(j.optBoolean("running")) "توقف التفريغ السابق · استُعيدت المقاطع المكتملة" else "استُعيدت الجلسة السابقة")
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
 /** Splits every over-long cue; returns how many cues were added. */
 fun splitLong(maxChars: Int, lines: Int): Int {
  var added = 0
  update { s -> s.copy(cues = s.cues.flatMap { c -> Srt.split(c, maxChars, lines).also { added += it.size - 1 } }) }
  return added
 }
 fun delete(id: String) = update { it.copy(cues=it.cues.filterNot { c -> c.id==id }) }
 fun merge(id: String) { update { s ->
  val cues=s.cues.toMutableList(); val i=cues.indexOfFirst { it.id==id }
  if(i>=0 && i<cues.lastIndex) { val a=cues[i]; val b=cues.removeAt(i+1); cues[i]=a.copy(startMs=minOf(a.startMs,b.startMs),endMs=maxOf(a.endMs,b.endMs),text=a.text.trim()+" "+b.text.trim()) }
  s.copy(cues=cues)
 } }
 @Synchronized fun save() {
  val s = state.value
  val o=s.options
  val j=JSONObject().put("uri",s.uri?:"").put("name",s.name).put("model",s.selectedModel).put("running",s.running).put("resume",s.resumeMs?:-1L)
   .put("options",JSONObject().put("vad",o.vad).put("sensitivity",o.sensitivity).put("enhance",o.enhance).put("lines",o.lines).put("secondPass",o.secondPass).put("gpu",o.gpu).put("quality",o.quality).put("translate",o.translate).put("prompt",o.prompt).put("language",o.language).put("threads",o.threads).put("maxChars",o.maxChars).put("snap",o.snap))
   .put("cues",JSONArray().apply { s.cues.forEach { put(JSONObject().put("id",it.id).put("start",it.startMs).put("end",it.endMs).put("text",it.text)) } })
  runCatching { val temp=File(context.filesDir,"session.tmp"); temp.writeText(j.toString()); check(temp.renameTo(File(context.filesDir,"session.json"))) }
 }
}
/** Big-core count: Snapdragon 8 Gen 2 (S23 Ultra) has 1+2+2 fast cores and 3 efficiency
 * cores. Whisper threads synchronise every layer, so slow cores hold everyone back. */
object Cpu {
 val performanceCores: Int by lazy {
  val freqs = (0 until Runtime.getRuntime().availableProcessors()).mapNotNull { cpu ->
   runCatching { File("/sys/devices/system/cpu/cpu$cpu/cpufreq/cpuinfo_max_freq").readText().trim().toLong() }.getOrNull()
  }
  val top = freqs.maxOrNull()
  val count = if (top == null) 4 else freqs.count { it >= top * 7 / 10 }
  count.coerceIn(2, 8)
 }
 fun threads(option: Int) = if (option in 1..8) option else performanceCores
}

object NativeEngine {
 init { System.loadLibrary("whisperstudio") }
 external fun reset()
 external fun cancel()
 external fun transcribe(model: String, pcm: String, vadModel: String, gpu: Boolean, vad: Boolean, sensitivity: Int, enhance: Int, quality: Int, language: String, threads: Int, maxChars: Int, lines: Int, snap: Boolean, secondPass: Boolean, resumeMs: Long, translate: Boolean, prompt: String, callback: Callback)
 interface Callback {
  fun onSegment(start: Long, end: Long, utf8: ByteArray)
  fun onProgress(percent: Int, message: String)
  /** 1 = the GPU backend failed on this device; it was switched off. */
  fun onNotice(kind: Int)
 }
}
