package com.whisperstudio

import java.util.UUID

/** How comfortable the subtitles are to read (Netflix timed-text rules): how long each line
 * stays, how fast it has to be read, and the gap before the next one. Only timing and the
 * splitting of over-long lines change here, never a word. No Android needed (unit-tested). */
object Readability {
 /** Five-sixths of a second, the shortest a line should stay. */
 const val MIN_MS = 833L
 /** The longest a line should stay. */
 const val MAX_MS = 7_000L
 /** Two frames at 24 fps between one line and the next, so the eye sees the change. */
 const val GAP_MS = 84L
 /** Characters a second an adult reads comfortably (English; most languages are a little lower). */
 const val MAX_CPS = 20.0
 /** A line touching or slightly overlapping the next is given the gap only up to this much
  * shorter (a real overlap of two voices is left alone). */
 private const val MAX_TRIM_MS = 500L

 enum class Issue(val label: String) { SHORT("قصير"), FAST("سريع"), LONG("طويل"), TIGHT("لاصق") }

 fun chars(c: Cue) = c.text.replace('\n', ' ').trim().length
 fun cps(c: Cue) = chars(c) * 1000.0 / (c.endMs - c.startMs).coerceAtLeast(1)

 /** The issues of each cue that has any, by cue id. */
 fun issues(cues: List<Cue>): Map<String, Set<Issue>> {
  val sorted = cues.sortedBy { it.startMs }
  val out = HashMap<String, Set<Issue>>()
  for ((i, c) in sorted.withIndex()) {
   val found = LinkedHashSet<Issue>()
   val length = c.endMs - c.startMs
   if (length < MIN_MS) found += Issue.SHORT
   if (cps(c) > MAX_CPS) found += Issue.FAST
   if (length > MAX_MS) found += Issue.LONG
   val next = sorted.getOrNull(i + 1)
   if (next != null && next.startMs - c.endMs < GAP_MS && c.endMs - next.startMs <= MAX_TRIM_MS) found += Issue.TIGHT
   if (found.isNotEmpty()) out[c.id] = found
  }
  return out
 }

 /** One line per kind for the report ("" when all is well). */
 fun summary(cues: List<Cue>): String {
  val all = issues(cues)
  if (cues.isEmpty()) return ""
  if (all.isEmpty()) return "سهولة القراءة: ممتازة"
  val counts = Issue.values().mapNotNull { k -> all.values.count { k in it }.takeIf { it > 0 }?.let { "${k.label} $it" } }
  return "سهولة القراءة: ${all.size} سطر يحتاج انتباه (${counts.joinToString("، ")}) · فلتر «قراءة» فيه زر الإصلاح"
 }

 data class Plan(val cues: List<Cue>, val extended: Int, val gapped: Int, val split: Int) {
  val changes get() = extended + gapped + split
 }

 /** The fixed timing. Lines over 7 s are split at the pause nearest their middle (when both
  * halves stay readable); short or fast lines stay longer into the silence after them, never
  * past the next line less the gap; lines touching the next get the gap. */
 fun fix(cues: List<Cue>, maxChars: Int = 42, lines: Int = 2): Plan {
  var extended = 0; var gapped = 0; var split = 0
  val out = ArrayList<Cue>()
  for (c in cues.sortedBy { it.startMs }) {
   val parts = if (c.endMs - c.startMs > MAX_MS) halves(c, maxChars, lines) else null
   if (parts != null) { out += parts; split++ } else out += c
  }
  for (i in out.indices) {
   val c = out[i]
   val next = out.getOrNull(i + 1)
   var end = c.endMs
   val wanted = c.startMs + maxOf(MIN_MS, (chars(c) * 1000.0 / MAX_CPS).toLong())
   if (end < wanted) {
    val longer = minOf(wanted, next?.let { it.startMs - GAP_MS } ?: wanted)
    if (longer > end) { end = longer; extended++ }
   }
   if (next != null && next.startMs - end < GAP_MS && end - (next.startMs - GAP_MS) <= MAX_TRIM_MS) {
    val shorter = next.startMs - GAP_MS
    if (shorter < end && shorter - c.startMs >= minOf(MIN_MS, c.endMs - c.startMs)) { end = shorter; gapped++ }
   }
   if (end != c.endMs) out[i] = c.copy(endMs = end, words = c.words.map { it.coerceAtMost((end - c.startMs).toInt()) }.takeIf { c.words.isNotEmpty() } ?: c.words)
  }
  return Plan(out, extended, gapped, split)
 }

 /** [c] in two at the pause nearest its middle (its own word timing, otherwise by letters);
  * null when either half would be too short to read. */
 internal fun halves(c: Cue, maxChars: Int = 42, lines: Int = 2): List<Cue>? {
  val words = Speakers.words(c.text)
  // An assistant correction keeps its old text for «رجوع»; split, that would no longer fit.
  if (words.size < 2 || c.before.isNotEmpty()) return null
  val timed = c.words.size == words.size * 2
  val span = c.endMs - c.startMs
  // Absolute end of word k and start of word k+1 for each place the line can be cut.
  val cuts = (0 until words.size - 1).map { k ->
   if (timed) Triple(k, c.startMs + c.words[2 * k + 1], c.startMs + c.words[2 * k + 2])
   else {
    val before = words.take(k + 1).sumOf { it.length + 1 }
    val total = words.sumOf { it.length + 1 }
    val at = c.startMs + span * before / total
    Triple(k, at, at)
   }
  }
  val middle = c.startMs + span / 2
  val k = cuts.filter { (_, endA, startB) -> endA - c.startMs >= MIN_MS && c.endMs - startB >= MIN_MS }
   // Nearest the middle, a longer pause counting as nearer.
   .minByOrNull { (_, endA, startB) -> kotlin.math.abs((endA + startB) / 2 - middle) - (startB - endA) }?.first ?: return null
  val (_, endA, startB) = cuts[k]
  val firstWords = words.take(k + 1); val secondWords = words.drop(k + 1)
  // Each half on one line, or two balanced lines when it is longer than a line.
  fun laid(part: List<String>) = if (lines >= 2 && maxChars > 0) Srt.twoLines(part, maxChars) else part.joinToString(" ")
  val firstTimes = if (timed) c.words.take(2 * (k + 1)) else emptyList()
  val secondTimes = if (timed) c.words.drop(2 * (k + 1)).map { (it - (startB - c.startMs)).toInt().coerceAtLeast(0) } else emptyList()
  val firstDoubt = c.doubt.filter { it <= k }
  val secondDoubt = c.doubt.filter { it > k }.map { it - (k + 1) }
  // A second voice that starts inside the line: where it lands.
  val turnInFirst = c.turn in 1..k
  val first = c.copy(endMs = endA, text = laid(firstWords), words = firstTimes, doubt = firstDoubt,
   turn = if (turnInFirst) c.turn else 0, speaker2 = if (turnInFirst) c.speaker2 else -1)
  val second = c.copy(id = UUID.randomUUID().toString(), startMs = startB, text = laid(secondWords), words = secondTimes, doubt = secondDoubt,
   speaker = if (c.turn > 0 && c.turn <= k + 1 && c.speaker2 >= 0) c.speaker2 else c.speaker,
   turn = if (c.turn > k + 1) c.turn - (k + 1) else 0, speaker2 = if (c.turn > k + 1) c.speaker2 else -1)
  return listOf(first, second)
 }
}
