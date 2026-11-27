package com.whisperstudio
import org.junit.Assert.*
import org.junit.Test

class ShotFinderTest {
 /** A picture: brightness from a pattern; [shift] slides it sideways (a camera move). */
 private fun frame(scene: Int, shift: Int = 0, flash: Boolean = false): Pair<FloatArray, FloatArray> =
  ShotFinder.features(320, 180) { x, y ->
   if (flash) 250 else when (scene) {
    0 -> ((x + shift) / 20 % 2) * 120 + 60 // stripes
    1 -> 30 + y / 3 // dark gradient
    else -> 200 - ((x + y + shift) / 15 % 3) * 40 // bright checks
   }
  }

 private fun run(frames: List<Pair<FloatArray, FloatArray>>, frameMs: Long = 40): LongArray {
  val f = ShotFinder()
  frames.forEachIndexed { i, (b, h) -> f.add(i * frameMs, b, h) }
  return f.cuts()
 }

 @Test fun findsHardCuts() {
  val frames = List(50) { frame(0, it) } + List(50) { frame(1) } + List(50) { frame(2, it * 2) }
  assertArrayEquals(longArrayOf(50 * 40L, 100 * 40L), run(frames))
 }

 @Test fun aCameraMoveIsNotACut() {
  assertEquals(0, run(List(120) { frame(0, it * 3) }).size)
  assertEquals(0, run(List(120) { frame(2, it * 4) }).size)
 }

 @Test fun aFlashIsNotACut() {
  val frames = List(30) { frame(0) } + listOf(frame(0, flash = true)) + List(30) { frame(0) }
  assertEquals(0, run(frames).size)
 }

 @Test fun cutsCloserThanTheGapCountOnce() {
  val frames = List(30) { frame(0) } + List(3) { frame(1) } + List(30) { frame(2) }
  assertEquals(1, run(frames).size)
 }
}
