package com.whisperstudio

import org.junit.Assert.*
import org.junit.Test
import kotlin.random.Random

/** Accepting a correction changes words, not lines (2.35.0 turned 650 lines into 460). */
class WeaveTest {
 private fun cue(a: Long, b: Long, text: String, timed: Boolean = true): Cue {
  val w = Speakers.words(text); val step = ((b - a) / w.size).toInt()
  return Cue(startMs = a, endMs = b, text = text, words = if (timed) w.indices.flatMap { listOf(it * step, (it + 1) * step) } else emptyList())
 }
 private val talk = listOf(cue(1000, 2000, "Where were you?"), cue(2600, 3200, "Out."), cue(3900, 5600, "I told you to stay here."), cue(6000, 7000, "I no."))
 private fun heard(text: String, from: Long = 800, to: Long = 7200) = listOf(Cue(startMs = from, endMs = to, text = text))

 @Test fun aBlockWithoutTimesCorrectsWordsInTheirLines() {
  val s = Refine.suggestion(talk, heard("Where were you? Out. I told you to stay there. I know."), 800, 7200, "Cohere", maxChars = 42)!!
  assertEquals(listOf("Where were you?", "Out.", "I told you to stay there.", "I know."), s.cues.map { it.text })
  assertEquals(talk.map { it.startMs to it.endMs }, s.cues.map { it.startMs to it.endMs })
  assertSame(talk[0], s.cues[0])
 }
 @Test fun aLineTheSecondModelDidNotHearStays() {
  val s = Refine.suggestion(talk, heard("Where were you? I told you to stay there. I know."), 800, 7200, "Cohere", maxChars = 42)!!
  assertEquals("Out.", s.cues[1].text); assertEquals(4, s.cues.size)
 }
 @Test fun farFewerWordsAreNotACorrection() = assertNull(Refine.suggestion(talk, heard("I told you."), 800, 7200, "Cohere", maxChars = 42))
 @Test fun newWordsInAPauseGetTheirOwnLine() {
  val old = listOf(cue(1000, 2000, "Where were you?"), cue(6000, 7000, "Fine then."))
  val s = Refine.suggestion(old, heard("Where were you? I was at home. Fine then."), 800, 7200, "Cohere", strict = false, maxChars = 42)!!
  assertEquals(listOf("Where were you?", "I was at home.", "Fine then."), s.cues.map { it.text })
  assertTrue(s.cues[1].startMs >= 2000 && s.cues[1].endMs <= 6000)
 }
 @Test fun newWordsStandWhereTheyWereHeard() {
  val old = listOf(cue(1000, 2000, "Where were you?"), cue(16000, 17000, "Fine then."))
  val s = Refine.suggestion(old, listOf(cue(1000, 2000, "Where were you?"), cue(9000, 10400, "I was at home."), cue(16000, 17000, "Fine then.")), 800, 17200, "Cohere", strict = false, maxChars = 42)!!
  assertEquals("I was at home.", s.cues[1].text)
  assertTrue("${s.cues[1].startMs}", s.cues[1].startMs in 8800..9200)
 }
 @Test fun gapWordsDoNotJoinLines() {
  val old = listOf(cue(1000, 2000, "One two"), cue(2100, 3000, "three four"))
  val s = Gaps.suggestions(old, listOf(Gap(1900, 2300, listOf("and"), listOf(1920, 1980))), 42, 2).single()
  assertEquals(listOf("One two and", "three four"), s.cues.map { it.text })
 }
 @Test fun neverFewerLinesNorLostWords() {
  var offered = 0
  val r = Random(7); val bank = "the of and you that was for are with his they this have from one had word but not what all were when".split(" ")
  repeat(3000) { round ->
   var t = 500L
   val old = List(r.nextInt(1, 7)) { val n = r.nextInt(1, 9); val a = t + r.nextInt(0, 1800); val b = a + 250 * n + r.nextInt(0, 400); t = b + 1
    cue(a, b, List(n) { bank.random(r) }.joinToString(" ") + (if (r.nextInt(3) == 0) "." else ""), r.nextBoolean()) }
   val words = old.flatMap { it.wordList() }.toMutableList()
   repeat(r.nextInt(1, 6)) { if (words.isNotEmpty()) when (r.nextInt(3)) { 0 -> words[r.nextInt(words.size)] = bank.random(r); 1 -> words.add(r.nextInt(words.size + 1), bank.random(r)); else -> words.removeAt(r.nextInt(words.size)) } }
   if (words.isEmpty()) return@repeat
   val strict = r.nextBoolean(); val end = t + r.nextInt(0, 1500)
   val s = Refine.suggestion(old, heard(words.joinToString(" "), 300, end), 300, end, "Cohere", strict = strict, maxChars = 42) ?: return@repeat
   offered++
   val label = "round $round: ${old.map { it.text }} + $words -> ${s.cues}"
   assertTrue(label, s.cues.size >= old.size)
   assertTrue(label, s.cues.all { Srt.validate(it) && (it.words.isEmpty() || it.timed()) && it.text.lines().size <= 2 })
   assertTrue(label, s.cues.zipWithNext().all { (x, y) -> x.endMs <= y.startMs })
   val left = s.after.split(" ").map { Refine.norm(it) }.groupingBy { it }.eachCount()
   assertTrue(label, words.map { Refine.norm(it) }.groupingBy { it }.eachCount().all { (w, n) -> (left[w] ?: 0) >= n })
  }
  assertTrue("$offered", offered > 1500)
 }
}
