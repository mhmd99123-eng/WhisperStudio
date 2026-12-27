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

/** doubt: indices (in whitespace-separated words of [text]) of words the model was unsure about. */
/** refined: re-transcribed with another (usually larger) model. */
data class Cue(val id: String = UUID.randomUUID().toString(), val startMs: Long, val endMs: Long, val text: String, val doubt: List<Int> = emptyList(), val lang: String = "", val refined: Boolean = false,
 /** Word timing: start and end (ms after [startMs]) of each whitespace-separated word; empty when unknown. */
 val words: List<Int> = emptyList(),
 /** Voice (speaker id, -1 unknown). [turn] > 0: a second voice [speaker2] begins at that word.
  * [overlap]: two people talk at once or alternate quickly inside the cue. */
 val speaker: Int = -1, val speaker2: Int = -1, val turn: Int = 0, val overlap: Boolean = false,
 /** Corrected by the context assistant; [before] keeps the text it had before. */
 val ai: Boolean = false, val before: String = "")
/** quality: 0 fast, 1 balanced (default), 2 accurate (beam 5).
 * threads = 0 means automatic (fast cores currently available). maxChars = 0 keeps Whisper's sentence-length cues.
 * prompt: names and terms that bias recognition. translate: output English. */
/** noise: 0 none, 1 steady-noise filter, 2 AI (DPDFNet); [boost] raises whispers (both combine).
 * lines: 1 or 2 per cue. secondPass: re-check quiet sounds that produced no text. */
data class Options(val vad: Boolean = true, val sensitivity: Int = 1, val noise: Int = 0, val gpu: Boolean = false, val quality: Int = 1, val language: String = "multi", val threads: Int = 0, val maxChars: Int = 42, val snap: Boolean = true, val translate: Boolean = false, val prompt: String = "", val lines: Int = 2, val secondPass: Boolean = true,
 /** Languages the video may contain; detection is limited to these when set. */
 val languages: List<String> = emptyList(),
 /** Burned subtitle placement on the video: x -1 (left) … 1 (right), y 0 (top) … 1 (bottom), centre of the text. */
 val burnSize: Int = 1, val burnBox: Boolean = false, val burnX: Float = 0f, val burnY: Float = 0.88f,
 /** Switch to the black performance screen when the phone is left alone during a job. */
 val autoPerformance: Boolean = false,
 /** Clean-up after transcription: remove filler sounds, digit style (0 as is, 1 123, 2 ١٢٣), find→replace rules. */
 val fillers: Boolean = false, val digits: Int = 0, val rules: List<Pair<String, String>> = emptyList(),
 /** Burn look: font id ("" system, "asset:…" bundled, file path imported), colours (ARGB, outline 0 = none), box opacity. */
 val burnFont: String = "asset:Tajawal-Bold.ttf", val burnColor: Int = -1, val burnOutline: Int = -16777216, val burnBoxAlpha: Float = 0.66f,
 /** Second subtitle track (bilingual): colour and relative size. */
 val secondColor: Int = -10496 /* #FFD700 */, val secondScale: Float = 0.85f,
 /** Output: 0 original, 1 1080p, 2 720p; HEVC; safe-area guides in the preview. */
 val burnRes: Int = 0, val burnHevc: Boolean = false, val safeArea: Boolean = false,
 /** Burn at most 30 frames a second (a 60 fps video burns about twice as fast). */
 val burnFps30: Boolean = false,
 /** Text size relative to the middle preset (1 = the old «متوسط»), box colour (RGB; its opacity is
  * [burnBoxAlpha]) and a box as wide as the frame instead of one per line. */
 val burnTextScale: Float = 1f, val burnBoxColor: Int = 0xFF000000.toInt(), val burnBoxWide: Boolean = false,
 /** One box around all the lines (instead of one per line), and a soft shadow behind the text. */
 val burnBoxOne: Boolean = false, val burnShadow: Boolean = false,
 /** After a burn of the whole video succeeds, move the original to the trash (asks once per file
  * unless the app may manage media). */
 val burnTrashSource: Boolean = false,
 /** Logo / watermark: image uri, corner (0 top-right, 1 top-left, 2 bottom-right, 3 bottom-left), width share, opacity. */
 val logo: String = "", val logoCorner: Int = 0, val logoSize: Float = 0.16f, val logoAlpha: Float = 0.85f,
 /** Speakers: detect after every transcription; expected count (0 automatic); how they appear
  * (Speakers.STYLE_*); a colour per voice when burning; how readily similar voices are told apart (0-2). */
 /** Two voices at once are read one by one after a run ([Overlap]; needs its model). */
 val overlap: Boolean = true,
 /** Ultra's encoder runs on the phone's NPU when its file is installed ([NpuEncoder]). */
 val npu: Boolean = true,
 val speakersAuto: Boolean = false, val speakerCount: Int = 0, val speakerStyle: Int = Speakers.STYLE_DASHES,
 val speakerColors: Boolean = false, val speakerSplit: Int = 1,
 /** Burn: colour the word being spoken (needs word timing). */
 val karaoke: Boolean = false, val karaokeColor: Int = 0xFFFFD54F.toInt(),
 /** Burn quality: 0 smaller file, 1 like the source, 2 highest (more data than the source). */
 val burnQuality: Int = 2,
 /** Raise whispers and quiet, distant speech (stronger levelling, higher speech sensitivity). */
 val boost: Boolean = false,
 /** With [boost]: the strong (old) boost, which raises everything quiet, the gaps inside loud
  * speech too; off: the smart boost, which raises only stretches quieter than the loud speech
  * around them. Strong is better for scenes that are all whispers under music. */
 val boostStrong: Boolean = false,
 /** Smart transcription: after the run, the doubtful cues are re-transcribed with [smartModel]
  * ("" = the best Turbo installed) and come back as suggestions. */
 val smart: Boolean = false, val smartModel: String = "",
 /** When a job ends on the performance screen, stay black and let the screen turn off. */
 val sleepAfter: Boolean = true,
 /** Skip nothing: the stretches between detected speech are transcribed too (cues still timed
  * by the speech map and by loudness). Slower; for voices the speech detector misses. */
 val keepAll: Boolean = false,
 /** Gap fill (Parakeet): after the run, speech that got no words is read again on its own (a
  * quiet voice raised like the whisper boost) and the words found there come back as
  * suggestions. For videos that mix two languages or have quiet voices. */
 val gapFill: Boolean = true,
 /** Dialogue separation: a 5.1/7.1 film is transcribed from the dialogue mix (centre whole, a
  * little of the fronts and surrounds, no LFE), a stereo one from its middle (what both
  * channels share kept, what differs lowered), instead of the plain average where music and
  * effects bury the voice. A one-channel file is unchanged. */
 val dialogue: Boolean = false,
 /** Netflix line-break rules for two-line cues ([LineBreaks]); off keeps the balanced break. */
 val netflixLines: Boolean = false,
 /** Quick review: the model last picked to read a doubtful line again. */
 val quickModel: String = "", val recoverySeconds: Int = 20, val deepRecovery: Boolean = false,
 /** Full track (Parakeet Ultra): the doubtful places of the whole file are read again and the
  * readings compared; missing and misheard words are put right in the subtitle itself. */
 val ultraTrack: Boolean = false,
 /** Quick review (Parakeet Ultra with Cohere installed): Cohere reads the doubtful places once and
  * the subtitle is put right from the two ([VoiceCheck]). */
 val quickCheck: Boolean = true) {
 fun readsTrack(model: String) = ultraTrack && model.contains("parakeet-ultra",ignoreCase=true)
 val accurate get() = quality == 2
 /** Native audio preparation: 1 hum removal and level, 2 whisper boost, 4 steady-noise filter
  * (the AI filter cleans the audio beforehand). */
 fun audioFlags() = 1 or (if (boost) 2 else 0) or (if (noise == 1) 4 else 0)
 /** [audioFlags] plus 8: a hand-picked stretch decoded with care; 16: skip nothing; 32: gap
  * fill ([gaps]: the run is a full Parakeet transcription); 64: report the stretches that still
  * have speech but no words ([holes]), listed for the user as «كلام ممكن ضايع» (re-reading them
  * automatically gave false words, so they are only listened to and transcribed on request). */
 fun engineFlags(forced: Boolean = false, gaps: Boolean = false, holes: Boolean = false) = audioFlags() or (if (boost && boostStrong) 128 else 0) or (if (forced) 8 else 0) or (if (keepAll && vad) 16 else 0) or (if (gaps && gapFill && secondPass && quality > 0 && recoverySeconds > 0) 32 else 0) or (if (holes) 64 else 0) or 256 or (if (ultraTrack && gaps && !forced) 1024 else 0) or (if (deepRecovery && vad && secondPass && gaps && gapFill && quality > 0 && recoverySeconds > 0) 512 else 0) or (recoverySeconds.coerceIn(0,180) shl 12)
}
/** Speech that got no words in the last full run: [sure] is how sure Silero is (0-100). */
data class Missed(val startMs: Long, val endMs: Long, val sure: Int)
data class StudioState(val uri: String? = null, val name: String = "لم يُختر ملف بعد", val cues: List<Cue> = emptyList(), val running: Boolean = false, val progress: Int = 0, val status: String = "جاهز · التفريغ يتم بالكامل على جهازك", val selectedModel: String = "", val options: Options = Options(),
 /** Set when a run stopped early: the next run can continue from here instead of restarting. */
 val resumeMs: Long? = null,
 val project: String = "",
 /** Optional second subtitle track (e.g. a translation) shown under the first. */
 val second: List<Cue> = emptyList(), val secondName: String = "",
 /** Summary shown after a run finishes (quality report). */
 val report: String? = null,
 val canUndo: Boolean = false, val canRedo: Boolean = false,
 /** Files to transcribe one after another; [queueActive] while the queue is being worked through;
  * [queueDone]: the files of this round that finished (in order), each with its project. */
 val queue: List<QueueItem> = emptyList(), val queueActive: Boolean = false, val queueDone: List<QueueDone> = emptyList(),
 /** Voices of this project and who spoke when (kept so refined or edited cues can be re-assigned). */
 val speakers: List<Speaker> = emptyList(), val turns: List<Turn> = emptyList(),
 /** Assistant corrections waiting for the user's yes or no. */
 val suggestions: List<Suggestion> = emptyList(),
 /** «كلام ممكن ضايع»: where Silero heard speech that got no words, to listen to. */
 val missed: List<Missed> = emptyList())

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
 /** Reads SRT or WebVTT. Unknown blocks are skipped; cue text keeps its line breaks. */
 fun parseFile(raw: String): List<Cue> {
  val text = raw.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
  val timing = Regex("""^\s*((?:\d{1,3}:)?\d{1,2}:\d{2}[,.]\d{1,3})\s*-->\s*((?:\d{1,3}:)?\d{1,2}:\d{2}[,.]\d{1,3})""")
  fun ms(t: String): Long? {
   val parts = t.replace(',', '.').split(':')
   val (sec, frac) = parts.last().split('.').let { it[0].toLongOrNull() to it.getOrElse(1) { "0" }.padEnd(3, '0').take(3).toLongOrNull() }
   if (sec == null || frac == null) return null
   val h = if (parts.size == 3) parts[0].toLongOrNull() ?: return null else 0L
   val m = parts[parts.size - 2].toLongOrNull() ?: return null
   return h * 3600000 + m * 60000 + sec * 1000 + frac
  }
  val out = mutableListOf<Cue>()
  for (block in text.split(Regex("\n\\s*\n"))) {
   val lines = block.lines().filter { it.isNotBlank() }
   val at = lines.indexOfFirst { timing.containsMatchIn(it) }
   if (at < 0) continue
   val m = timing.find(lines[at])!!
   val start = ms(m.groupValues[1]) ?: continue
   val end = ms(m.groupValues[2]) ?: continue
   // Drop simple formatting tags (<i>, <b>, <font …>, {\an8}).
   val body = lines.drop(at + 1).joinToString("\n") { it.replace(Regex("<[^>]+>|\\{\\\\[^}]*\\}"), "").trim() }.trim()
   if (body.isNotEmpty() && end > start) out += Cue(startMs = start, endMs = end, text = body)
  }
  return out.sortedBy { it.startMs }
 }
 /** Subtitle files from older tools are often Windows-1256 (Arabic) rather than UTF-8. */
 fun decode(bytes: ByteArray): String {
  val utf8 = java.nio.charset.StandardCharsets.UTF_8.newDecoder()
   .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT).onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
  return runCatching { utf8.decode(java.nio.ByteBuffer.wrap(bytes)).toString() }
   .getOrElse { String(bytes, charset("windows-1256")) }
 }
 fun validate(cue: Cue): Boolean = cue.startMs >= 0 && cue.endMs > cue.startMs && cue.text.isNotBlank()

 private fun letters(s: String) = s.codePointCount(0, s.length)
 private val clauseEnd = Regex("[.,!?:;،؛؟…]$")

 /** Re-lays out an already transcribed cue: at most [lines] lines of [maxChars]
  * letters per cue, balanced lines, breaks preferred at punctuation, no lone last
  * word. Time is shared by letter count. Cues that already fit are returned as is. */
 fun split(cue: Cue, maxChars: Int, lines: Int = 1, rules: Boolean = false): List<Cue> {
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
  val bounds = mutableListOf<Pair<Int, Int>>()
  var i = n
  while (i > 0) { groups.add(0, words.subList(from[i], i)); bounds.add(0, from[i] to i); i = from[i] }
  // With word timing every piece starts and ends on its own words.
  if (cue.timed()) {
   var previousEnd = cue.startMs
   return bounds.mapIndexed { index, (a, b) ->
    val start = if (index == 0) cue.startMs else maxOf(previousEnd, cue.startMs + cue.words[2 * a])
    val end = if (index == bounds.lastIndex) cue.endMs else maxOf(start + 1, cue.startMs + cue.words[2 * (b - 1) + 1])
    previousEnd = end
    val group = groups[index]
    cue.slice(a, b, if (lines >= 2) twoLines(group, maxChars, rules, cue.lang) else group.joinToString(" "), start, end)
   }
  }
  val span = cue.endMs - cue.startMs
  var before = 0
  var start = cue.startMs
  return groups.mapIndexed { index, group ->
   val flat = group.joinToString(" ")
   before += letters(flat) + 1
   val end = if (index == groups.lastIndex) cue.endMs else cue.startMs + span * before / (total + 1)
   cue.slice(bounds[index].first, bounds[index].second, if (lines >= 2) twoLines(group, maxChars, rules, cue.lang) else flat, start, maxOf(end, start + 1)).also { start = it.endMs }
  }
 }

 /** Balanced break into two lines when one line is too long; with [rules], also the Netflix
  * line-break rules ([LineBreaks]). */
 fun twoLines(words: List<String>, maxChars: Int, rules: Boolean = false, lang: String = ""): String {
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
   if (rules) cost += LineBreaks.cost(words, k, left, right, lang)
   if (cost < bestCost) { bestCost = cost; bestCut = k + 1 }
  }
  return words.subList(0, bestCut).joinToString(" ") + "\n" + words.subList(bestCut, words.size).joinToString(" ")
 }
}

object FullTrack {
 /** The cues from [from] on give way to [fresh]; null when [fresh] is clearly incomplete (never
  * trade a good transcript for less of it). */
 fun replace(old: List<Cue>, from: Long, fresh: List<Cue>): List<Cue>? {
  fun words(list: List<Cue>) = list.sumOf { Speakers.words(it.text).size }
  val (kept, replaced) = old.partition { it.startMs < from }
  if (fresh.isEmpty() || words(fresh) * 10 < words(replaced) * 8) return null
  return (kept + fresh).sortedBy(Cue::startMs)
 }
}

class StudioApp : Application() { override fun onCreate() { super.onCreate(); CrashLog.install(this)
 // Left by 2.39 (Whisper on the chip, withdrawn): about 1.6 GB each.
 Thread { listOf("turbo-sm8550-239","full-sm8550-239","turbo-import").forEach { java.io.File(noBackupFilesDir,it).deleteRecursively() }; java.io.File(filesDir,"whisper_chip_phase").delete() }.start()
 Sessions.init(this); Models.init(this); BurnStyles.init(this)
 // The previous process was closed by Android 17 over its memory limit: say so, and do not resume on its own.
 if (MemoryWatch.newLimiterExit(this) != null) { MemoryWatch.closedForMemory = true; Sessions.update { it.copy(running = false, status = MemoryWatch.CLOSED_MESSAGE) } }
} }
/** Clean-up applied to new cues: filler sounds, digit style and user rules. */
object Cleanup {
 private val fillerWords = setOf(
  "آآ","آ","اه","آه","ااه","آآه","اا","امم","اممم","ام","ممم","مم","إمم","ايه","إيه","ااا",
  "uh","um","umm","uhm","erm","er","hmm","mm","mmm","ah","eh",
  "э","ээ","эм","эээ","ммм","мм","а-а","хм")
 private val punctuation = Regex("^[\\p{P}\\p{S}]+|[\\p{P}\\p{S}]+$")
 fun apply(text: String, o: Options): String {
  var t = text
  if (o.fillers) {
   t = t.split('\n').joinToString("\n") { line ->
    line.split(' ').filter { w -> w.isEmpty() || punctuation.replace(w, "").lowercase() !in fillerWords }.joinToString(" ")
   }.replace(Regex(" {2,}"), " ").lines().filter { it.isNotBlank() }.joinToString("\n") { it.trim() }
  }
  for ((from, to) in o.rules) if (from.isNotBlank()) t = t.replace(Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(from.trim()) + "(?![\\p{L}\\p{N}])"), to.trim())
  t = when (o.digits) {
   1 -> t.map { c -> if (c in '٠'..'٩') '0' + (c - '٠') else if (c in '۰'..'۹') '0' + (c - '۰') else c }.joinToString("")
   2 -> t.map { c -> if (c in '0'..'9') '٠' + (c - '0') else c }.joinToString("")
   else -> t
  }
  return t.trim()
 }
 /** For each word of [cleaned], the index of the word of [raw] it came from, or null when
  * that is not known (a find→replace rule changed the number of words). Removed filler
  * sounds are the only words that disappear, so the others keep their timing and marks. */
 fun wordMap(raw: String, cleaned: String, o: Options): List<Int>? {
  val before = Speakers.words(raw); val after = Speakers.words(cleaned)
  if (before.size == after.size) return before.indices.toList()
  if (!o.fillers) return null
  val kept = before.indices.filter { punctuation.replace(before[it], "").lowercase() !in fillerWords }
  return kept.takeIf { it.size == after.size }
 }
 /** Cleaned cue; word timing and confidence marks follow the words that remain. */
 fun apply(c: Cue, o: Options): Cue {
  val t = apply(c.text, o)
  if (t == c.text) return c
  val map = wordMap(c.text, t, o) ?: return c.copy(text = t, doubt = emptyList(), words = emptyList(), turn = 0, speaker2 = -1)
  if (map.size == Speakers.words(c.text).size) return c.copy(text = t)
  return c.copy(text = t, doubt = map.indices.filter { map[it] in c.doubt },
   words = if (c.timed()) map.flatMap { listOf(c.words[2 * it], c.words[2 * it + 1]) } else emptyList(), turn = 0, speaker2 = -1)
 }
 fun active(o: Options) = o.fillers || o.digits != 0 || o.rules.any { it.first.isNotBlank() }
}

/** A file waiting in the transcription queue. */
data class QueueItem(val uri: String, val name: String)
/** A queued file that finished: its project, whether it worked, and a short note. */
data class QueueDone(val name: String, val project: String, val ok: Boolean, val note: String)

/** One transcribed file: its source, cues and resume point. */
data class ProjectInfo(val id: String, val name: String, val uri: String, val cues: Int, val updated: Long)

@OptIn(kotlinx.coroutines.FlowPreview::class)
object Sessions {
 private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
 private lateinit var context: Application
 private val lock=Any()
 private val mutable=MutableStateFlow(StudioState())
 val state=mutable.asStateFlow()
 private val projectList=MutableStateFlow<List<ProjectInfo>>(emptyList())
 val projects=projectList.asStateFlow()
 private val folder get()=File(context.filesDir,"projects").apply { mkdirs() }
 // Undo/redo of cue edits (not of transcription itself).
 private val undoStack=ArrayDeque<List<Cue>>(); private val redoStack=ArrayDeque<List<Cue>>()

 private fun cueJson(c: Cue)=JSONObject().put("id",c.id).put("start",c.startMs).put("end",c.endMs).put("text",c.text).apply {
  if(c.doubt.isNotEmpty()) put("doubt",JSONArray(c.doubt)); if(c.lang.isNotEmpty()) put("lang",c.lang); if(c.refined) put("refined",true)
  if(c.words.isNotEmpty()) put("w",JSONArray(c.words)); if(c.speaker>=0) put("spk",c.speaker)
  if(c.turn>0 && c.speaker2>=0) { put("spk2",c.speaker2); put("turn",c.turn) }; if(c.overlap) put("ovl",true)
  if(c.ai) put("ai",true); if(c.before.isNotEmpty()) put("before",c.before) }
 private fun cueOf(v: JSONObject)=Cue(v.getString("id"),v.getLong("start"),v.getLong("end"),v.getString("text"),
  v.optJSONArray("doubt")?.let { d -> (0 until d.length()).map(d::getInt) } ?: emptyList(),v.optString("lang",""),v.optBoolean("refined"),
  v.optJSONArray("w")?.let { d -> (0 until d.length()).map(d::getInt) } ?: emptyList(),v.optInt("spk",-1),v.optInt("spk2",-1),v.optInt("turn",0),v.optBoolean("ovl"),v.optBoolean("ai"),v.optString("before",""))
 private fun speakersOf(a: JSONArray?)=a?.let { (0 until it.length()).map { i -> it.getJSONObject(i).let { v -> Speaker(v.getInt("id"),v.optString("name",Speakers.defaultName(v.getInt("id"))),v.optInt("color",Speakers.palette[0])) } } } ?: emptyList()
 private fun missedOf(a: JSONArray?)=a?.let { (0 until it.length() / 3).map { i -> Missed(it.getLong(3 * i), it.getLong(3 * i + 1), it.getInt(3 * i + 2)) } } ?: emptyList()
 private fun suggestionsOf(a: JSONArray?)=a?.let { (0 until it.length()).map { i -> it.getJSONObject(i).let { v ->
  Suggestion(v.getString("cue"),v.getString("before"),v.getString("after"),v.optLong("start",-1L),v.optLong("end",-1L),cuesOf(v.optJSONArray("cues")),v.optString("model","")) } } } ?: emptyList()
 private fun turnsOf(a: JSONArray?)=a?.let { (0 until it.length() step 3).map { i -> Turn(it.getLong(i),it.getLong(i+1),it.getInt(i+2)) } } ?: emptyList()
 private fun cuesOf(a: JSONArray?)=a?.let { (0 until it.length()).map { i -> cueOf(it.getJSONObject(i)) } } ?: emptyList()

 private fun optionsOf(o: JSONObject, wasRunning: Boolean)=Options(o.optBoolean("vad",true),o.optInt("sensitivity",1).coerceIn(0, 3),(if(o.has("noise")) o.optInt("noise",0) else when(legacyEnhance(o)) { 3 -> 1; 4 -> 2; else -> 0 }).coerceIn(0,2),o.optBoolean("gpu", false) && !wasRunning,(if(o.has("quality")) o.optInt("quality",1) else if(o.optBoolean("accurate")) 2 else 1).coerceIn(0,2),o.optString("language","multi").let { if (it == "auto") "multi" else it },o.optInt("threads",0).coerceIn(0,8),o.optInt("maxChars",42).coerceIn(0,120),o.optBoolean("snap",true),o.optBoolean("translate"),o.optString("prompt",""),o.optInt("lines",2).coerceIn(1,2),o.optBoolean("secondPass",true),
  o.optString("languages","").split(',').map(String::trim).filter(String::isNotEmpty),
  o.optInt("burnSize",1).coerceIn(0,2),o.optBoolean("burnBox"),o.optDouble("burnX",0.0).toFloat().coerceIn(-1f,1f),
  o.optDouble("burnY",if(o.optBoolean("burnRaised")) 0.75 else 0.88).toFloat().coerceIn(0f,1f),o.optBoolean("autoPerformance2",false),
  o.optBoolean("fillers"),o.optInt("digits",0).coerceIn(0,2),
  o.optJSONArray("rules")?.let { r -> (0 until r.length()).map { r.getJSONArray(it).let { p -> p.getString(0) to p.getString(1) } } } ?: emptyList()).let { d ->
   d.copy(burnFont=o.optString("burnFont",d.burnFont),burnColor=o.optInt("burnColor",d.burnColor),burnOutline=o.optInt("burnOutline",d.burnOutline),
    burnBoxAlpha=o.optDouble("burnBoxAlpha",d.burnBoxAlpha.toDouble()).toFloat().coerceIn(0f,1f),secondColor=o.optInt("secondColor",d.secondColor),
    secondScale=o.optDouble("secondScale",d.secondScale.toDouble()).toFloat().coerceIn(0.5f,1.2f),burnRes=o.optInt("burnRes",0).coerceIn(0,2),
    burnHevc=o.optBoolean("burnHevc"),burnFps30=o.optBoolean("burnFps30"),
    // Before 2.19 three sizes: the same size as a scale of the middle one.
    burnTextScale=(if(o.has("burnTextScale")) o.optDouble("burnTextScale",1.0).toFloat() else SubtitleLook.sizes[o.optInt("burnSize",1).coerceIn(0,2)]/SubtitleLook.sizes[1]).coerceIn(0.5f,1.8f),
    burnBoxColor=o.optInt("burnBoxColor",d.burnBoxColor),burnBoxWide=o.optBoolean("burnBoxWide"),burnBoxOne=o.optBoolean("burnBoxOne"),burnShadow=o.optBoolean("burnShadow"),burnTrashSource=o.optBoolean("burnTrashSource"),safeArea=o.optBoolean("safeArea"),logo=o.optString("logo",""),logoCorner=o.optInt("logoCorner",0).coerceIn(0,3),
    logoSize=o.optDouble("logoSize",d.logoSize.toDouble()).toFloat().coerceIn(0.05f,0.5f),logoAlpha=o.optDouble("logoAlpha",d.logoAlpha.toDouble()).toFloat().coerceIn(0.1f,1f),
    overlap=o.optBoolean("overlap",true),npu=o.optBoolean("npu",true),speakersAuto=o.optBoolean("speakersAuto"),speakerCount=o.optInt("speakerCount",0).coerceIn(0,8),speakerStyle=o.optInt("speakerStyle",d.speakerStyle).coerceIn(0,2),
    speakerColors=o.optBoolean("speakerColors"),speakerSplit=o.optInt("speakerSplit",1).coerceIn(0,2),
    karaoke=o.optBoolean("karaoke"),karaokeColor=o.optInt("karaokeColor",d.karaokeColor),burnQuality=o.optInt("burnQuality",2).coerceIn(0,2),
    boost=if(o.has("noise")) o.optBoolean("whisperBoost") else legacyEnhance(o)==2,smart=o.optBoolean("smart"),smartModel=o.optString("smartModel",""),
    sleepAfter=o.optBoolean("sleepAfter",true),keepAll=o.optBoolean("keepAll"),gapFill=o.optBoolean("gapFill",true),dialogue=o.optBoolean("dialogue"),boostStrong=o.optBoolean("boostStrong"),netflixLines=o.optBoolean("netflixLines"),quickModel=o.optString("quickModel",""),ultraTrack=o.optBoolean("fullTrack"),quickCheck=o.optBoolean("quickCheck",true),deepRecovery=o.optBoolean("deepRecovery"),recoverySeconds=o.optInt("recoverySeconds",20).coerceIn(0,180))
  }
 /** Before 2.11 one choice: 0 none, 1 light, 2 whisper, 3 noisy, 4 AI. */
 private fun legacyEnhance(o: JSONObject) = if(o.has("enhance")) o.optInt("enhance",1) else if(o.optBoolean("boost")) 2 else 1
 private fun optionsJson(o: Options)=JSONObject().put("vad",o.vad).put("sensitivity",o.sensitivity).put("noise",o.noise).put("whisperBoost",o.boost).put("smart",o.smart).put("smartModel",o.smartModel).put("sleepAfter",o.sleepAfter).put("keepAll",o.keepAll).put("gapFill",o.gapFill).put("fullTrack",o.ultraTrack).put("quickCheck",o.quickCheck).put("deepRecovery",o.deepRecovery).put("recoverySeconds",o.recoverySeconds).put("dialogue",o.dialogue).put("boostStrong",o.boostStrong).put("netflixLines",o.netflixLines).put("quickModel",o.quickModel).put("lines",o.lines).put("secondPass",o.secondPass).put("languages",o.languages.joinToString(",")).put("burnSize",o.burnSize).put("burnBox",o.burnBox).put("burnX",o.burnX.toDouble()).put("burnY",o.burnY.toDouble()).put("autoPerformance2",o.autoPerformance).put("gpu",o.gpu).put("quality",o.quality).put("translate",o.translate).put("prompt",o.prompt).put("language",o.language).put("threads",o.threads).put("maxChars",o.maxChars).put("snap",o.snap)
  .put("burnFont",o.burnFont).put("burnColor",o.burnColor).put("burnOutline",o.burnOutline).put("burnBoxAlpha",o.burnBoxAlpha.toDouble()).put("secondColor",o.secondColor).put("secondScale",o.secondScale.toDouble())
  .put("burnRes",o.burnRes).put("burnHevc",o.burnHevc).put("burnFps30",o.burnFps30)
  .put("burnTextScale",o.burnTextScale.toDouble()).put("burnBoxColor",o.burnBoxColor).put("burnBoxWide",o.burnBoxWide).put("burnBoxOne",o.burnBoxOne).put("burnShadow",o.burnShadow).put("burnTrashSource",o.burnTrashSource).put("safeArea",o.safeArea).put("logo",o.logo).put("logoCorner",o.logoCorner).put("logoSize",o.logoSize.toDouble()).put("logoAlpha",o.logoAlpha.toDouble())
  .put("overlap",o.overlap).put("npu",o.npu).put("speakersAuto",o.speakersAuto).put("speakerCount",o.speakerCount).put("speakerStyle",o.speakerStyle).put("speakerColors",o.speakerColors).put("speakerSplit",o.speakerSplit).put("karaoke",o.karaoke).put("karaokeColor",o.karaokeColor).put("burnQuality",o.burnQuality)
  .put("fillers",o.fillers).put("digits",o.digits).put("rules",JSONArray().apply { o.rules.forEach { put(JSONArray().put(it.first).put(it.second)) } })

 fun init(c: Application) {
  context=c
  runCatching {
   val j=JSONObject(File(context.filesDir,"session.json").readText())
   val wasRunning=j.optBoolean("running")
   val options=optionsOf(j.optJSONObject("options")?:JSONObject(),wasRunning)
   var project=j.optString("project")
   // Older versions kept the cues in session.json: move them into a project.
   if(project.isBlank()) {
    project=UUID.randomUUID().toString()
    writeProject(project,j.optString("uri"),j.optString("name","لم يُختر ملف بعد"),cuesOf(j.optJSONArray("cues")),j.optLong("resume",-1L))
   }
   val p=runCatching { JSONObject(File(folder,"$project.json").readText()) }.getOrDefault(JSONObject())
   val cues=cuesOf(p.optJSONArray("cues"))
   mutable.value=StudioState(uri=p.optString("uri").ifBlank { null },name=p.optString("name","لم يُختر ملف بعد"),cues=cues,selectedModel=j.optString("model"),options=options,
    resumeMs=(if(wasRunning) cues.lastOrNull()?.endMs else p.optLong("resume",-1L).takeIf { it>=0 })?.takeIf { cues.isNotEmpty() },
    project=project,second=cuesOf(p.optJSONArray("second")),speakers=speakersOf(p.optJSONArray("speakers")),turns=turnsOf(p.optJSONArray("turns")),suggestions=suggestionsOf(p.optJSONArray("suggestions")),missed=missedOf(p.optJSONArray("missed")),
    queue=j.optJSONArray("queue")?.let { q -> (0 until q.length()).map { q.getJSONObject(it).let { v -> QueueItem(v.getString("uri"), v.optString("name")) } } } ?: emptyList(),
    queueActive=j.optBoolean("queueActive") && wasRunning,secondName=p.optString("secondName"),status=if(wasRunning) "توقف التفريغ السابق · استُعيدت المقاطع المكتملة" else "استُعيدت الجلسة السابقة")
  }
  if(state.value.project.isBlank()) mutable.value=state.value.copy(project=UUID.randomUUID().toString())
  refreshProjects()
  scope.launch {
   state.map { it.copy(progress = 0, status = "", report = null, canUndo = false, canRedo = false) }.distinctUntilChanged()
    .sample(1200).collect { save() }
  }
 }
 fun update(f: (StudioState)->StudioState) { synchronized(lock) { mutable.value=f(mutable.value) } }

 /** Cue edits go through here so they can be undone. */
 private fun edit(f: (List<Cue>)->List<Cue>) { synchronized(lock) {
  val before=mutable.value.cues
  val after=f(before)
  if(after!=before) {
   undoStack.addLast(before); if(undoStack.size>60) undoStack.removeFirst(); redoStack.clear()
   mutable.value=mutable.value.copy(cues=after,canUndo=true,canRedo=false)
  }
 } }
 fun undo() { synchronized(lock) { undoStack.removeLastOrNull()?.let { redoStack.addLast(mutable.value.cues); mutable.value=mutable.value.copy(cues=it,canUndo=undoStack.isNotEmpty(),canRedo=true) } } }
 fun redo() { synchronized(lock) { redoStack.removeLastOrNull()?.let { undoStack.addLast(mutable.value.cues); mutable.value=mutable.value.copy(cues=it,canUndo=true,canRedo=redoStack.isNotEmpty()) } } }
 private fun clearHistory() { undoStack.clear(); redoStack.clear() }

 fun addBatch(cues: List<Cue>) {
  val valid = cues.filter(Srt::validate).sortedBy(Cue::startMs)
  if (valid.isEmpty()) return
  update {
   val merged = it.cues + valid
   it.copy(cues = if ((it.cues.lastOrNull()?.startMs ?: 0L) <= valid.first().startMs) merged
                 else merged.sortedBy(Cue::startMs))
  }
 }
 /** Full track: the compared readings take the place of the first one's cues (one undo step). */
 fun rewrite(from: Long, fresh: List<Cue>): Boolean {
  var done=false
  edit { old -> FullTrack.replace(old,from,fresh.filter(Srt::validate))?.also { done=true } ?: old }
  return done
 }
 /** Replaces the cues inside [ranges] (ms pairs) with re-transcribed ones; undoable. */
 fun replaceRanges(ranges: LongArray, fresh: List<Cue>) { edit { cues ->
  fun inside(c: Cue): Boolean { val mid=(c.startMs+c.endMs)/2; var i=0; while(i+1<ranges.size) { if(mid in ranges[i]..ranges[i+1]) return true; i+=2 }; return false }
  val turns=state.value.turns
  val refined=fresh.filter(Srt::validate).map { it.copy(refined=true) }.let { if(turns.isEmpty()) it else Speakers.assign(it,turns) }
  (cues.filterNot(::inside) + refined).sortedBy(Cue::startMs)
 } }
 /** Saves a cue from the editor (see [revised]). */
 fun edit(cue: Cue) {
  if(!Srt.validate(cue)) return
  edit { it.map { old -> if(old.id==cue.id) cue else old }.sortedBy(Cue::startMs) }
  if(cue.speaker>=0) update { s -> s.copy(speakers = Speakers.forIds(s.speakers.map { it.id } + cue.speaker + cue.speaker2, s.speakers)) }
 }
 /** Replaces the cues with subtitles imported from a file (e.g. a translation). */
 fun replaceCues(cues: List<Cue>, status: String) { edit { cues.filter(Srt::validate).sortedBy(Cue::startMs) }; update { it.copy(resumeMs=null, status=status) } }
 /** Readability timing fix (one undoable step; words untouched); returns what changed. */
 fun fixReadability(maxChars: Int, lines: Int): Readability.Plan {
  var plan = Readability.Plan(emptyList(), 0, 0, 0, 0)
  val o = state.value.options
  edit { list -> Readability.fix(list, maxChars, lines, Readability.language(o), o.netflixLines).also { plan = it }.cues }
  return plan
 }
 /** Lines timed to the shot changes of the video (one undoable step). */
 fun snapToShots(cuts: LongArray, frameMs: Double): Readability.Snap {
  var snap = Readability.Snap(emptyList(), 0, 0)
  val o = state.value.options
  edit { list -> Readability.snapToShots(list, cuts, frameMs, Readability.language(o)).also { snap = it }.cues }
  return snap
 }
 /** The Netflix line-break rules on the existing cues (one undoable step); returns how many
  * cues got a different break. Two voices in one cue keep their lines. */
 fun rebreakLines(maxChars: Int): Int {
  var changed = 0
  edit { list -> list.map { c ->
   if (c.turn > 0 || c.overlap) c else LineBreaks.rebreak(c.text, maxChars, c.lang).let { t -> if (t != c.text) { changed++; c.copy(text = t) } else c }
  } }
  return changed
 }
 /** Quick review: line [id] as given ([text] and times, or as it is when [text] is null), its
  * doubt marks cleared, then, when [merge] is -1 or 1, joined to the line before (its words at
  * the end) or after (its words at the start). One undoable step; false when nothing changed
  * (the line was edited since, or has no neighbour on that side). */
 fun reviewed(id: String, before: String, text: String?, start: Long, end: Long, times: List<Long>, merge: Int = 0): Boolean {
  var done = false
  val o = state.value.options
  edit { list ->
   val cues = list.sortedBy { it.startMs }.toMutableList()
   val i = cues.indexOfFirst { it.id == id }
   if (i < 0 || cues[i].text != before) return@edit list
   val c = cues[i]
   var u = if (text == null) c.copy(doubt = emptyList()) else {
    val r = c.revised(text, start, end, reviewed = true)
    val n = Speakers.words(text).size
    r.copy(refined = true, words = if (times.size == n * 2) times.map { (it - start).toInt().coerceIn(0, (end - start).toInt()) } else r.words)
   }
   val j = i + merge
   if (merge != 0) {
    if (j !in cues.indices) return@edit list
    val joined = if (merge < 0) mergeCues(cues[j], u) else mergeCues(u, cues[j])
    // Laid out again as one or two lines (an over-long result is left to «ترتيب الجمل الطويلة»).
    val words = Speakers.words(joined.text)
    val fits = o.maxChars > 0 && o.lines >= 2 && words.sumOf { it.length } + words.size - 1 <= 2 * o.maxChars
    u = joined.copy(text = if (fits) Srt.twoLines(words, o.maxChars, o.netflixLines, joined.lang) else words.joinToString(" "))
    cues[minOf(i, j)] = u; cues.removeAt(maxOf(i, j))
   } else cues[i] = u
   done = true
   cues.sortedBy { it.startMs }
  }
  return done
 }
 /** The doubt marks of [id] cleared: its words were heard and are right. */
 fun confirm(id: String) { edit { list -> list.map { if (it.id == id && it.doubt.isNotEmpty()) it.copy(doubt = emptyList()) else it } } }
 /** Splits every over-long cue; returns how many cues were added. */
 fun splitLong(maxChars: Int, lines: Int): Int {
  var added = 0
  val rules = state.value.options.netflixLines
  edit { list -> list.flatMap { c -> Srt.split(c, maxChars, lines, rules).also { added += it.size - 1 } } }
  return added
 }
 fun delete(id: String) { edit { it.filterNot { c -> c.id==id } } }
 /** New assistant suggestions (replacing older ones for the same cues). */
 fun addSuggestions(found: List<Suggestion>) { if(found.isNotEmpty()) update { s -> s.copy(suggestions=s.suggestions.filterNot { old -> found.any { it.cueId==old.cueId } } + found) } }
 /** Accepts suggestions (one undo step). A cue edited since the suggestion was made is skipped. */
 fun acceptSuggestions(ids: Set<String>) {
  val picked=state.value.suggestions.filter { it.cueId in ids }
  val chosen=picked.filterNot { it.isRange }.associateBy { it.cueId }
  val stretches=picked.filter { it.isRange }
  val turns=state.value.turns
  edit { list ->
   var cues=list.map { c -> val s=chosen[c.id]
    if(s==null || c.text!=s.before) c else c.revised(s.after,c.startMs,c.endMs,reviewed=false).copy(ai=true,before=c.before.ifEmpty { c.text }) }
   // Re-transcribed stretches: the cues there are replaced, unless edited since.
   for(s in stretches) {
    val old=Refine.inside(cues,s.start,s.end)
    if(old.sortedBy { it.startMs }.joinToString(" ") { Proofread.flat(it.text) }!=s.before) continue
    // Never fewer lines than there were: suggestions saved by 2.35.0 and before joined them.
    val offered=s.cues.filter(Srt::validate).let { if(it.isNotEmpty() && it.size<old.size) Weave.into(old,it,s.start,s.end,state.value.options.maxChars,state.value.options.lines).filter(Srt::validate) else it }
    val fresh=offered.map { if(it in old) it else it.copy(refined=true) }.let { if(turns.isEmpty()) it else Speakers.assign(it,turns) }
    cues=(cues-old.toSet()+fresh).sortedBy(Cue::startMs)
   }
   cues
  }
  update { it.copy(suggestions=it.suggestions.filterNot { s -> s.cueId in ids }) }
 }
 /** The missing stretches of a full run ([append]: a resumed run adds to the ones before it). */
 fun setMissed(found: List<Missed>, append: Boolean) { update { s -> s.copy(missed = ((if (append) s.missed else emptyList()) + found).sortedBy { it.startMs }) }; save() }
 /** One stretch dealt with (listened to, or sent to be transcribed). */
 fun dropMissed(m: Missed) { update { s -> s.copy(missed = s.missed - m) }; save() }
 fun rejectSuggestions(ids: Set<String>) = update { it.copy(suggestions=it.suggestions.filterNot { s -> s.cueId in ids }) }
 /** Back to the text before the assistant changed it. */
 fun restore(id: String) { edit { list -> list.map { c -> if(c.id==id && c.before.isNotEmpty()) c.revised(c.before,c.startMs,c.endMs,reviewed=false).copy(ai=false,before="") else c } } }
 /** New start/end for one cue (timeline); word timing follows, marks stay. */
 fun retime(id: String, start: Long, end: Long) { edit { list -> list.map { c -> if(c.id==id && end>start) c.revised(c.text,start,end,reviewed=false) else c }.sortedBy(Cue::startMs) } }
 /** Splits a cue at [ms]: on the nearest word start when word timing is known, otherwise by letters. */
 fun splitAt(id: String, ms: Long): Boolean {
  val o=state.value.options; var done=false
  edit { list -> list.flatMap { c ->
   val w=c.wordList()
   if(c.id!=id || w.size<2 || ms<=c.startMs+100 || ms>=c.endMs-100) return@flatMap listOf(c)
   val k=if(c.timed()) (1 until w.size).minByOrNull { kotlin.math.abs(c.startMs+c.words[2*it]-ms) }!!
    else { val total=w.sumOf { it.length+1 }.toDouble(); var acc=0; (1 until w.size).minByOrNull { i -> acc=w.take(i).sumOf { it.length+1 }; kotlin.math.abs(acc/total-(ms-c.startMs).toDouble()/(c.endMs-c.startMs)) }!! }
   fun lay(part: List<String>) = if(o.lines>=2 && o.maxChars>0) Srt.twoLines(part,o.maxChars,o.netflixLines,c.lang) else part.joinToString(" ")
   done=true
   listOf(c.slice(0,k,lay(w.subList(0,k)),c.startMs,ms), c.slice(k,w.size,lay(w.subList(k,w.size)),ms,c.endMs))
  } }
  return done
 }
 fun merge(id: String) { edit { list ->
  val cues=list.toMutableList(); val i=cues.indexOfFirst { it.id==id }
  if(i>=0 && i<cues.lastIndex) { val a=cues[i]; val b=cues.removeAt(i+1); cues[i]=mergeCues(a,b) }
  cues
 } }
 /** Moves cues by [ms] (all, or from [fromMs] on); never before zero. */
 fun shift(ms: Long, fromMs: Long = Long.MIN_VALUE) { edit { list -> list.map { c ->
  if(c.startMs<fromMs) c else { val d=maxOf(ms,-c.startMs); c.copy(startMs=c.startMs+d,endMs=c.endMs+d) } } } }
 /** Replaces text in all cues; returns the number of cues changed. */
 fun replaceAll(find: String, with: String, ignoreCase: Boolean = true): Int {
  if(find.isEmpty()) return 0
  var changed=0
  edit { list -> list.map { c -> val t=c.text.replace(find,with,ignoreCase); if(t!=c.text) { changed++; c.revised(t,c.startMs,c.endMs) } else c } }
  return changed
 }
 /** Applies the clean-up settings to existing cues; returns the number changed. */
 fun cleanup(): Int {
  val o=state.value.options; var changed=0
  edit { list -> list.map { c -> Cleanup.apply(c,o).also { if(it!=c) changed++ } }.filter { it.text.isNotBlank() } }
  return changed
 }

 // ---------- speakers ----------
 /** Stores diarization [turns] and gives every cue its voice (undoable). */
 fun applySpeakers(turns: List<Turn>) {
  edit { cues -> Speakers.assign(cues, turns) }
  update { s ->
   val ids = s.cues.flatMap { listOf(it.speaker, it.speaker2) }.filter { it >= 0 }.toSet() + turns.map { it.speaker }
   s.copy(turns = turns, speakers = Speakers.forIds(ids, s.speakers))
  }
 }
 /** The cues where two voices talk at once, written again (undoable); returns how many places changed. */
 /** Quick review: lines (by id) that give way to new ones, all in one undo step. */
 fun applyReview(fixes: List<Pair<List<Cue>, List<Cue>>>) {
  if (fixes.isEmpty()) return
  val gone = fixes.flatMap { it.first }.map { it.id }.toSet(); val fresh = fixes.flatMap { it.second }.filter(Srt::validate)
  edit { cues -> (cues.filterNot { it.id in gone } + fresh).sortedBy(Cue::startMs) }
  // Places that have words now need no listening.
  update { s -> s.copy(missed = s.missed.filterNot { m -> fresh.any { it.startMs < m.endMs && it.endMs > m.startMs } }) }
 }
 fun applyOverlap(fixes: List<Overlap.Fix>): Int {
  if (fixes.isEmpty()) return 0
  val turns = state.value.turns
  edit { cues ->
   val new = Overlap.apply(cues, fixes)
   if (turns.isEmpty()) new else { val fresh = fixes.flatMap { it.cues }.map { it.id }.toSet(); new.map { c -> if (c.id in fresh && !c.overlap) Speakers.assign(listOf(c), turns).single() else c } }
  }
  update { s -> s.copy(suggestions = s.suggestions.filterNot { g -> if (g.isRange) fixes.any { it.from < g.end && it.to > g.start } else fixes.any { f -> f.old.any { it.id == g.cueId } } }) }
  return fixes.size
 }
 fun renameSpeaker(id: Int, name: String) = update { s -> s.copy(speakers = Speakers.forIds(s.speakers.map { it.id } + id, s.speakers).map { if (it.id == id) it.copy(name = name.trim().ifBlank { Speakers.defaultName(id) }) else it }) }
 fun recolorSpeaker(id: Int, color: Int) = update { s -> s.copy(speakers = Speakers.forIds(s.speakers.map { it.id } + id, s.speakers).map { if (it.id == id) it.copy(color = color) else it }) }
 /** Treats voice [from] as [into] everywhere (diarization split one person in two). */
 fun mergeSpeakers(from: Int, into: Int) {
  if (from == into) return
  fun Cue.moved(): Cue { val a = if (speaker == from) into else speaker; val b = if (speaker2 == from) into else speaker2
   return if (b == a) copy(speaker = a, speaker2 = -1, turn = 0) else copy(speaker = a, speaker2 = b) }
  edit { cues -> cues.map { it.moved() } }
  update { s -> s.copy(turns = s.turns.map { if (it.speaker == from) it.copy(speaker = into) else it }, speakers = s.speakers.filterNot { it.id == from }) }
 }
 /** Sets the voice of one cue (or of its second voice when [second]). */
 fun setSpeaker(cueId: String, speaker: Int, second: Boolean = false) {
  edit { cues -> cues.map { c -> if (c.id != cueId) c else if (second) c.copy(speaker2 = speaker) else c.copy(speaker = speaker).let { if (it.speaker2 == speaker) it.copy(speaker2 = -1, turn = 0) else it } } }
  update { s -> s.copy(speakers = Speakers.forIds(s.speakers.map { it.id } + speaker, s.speakers)) }
 }
 /** Starts a new voice for one cue (a person diarization missed). */
 fun newSpeakerFor(cueId: String): Int {
  val id = (state.value.speakers.map { it.id } + state.value.cues.map { it.speaker } + (-1)).max() + 1
  setSpeaker(cueId, id); return id
 }
 fun clearSpeakers() { edit { cues -> cues.map { it.copy(speaker = -1, speaker2 = -1, turn = 0, overlap = false) } }; update { it.copy(speakers = emptyList(), turns = emptyList()) } }

 // ---------- projects ----------
 private fun writeProject(id: String, uri: String, name: String, cues: List<Cue>, resume: Long, second: List<Cue> = emptyList(), secondName: String = "", speakers: List<Speaker> = emptyList(), turns: List<Turn> = emptyList(), suggestions: List<Suggestion> = emptyList(), missed: List<Missed> = emptyList()) {
  val j=JSONObject().put("id",id).put("uri",uri).put("name",name).put("resume",resume).put("updated",System.currentTimeMillis())
   .put("cues",JSONArray().apply { cues.forEach { put(cueJson(it)) } })
   .put("secondName",secondName).put("second",JSONArray().apply { second.forEach { put(cueJson(it)) } })
   .put("speakers",JSONArray().apply { speakers.forEach { put(JSONObject().put("id",it.id).put("name",it.name).put("color",it.color)) } })
   .put("turns",JSONArray().apply { turns.forEach { t -> put(t.start); put(t.end); put(t.speaker) } })
   .put("suggestions",JSONArray().apply { suggestions.forEach { put(JSONObject().put("cue",it.cueId).put("before",it.before).put("after",it.after).apply {
    if(it.isRange) { put("start",it.start); put("end",it.end); put("model",it.model); put("cues",JSONArray().apply { it.cues.forEach { c -> put(cueJson(c)) } }) } }) } })
  j.put("missed",JSONArray().apply { missed.forEach { put(it.startMs); put(it.endMs); put(it.sure) } })
  val temp=File(folder,"$id.tmp"); temp.writeText(j.toString()); check(temp.renameTo(File(folder,"$id.json")))
 }
 private fun refreshProjects() = runCatching {
  projectList.value=folder.listFiles()?.filter { it.extension=="json" }?.mapNotNull { f -> runCatching {
   val j=JSONObject(f.readText()); val cues=j.optJSONArray("cues")?.length()?:0
   if(cues==0 && j.optString("uri").isBlank()) null else ProjectInfo(j.getString("id"),j.optString("name"),j.optString("uri"),cues,j.optLong("updated"))
  }.getOrNull() }?.sortedByDescending { it.updated } ?: emptyList()
 }
 /** Starts a new project for a newly opened file; the current one stays in the library. */
 fun newProject(uri: String, name: String) {
  if(state.value.running) return
  save(); clearHistory()
  update { it.copy(project=UUID.randomUUID().toString(), uri=uri, name=name, cues=emptyList(), second=emptyList(), secondName="", speakers=emptyList(), turns=emptyList(), suggestions=emptyList(), missed=emptyList(), resumeMs=null, progress=0, report=null, status="جاهز للتفريغ", canUndo=false, canRedo=false) }
  save(); refreshProjects()
 }
 fun openProject(id: String) {
  if(state.value.running || id==state.value.project) return
  save()
  val j=runCatching { JSONObject(File(folder,"$id.json").readText()) }.getOrNull() ?: return
  clearHistory()
  val cues=cuesOf(j.optJSONArray("cues"))
  update { it.copy(project=id, uri=j.optString("uri").ifBlank { null }, name=j.optString("name"), cues=cues, second=cuesOf(j.optJSONArray("second")), secondName=j.optString("secondName"), speakers=speakersOf(j.optJSONArray("speakers")), turns=turnsOf(j.optJSONArray("turns")), suggestions=suggestionsOf(j.optJSONArray("suggestions")), missed=missedOf(j.optJSONArray("missed")), resumeMs=j.optLong("resume",-1L).takeIf { r -> r>=0 && cues.isNotEmpty() }, report=null, status="فُتح المشروع", canUndo=false, canRedo=false) }
  refreshProjects()
 }
 /** Something is working on the open project (transcription, burn or assistant). */
 fun busy() = state.value.running || Burns.state.value.running || Assistant.state.value.running
 /** Nothing open, like a fresh start (the player closes too); the project stays in the library. */
 fun closeProject(): Boolean {
  if(busy()) return false
  save(); clearToEmpty(); return true
 }
 private fun clearToEmpty() {
  clearHistory()
  update { it.copy(project=UUID.randomUUID().toString(), uri=null, name="لم يُختر ملف بعد", cues=emptyList(), second=emptyList(), secondName="", speakers=emptyList(), turns=emptyList(), suggestions=emptyList(), missed=emptyList(), resumeMs=null, progress=0, report=null, status="جاهز · اختر ملفاً", canUndo=false, canRedo=false) }
  Assistant.update { a -> if(a.running) a else a.copy(message="", progress=0) }
  save(); refreshProjects()
 }
 /** Deletes projects, the open one included (then nothing is open). The decoded audio kept for
  * their files goes too when no other project uses it; the video itself is never touched. */
 fun deleteProjects(ids: Set<String>): Boolean {
  if(ids.isEmpty()) return true
  val current=state.value.project in ids
  if(current && busy()) return false
  val uris=ids.mapNotNull { id -> runCatching { JSONObject(File(folder,"$id.json").readText()).optString("uri") }.getOrNull()?.ifBlank { null } } +
   (if(current) listOfNotNull(state.value.uri) else emptyList())
  ids.forEach { File(folder,"$it.json").delete() }
  if(current) clearToEmpty() else refreshProjects()
  val stillUsed=projects.value.map { it.uri }.toSet()+listOfNotNull(state.value.uri)
  uris.distinct().filter { it !in stillUsed }.forEach { u -> runCatching { AudioCache.forget(context, android.net.Uri.parse(u)) } }
  return true
 }
 fun deleteProject(id: String) = deleteProjects(setOf(id))

 // ---------- queue ----------
 fun enqueue(items: List<QueueItem>) = update { s -> s.copy(queue = s.queue + items.filter { i -> s.queue.none { it.uri == i.uri } }) }
 fun dequeue(index: Int) = update { s -> s.copy(queue = s.queue.filterIndexed { i, _ -> i != index }) }
 fun stopQueue() = update { it.copy(queueActive = false) }
 /** Opens the next queued file as a new project; null when the queue is empty. */
 fun nextFromQueue(): QueueItem? {
  val next = state.value.queue.firstOrNull() ?: run { update { it.copy(queueActive = false) }; return null }
  update { it.copy(queue = it.queue.drop(1), queueActive = true) }
  if (state.value.uri == next.uri && state.value.cues.isEmpty()) update { it.copy(name = next.name) } else newProject(next.uri, next.name)
  return next
 }

 @Synchronized fun save() {
  val s = state.value
  val j=JSONObject().put("model",s.selectedModel).put("running",s.running).put("project",s.project).put("options",optionsJson(s.options))
   .put("queueActive",s.queueActive).put("queue",JSONArray().apply { s.queue.forEach { put(JSONObject().put("uri",it.uri).put("name",it.name)) } })
  runCatching { val temp=File(context.filesDir,"session.tmp"); temp.writeText(j.toString()); check(temp.renameTo(File(context.filesDir,"session.json"))) }
  // An empty project (nothing opened yet) is not written, so closing leaves no empty files.
  runCatching { if(s.project.isNotBlank() && (s.uri!=null || s.cues.isNotEmpty())) writeProject(s.project,s.uri?:"",s.name,s.cues,s.resumeMs?:-1L,s.second,s.secondName,s.speakers,s.turns,s.suggestions,s.missed) }
  scope.launch { refreshProjects() }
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
 /** [threads], but no more than the fast cores the app may use at this moment: Android takes cores
  * from an app in the background, and ONNX Runtime's threads then fight over what is left. The
  * whisper engine sees to that itself, window by window (cpu_cores.h). */
 fun now(option: Int): Int {
  val allowed = runCatching { File("/proc/self/status").useLines { l -> cores(l.first { it.startsWith("Cpus_allowed_list") }.substringAfter(':')) } }.getOrNull()
  if (allowed.isNullOrEmpty()) return threads(option)
  val freqs = allowed.map { cpu -> runCatching { File("/sys/devices/system/cpu/cpu$cpu/cpufreq/cpuinfo_max_freq").readText().trim().toLong() }.getOrDefault(0L) }
  return minOf(threads(option), fast(freqs))
 }
 /** "0-2,5" → 0, 1, 2, 5. */
 internal fun cores(list: String) = list.trim().split(',').filter { it.isNotBlank() }.flatMap { r -> val a = r.substringBefore('-').trim().toInt(); a..r.substringAfter('-').trim().toInt() }
 internal fun fast(freqs: List<Long>): Int {
  val top = freqs.max(); if (top <= 0) return (freqs.size - 1).coerceIn(1, 6)
  val fast = freqs.count { it * 10 >= top * 7 }
  return if (fast < 2) (freqs.size - 1).coerceIn(1, 4) else fast.coerceAtMost(8)
 }
}

object NativeEngine {
 init { System.loadLibrary("whisperstudio") }
 external fun reset()
 external fun cancel()
 /** Diagnosis of [fromMs, toMs]: speech@medium, maybe@medium, speech@highest, maybe@highest,
  * level and background (dBFS), louder-than-background share; null on failure. */
 external fun speechStats(pcm: String, vadModel: String, fromMs: Long, toMs: Long): FloatArray?
 external fun limitNext(milliseconds: Long)
 external fun modelWindows(pcm: String, vad: String, sensitivity: Int, resume: Long, seconds: Int, ranges: LongArray?): LongArray
 external fun prepareModelWindow(samples: FloatArray, flags: Int)
 /** First and last ms of talk in the samples (voice network), or null. */
 external fun voiceSpan(samples: FloatArray): LongArray?
 /** An object with encode(FloatArray, Int): FloatArray? that does Parakeet's encoder in the next runs; null: the engine. */
 external fun encoder(encoder: Any?)
 external fun recoverySource(path: String, fd: Int, ordinal: Int)
 external fun captureNext(path: String)
 external fun transcribe(model: String, pcm: String, vadModel: String, gpu: Boolean, vad: Boolean, sensitivity: Int, enhance: Int, quality: Int, language: String, threads: Int, maxChars: Int, lines: Int, snap: Boolean, secondPass: Boolean, resumeMs: Long, translate: Boolean, prompt: String, languages: String, ranges: LongArray?, callback: Callback)
 interface Callback {
  /** confidence: one value 0-100 per whitespace-separated word of the text. */
  /** wordTimes: absolute start/end ms of each word (may be empty). */
  fun onSegment(start: Long, end: Long, utf8: ByteArray, confidence: ByteArray, wordTimes: IntArray, language: String)
  /** Gap fill: words heard in speech that got no words (same layout as [onSegment]); a suggestion, not a cue. */
  fun onGap(start: Long, end: Long, utf8: ByteArray, confidence: ByteArray, wordTimes: IntArray, language: String)
  /** Full track: the readings were compared; the cues that follow (onSegment) replace every cue
   * from [from] ms on. [changed]: how many words differ from the first reading. */
  fun onRewrite(from: Long, changed: Int) {}
  /** Speech that still got no words after the run (ms), and how sure Silero is of it (0-100). */
  fun onHole(start: Long, end: Long, sure: Int) {}
  fun onProgress(percent: Int, message: String)
  /** 1 = the GPU backend failed on this device; it was switched off. */
  fun onNotice(kind: Int)
 }
}
