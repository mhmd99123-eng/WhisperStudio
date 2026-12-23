package com.whisperstudio

import java.io.File
import org.junit.Assert.*
import org.junit.Test

/** Two voices at once: where they are, and how the lines there are written again. */
class OverlapTest {
 private fun words(voice: Int, at: Long, text: String, each: Long = 300, sure: Float = 0.9f) =
  text.split(' ').mapIndexed { i, w -> Overlap.Word(voice, at + i * each, at + i * each + each - 40, sure, w) }
 private fun cue(a: Long, b: Long, text: String) = Cue(startMs = a, endMs = b, text = text, lang = "en")
 private fun tidy(cues: List<Cue>) { for ((a, b) in cues.sortedBy { it.startMs }.zipWithNext()) assertTrue("${a.text} / ${b.text}", a.endMs <= b.startMs); cues.forEach { assertTrue(it.text, it.endMs > it.startMs) } }

 @Test fun `places need two voices for long enough`() {
  val mask = ByteArray(1000); for (i in 100 until 400) mask[i] = 1
  for (i in 200 until 250) mask[i] = 3          // half a second together
  for (i in 280 until 300) mask[i] = 5          // soon after: the same place
  for (i in 600 until 610) mask[i] = 3          // a tenth of a second: a breath
  val p = Overlap.places(mask, 5_000)
  assertEquals(listOf(7_000L to 8_000L), p.map { it.from to it.to })
 }

 @Test fun `stretches take whole lines and never share one`() {
  val cues = (0 until 20).map { cue(it * 2_000L, it * 2_000L + 1_900, "line $it") }
  val s = Overlap.stretches(listOf(Overlap.Stretch(4_500, 5_000), Overlap.Stretch(5_500, 6_500), Overlap.Stretch(20_000, 39_000)), cues)
  for ((a, b) in s.zipWithNext()) assertTrue(a.to <= b.from)
  for (x in s) { assertTrue(x.to - x.from <= 18_000); for (c in cues) assertFalse("cut ${c.text}", c.startMs < x.from && c.endMs > x.from || c.startMs < x.to && c.endMs > x.to) }
 }

 @Test fun `two voices together share a cue, a dash each, and nothing is lost`() {
  val all = words(0, 1_000, "I told you to leave me alone.") + words(1, 1_300, "You never told me anything!") + words(0, 4_000, "Fine then.")
  val out = Overlap.compose(all, 900, 6_000, 42, 2, "en")
  assertEquals("-I told you to leave me alone.\n-You never told me anything!", out[0].text)
  assertTrue(out[0].overlap && out[0].words.isEmpty())
  assertEquals("Fine then.", out[1].text); assertFalse(out[1].overlap)
  assertEquals(all.map { it.text }.sorted(), out.flatMap { it.wordList() }.map { it.removePrefix("-") }.sorted())
  tidy(out)
 }

 @Test fun `one row a cue when the user wants single lines`() {
  val out = Overlap.compose(words(0, 1_000, "I told you to leave.") + words(1, 1_300, "You never told me!"), 900, 6_000, 42, 1, "en")
  assertEquals(2, out.size); assertTrue(out.none { "\n" in it.text }); tidy(out)
 }

 @Test fun `a new reading is taken only when it keeps what was written and adds to it`() {
  val old = listOf(cue(0, 900, "Before that."), cue(1_000, 3_200, "I told you to leave me alone."), cue(5_000, 6_000, "After."))
  val place = Overlap.Stretch(1_000, 3_200)
  val both = words(0, 1_000, "I told you to leave me alone.") + words(1, 1_300, "You never told me!")
  val fix = Overlap.fix(place, both, old, 42, 2)!!
  val now = Overlap.apply(old, listOf(fix))
  assertEquals(listOf("Before that.", "-I told you to leave me alone.\n-You never told me!", "After."), now.map { it.text }); tidy(now)
  assertNull("one voice", Overlap.fix(place, words(0, 1_000, "I told you to leave me alone now please."), old, 42, 2))
  assertNull("another sentence", Overlap.fix(place, words(0, 1_000, "Something else was heard here today") + words(1, 1_300, "and more of it"), old, 42, 2))
  assertNull("unsure", Overlap.fix(place, both.map { it.copy(sure = 0.3f) }, old, 42, 2))
  assertNull("nothing more", Overlap.fix(place, words(0, 1_000, "I told you to") + words(1, 1_300, "leave me alone."), old, 42, 2))
 }

 @Test fun `a line edited meanwhile stays as the user left it`() {
  val old = listOf(cue(1_000, 3_200, "I told you to leave me alone."))
  val fix = Overlap.fix(Overlap.Stretch(1_000, 3_200), words(0, 1_000, "I told you to leave me alone.") + words(1, 1_300, "You never told me!"), old, 42, 2)!!
  val edited = listOf(old[0].copy(text = "I told you: leave!"))
  assertEquals(edited, Overlap.apply(edited, listOf(fix)))
 }

 @Test fun `the whole pass reads only where voices meet`() {
  val pcm = File.createTempFile("overlap", ".pcm"); try {
   val sound = java.nio.ByteBuffer.allocate(60_000 * 16 * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
   for (i in 22_000 * 16 until 23_000 * 16) sound.putFloat(i * 4, 0.1f) // the stand-in finder hears two voices where there is sound
   pcm.writeBytes(sound.array())
   val cues = (0 until 12).map { cue(it * 5_000L, it * 5_000L + 4_000, "This is line number $it here") }
   var open = 0; var reads = 0
   class F : Overlap.Finder { init { open++; assertEquals(1, open) }; override fun close() { open-- }
    override fun voices(samples: FloatArray) = ByteArray(samples.size / 160) { if (samples[it * 160] != 0f) 3 else 1 } }
   class R : Overlap.Reader { init { open++; assertEquals(1, open) }; override fun close() { open-- }
    override fun read(samples: FloatArray, voices: ByteArray): List<Overlap.Word> { reads++; assertEquals(samples.size / 160, voices.size); assertEquals(100, voices.count { it.toInt() == 3 }); return emptyList() } }
   val r = Overlap.review(pcm, cues, 42, 2, ::F, ::R, { 0L }, { false }) { _, _ -> }
   assertEquals(0, open); assertEquals(1, r.places); assertEquals(1, reads); assertTrue(r.fixes.isEmpty())
  } finally { pcm.delete() }
 }

 @Test fun `sound without lines is not searched, and one voice is not read`() {
  val pcm = File.createTempFile("overlap", ".pcm"); try {
   java.io.RandomAccessFile(pcm, "rw").use { it.setLength(300_000L * 16 * 4) }
   val cues = listOf(cue(130_000, 133_000, "The only line."))
   var asked = 0; var reads = 0
   class F(val both: Int) : Overlap.Finder { override fun close() {}
    override fun voices(samples: FloatArray) = ByteArray(samples.size / 160) { if (it < both) 3 else 1 }.also { asked++ } }
   class R : Overlap.Reader { override fun close() {}; override fun read(samples: FloatArray, voices: ByteArray): List<Overlap.Word> { reads++; return emptyList() } }
   Overlap.review(pcm, cues, 42, 2, { F(0) }, ::R, { 0L }, { false }) { _, _ -> }
   assertTrue("$asked of 15 windows", asked in 1..2); assertEquals(0, reads)
  } finally { pcm.delete() }
  fun mask(second: Int) = ByteArray(300) { if (it < second) 3 else 1 }
  assertFalse(Overlap.several(ByteArray(0))); assertFalse(Overlap.several(ByteArray(300) { 1 }))
  assertFalse("0.4 s", Overlap.several(mask(40))); assertTrue("0.6 s", Overlap.several(mask(60)))
 }

 @Test fun `threads follow the cores the app may use now`() {
  assertEquals(listOf(0, 1, 2, 5), Cpu.cores(" 0-2,5\n"))
  val s23 = listOf(2016L, 2016, 2016, 2803, 2803, 2803, 2803, 3360).map { it * 1000 }
  assertEquals(5, Cpu.fast(s23)); assertEquals(3, Cpu.fast(s23.take(4)).coerceAtMost(3)); assertEquals(3, Cpu.fast(s23.take(3)))
  assertEquals(1, Cpu.fast(listOf(0L)))
 }
}
