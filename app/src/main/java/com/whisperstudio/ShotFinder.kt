package com.whisperstudio

import kotlin.math.abs

/** Finds shot changes (hard cuts) in a run of small pictures of consecutive frames: for each
 * frame the mean brightness of a grid of blocks and a brightness histogram. A cut is a frame
 * that differs from the one before by much more than the frames around it usually do (so fast
 * motion and camera moves are not cuts), and is not a flash (a frame that comes back to the
 * picture of two frames before). Plain Kotlin, no Android, so it can be tested. */
class ShotFinder(private val minGapMs: Long = 400) {
 private class Frame(val time: Long, val blocks: FloatArray, val hist: FloatArray)
 private class Candidate(val time: Long, val score: Float, val before: Frame)

 private var last: Frame? = null
 private var waiting: Candidate? = null
 private val recent = ArrayDeque<Float>()
 private val found = ArrayList<Pair<Long, Float>>()

 /** How different two frames are: block brightness (0..1) and histogram (0..1). */
 private fun distance(a: Frame, b: Frame): Pair<Float, Float> {
  var d = 0f
  for (i in a.blocks.indices) d += abs(a.blocks[i] - b.blocks[i])
  var h = 0f
  for (i in a.hist.indices) h += abs(a.hist[i] - b.hist[i])
  return d / a.blocks.size / 255f to h / 2f
 }

 private fun keep(time: Long, score: Float) {
  val prev = found.lastOrNull()
  if (prev != null && time - prev.first < minGapMs) { if (score > prev.second) found[found.size - 1] = time to score }
  else found += time to score
 }

 /** One frame shown at [timeMs]: [blocks] the mean brightness (0..255) of each grid block,
  * [hist] a histogram of brightness that sums to 1. */
 fun add(timeMs: Long, blocks: FloatArray, hist: FloatArray) {
  val frame = Frame(timeMs, blocks, hist)
  // A cut waiting for this frame: a flash when this frame is back to the one before the cut.
  var flash = false
  waiting?.let { c ->
   val (d, h) = distance(c.before, frame)
   if (d + h >= c.score * 0.45f) keep(c.time, c.score) else flash = true
   waiting = null
  }
  val prev = last
  last = frame
  if (prev == null) return
  val (d, h) = distance(prev, frame)
  val score = d + h
  val usual = if (recent.isEmpty()) 0f else recent.sorted()[recent.size / 2]
  val strong = (h >= 0.25f && d >= 0.05f) || (d >= 0.18f && h >= 0.10f)
  // Right after a flash the picture comes back: not a cut either.
  if (strong && !flash && score > usual * 2.5f + 0.06f) waiting = Candidate(timeMs, score, prev)
  recent.addLast(score); if (recent.size > 12) recent.removeFirst()
 }

 /** Times (ms) of the first frame of each new shot. */
 fun cuts(): LongArray {
  waiting?.let { keep(it.time, it.score); waiting = null }
  return LongArray(found.size) { found[it].first }
 }

 companion object {
  const val COLUMNS = 16
  const val ROWS = 9
  const val BINS = 32

  /** Block means and histogram of a brightness picture read through [luma] (x, y → 0..255),
   * sampled on a coarse grid ([width]×[height] pixels). */
  inline fun features(width: Int, height: Int, luma: (Int, Int) -> Int): Pair<FloatArray, FloatArray> {
   val blocks = FloatArray(COLUMNS * ROWS)
   val hist = FloatArray(BINS)
   val per = 4 // samples per block side
   var total = 0
   for (by in 0 until ROWS) for (bx in 0 until COLUMNS) {
    var sum = 0
    for (sy in 0 until per) for (sx in 0 until per) {
     val x = ((bx * per + sx) * 2 + 1) * width / (COLUMNS * per * 2)
     val y = ((by * per + sy) * 2 + 1) * height / (ROWS * per * 2)
     val v = luma(x.coerceIn(0, width - 1), y.coerceIn(0, height - 1)).coerceIn(0, 255)
     sum += v; hist[v * BINS / 256] += 1f; total++
    }
    blocks[by * COLUMNS + bx] = sum.toFloat() / (per * per)
   }
   for (i in hist.indices) hist[i] /= total
   return blocks to hist
  }
 }
}
