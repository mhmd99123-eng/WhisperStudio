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
