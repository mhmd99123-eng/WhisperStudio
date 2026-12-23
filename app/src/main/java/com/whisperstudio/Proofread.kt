package com.whisperstudio

/** A correction waiting for the user's yes or no: one cue's new text (context assistant),
 * or, for a re-transcription with a larger model, new [cues] for the stretch [start, end]
 * (the cues there now read [before]). */
data class Suggestion(val cueId: String, val before: String, val after: String,
                      val start: Long = -1, val end: Long = -1, val cues: List<Cue> = emptyList(), val model: String = "") {
 val isRange get() = start >= 0
}

/** Re-transcribing doubtful cues with a larger model. */
/** What a suggestion does to its line, for the two tabs of the review: [added] words that were
 * not written before (insertions, and the extra words of a longer replacement) and whether it
 * also [corrects] written words (replaces or removes them). New speech, even with corrections,
 * goes to «كلام جديد»: it is where a model can write words nobody said, so it is listened to. */
data class SuggestionKind(val added: Int, val corrects: Boolean) {
 val newSpeech get() = added > 0
 companion object {
  fun of(before: String, after: String): SuggestionKind {
   val old = Speakers.words(before); val new = Speakers.words(after)
   if (old.isEmpty()) return SuggestionKind(new.size, false)
   var added = 0; var corrects = false
   for (seg in Refine.segments(old, new)) {
    if (seg.same) continue
    added += maxOf(0, seg.new.size - seg.old.size)
    if (seg.old.isNotEmpty()) corrects = true
   }
   return SuggestionKind(added, corrects)
  }
 }
}

object Refine {
 /** Most doubtful first: share of uncertain words, then their number. */
 fun worstFirst(cues: List<Cue>): List<Cue> = cues.sortedWith(compareByDescending<Cue> { it.doubt.size.toDouble() / Speakers.words(it.text).size.coerceAtLeast(1) }.thenByDescending { it.doubt.size })

 /** Stretches (ms pairs) to re-transcribe: each cue with 0.4 s around it; cues closer than
  * [join] share one stretch while it stays under [max] (one encoder pass instead of two,
  * without re-reading much audio in between). */
 fun ranges(cues: List<Cue>, join: Long = 3_000, max: Long = 12_000): LongArray {
  val out = ArrayList<Long>()
  var start = -1L; var end = -1L
  for (c in cues.sortedBy { it.startMs }) {
   val a = (c.startMs - 400).coerceAtLeast(0); val b = c.endMs + 400
   if (start >= 0 && a - end <= join && b - start <= max) end = maxOf(end, b)
   else { if (start >= 0) { out += start; out += end }; start = a; end = b }
  }
  if (start >= 0) { out += start; out += end }
  return out.toLongArray()
 }

 /** Quick review: words heard again and their absolute start/end times. */
 data class Heard(val text: String, val times: List<Long>)

 /** Every word of a re-reading with its absolute start and end (spread by letters where the
  * model gave no word timing), in time order. */
 fun timedWords(fresh: List<Cue>): List<Pair<String, LongArray>> {
  val heard = ArrayList<Pair<String, LongArray>>()
  for (c in clean(fresh).sortedBy { it.startMs }) {
   val ws = c.wordList()
   if (ws.isEmpty()) continue
   if (c.timed()) ws.forEachIndexed { i, w -> heard += w to longArrayOf(c.startMs + c.words[2 * i], c.startMs + c.words[2 * i + 1]) }
   else {
    val total = ws.sumOf { it.length + 1 }.coerceAtLeast(1)
    val span = c.endMs - c.startMs
    var before = 0
    for (w in ws) { val a = c.startMs + span * before / total; before += w.length + 1; heard += w to longArrayOf(a, c.startMs + span * before / total) }
   }
  }
  return heard
 }

 /** The words a re-reading heard inside [from, to] (the line plus any seconds the user added);
  * the context read around it is left out. Null when nothing was heard there. */
 fun focus(fresh: List<Cue>, from: Long, to: Long, slack: Long = 150): Heard? {
  val kept = timedWords(fresh).filter { (_, t) -> (t[0] + t[1]) / 2 in (from - slack)..(to + slack) }
  if (kept.isEmpty()) return null
  return Heard(kept.joinToString(" ") { it.first }, kept.flatMap { listOf(it.second[0], it.second[1]) })
 }

 private val edge = Regex("""^[\p{P}\p{S}]+|[\p{P}\p{S}]+$""")
 /** A word as compared: without surrounding punctuation, lower case. */
 fun norm(word: String) = edge.replace(word, "").lowercase()
 /** One letter apart (added, dropped or changed), in words of four letters or more. */
 fun near(a: String, b: String): Boolean {
  if (minOf(a.length, b.length) < 4 || kotlin.math.abs(a.length - b.length) > 1) return false
  var i = 0; var j = 0; var edits = 0
  while (i < a.length && j < b.length) {
   if (a[i] == b[j]) { i++; j++; continue }
   if (++edits > 1) return false
   when { a.length > b.length -> i++; b.length > a.length -> j++; else -> { i++; j++ } }
  }
  return edits + (a.length - i) + (b.length - j) <= 1
 }

 /** Quick review: the stretch of a re-reading that is [line], found by its words and their
  * times together. Words heard inside [from, to] are kept (they were said in the line, or in
  * the seconds the user added); a word heard just outside is taken only when it is one of the
  * line's own words (an edge word the new reading timed a little differently), so a word cut at
  * the edge is not lost and the neighbouring line's words do not come in. Null when nothing of
  * the line was heard. */
 fun match(line: Cue, fresh: List<Cue>, from: Long, to: Long, previous: List<String> = emptyList(), next: List<String> = emptyList(), slack: Long = 150): Heard? {
  val heard = timedWords(fresh)
  if (heard.isEmpty()) return null
  val old = Speakers.words(line.text).map(::norm)
  val new = heard.map { norm(it.first) }
  val inside = heard.map { (_, t) -> (t[0] + t[1]) / 2 in (from - slack)..(to + slack) }
  // Only words about a second from the line can be its edge words (the context read around it).
  val close = heard.map { (_, t) -> (t[0] + t[1]) / 2 in (from - 1200)..(to + 1200) }
  val n = old.size; val m = heard.size
  val never = 1e6
  // Costs: leaving out a word heard inside the line costs more than taking it in; a word heard
  // outside is free to leave out and dear to take in, unless it is one of the line's words.
  fun skip(j: Int) = if (inside[j]) 1.5 else 0.0
  fun insert(j: Int) = if (inside[j]) 1.0 else if (close[j]) 1.5 else never
  fun substitute(i: Int, j: Int): Double {
   if (!close[j]) return never
   val base = when { old[i] == new[j] -> 0.0; near(old[i], new[j]) -> 0.5; else -> 1.0 }
   return if (base == 0.0 || inside[j]) base else base + 0.2
  }
  // d[i][j]: the line's first i words against heard words up to j, the stretch starting at
  // first[i][j]; words before the stretch are left out.
  val d = Array(n + 1) { DoubleArray(m + 1) }
  val first = Array(n + 1) { IntArray(m + 1) }
  var skipped = 0.0
  for (j in 0..m) {
   if (j == 0) { d[0][0] = 0.0; first[0][0] = 0; continue }
   skipped += skip(j - 1)
   val extend = d[0][j - 1] + insert(j - 1)
   if (skipped <= extend) { d[0][j] = skipped; first[0][j] = j } else { d[0][j] = extend; first[0][j] = first[0][j - 1] }
  }
  for (i in 1..n) {
   d[i][0] = d[i - 1][0] + 1.0; first[i][0] = 0
   for (j in 1..m) {
    val diagonal = d[i - 1][j - 1] + substitute(i - 1, j - 1)
    val dropped = d[i - 1][j] + 1.0
    val added = d[i][j - 1] + insert(j - 1)
    when {
     diagonal <= dropped && diagonal <= added -> { d[i][j] = diagonal; first[i][j] = first[i - 1][j - 1] }
     dropped <= added -> { d[i][j] = dropped; first[i][j] = first[i - 1][j] }
     else -> { d[i][j] = added; first[i][j] = first[i][j - 1] }
    }
   }
  }
  // Words after the stretch are left out too.
  var best = Double.MAX_VALUE; var end = 0; var rest = (0 until m).sumOf { skip(it) }
  for (j in 0..m) {
   if (j > 0) rest -= skip(j - 1)
   if (d[n][j] + rest < best) { best = d[n][j] + rest; end = j }
  }
  var start = first[n][end]
  // The new reading often times the neighbouring line's edge words into this one: the last words
  // that are the next line's first words (or the first words that are the previous line's last)
  // are its words, unless this line itself ends (begins) with them.
  val after = next.take(4).map(::norm); val before = previous.takeLast(4).map(::norm)
  for (k in minOf(after.size, end - start) downTo 1) {
   val tail = new.subList(end - k, end)
   if (tail == after.take(k) && old.takeLast(k) != tail) { end -= k; break }
  }
  for (k in minOf(before.size, end - start) downTo 1) {
   val head = new.subList(start, start + k)
   if (head == before.takeLast(k) && old.take(k) != head) { start += k; break }
  }
  if (end <= start) return null
  val kept = heard.subList(start, end)
  return Heard(kept.joinToString(" ") { it.first }, kept.flatMap { listOf(it.second[0], it.second[1]) })
 }

 /** A stretch of a line and of the new reading: the same word, or words that differ. */
 data class Segment(val old: List<String>, val new: List<String>) { val same get() = old == new }

 /** The line's words against the new reading's, word for word: unchanged words one by one (a
  * difference in punctuation or case alone counts as unchanged and keeps the line's own), and
  * each run of differences as one segment the user can take or leave. */
 fun segments(old: List<String>, new: List<String>): List<Segment> {
  val a = old.map(::norm); val b = new.map(::norm)
  val n = a.size; val m = b.size
  val lcs = Array(n + 1) { IntArray(m + 1) }
  for (i in n - 1 downTo 0) for (j in m - 1 downTo 0) lcs[i][j] = if (a[i] == b[j]) lcs[i + 1][j + 1] + 1 else maxOf(lcs[i + 1][j], lcs[i][j + 1])
  val out = ArrayList<Segment>()
  var i = 0; var j = 0; var fromI = 0; var fromJ = 0
  fun flush() { if (fromI < i || fromJ < j) out += Segment(old.subList(fromI, i), new.subList(fromJ, j)) }
  while (i < n && j < m) {
   if (a[i] == b[j]) { flush(); out += Segment(listOf(old[i]), listOf(old[i])); i++; j++; fromI = i; fromJ = j }
   else if (lcs[i + 1][j] >= lcs[i][j + 1]) i++ else j++
  }
  i = n; j = m; flush()
  return out
 }

 /** The words with the new reading taken where [chosen] is true (one flag per segment). */
 fun choose(segments: List<Segment>, chosen: List<Boolean>): List<String> =
  segments.flatMapIndexed { k, s -> if (s.same || chosen.getOrElse(k) { true }) s.new else s.old }

 /** Cues whose middle lies in [start, end]. */
 fun inside(cues: List<Cue>, start: Long, end: Long) = cues.filter { (it.startMs + it.endMs) / 2 in start..end }

 /** A stretch picked on the timeline, widened so it never cuts through a cue: every cue it
  * touches is re-transcribed whole (and replaced whole when the suggestion is accepted). */
 fun cover(cues: List<Cue>, start: Long, end: Long): Pair<Long, Long> {
  var a = minOf(start, end); var b = maxOf(start, end)
  for (c in cues) if (c.endMs > a && c.startMs < b) { a = minOf(a, c.startMs); b = maxOf(b, c.endMs) }
  return a.coerceAtLeast(0L) to b
 }

 /** Use the same 500 ms merge as the native engine so a decode window becomes one suggestion. */
 fun missedRanges(missed: List<Missed>, cues: List<Cue>, contextMs: Long): LongArray {
  val ranges = missed.map { cover(cues, it.startMs - contextMs, it.endMs + contextMs) }.sortedBy { it.first }
  val merged = ArrayList<Long>()
  for ((start, end) in ranges) {
   if (merged.isNotEmpty() && start - merged.last() <= 500L) merged[merged.lastIndex] = maxOf(merged.last(), end)
   else { merged += start; merged += end }
  }
  return merged.toLongArray()
 }

 /** New cues without the repetition a large model sometimes adds on a short clip: a cue
  * that says its sentence twice, or a cue that repeats the one before it. */
 fun clean(fresh: List<Cue>): List<Cue> {
  val out = ArrayList<Cue>()
  for (c in fresh.sortedBy { it.startMs }) {
   val w = Speakers.words(c.text)
   val half = w.size / 2
   val once = if (w.size >= 4 && w.size % 2 == 0 && w.subList(0, half) == w.subList(half, w.size)) c.copy(text = w.subList(0, half).joinToString(" "), words = emptyList(), doubt = emptyList()) else c
   if (out.isNotEmpty() && Proofread.flat(out.last().text) == Proofread.flat(once.text)) continue
   out += once
  }
  return out
 }

 /** A suggestion for one stretch, or null when the new text adds nothing (or is clearly
  * longer than what was said, which is a repetition rather than a correction). A stretch the
  * user picked because speech was missed is not [strict]: much more text is the point there. */
 fun suggestion(old: List<Cue>, fresh: List<Cue>, start: Long, end: Long, model: String, strict: Boolean = true, maxChars: Int = 0, lines: Int = 2): Suggestion? {
  val heard = clean(fresh)
  if (heard.isEmpty()) return null
  val before = old.sortedBy { it.startMs }.joinToString(" ") { Proofread.flat(it.text) }
  val a = Speakers.words(before); val b = heard.flatMap { Speakers.words(Proofread.flat(it.text)) }
  if (a == b) return null
  if (strict && a.isNotEmpty() && b.size > a.size * 9 / 5 + 4) return null
  // Far fewer words than are written: the model missed speech there, it does not correct it.
  if (strict && a.size >= 4 && b.size * 2 < a.size) return null
  // A correction goes into the lines that are there. Only a stretch the user picked and a model
  // that times its own words replace them as a whole.
  val cues = if (old.isNotEmpty() && (strict || heard.any { !it.timed() })) Weave.into(old, heard, start, end, maxChars, lines) else heard
  val after = cues.joinToString(" ") { Proofread.flat(it.text) }
  if (a == Speakers.words(after)) return null
  return Suggestion("range:$start", before, after, start, end, cues, model)
 }
}

/** New words put into the lines that are already there: every line keeps its place and times, and
 * only the words that differ change. (Replacing the lines by the new reading's own ones joined
 * short lines into long ones: 650 lines became 460, and speech the second model had missed went
 * with them.) */
internal object Weave {
 /** A word on the source timeline; [origin]: its place in the line it was in, -1 for a new one. */
 class W(val text: String, val start: Long, val end: Long, val doubt: Boolean = false, val origin: Int = -1)
 private val sentenceEnd = Regex("""[.!?\u2026\u061F]["')\]»”]*$""")

 /** A line's words on the timeline: its own word timing, otherwise spread by letters. */
 fun wordsOf(c: Cue): List<W> {
  val ws = c.wordList()
  if (c.timed()) return ws.mapIndexed { i, w -> W(w, c.startMs + c.words[2 * i], c.startMs + c.words[2 * i + 1], i in c.doubt, i) }
  return spread(ws, c.startMs, c.endMs).mapIndexed { i, w -> W(w.text, w.start, w.end, i in c.doubt, i) }
 }
 private fun spread(ws: List<String>, from: Long, to: Long): List<W> {
  val total = ws.sumOf { it.length + 1 }.coerceAtLeast(1); val span = (to - from).coerceAtLeast(0)
  var before = 0
  return ws.map { w -> val a = from + span * before / total; before += w.length + 1; W(w, a, from + span * before / total) }
 }
 private fun typical(ws: List<String>) = ws.sumOf { it.length + 1 } * 65L

 /** [c] with [ws] as its words (split when they no longer fit); itself when nothing changed. */
 fun line(c: Cue, ws: List<W>, maxChars: Int, lines: Int): List<Cue> {
  if (ws.isEmpty() || (ws.size == c.wordList().size && ws.indices.all { ws[it].origin == it })) return listOf(c)
  val start = minOf(c.startMs, ws.first().start); val end = maxOf(c.endMs, ws.last().end, start + 1)
  val span = (end - start).toInt()
  var at = 0
  val timing = if (c.text.isNotBlank() && !c.timed()) emptyList() else ws.flatMap { w ->
   val a = (w.start - start).toInt().coerceIn(at, span); val z = (w.end - start).toInt().coerceIn(a, span); at = a; listOf(a, z) }
  val turn = if (c.turn > 0) ws.indexOfFirst { it.origin >= c.turn }.coerceAtLeast(0) else 0
  val text = ws.joinToString(" ") { it.text }
  val made = c.copy(startMs = start, endMs = end, text = if (c.text.isBlank()) text else Proofread.layout(c.text, text, lines, maxChars), words = timing,
   doubt = ws.indices.filter { ws[it].doubt }, turn = turn, speaker2 = if (turn > 0) c.speaker2 else -1, ai = false, before = "")
  return Srt.split(made, maxChars, lines)
 }

 /** [fresh] (a new reading of [from, to]) woven into [old], the lines there. A line the new
  * reading has no words for stays: that a model heard nothing does not show nothing was said. */
 fun into(old: List<Cue>, fresh: List<Cue>, from: Long, to: Long, maxChars: Int, lines: Int): List<Cue> {
  val cues = old.sortedBy { it.startMs }
  val owner = ArrayList<Int>(); val all = ArrayList<W>()
  cues.forEachIndexed { k, c -> wordsOf(c).forEach { owner += k; all += it } }
  if (all.isEmpty()) return fresh
  val filled = List(cues.size) { ArrayList<W>() }
  val added = ArrayList<Cue>()
  var p = 0; var q = 0
  val times = Refine.timedWords(fresh)
  for (seg in Refine.segments(all.map { it.text }, fresh.flatMap { it.wordList() })) {
   val said = times.getOrNull(q)?.second?.get(0); q += seg.new.size
   if (seg.same) { filled[owner[p]] += all[p].let { W(it.text, it.start, it.end, false, it.origin) }; p++; continue }
   val k = seg.old.size; val n = seg.new.size
   if (k > 0) {
    // In place of the words it differs from; over several lines, each gets its share.
    seg.new.indices.groupBy { owner[p + it * k / n] }.forEach { (line, mine) ->
     val there = (p until p + k).filter { owner[it] == line }
     val words = mine.map { seg.new[it] }
     filled[line] += if (words.size == there.size) words.indices.map { W(words[it], all[there[it]].start, all[there[it]].end) } else spread(words, all[there.first()].start, all[there.last()].end)
    }
    p += k; continue
   }
   // Words where none were written: inside a line, or between two.
   val left = if (p > 0) owner[p - 1] else -1; val right = if (p < all.size) owner[p] else -1
   if (left == right) { filled[left] += spread(seg.new, all[p - 1].end, maxOf(all[p - 1].end, all[p].start)); continue }
   val open = if (left >= 0) cues[left].endMs else minOf(from, cues[right].startMs); val close = if (right >= 0) cues[right].startMs else maxOf(to, cues[left].endMs)
   val need = typical(seg.new)
   if (n >= 2 && close - open >= 1000) {
    val long = minOf(close - open - 160, maxOf(900L, need))
    // At about the time it was heard, inside the pause.
    val a = (said ?: if (left < 0) close else open).coerceIn(open + 80, maxOf(open + 80, close - 80 - long))
    added += line(Cue(startMs = a, endMs = a + long, text = "", lang = cues[maxOf(left, 0)].lang), spread(seg.new, a, a + long), maxChars, lines)
   } else if (left >= 0 && (right < 0 || !sentenceEnd.containsMatchIn(cues[left].text.trim()))) {
    val a = maxOf(all[p - 1].end, minOf(cues[left].endMs, all[p - 1].end)); filled[left] += spread(seg.new, a, maxOf(cues[left].endMs, minOf(close - 80, a + need)))
   } else {
    val z = all[p].start; filled[right] += spread(seg.new, minOf(cues[right].startMs, maxOf(open + 80, z - need)), z)
   }
  }
  return (cues.flatMapIndexed { k, c -> line(c, filled[k], maxChars, lines) } + added).sortedBy { it.startMs }
 }
}

/** Words heard when a stretch of speech that produced no words was read again on its own
 * (gap fill, Parakeet). Times are absolute ms, a start and an end per word (may be empty). */
data class Gap(val start: Long, val end: Long, val words: List<String>, val times: List<Long> = emptyList(), val confidence: List<Int> = emptyList())

/** Gap fill: the words found in a gap are offered as a suggestion that puts them, in time
 * order, into the cue around them (or a new cue where there was none). Nothing changes
 * until the user accepts it. */
object Gaps {
 const val LABEL = "سد الثغرات"
 private val edge = Regex("""^[\p{P}\p{S}]+|[\p{P}\p{S}]+$""")
 private fun bare(word: String) = edge.replace(word, "").lowercase()

 private fun wordsOf(g: Gap, doubtPercent: Int): List<Weave.W> {
  val n = g.words.size
  val timed = g.times.size == n * 2
  val sure = g.confidence.size == n
  val span = (g.end - g.start).coerceAtLeast(1)
  return g.words.mapIndexed { i, w ->
   val a = if (timed) g.times[2 * i] else g.start + span * i / n
   val z = if (timed) g.times[2 * i + 1] else g.start + span * (i + 1) / n
   Weave.W(w, a, maxOf(a, z), sure && g.confidence[i] < doubtPercent)
  }
 }

 fun suggestions(cues: List<Cue>, gaps: List<Gap>, maxChars: Int, lines: Int, doubtPercent: Int = 40): List<Suggestion> {
  val sorted = cues.sortedBy { it.startMs }
  // Each gap widened to the cues it touches; gaps that share cues become one suggestion.
  class Group(var start: Long, var end: Long, val gaps: MutableList<Gap>)
  val groups = ArrayList<Group>()
  for (g in gaps.filter { it.words.isNotEmpty() && it.end > it.start }.sortedBy { it.start }) {
   var a = g.start; var b = g.end
   for (c in sorted) if (c.endMs > g.start && c.startMs < g.end) { a = minOf(a, c.startMs); b = maxOf(b, c.endMs) }
   val last = groups.lastOrNull()
   if (last != null && a < last.end) { last.start = minOf(last.start, a); last.end = maxOf(last.end, b); last.gaps += g }
   else groups += Group(a, b, mutableListOf(g))
  }
  val out = ArrayList<Suggestion>()
  for (group in groups) {
   // Exactly the cues that accepting replaces (same rule as acceptSuggestions).
   val old = Refine.inside(cues, group.start, group.end).sortedBy { it.startMs }
   val existing = old.flatMap(Weave::wordsOf)
   // A word the main pass already wrote at that moment is not added twice.
   val fresh = group.gaps.flatMap { wordsOf(it, doubtPercent) }
    .filterNot { f -> existing.any { e -> bare(e.text) == bare(f.text) && kotlin.math.abs(e.start - f.start) < 500 } }
   if (fresh.none { bare(it.text).isNotEmpty() }) continue
   // Every word goes into the line it was said in; the ones said between lines become a line of
   // their own (a lone one joins the line next to it). No line is joined with another.
   val inLine = HashMap<Int, MutableList<Weave.W>>(); val between = ArrayList<MutableList<Weave.W>>()
   for (w in fresh.filter { bare(it.text).isNotEmpty() || it.text.isNotBlank() }) {
    val middle = (w.start + w.end) / 2
    val k = old.indexOfFirst { middle in it.startMs..it.endMs }
    if (k >= 0) inLine.getOrPut(k) { ArrayList() } += w
    else if (between.isNotEmpty() && w.start - between.last().last().end <= 800 && old.none { it.startMs >= between.last().last().end && it.startMs < w.start }) between.last() += w
    else between += mutableListOf(w)
   }
   val own = between.filter { part ->
    if (part.size > 1 || old.isEmpty()) return@filter true
    val k = old.indices.minByOrNull { minOf(kotlin.math.abs(old[it].endMs - part[0].start), kotlin.math.abs(old[it].startMs - part[0].end)) }!!
    if (minOf(kotlin.math.abs(old[k].endMs - part[0].start), kotlin.math.abs(old[k].startMs - part[0].end)) > 800) return@filter true
    inLine.getOrPut(k) { ArrayList() } += part[0]; false
   }
   val laid = (old.flatMapIndexed { k, c -> inLine[k]?.let { Weave.line(c, (Weave.wordsOf(c) + it).sortedBy { w -> w.start }, maxChars, lines) } ?: listOf(c) } +
    own.flatMap { part ->
     val a = maxOf(sorted.lastOrNull { it.startMs <= part.first().start }?.endMs ?: 0L, part.first().start)
     // It stays on screen long enough to read (not past the next line).
     val z = minOf(sorted.firstOrNull { it.startMs > a }?.startMs ?: Long.MAX_VALUE, maxOf(part.last().end, a + 900))
     if (z <= a) emptyList() else Weave.line(Cue(startMs = a, endMs = z, text = ""), part.map { Weave.W(it.text, it.start.coerceIn(a, z), it.end.coerceIn(a, z), it.doubt) }, maxChars, lines)
    }).sortedBy { it.startMs }
   if (laid.isEmpty()) continue
   val before = old.joinToString(" ") { Proofread.flat(it.text) }
   val after = laid.joinToString(" ") { Proofread.flat(it.text) }
   if (Speakers.words(before) == Speakers.words(after)) continue
   out += Suggestion("gap:${group.start}", before, after, group.start, group.end, laid, LABEL)
  }
  return out
 }
}

/** Gap fill checked by a second model that read the same stretch on its own. */
object Agreement {
 enum class Verdict { Confirmed, Unheard, Unsure }
 private val edge = Regex("""^[\p{P}\p{S}]+|[\p{P}\p{S}]+$""")
 private fun plain(words: List<String>) = words.map { edge.replace(it, "").lowercase() }.filter { it.isNotEmpty() }
 /** [gap]: the words the main model offered; [heard]: what the other model wrote for a stretch
  * that contains them. Unheard: it wrote nothing at all there. Confirmed: at least two of the
  * words, and two thirds of them, stand in the same order close together in [heard]. */
 fun of(gap: List<String>, heard: List<String>): Verdict {
  val a = plain(gap); val b = plain(heard)
  if (b.isEmpty()) return Verdict.Unheard
  if (a.isEmpty()) return Verdict.Unsure
  val width = a.size + 2
  var best = 0
  for (from in 0..maxOf(0, b.size - 1)) {
   val part = b.subList(from, minOf(b.size, from + width))
   var row = IntArray(part.size + 1)
   for (w in a) {
    val next = IntArray(part.size + 1)
    for (j in part.indices) next[j + 1] = if (w == part[j]) row[j] + 1 else maxOf(next[j], row[j + 1])
    row = next
   }
   best = maxOf(best, row.last())
  }
  return if (best >= 2 && best * 3 >= a.size * 2) Verdict.Confirmed else Verdict.Unsure
 }
}

/** The diagnosis of one stretch as text: numbers only (shares, levels, word counts), no words,
 * so it can be shared; and a one-line reading of what the numbers mean. */
object Diagnosis {
 /** [stats]: speech@medium, maybe@medium, speech@highest, maybe@highest (0..1), level and
  * background (dBFS), louder-than-background share; [heard]/[sure]: words and mean confidence
  * (-1 unknown) of each reading in [labels]: main model, main + boost, then another model. */
 fun report(from: Long, to: Long, stats: FloatArray?, written: Int, labels: List<String>, heard: List<Int>, sure: List<Int>): String {
  fun pct(v: Float) = if (v < 0) "؟" else "${(v * 100).toInt()}%"
  val lines = ArrayList<String>()
  lines += "تشخيص ${Srt.time(from)} → ${Srt.time(to)} (${(to - from + 500) / 1000} ث)"
  if (stats != null && stats.size >= 7) {
   lines += "• Silero بالحساسية المتوسطة: كلام ${pct(stats[0])} · محتمل ${pct(stats[1])}"
   lines += "• Silero بأعلى حساسية: كلام ${pct(stats[2])} · محتمل ${pct(stats[3])}"
   lines += "• الصوت ${stats[4].toInt()} dB · الخلفية ${stats[5].toInt()} dB (الفرق ${(stats[4] - stats[5]).toInt()} dB) · أعلى من الخلفية ${pct(stats[6])} من الوقت"
  } else lines += "• تعذّر قياس كشف الكلام ومستوى الصوت"
  lines += "• في الترجمة الحالية: $written كلمة"
  labels.forEachIndexed { i, label -> lines += "• $label لحاله: ${heard.getOrElse(i) { 0 }} كلمة" + (sure.getOrElse(i) { -1 }.takeIf { it >= 0 }?.let { " (ثقة $it%)" } ?: "") }
  val main = heard.getOrElse(0) { 0 }; val boosted = heard.getOrElse(1) { 0 }; val other = heard.getOrNull(2)
  val best = maxOf(main, boosted, other ?: 0)
  val speech = stats?.getOrNull(0) ?: -1f
  lines += "الخلاصة: " + when {
   best == 0 -> "ولا نموذج سمع كلمات يمكن التحقق منها بهذه الإعدادات. استمع إلى المدخل وقارنه بالأصل."
   written * 2 < maxOf(main, boosted) && speech in 0f..0.3f -> "النموذج يسمع الكلام لما يقرأ الجزء لحاله، بس Silero ما اعتبره كلام: ارفع الحساسية أو فعّل «لا تتخطَّ أي جزء»."
   written * 2 < maxOf(main, boosted) -> "النموذج يسمع الكلام لما يقرأ الجزء لحاله، بس ضاع وقت التفريغ الكامل: «تفريغ الجزء» يجيبه."
   main * 10 < boosted * 7 -> "الصوت واطي هنا: «تقوية الهمس» تجيب كلمات أكثر."
   other != null && other * 10 > maxOf(main, boosted) * 13 && sure.getOrElse(2) { -1 } !in 0..59 -> "${labels.getOrElse(2) { "" }.substringBefore(" +")} يسمع هنا أكثر: «تفريغ الجزء» به يجيب الناقص."
   other != null && other > maxOf(main,boosted) -> "ظهر نص إضافي غير مؤكد في القراءة البديلة. قارنه بالصوت."
   else -> "عدد الكلمات وحده ما يكفي لتحديد دقة هذه القراءات."
  }
  return lines.joinToString("\n")
 }
}

/** Turning the assistant's reply into safe corrections (no Android needed, unit-tested). */
object Proofread {
 private val numbered = Regex("""^\s*(\d+)\s*[|｜:]\s?(.*)$""")
 private val arrow = Regex("""\s*(?:→|->|=>|⟶|⇒)\s*""")
 private val marks = Regex("[⟦⟧]")
 private val edge = Regex("""^[\p{P}\p{S}]+|[\p{P}\p{S}]+$""")
 private const val QUOTES = "\"'«»“”`"

 fun flat(text: String) = text.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
 private fun bare(word: String) = edge.replace(word, "")

 /** Corrections in [reply] for the asked [lines] (number → current text on one line):
  * `n| wrong → right` replaces those words; a plain `n| text` is a corrected whole line.
  * Only results close to the original are kept. */
 fun apply(reply: String, lines: Map<Int, String>): Map<Int, String> {
  val out = HashMap<Int, String>()
  for (raw in reply.lines()) {
   val m = numbered.matchEntire(raw.trim()) ?: continue
   val n = m.groupValues[1].toInt()
   val original = lines[n] ?: continue
   val current = out[n] ?: original
   val body = marks.replace(m.groupValues[2], "").trim()
   if (body.isEmpty() || body.equals("none", true)) continue
   val parts = body.split(arrow, limit = 2)
   val fixed = if (parts.size == 2) {
    val wrong = parts[0].trim().trim { it in QUOTES }; val right = parts[1].trim().trim { it in QUOTES }
    if (wrong.isEmpty() || wrong == right) continue
    replaceWords(current, wrong, right) ?: continue
   } else flat(body)
   if (fixed != current && acceptable(original, fixed)) out[n] = fixed
  }
  return out
 }

 /** [text] with the words [wrong] (matched as whole words, punctuation aside) replaced
  * by [right]; punctuation around the replaced words is kept. Null when not found. */
 fun replaceWords(text: String, wrong: String, right: String): String? {
  val words = Speakers.words(text)
  val target = Speakers.words(wrong).map(::bare).filter { it.isNotEmpty() }
  val replacement = Speakers.words(right).map(::bare).filter { it.isNotEmpty() }
  if (target.isEmpty()) return null
  for (i in 0..words.size - target.size) {
   if ((target.indices).all { bare(words[i + it]) == target[it] }) {
    val first = words[i]; val last = words[i + target.size - 1]
    val lead = first.substring(0, first.indexOf(bare(first)).coerceAtLeast(0))
    val tail = last.substring((last.lastIndexOf(bare(last)) + bare(last).length).coerceIn(0, last.length))
    val middle = if (replacement.isEmpty()) emptyList() else listOf(lead + replacement.joinToString(" ") + tail)
    return (words.subList(0, i) + middle + words.subList(i + target.size, words.size)).joinToString(" ")
   }
  }
  return null
 }

 /** Kept only when plausibly the same sentence: at most about half of the words changed
  * and the length stays close; anything else is a rewrite or a model mistake. */
 fun acceptable(before: String, after: String): Boolean {
  val a = Speakers.words(before); val b = Speakers.words(after)
  if (b.isEmpty() || a.isEmpty()) return false
  if (b.size > a.size * 3 / 2 + 2 || b.size < a.size / 2) return false
  val (removed, added) = changed(a, b)
  return maxOf(removed.size, added.size) <= maxOf(2, (a.size + 1) / 2)
 }

 /** Word-level difference: indices of words of [a] that are gone and of [b] that are new. */
 fun changed(a: List<String>, b: List<String>): Pair<Set<Int>, Set<Int>> {
  val n = a.size; val m = b.size
  val lcs = Array(n + 1) { IntArray(m + 1) }
  for (i in n - 1 downTo 0) for (j in m - 1 downTo 0)
   lcs[i][j] = if (a[i] == b[j]) lcs[i + 1][j + 1] + 1 else maxOf(lcs[i + 1][j], lcs[i][j + 1])
  val removed = HashSet<Int>(); val added = HashSet<Int>()
  var i = 0; var j = 0
  while (i < n && j < m) {
   when {
    a[i] == b[j] -> { i++; j++ }
    lcs[i + 1][j] >= lcs[i][j + 1] -> removed += i++
    else -> added += j++
   }
  }
  while (i < n) removed += i++
  while (j < m) added += j++
  return removed to added
 }

 /** The corrected words laid out like [original] (the same line break when the word
  * count is unchanged; otherwise balanced lines within [maxChars]). */
 fun layout(original: String, corrected: String, lines: Int, maxChars: Int): String {
  val words = Speakers.words(corrected)
  val parts = original.trim().split('\n')
  if (parts.size == 2) {
   val first = Speakers.words(parts[0]).size
   if (words.size == Speakers.words(original).size && first in 1 until words.size)
    return words.subList(0, first).joinToString(" ") + "\n" + words.subList(first, words.size).joinToString(" ")
   if (lines >= 2 && maxChars > 0) return Srt.twoLines(words, maxChars)
  }
  return words.joinToString(" ")
 }
}
