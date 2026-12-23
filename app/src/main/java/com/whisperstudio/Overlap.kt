package com.whisperstudio

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.CancellationException

/** Two people talking at once. The main model writes one of them, or a mix of both. Here the
 * places where voices overlap are found, each voice is read on its own (voices.h), and the lines
 * there are written again: two voices at the same moment share a cue, a line and a dash each.
 * Everything outside those places stays as it is. No Android in this object: it is unit-tested. */
object Overlap {
 private const val RATE = 16L // samples per ms
 /** One word of one voice; times are absolute ms. */
 data class Word(val voice: Int, val start: Long, val end: Long, val sure: Float, val text: String) { val middle get() = (start + end) / 2 }
 /** The native models. At most 30 s a call; times are relative to the samples. */
 interface Finder : AutoCloseable { /** One bit per voice, every 10 ms. */ fun voices(samples: FloatArray): ByteArray }
 interface Reader : AutoCloseable { fun read(samples: FloatArray, voices: ByteArray): List<Word> }
 /** The cues of [from]..[to] and what replaces them. */
 class Fix(val from: Long, val to: Long, val old: List<Cue>, val cues: List<Cue>)
 class Stretch(val from: Long, val to: Long)

 // ------------------------------------------------------------ where

 /** Moments in which two or more voices talk: at least [least] ms of it, pauses up to [join] ms
  * inside. [mask]: one byte per 10 ms from [offset] on. */
 fun places(mask: ByteArray, offset: Long, least: Int = 300, join: Int = 600): List<Stretch> {
  val out = ArrayList<Stretch>()
  var start = -1; var end = -1; var both = 0
  fun close() { if (start >= 0 && both * 10 >= least) out += Stretch(offset + start * 10L, offset + end * 10L); start = -1; both = 0 }
  for (i in mask.indices) if (Integer.bitCount(mask[i].toInt() and 255) >= 2) {
   if (start >= 0 && (i - end) * 10 > join) close()
   if (start < 0) start = i
   end = i + 1; both++
  }
  close()
  return out
 }

 /** Whole cues around the places, in stretches a single reading can hold; stretches never share a cue. */
 fun stretches(places: List<Stretch>, cues: List<Cue>, limit: Long = 18_000): List<Stretch> {
  val out = ArrayList<Stretch>()
  for (p in places.sortedBy { it.from }) {
   var a = p.from
   while (a < p.to) {
    val z = minOf(p.to, a + limit - 6_000)
    var (from, to) = Refine.cover(cues, (a - 150).coerceAtLeast(0), z + 150)
    val last = out.lastOrNull()
    if (last != null && from < last.to + 100) {
     if (maxOf(to, last.to) - last.from <= limit) { out[out.lastIndex] = Stretch(last.from, maxOf(to, last.to)); a = z; continue }
     from = maxOf(from, last.to)
    }
    if (to - from >= 300) out += Stretch(from, to)
    a = z
   }
  }
  return out
 }

 /** The film in windows of about 20 s, cut at the quietest moment of the last 3 s. */
 private fun windows(total: Long, level: (Long, Long) -> Float): List<Pair<Long, Long>> {
  val out = ArrayList<Pair<Long, Long>>(); val size = 20_000 * RATE; var at = 0L
  while (at < total) {
   var end = minOf(total, at + size)
   if (end < total) { var best = Float.MAX_VALUE; var t = end - 3_000 * RATE; val edge = end; while (t < edge) { val l = level(t - 1600, t + 1600); if (l < best) { best = l; end = t }; t += 1600 } }
   if (end - at >= 500 * RATE) out += at to end
   at = end
  }
  return out
 }

 // ------------------------------------------------------------ what

 private class Line(val voice: Int, val words: List<Word>) {
  val start get() = words.first().start; val end get() = words.maxOf { it.end }
  val text get() = words.joinToString(" ") { it.text }
 }
 private val stop = Regex("""[.!?…؟]["')\]»”]*$""")
 private val short = setOf("mr.", "mrs.", "ms.", "dr.", "st.", "sr.", "jr.", "prof.", "capt.", "lt.", "sgt.", "gen.", "col.")
 private fun ends(word: String) = stop.containsMatchIn(word) && word.lowercase() !in short

 /** One voice's words as lines of at most [maxChars] letters, cut at sentence ends and pauses. */
 private fun lines(words: List<Word>, maxChars: Int): List<Line> {
  val limit = if (maxChars > 0) maxChars else 60
  val out = ArrayList<Line>(); var part = ArrayList<Word>()
  fun flush() { if (part.isNotEmpty()) out += Line(part.first().voice, part); part = ArrayList() }
  for (w in words.sortedBy { it.start }) {
   val before = part.lastOrNull()
   if (before != null && (w.start - before.end > 700 || ends(before.text) || part.sumOf { it.text.length + 1 } + w.text.length > limit || w.end - part.first().start > 6_000)) flush()
   part += w
  }
  flush()
  return out
 }

 /** The voices' words as cues between [from] and [to]: in time order, never overlapping. */
 fun compose(words: List<Word>, from: Long, to: Long, maxChars: Int, rows: Int, lang: String): List<Cue> {
  val all = words.groupBy { it.voice }.values.flatMap { lines(it, maxChars) }.sortedBy { it.start }.toMutableList()
  // A cue being filled: the first voice's lines and, when they talk together, the second's.
  class Shown(val first: MutableList<Line>, val second: MutableList<Line>) {
   val start get() = first.first().start; val end get() = (first + second).maxOf { it.end }
   fun size(l: List<Line>) = l.sumOf { it.text.length + 1 } - 1
  }
  val limit = if (maxChars > 0) maxChars else 60
  val shown = ArrayList<Shown>()
  for (l in all) {
   val last = shown.lastOrNull()
   if (last != null && rows >= 2) {
    val together = minOf(last.end, l.end) - l.start
    val fits = maxOf(last.end, l.end) - last.start <= 7_000
    val enough = together >= 250 && together * 10 >= (l.end - l.start) * 3
    if (last.second.isEmpty() && l.voice != last.first.first().voice && enough && fits) { last.second += l; continue }
    if (last.second.isNotEmpty() && fits && together > 0) {
     val row = if (l.voice == last.first.first().voice) last.first else if (l.voice == last.second.first().voice) last.second else null
     if (row != null && last.size(row) + 1 + l.text.length <= limit) { row += l; continue }
    }
   }
   shown += Shown(mutableListOf(l), mutableListOf())
  }
  val out = ArrayList<Cue>()
  var upper = -1; var lower = -1 // a voice keeps its row from one shared cue to the next
  for ((i, s) in shown.withIndex()) {
   val next = shown.getOrNull(i + 1)?.start
   val begin = maxOf(s.start, out.lastOrNull()?.endMs?.plus(1) ?: from)
   // It leaves the screen for the next one, but has been there long enough to be read.
   val room = maxOf(begin + 900, if (next != null) next - 1 else to)
   val finish = minOf(maxOf(s.end, begin + 900), room).coerceAtLeast(begin + 100)
   if (s.second.isEmpty()) {
    val ws = s.first.flatMap { it.words }
    val span = (finish - begin).toInt(); var at = 0
    out += Cue(startMs = begin, endMs = finish, text = ws.joinToString(" ") { it.text }, lang = lang, refined = true,
     doubt = ws.indices.filter { ws[it].sure < 0.4f },
     words = ws.flatMap { val a = (it.start - begin).toInt().coerceIn(at, span); val z = (it.end - begin).toInt().coerceIn(a, span); at = a; listOf(a, z) })
   } else {
    // A dash per voice. The two voices' times cross, so the cue keeps no word timing.
    var a = s.first.flatMap { it.words }; var b = s.second.flatMap { it.words }
    if (a.first().voice == lower || b.first().voice == upper) a = b.also { b = a }
    upper = a.first().voice; lower = b.first().voice
    out += Cue(startMs = begin, endMs = finish, text = "-" + a.joinToString(" ") { it.text } + "\n-" + b.joinToString(" ") { it.text }, lang = lang, refined = true, overlap = true,
     doubt = (a + b).indices.filter { (a + b)[it].sure < 0.4f })
   }
  }
  return out
 }

 private fun plain(words: List<String>) = words.map(Refine::norm).filter { it.isNotEmpty() }

 /** The new reading of one stretch, or null when it is not clearly better: it must hold most of
  * what is written there, and more. */
 fun fix(stretch: Stretch, heard: List<Word>, cues: List<Cue>, maxChars: Int, rows: Int): Fix? {
  val old = Refine.inside(cues, stretch.from, stretch.to).sortedBy { it.startMs }
  val before = cues.filter { it.endMs <= stretch.from + 50 && it !in old }.maxByOrNull { it.endMs }
  val after = cues.filter { it.startMs >= stretch.to - 50 && it !in old }.minByOrNull { it.startMs }
  var words = heard.filter { it.middle in (stretch.from - 200)..(stretch.to + 200) }.sortedBy { it.start }
  // The neighbouring lines' edge words, timed a little differently here, are theirs.
  val left = plain(before?.takeIf { stretch.from - it.endMs < 600 }?.wordList().orEmpty()).takeLast(3)
  val right = plain(after?.takeIf { it.startMs - stretch.to < 600 }?.wordList().orEmpty()).take(3)
  val was = plain(old.flatMap { it.wordList() })
  words = words.dropWhile { it.start < stretch.from + 250 && Refine.norm(it.text) in left && was.firstOrNull() != Refine.norm(it.text) }
  words = words.dropLastWhile { it.end > stretch.to - 250 && Refine.norm(it.text) in right && was.lastOrNull() != Refine.norm(it.text) }
  if (words.map { it.voice }.distinct().size < 2) return null
  val now = plain(words.map { it.text })
  if (words.map { it.sure }.average() < 0.5) return null
  val counts = now.groupingBy { it }.eachCount().toMutableMap()
  val kept = was.count { w -> (counts[w] ?: 0) > 0 && run { counts[w] = counts.getValue(w) - 1; true } }
  if (was.isNotEmpty() && kept * 10 < was.size * 6) return null
  if (now.size < was.size + 1) return null
  val lang = old.firstOrNull { it.lang.isNotBlank() }?.lang ?: before?.lang ?: ""
  val floor = before?.endMs ?: 0L; val ceiling = after?.startMs ?: Long.MAX_VALUE
  val fresh = compose(words, maxOf(floor, minOf(stretch.from, words.first().start)), minOf(ceiling, stretch.to), maxChars, rows, lang)
   .mapNotNull { c -> val a = maxOf(c.startMs, floor); val z = minOf(c.endMs, ceiling); if (z - a < 100) null else if (a == c.startMs && z == c.endMs) c else c.copy(startMs = a, endMs = z, words = emptyList()) }
  return if (fresh.isEmpty()) null else Fix(stretch.from, stretch.to, old, fresh)
 }

 /** Two voices with half a second each, counted as the reader does (voices.h): with fewer it reads
  * one voice only, and [fix] turns that down. */
 fun several(mask: ByteArray): Boolean = (0 until 8).count { v ->
  (mask.indices step 8).count { b -> (b until minOf(mask.size, b + 8)).any { mask[it].toInt() shr v and 1 == 1 } } * 80 >= 500 } >= 2

 // ------------------------------------------------------------ the pass

 class Report(val fixes: List<Fix>, val places: Int, val findMs: Long, val readMs: Long)

 /** The whole pass over a 16 kHz mono float PCM file. The two models are never in memory
  * together. [clock]: ms. */
 fun review(pcm: File, cues: List<Cue>, maxChars: Int, rows: Int, finder: () -> Finder, reader: () -> Reader, clock: () -> Long,
            cancelled: () -> Boolean, progress: (Int, String) -> Unit): Report {
  val total = pcm.length() / 4
  val sorted = cues.sortedBy { it.startMs }
  fun check() { if (cancelled()) throw CancellationException("Cancelled") }
  RandomAccessFile(pcm, "r").use { file ->
   fun samples(from: Long, to: Long): FloatArray {
    val a = from.coerceIn(0, total); val count = (to.coerceIn(a, total) - a).toInt()
    if (count == 0) return FloatArray(0)
    val buffer = file.channel.map(FileChannel.MapMode.READ_ONLY, a * 4, count * 4L).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    return FloatArray(count).also { buffer.get(it) }
   }
   val started = clock()
   val found = ArrayList<Stretch>()
   progress(0, "أصوات متداخلة · بحث")
   finder().use { f ->
    // Only where something is written: a new reading is taken only next to lines that are there.
    val parts = windows(total) { a, z -> var e = 0f; for (x in samples(a, z)) e += x * x; e }
     .filter { (a, z) -> sorted.any { it.startMs < z / RATE + 500 && it.endMs > a / RATE - 500 } }
    for ((i, w) in parts.withIndex()) {
     check(); progress(i * 40 / parts.size, "أصوات متداخلة · بحث")
     found += places(f.voices(samples(w.first, w.second)), w.first / RATE)
    }
   }
   val searched = clock()
   val todo = stretches(found, sorted)
   val fixes = ArrayList<Fix>()
   if (todo.isNotEmpty()) {
    // Who talks is asked again for exactly the stretch that is read.
    val context = 1_500L
    val heard = ArrayList<Triple<Stretch, Long, ByteArray>>()
    finder().use { f -> for (s in todo) { check(); val a = (s.from - context).coerceAtLeast(0); heard += Triple(s, a, f.voices(samples(a * RATE, (s.to + context) * RATE))) } }
    heard.removeAll { !several(it.third) }
    if (heard.isNotEmpty()) reader().use { r ->
     for ((i, h) in heard.withIndex()) {
      check(); progress(40 + i * 60 / heard.size, "أصوات متداخلة · ${i + 1}/${heard.size}")
      val (s, a, mask) = h
      val words = r.read(samples(a * RATE, (s.to + context) * RATE), mask).map { it.copy(start = it.start + a, end = it.end + a) }
      fix(s, words, sorted, maxChars, rows)?.let { fixes += it }
     }
    }
   }
   return Report(fixes, todo.size, searched - started, clock() - searched)
  }
 }

 /** [cues] with the fixes in place; a stretch edited since is left alone. */
 fun apply(cues: List<Cue>, fixes: List<Fix>): List<Cue> {
  var out = cues
  for (f in fixes) if (Refine.inside(out, f.from, f.to).toSet() == f.old.toSet()) out = out - f.old.toSet() + f.cues
  // Two stretches side by side: the first gives way to the second.
  val sorted = out.sortedBy { it.startMs }
  return sorted.mapIndexed { i, c -> val next = sorted.getOrNull(i + 1)
   if (next != null && c.refined && c.endMs > next.startMs && next.startMs - c.startMs >= 100) c.copy(endMs = next.startMs, words = emptyList()) else c }
 }
}
