package com.whisperstudio

import org.junit.Assert.*
import org.junit.Test

class VoiceCheckTest {
 private fun w(vararg p: Pair<String, Int>) = p.map { VoiceCheck.Word(it.first, it.second) }
 private fun cue(a: Long, b: Long, text: String) = Cue(startMs = a, endMs = b, text = text)
 private val sureOf = { c: Cue -> Speakers.words(c.text).map { if (it.endsWith("?")) 40 else 95 } }

 @Test fun anUnsureWordGivesWayAndASureOneStays() {
  assertEquals(listOf("I", "know", "him."), VoiceCheck.compare(w("I" to 99, "no" to 50, "him." to 99), listOf("I", "know", "him."), 3000))
  assertNull(VoiceCheck.compare(w("I" to 99, "no" to 95, "him." to 99), listOf("I", "know", "him."), 3000))
 }
 @Test fun aMissingWordIsAdded() =
  assertEquals(listOf("Tell", "me", "the", "truth."), VoiceCheck.compare(w("Tell" to 99, "me" to 99, "truth." to 99), listOf("Tell", "me", "the", "truth."), 3000))
 @Test fun onlyUnsureUnheardWordsAreLeftOut() =
  assertEquals(listOf("Stay", "here"), VoiceCheck.compare(w("uh" to 30, "Stay" to 85, "here" to 99), listOf("here"), 3000))
 @Test fun swearWordsAreNeverMasked() =
  assertNull(VoiceCheck.compare(w("Oh" to 99, "shit." to 50), listOf("Oh", "s***."), 3000))
 @Test fun nothingHeardOrARunawayChangesNothing() {
  assertNull(VoiceCheck.compare(w("hello" to 20), emptyList(), 3000))
  assertNull(VoiceCheck.compare(w("hello" to 20), List(12) { "you" }, 9000))
  assertNull(VoiceCheck.compare(w("hello" to 20), List(80) { "word$it" }, 5000))
 }
 @Test fun onlyDoubtfulStretchesAreRead() {
  val cues = listOf(cue(1000, 3000, "all is well"), cue(20000, 22000, "what? now"), cue(60000, 62000, "fine"))
  val s = VoiceCheck.stretches(cues, sureOf, emptyList(), 70000)
  assertEquals(1, s.size); assertEquals(1..1, s[0].cues); assertTrue(s[0].from in 19000..20000 && s[0].to in 22000..23000)
 }
 @Test fun speechWithoutWordsBetweenLinesIsRead() {
  val cues = listOf(cue(1000, 3000, "all is well"), cue(20000, 22000, "good now"))
  val s = VoiceCheck.stretches(cues, sureOf, listOf(Missed(8000, 9500, 60), Missed(14000, 15000, 0)), 30000)
  assertEquals(1, s.size); assertTrue(s[0].cues.isEmpty()); assertTrue(s[0].from <= 8000 && s[0].to >= 9500)
 }
 @Test fun longTalkIsCutAndNeverOverlaps() {
  val cues = (0 until 60).map { cue(it * 3000L, it * 3000L + 2900, "is that so?") }
  val s = VoiceCheck.stretches(cues, sureOf, emptyList(), 180000)
  assertEquals((0 until 60).toList(), s.flatMap { it.cues.toList() })
  assertTrue(s.zipWithNext().all { (a, b) -> a.to <= b.from }); assertTrue(s.all { it.to - it.from <= 14500 })
 }
}
