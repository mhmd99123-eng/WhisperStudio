package com.whisperstudio

/** One voice in a project: its id from diarization, an editable name and a colour (ARGB). */
data class Speaker(val id: Int, val name: String, val color: Int)

/** Who spoke when (ms on the source timeline). Turns of different speakers may overlap. */
data class Turn(val start: Long, val end: Long, val speaker: Int)

/** Speaker logic that needs no Android: assigning diarization turns to cues and
 * presenting cues with dialogue dashes or speaker names. */
object Speakers {
 val palette = intArrayOf(
  0xFFFFFFFF.toInt(), 0xFFFFD54F.toInt(), 0xFF4DD0E1.toInt(), 0xFFAED581.toInt(),
  0xFFF48FB1.toInt(), 0xFFFFB74D.toInt(), 0xFFB39DDB.toInt(), 0xFF90CAF9.toInt())
 /** How speakers appear in subtitles: none, a dash per voice in two-voice cues, or names. */
 const val STYLE_NONE = 0; const val STYLE_DASHES = 1; const val STYLE_NAMES = 2

 fun defaultName(id: Int) = "متحدث ${id + 1}"
 fun name(list: List<Speaker>, id: Int) = list.firstOrNull { it.id == id }?.name ?: defaultName(id)
 fun color(list: List<Speaker>, id: Int) = list.firstOrNull { it.id == id }?.color ?: palette[Math.floorMod(id, palette.size)]
 /** Keeps names and colours already given to these ids; new ids get defaults. */
 fun forIds(ids: Collection<Int>, existing: List<Speaker>): List<Speaker> =
  ids.filter { it >= 0 }.distinct().sorted().map { id -> existing.firstOrNull { it.id == id } ?: Speaker(id, defaultName(id), palette[id % palette.size]) }

 private val space = Regex("\\s+")
 fun words(text: String): List<String> = text.trim().split(space).filter { it.isNotEmpty() }

 // ---------------------------------------------------------------- assignment

 private class Index(turns: List<Turn>) {
  val list = turns.filter { it.end > it.start }.sortedBy { it.start }
  private val starts = LongArray(list.size) { list[it].start }
  private val reach = LongArray(list.size).also { r -> var m = Long.MIN_VALUE; for (i in list.indices) { m = maxOf(m, list[i].end); r[i] = m } }
  /** Turns that overlap [a, b). */
  fun overlapping(a: Long, b: Long): List<Turn> {
   var low = 0; var high = starts.size
   while (low < high) { val m = (low + high) ushr 1; if (starts[m] < b) low = m + 1 else high = m }
   val out = ArrayList<Turn>(4)
   var i = low - 1
   while (i >= 0 && reach[i] > a) { val t = list[i]; if (t.end > a) out += t; i-- }
   return out
  }
  /** Speaker of the turn closest to [t], if within [limit] ms. */
  fun nearest(t: Long, limit: Long): Int {
   val around = overlapping(t - limit, t + limit)
   return around.minByOrNull { if (t < it.start) it.start - t else if (t > it.end) t - it.end else 0L }?.speaker ?: -1
  }
 }

 private fun coverage(a: Long, b: Long, turns: List<Turn>): Map<Int, Long> {
  val out = HashMap<Int, Long>()
  for (t in turns) { val d = minOf(b, t.end) - maxOf(a, t.start); if (d > 0) out[t.speaker] = (out[t.speaker] ?: 0L) + d }
  return out
 }

 /** Milliseconds in [a, b) where two or more different speakers talk at once. */
 internal fun simultaneous(a: Long, b: Long, turns: List<Turn>): Long {
  val events = ArrayList<Triple<Long, Int, Int>>() // time, +1/-1, speaker
  for (t in turns) { val s = maxOf(a, t.start); val e = minOf(b, t.end); if (e > s) { events += Triple(s, 1, t.speaker); events += Triple(e, -1, t.speaker) } }
  events.sortWith(compareBy({ it.first }, { it.second }))
  val active = HashMap<Int, Int>()
  var last = a; var total = 0L
  for ((time, delta, speaker) in events) {
   if (active.count { it.value > 0 } >= 2) total += time - last
   last = time
   active[speaker] = (active[speaker] ?: 0) + delta
  }
  return total
 }

 private data class Run(val speaker: Int, val from: Int, val to: Int, val ms: Long)

 /** Gives every cue its speaker from diarization [turns]. With word timing, a cue in
  * which a second voice answers gets [Cue.turn] (the first word of that voice) so it
  * can be shown as a two-line dialogue. [Cue.overlap] flags simultaneous speech or a
  * rapid back-and-forth inside one cue, for review. */
 fun assign(cues: List<Cue>, turns: List<Turn>): List<Cue> {
  val index = Index(turns)
  if (index.list.isEmpty()) return cues.map { it.copy(speaker = -1, speaker2 = -1, turn = 0, overlap = false) }
  return cues.map { c -> assignOne(c, index) }
 }

 private fun assignOne(c: Cue, index: Index): Cue {
  val a = c.startMs; val b = maxOf(c.endMs, c.startMs + 1)
  val near = index.overlapping(a, b)
  if (near.isEmpty()) return c.copy(speaker = index.nearest((a + b) / 2, 1500), speaker2 = -1, turn = 0, overlap = false)
  val cover = coverage(a, b, near)
  val ranked = cover.entries.sortedByDescending { it.value }
  val main = ranked.first().key
  val duration = b - a
  val together = simultaneous(a, b, near)
  var overlap = together >= 500 && together * 10 >= duration * 3
  val w = words(c.text)
  if (c.words.size == w.size * 2 && w.size >= 2) {
   val voice = IntArray(w.size) { i ->
    val ws = a + c.words[2 * i]; val we = maxOf(a + c.words[2 * i + 1], ws + 1)
    val here = coverage(ws, we, near).maxByOrNull { it.value }?.key
    here ?: index.nearest((ws + we) / 2, 1000).takeIf { it >= 0 } ?: main
   }
   var runs = ArrayList<Run>()
   for (i in w.indices) {
    val ms = maxOf(1L, (c.words[2 * i + 1] - c.words[2 * i]).toLong())
    val last = runs.lastOrNull()
    if (last != null && last.speaker == voice[i]) runs[runs.lastIndex] = last.copy(to = i + 1, ms = last.ms + ms) else runs += Run(voice[i], i, i + 1, ms)
   }
   // Diarization edges are fuzzy by a few hundred ms: a lone short word does not make a turn.
   while (runs.size > 1) {
    val k = runs.indices.firstOrNull { (runs[it].to - runs[it].from <= 1 && runs[it].ms < 450) || runs[it].ms < 250 } ?: break
    val into = when { k == 0 -> 1; k == runs.lastIndex -> k - 1; runs[k - 1].ms >= runs[k + 1].ms -> k - 1; else -> k + 1 }
    val target = runs[into]
    runs[into] = target.copy(from = minOf(target.from, runs[k].from), to = maxOf(target.to, runs[k].to), ms = target.ms + runs[k].ms)
    runs.removeAt(k)
    // Neighbours of the same voice become one run.
    val merged = ArrayList<Run>()
    for (r in runs) { val l = merged.lastOrNull(); if (l != null && l.speaker == r.speaker) merged[merged.lastIndex] = l.copy(to = r.to, ms = l.ms + r.ms) else merged += r }
    runs = merged
   }
   return when (runs.size) {
    1 -> c.copy(speaker = runs[0].speaker, speaker2 = -1, turn = 0, overlap = overlap)
    2 -> c.copy(speaker = runs[0].speaker, speaker2 = runs[1].speaker, turn = runs[1].from, overlap = overlap)
    else -> c.copy(speaker = runs.groupBy { it.speaker }.maxByOrNull { e -> e.value.sumOf { it.ms } }!!.key, speaker2 = -1, turn = 0, overlap = true)
   }
  }
  // No word timing (e.g. imported subtitles): the voice heard most; two clear voices are flagged.
  val second = ranked.getOrNull(1)?.value ?: 0L
  if (second >= 700 && second * 10 >= duration * 3) overlap = true
  return c.copy(speaker = main, speaker2 = -1, turn = 0, overlap = overlap)
 }

 // ---------------------------------------------------------------- presentation

 /** True when [c] holds two voices one after the other that can be shown as dialogue. */
 fun isDialogue(c: Cue): Boolean = c.speaker >= 0 && c.speaker2 >= 0 && c.speaker != c.speaker2 && c.turn > 0 && c.turn < words(c.text).size

 /** Cues as they should be shown or exported. Dashes: a two-voice cue becomes
  * "- first voice / - second voice". Names: the speaker's name opens each change of voice. */
 fun present(cues: List<Cue>, style: Int, speakers: List<Speaker>): List<Cue> {
  if (style == STYLE_NONE || cues.none { it.speaker >= 0 }) return cues
  var last = Int.MIN_VALUE
  return cues.sortedBy { it.startMs }.map { c ->
   val w = words(c.text)
   if (isDialogue(c)) {
    val first = w.subList(0, c.turn).joinToString(" "); val second = w.subList(c.turn, w.size).joinToString(" ")
    last = c.speaker2
    if (c.text.startsWith("-") && "\n-" in c.text) c // already written with its dashes (Overlap)
    else if (style == STYLE_DASHES) c.copy(text = "- $first\n- $second")
    else c.copy(text = "${name(speakers, c.speaker)}: $first\n${name(speakers, c.speaker2)}: $second")
   } else {
    val shown = if (style == STYLE_NAMES && c.speaker >= 0 && c.speaker != last) c.copy(text = "${name(speakers, c.speaker)}: ${c.text.trim()}") else c
    if (c.speaker >= 0) last = c.speaker
    shown.copy(speaker2 = -1, turn = 0)
   }
  }
 }

 /** Speaker of each displayed line of a presented cue (-1 unknown). */
 fun lineSpeakers(c: Cue): List<Int> {
  val lines = c.text.split('\n').size
  return if (c.turn > 0 && c.speaker2 >= 0 && lines == 2) listOf(c.speaker, c.speaker2) else List(lines) { c.speaker }
 }

 /** Plain transcript: a paragraph per change of speaker, opened by the speaker's name. */
 fun transcript(cues: List<Cue>, speakers: List<Speaker>): String = buildString {
  var last = Int.MIN_VALUE
  fun say(speaker: Int, text: String) {
   if (speaker != last || isEmpty()) {
    if (isNotEmpty()) append("\n\n")
    if (speaker >= 0) append(name(speakers, speaker)).append(": ")
    last = speaker
   } else append(' ')
   append(text.replace('\n', ' ').trim())
  }
  for (c in cues.sortedBy { it.startMs }) {
   val w = words(c.text)
   if (isDialogue(c)) { say(c.speaker, w.subList(0, c.turn).joinToString(" ")); say(c.speaker2, w.subList(c.turn, w.size).joinToString(" ")) }
   else say(c.speaker, c.text)
  }
  append('\n')
 }

 /** Short summary for the quality report. */
 fun summary(cues: List<Cue>, speakers: List<Speaker>): String? {
  val talk = HashMap<Int, Long>()
  for (c in cues) if (c.speaker >= 0) talk[c.speaker] = (talk[c.speaker] ?: 0L) + (c.endMs - c.startMs)
  if (talk.isEmpty()) return null
  val total = talk.values.sum().coerceAtLeast(1)
  val share = talk.entries.sortedByDescending { it.value }.joinToString(" · ") { "${name(speakers, it.key)} ${it.value * 100 / total}%" }
  val overlaps = cues.count { it.overlap }
  return "المتحدثون: $share" + if (overlaps > 0) "\nتداخل أو تبادل سريع في $overlaps مقطع (فلتر «تداخل»)" else ""
 }
}

// ---------------------------------------------------------------- cue edits that keep word timing

/** Whitespace-separated words of the cue. */
fun Cue.wordList(): List<String> = Speakers.words(text)
/** True when [Cue.words] holds a start/end for every word. */
fun Cue.timed(): Boolean = words.isNotEmpty() && words.size == wordList().size * 2

/** The cue after the user changed its text and/or times: word timing and the
 * dialogue turn survive when the words still line up. Word marks are cleared when
 * [reviewed] (saved from the editor) or when the text changed. */
fun Cue.revised(newText: String, newStart: Long, newEnd: Long, reviewed: Boolean = true): Cue {
 val sameCount = Speakers.words(newText).size == wordList().size
 val shift = startMs - newStart
 val span = (newEnd - newStart).toInt()
 val rebased = if (sameCount && timed()) words.map { (it + shift).toInt().coerceIn(0, span) } else emptyList()
 return copy(startMs = newStart, endMs = newEnd, text = newText, doubt = if (reviewed || newText != text) emptyList() else doubt, words = rebased,
  turn = if (sameCount) turn else 0, speaker2 = if (sameCount) speaker2 else -1)
}

/** [a] followed by [b] as one cue: words, marks and voices are carried over. */
fun mergeCues(a: Cue, b: Cue): Cue {
 val na = a.wordList().size
 val start = minOf(a.startMs, b.startMs); val end = maxOf(a.endMs, b.endMs)
 val words = if (a.timed() && b.timed()) a.words.map { (it + a.startMs - start).toInt() } + b.words.map { (it + b.startMs - start).toInt() } else emptyList()
 val dialogue = a.turn == 0 && b.turn == 0 && a.speaker >= 0 && b.speaker >= 0 && a.speaker != b.speaker
 return a.copy(startMs = start, endMs = end, text = a.text.trim() + " " + b.text.trim(), doubt = a.doubt + b.doubt.map { it + na }, words = words,
  speaker = if (a.speaker >= 0) a.speaker else b.speaker, speaker2 = if (dialogue) b.speaker else a.speaker2, turn = if (dialogue) na else a.turn,
  overlap = a.overlap || b.overlap, refined = a.refined && b.refined)
}

/** Slice of a timed cue: words [from, to) with their own timing, marks and voice. */
fun Cue.slice(from: Int, to: Int, text: String, start: Long, end: Long): Cue {
 val ws = if (timed()) (from until to).flatMap { i -> listOf(words[2 * i], words[2 * i + 1]) }.map { (it + startMs - start).toInt().coerceIn(0, (end - start).toInt()) } else emptyList()
 val voiceTurn = turn - from
 val (sp, sp2, t) = when {
  turn <= 0 || speaker2 < 0 -> Triple(speaker, -1, 0)
  to <= turn -> Triple(speaker, -1, 0)
  from >= turn -> Triple(speaker2, -1, 0)
  else -> Triple(speaker, speaker2, voiceTurn)
 }
 return copy(id = java.util.UUID.randomUUID().toString(), startMs = start, endMs = end, text = text,
  doubt = doubt.filter { it in from until to }.map { it - from }, words = ws, speaker = sp, speaker2 = sp2, turn = t)
}

// ---------------------------------------------------------------- word highlight (karaoke)

/** Index of the word being spoken at [ms] (the last one that has started), or -1. */
fun Cue.wordAt(ms: Long, count: Int = wordList().size): Int {
 if (words.size != count * 2 || count == 0 || ms < startMs || ms >= endMs) return -1
 var low = 0; var high = count
 while (low < high) { val m = (low + high) ushr 1; if (startMs + words[2 * m] <= ms) low = m + 1 else high = m }
 return low - 1
}

/** Character range of every word of [originalText] inside [shown].text, where [shown]
 * is the same cue after [Speakers.present] (dashes or names may open its lines).
 * Null when the words cannot be found in order. */
fun wordRanges(shown: Cue, originalText: String): List<IntRange>? {
 val words = Speakers.words(originalText)
 val text = shown.text
 val prefixed = text.trim() != originalText.trim()
 val dialogue = shown.turn > 0 && shown.speaker2 >= 0 && text.count { it == '\n' } == 1
 val lineStarts = listOf(0) + text.indices.filter { text[it] == '\n' }.map { it + 1 }
 fun contentStart(line: Int): Int {
  val s = lineStarts.getOrElse(line) { return text.length }
  val end = text.indexOf('\n', s).let { if (it < 0) text.length else it }
  val l = text.substring(s, end)
  return when {
   !prefixed || (line > 0 && !dialogue) -> s
   l.startsWith("- ") -> s + 2
   else -> l.indexOf(": ").let { if (it >= 0) s + it + 2 else s }
  }
 }
 var cursor = contentStart(0)
 val out = ArrayList<IntRange>(words.size)
 for ((i, w) in words.withIndex()) {
  if (dialogue && i == shown.turn) cursor = maxOf(cursor, contentStart(1))
  val at = text.indexOf(w, cursor)
  if (at < 0) return null
  out += at until at + w.length
  cursor = at + w.length
 }
 return out
}

/** Highlight ranges for the spoken word of each shown cue, in the text the cues make
 * when trimmed and joined with '\n'. [originals]: cue id → text before [Speakers.present]. */
fun karaokeRanges(shown: List<Cue>, originals: Map<String, String>, ms: Long): List<IntRange> {
 val out = ArrayList<IntRange>(2)
 var offset = 0
 for (c in shown) {
  val t = c.text.trim()
  val original = originals[c.id] ?: t
  val i = c.wordAt(ms, Speakers.words(original).size)
  if (i >= 0) wordRanges(c.copy(text = t), original)?.getOrNull(i)?.let { out += (it.first + offset)..(it.last + offset) }
  offset += t.length + 1
 }
 return out
}
