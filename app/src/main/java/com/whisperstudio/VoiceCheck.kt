package com.whisperstudio

/** Quick review: Ultra reads the file once, and a second light model (Cohere) reads only the
 * places Ultra was unsure of. The two texts are compared word by word; what comes out is woven
 * into the same lines (Weave). Measured in VALIDATION.md (2.42.0). Pure code, no Android. */
internal object VoiceCheck {
 const val UNSURE = 60 // a stretch with a word under this is read again
 const val REPLACE = 90 // a word under this gives way to another one heard there
 const val KEEP = 80 // a word the second model did not hear stays from here up
 const val MAX_MS = 13000L
 const val HOLE_SURE = 15

 class Word(val text: String, val sure: Int)
 /** [cues]: positions of the lines inside. */
 class Stretch(val from: Long, val to: Long, val cues: IntRange)

 /** The file in stretches of at most about [MAX_MS], cut between lines at the widest pause. Only
  * those worth reading again: an unsure word, or speech that got no words between lines. */
 fun stretches(cues: List<Cue>, sure: (Cue) -> List<Int>, holes: List<Missed>, totalMs: Long): List<Stretch> {
  val out = ArrayList<Stretch>()
  val real = holes.filter { it.sure >= HOLE_SURE && it.endMs - it.startMs >= 350 }
  fun silent(from: Long, to: Long, at: Int) {
   val inside = real.filter { it.startMs >= from && it.endMs <= to }
   var k = 0
   while (k < inside.size) {
    var z = k
    while (z + 1 < inside.size && inside[z + 1].endMs - inside[k].startMs <= MAX_MS - 1000) z++
    out += Stretch((inside[k].startMs - 500).coerceAtLeast(from), (inside[z].endMs + 500).coerceAtMost(to), at until at)
    k = z + 1
   }
  }
  var i = 0
  var before = 0L
  while (i < cues.size) {
   // Lines that belong together: no pause of 1.5 s, at most MAX_MS.
   var last = i
   while (last + 1 < cues.size && cues[last + 1].startMs - cues[last].endMs < 1500 && cues[last + 1].endMs - cues[i].startMs <= MAX_MS) last++
   if (last + 1 < cues.size && cues[last + 1].startMs - cues[last].endMs < 1500) {
    // Talk goes on: cut at the widest pause of the last five seconds.
    var best = last
    for (k in last downTo i) {
     if (k < last && cues[k].endMs - cues[i].startMs < MAX_MS - 5000) break
     if (cues[k + 1].startMs - cues[k].endMs > cues[best + 1].startMs - cues[best].endMs) best = k
    }
    last = best
   }
   val next = if (last + 1 < cues.size) cues[last + 1].startMs else totalMs
   val from = maxOf(cues[i].startMs - 500, (before + cues[i].startMs) / 2).coerceIn(0L, cues[i].startMs)
   val to = maxOf(cues[last].endMs, minOf(cues[last].endMs + 500, (cues[last].endMs + next) / 2)).coerceAtMost(maxOf(totalMs, cues[last].endMs))
   if (cues[i].startMs - before >= 1500) silent(before, from, i)
   if ((i..last).any { k -> sure(cues[k]).any { it < UNSURE } }) out += Stretch(from, to, i..last)
   before = cues[last].endMs
   i = last + 1
  }
  if (totalMs - before >= 1500) silent(before + 500, totalMs, cues.size)
  return out
 }

 private val edge = Regex("""^[\p{P}\p{S}]+|[\p{P}\p{S}]+$""")
 private fun key(w: String) = edge.replace(w.replace('\u2019', '\''), "").lowercase()
 private fun near(a: String, b: String): Boolean {
  val short = minOf(a.length, b.length); val long = maxOf(a.length, b.length)
  if (short < 4) return false
  if (a in b || b in a) return true
  return long - short + (0 until short).count { a[it] != b[it] } <= 1
 }

 /** The words to write for a stretch; null: leave it as it is. */
 fun compare(old: List<Word>, heard: List<String>, ms: Long): List<String>? {
  val new = heard.filter { key(it).isNotEmpty() }
  if (new.isEmpty() || runaway(new, ms)) return null
  val a = old.map { key(it.text) }; val b = new.map(::key)
  val n = a.size; val m = b.size
  fun cost(i: Int, j: Int) = if (a[i] == b[j]) 0f else if (near(a[i], b[j])) 0.5f else 1.1f
  val d = Array(n + 1) { FloatArray(m + 1) }
  for (i in 0..n) d[i][0] = i.toFloat()
  for (j in 0..m) d[0][j] = j.toFloat()
  for (i in 1..n) for (j in 1..m) d[i][j] = minOf(d[i - 1][j - 1] + cost(i - 1, j - 1), d[i - 1][j] + 1, d[i][j - 1] + 1)
  val out = ArrayList<String>()
  var i = n; var j = m
  while (i > 0 || j > 0) {
   if (i > 0 && j > 0 && d[i][j] == d[i - 1][j - 1] + cost(i - 1, j - 1)) {
    i--; j--
    // A masked word ("f***") never takes the place of what was said.
    out += if (a[i] == b[j] || old[i].sure >= REPLACE || masked(new[j])) old[i].text else new[j]
   } else if (i > 0 && d[i][j] == d[i - 1][j] + 1) { i--; if (old[i].sure >= KEEP) out += old[i].text }
   else { j--; if (!masked(new[j])) out += new[j] }
  }
  out.reverse()
  return out.takeIf { it.isNotEmpty() && it != old.map { w -> w.text } }
 }
 private fun masked(w: String) = '*' in w || "[" in w
 /** Far more words than anyone says in that time, or the same few over and over. */
 private fun runaway(words: List<String>, ms: Long): Boolean {
  if (words.size > 4 + ms * 6 / 1000) return true
  for (size in 1..4) {
   var times = 1
   for (k in size..words.size - size step size) {
    if ((0 until size).all { key(words[k + it]) == key(words[k - size + it]) }) { if (++times >= 5) return true } else times = 1
   }
  }
  return false
 }
}
