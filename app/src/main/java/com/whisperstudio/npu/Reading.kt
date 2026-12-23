package com.whisperstudio.npu

/** What does not need a phone: windows, the decoder's loop, words and errors. */
object Reading {
 const val WINDOW = 479_840 // samples of a 30 s window
 private const val BLANK = 8192

 /** Windows of at most 30 s, cut at the quietest moment of the last 4 s. */
 fun windows(x: FloatArray): List<IntRange> {
  val out = ArrayList<IntRange>(); var at = 0
  while (at < x.size) {
   var end = minOf(x.size, at + WINDOW)
   if (end < x.size) { var best = Float.MAX_VALUE; val edge = end; var t = edge - 64_000
    while (t + 3_200 <= edge) { var e = 0f; for (i in t until t + 3_200) e += x[i] * x[i]; if (e < best) { best = e; end = t + 1_600 }; t += 800 } }
   out += at until end; at = end
  }
  return out
 }

 /** The small network that turns sound frames into tokens. */
 interface Decoder { /** The token's state; -1 starts over. */ fun predict(token: Int); fun joint(encoded: FloatArray, frame: Int): FloatArray }

 fun decode(encoded: FloatArray, frames: Int, d: Decoder): List<Int> {
  val out = ArrayList<Int>(); d.predict(-1)
  var t = 0; var here = 0; var steps = 0
  while (t < frames && steps++ < 3750) {
   val l = d.joint(encoded, t)
   var token = 0; for (i in 1..BLANK) if (l[i] > l[token]) token = i
   var step = 0; for (i in 1..4) if (l[BLANK + 1 + i] > l[BLANK + 1 + step]) step = i
   if (token == BLANK) { if (step == 0) step = 1 } else { out += token; d.predict(token); if (step == 0 && ++here >= 10) step = 1 }
   if (step > 0) here = 0
   t += step
  }
  return out
 }

 fun text(tokens: List<Int>, vocab: List<String>) = tokens.map { vocab[it] }.filter { !(it.startsWith("<") && it.endsWith(">")) }.joinToString("").replace('\u2581', ' ').trim()
 fun words(text: String) = text.lowercase().map { if (it.isLetterOrDigit() || it == '\'') it else ' ' }.joinToString("").split(' ').filter { it.isNotEmpty() }

 /** Wrong words out of a hundred. */
 fun wer(ref: String, hyp: String): Double {
  val a = words(ref); val b = words(hyp); var row = IntArray(b.size + 1) { it }
  for (i in 1..a.size) { val next = IntArray(b.size + 1); next[0] = i; for (j in 1..b.size) next[j] = minOf(row[j] + 1, next[j - 1] + 1, row[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1); row = next }
  return 100.0 * row[b.size] / a.size
 }
}
