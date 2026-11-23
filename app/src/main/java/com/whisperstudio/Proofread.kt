package com.whisperstudio

/** A correction waiting for the user's yes or no: one cue's new text (context assistant),
 * or, for a re-transcription with a larger model, new [cues] for the stretch [start, end]
 * (the cues there now read [before]). */
data class Suggestion(val cueId: String, val before: String, val after: String,
                      val start: Long = -1, val end: Long = -1, val cues: List<Cue> = emptyList(), val model: String = "") {
 val isRange get() = start >= 0
}

/** Re-transcribing doubtful cues with a larger model. */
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

 /** Stretches (ms pairs) sorted and merged where they overlap or lie within [gap] of each other. */
 fun join(stretches: List<Pair<Long, Long>>, gap: Long = 1_000): List<Pair<Long, Long>> {
  val out = ArrayList<Pair<Long, Long>>()
  for ((a, b) in stretches.filter { it.second > it.first }.sortedBy { it.first }) {
   val last = out.lastOrNull()
   if (last != null && a <= last.second + gap) out[out.lastIndex] = last.first to maxOf(last.second, b) else out += a to b
  }
  return out
 }

 /** Cues whose middle lies in [start, end]. */
 fun inside(cues: List<Cue>, start: Long, end: Long) = cues.filter { (it.startMs + it.endMs) / 2 in start..end }

 /** A stretch picked on the timeline, widened so it never cuts through a cue: every cue it
  * touches is re-transcribed whole (and replaced whole when the suggestion is accepted). */
 fun cover(cues: List<Cue>, start: Long, end: Long): Pair<Long, Long> {
  var a = minOf(start, end); var b = maxOf(start, end)
  for (c in cues) if (c.endMs > a && c.startMs < b) { a = minOf(a, c.startMs); b = maxOf(b, c.endMs) }
  return a.coerceAtLeast(0L) to b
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
 fun suggestion(old: List<Cue>, fresh: List<Cue>, start: Long, end: Long, model: String, strict: Boolean = true): Suggestion? {
  val cues = clean(fresh)
  if (cues.isEmpty()) return null
  val before = old.sortedBy { it.startMs }.joinToString(" ") { Proofread.flat(it.text) }
  val after = cues.joinToString(" ") { Proofread.flat(it.text) }
  val a = Speakers.words(before); val b = Speakers.words(after)
  if (a == b) return null
  if (strict && a.isNotEmpty() && b.size > a.size * 9 / 5 + 4) return null
  return Suggestion("range:$start", before, after, start, end, cues, model)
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
 private class W(val text: String, val start: Long, val end: Long, val doubt: Boolean)
 private val edge = Regex("""^[\p{P}\p{S}]+|[\p{P}\p{S}]+$""")
 private fun bare(word: String) = edge.replace(word, "").lowercase()

 /** A cue's words on the source timeline: its own word timing when it lines up, otherwise
  * spread over the cue by letters. */
 private fun wordsOf(c: Cue): List<W> {
  val ws = c.wordList()
  if (c.timed()) return ws.mapIndexed { i, w -> W(w, c.startMs + c.words[2 * i], c.startMs + c.words[2 * i + 1], i in c.doubt) }
  val total = ws.sumOf { it.length + 1 }.coerceAtLeast(1)
  val span = c.endMs - c.startMs
  var before = 0
  return ws.mapIndexed { i, w ->
   val a = c.startMs + span * before / total
   before += w.length + 1
   W(w, a, c.startMs + span * before / total, i in c.doubt)
  }
 }

 private fun wordsOf(g: Gap, doubtPercent: Int): List<W> {
  val n = g.words.size
  val timed = g.times.size == n * 2
  val sure = g.confidence.size == n
  val span = (g.end - g.start).coerceAtLeast(1)
  return g.words.mapIndexed { i, w ->
   val a = if (timed) g.times[2 * i] else g.start + span * i / n
   val z = if (timed) g.times[2 * i + 1] else g.start + span * (i + 1) / n
   W(w, a, maxOf(a, z), sure && g.confidence[i] < doubtPercent)
  }
 }

 /** Smart transcription of missing stretches: of what another model heard ([heard], read with
  * the cues around each hole as context), only the words whose middle lies in a hole, not on a
  * word already written, that the model is at least [sure] % sure of; one gap per hole. */
 fun newWords(holes: List<Pair<Long, Long>>, heard: List<Gap>, cues: List<Cue>, sure: Int): List<Gap> {
  val written = cues.flatMap { c -> if (c.timed()) wordsOf(c).map { it.start to it.end } else listOf(c.startMs to c.endMs) }
  val out = ArrayList<Gap>()
  for ((a, b) in holes) {
   val kept = ArrayList<Triple<String, Long, Long>>(); val sureOf = ArrayList<Int>()
   for (g in heard) {
    val n = g.words.size
    if (g.times.size != 2 * n || g.confidence.size != n) continue
    for (i in 0 until n) {
     val mid = (g.times[2 * i] + g.times[2 * i + 1]) / 2
     if (mid < a || mid > b || g.confidence[i] < sure || written.any { (s, e) -> mid in s..e }) continue
     kept += Triple(g.words[i], g.times[2 * i], g.times[2 * i + 1]); sureOf += g.confidence[i]
    }
   }
   if (kept.isEmpty()) continue
   val order = kept.indices.sortedBy { kept[it].second }
   out += Gap(kept[order.first()].second, order.maxOf { kept[it].third }, order.map { kept[it].first }, order.flatMap { listOf(kept[it].second, kept[it].third) }, order.map { sureOf[it] })
  }
  return out
 }

 fun suggestions(cues: List<Cue>, gaps: List<Gap>, maxChars: Int, lines: Int, doubtPercent: Int = 40, label: String = LABEL): List<Suggestion> {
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
   val existing = old.flatMap(::wordsOf)
   // A word the main pass already wrote at that moment is not added twice.
   val fresh = group.gaps.flatMap { wordsOf(it, doubtPercent) }
    .filterNot { f -> existing.any { e -> bare(e.text) == bare(f.text) && kotlin.math.abs(e.start - f.start) < 500 } }
   if (fresh.none { bare(it.text).isNotEmpty() }) continue
   val all = (existing + fresh).sortedBy { it.start }
   val previousEnd = sorted.lastOrNull { it.endMs <= group.start && it !in old }?.endMs ?: 0L
   val nextStart = sorted.firstOrNull { it.startMs >= group.end && it !in old }?.startMs ?: Long.MAX_VALUE
   val start = maxOf(previousEnd, minOf(old.firstOrNull()?.startMs ?: Long.MAX_VALUE, all.first().start))
   // A cue of only new words stays on screen long enough to read (not past the next cue).
   val end = minOf(nextStart, maxOf(old.lastOrNull()?.endMs ?: 0L, all.last().end, start + if (old.isEmpty()) 900 else 1))
   if (end <= start) continue
   val span = (end - start).toInt()
   val base = old.firstOrNull() ?: Cue(startMs = start, endMs = end, text = "")
   val merged = base.copy(id = java.util.UUID.randomUUID().toString(), startMs = start, endMs = end,
    text = all.joinToString(" ") { it.text },
    words = all.flatMap { listOf((it.start - start).toInt().coerceIn(0, span), (it.end - start).toInt().coerceIn(0, span)) },
    doubt = all.indices.filter { all[it].doubt }, refined = false, speaker2 = -1, turn = 0, overlap = false, ai = false, before = "")
   val laid = Srt.split(merged, maxChars, lines)
   val before = old.joinToString(" ") { Proofread.flat(it.text) }
   val after = laid.joinToString(" ") { Proofread.flat(it.text) }
   if (Speakers.words(before) == Speakers.words(after)) continue
   out += Suggestion("gap:${group.start}", before, after, group.start, group.end, laid, label)
  }
  return out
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
   best == 0 -> "ولا نموذج سمع كلام واضح هنا (همس شديد، أو كلام تحت صوت أعلى منه)."
   written * 2 < maxOf(main, boosted) && speech in 0f..0.3f -> "النموذج يسمع الكلام لما يقرأ الجزء لحاله، بس Silero ما اعتبره كلام: ارفع الحساسية أو فعّل «لا تتخطَّ أي جزء»."
   written * 2 < maxOf(main, boosted) -> "النموذج يسمع الكلام لما يقرأ الجزء لحاله، بس ضاع وقت التفريغ الكامل: «التفريغ الذكي» أو تفريغ الجزء يجيبه."
   main * 10 < boosted * 7 -> "الصوت واطي هنا: «تقوية الهمس» تجيب كلمات أكثر."
   other != null && other * 10 > maxOf(main, boosted) * 13 -> "${labels.getOrElse(2) { "" }.substringBefore(" +")} يسمع هنا أكثر: «التفريغ الذكي» به يجيب الناقص."
   else -> "النماذج تسمع هنا نفس الشي تقريباً."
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
