package com.whisperstudio
import org.junit.Assert.*
import org.junit.Test

class SpeakersTest {
 // Two voices one after the other inside one cue, with word timing (ms after the start).
 private val dialogue = Cue(startMs = 1000, endMs = 5000, text = "كيف حالك اليوم بخير والحمد لله",
  words = listOf(0, 300, 350, 700, 750, 1100, 1900, 2300, 2350, 2800, 2850, 3300))

 @Test fun secondVoiceInsideACueBecomesADialogueTurn() {
  val a = Speakers.assign(listOf(dialogue), listOf(Turn(900, 2150, 0), Turn(2700, 5200, 1)))[0]
  assertEquals(0, a.speaker); assertEquals(1, a.speaker2); assertEquals(3, a.turn)
  val dashes = Speakers.present(listOf(a), Speakers.STYLE_DASHES, emptyList())[0]
  assertEquals("- كيف حالك اليوم\n- بخير والحمد لله", dashes.text)
  assertEquals(listOf(0, 1), Speakers.lineSpeakers(dashes))
  val names = Speakers.present(listOf(a), Speakers.STYLE_NAMES, listOf(Speaker(0, "أحمد", 0), Speaker(1, "سارة", 0)))[0]
  assertEquals("أحمد: كيف حالك اليوم\nسارة: بخير والحمد لله", names.text)
 }

 @Test fun loneEdgeWordDoesNotMakeATurn() {
  val a = Speakers.assign(listOf(dialogue), listOf(Turn(0, 1200, 1), Turn(1200, 6000, 0)))[0]
  assertEquals(0, a.speaker); assertEquals(0, a.turn)
 }

 @Test fun simultaneousSpeechAndRapidExchangeAreFlagged() {
  val together = Speakers.assign(listOf(dialogue.copy(words = emptyList())), listOf(Turn(1000, 5000, 0), Turn(2000, 4500, 1)))[0]
  assertTrue(together.overlap); assertEquals(0, together.speaker)
  val exchange = Speakers.assign(listOf(dialogue), listOf(Turn(900, 1700, 0), Turn(1700, 3340, 1), Turn(3340, 5000, 0)))[0]
  assertTrue(exchange.overlap); assertEquals(0, exchange.turn)
  assertEquals(0L, Speakers.simultaneous(0, 10, listOf(Turn(0, 10, 0), Turn(5, 10, 0))))
 }

 @Test fun namesOnlyWhenTheVoiceChanges() {
  val cues = listOf(Cue(startMs = 0, endMs = 1000, text = "a", speaker = 0), Cue(startMs = 1000, endMs = 2000, text = "b", speaker = 0), Cue(startMs = 2000, endMs = 3000, text = "c", speaker = 1))
  assertEquals(listOf("متحدث 1: a", "b", "متحدث 2: c"), Speakers.present(cues, Speakers.STYLE_NAMES, emptyList()).map { it.text })
  assertEquals("متحدث 1: a b\n\nمتحدث 2: c\n", Speakers.transcript(cues, emptyList()))
 }

 @Test fun editsKeepWordTimingWhenWordsLineUp() {
  val a = Cue(startMs = 0, endMs = 1000, text = "نعم صحيح", words = listOf(0, 400, 450, 900), speaker = 0)
  val b = Cue(startMs = 1200, endMs = 2000, text = "أكيد", words = listOf(0, 500), speaker = 1, doubt = listOf(0))
  val m = mergeCues(a, b)
  assertEquals(listOf(0, 400, 450, 900, 1200, 1700), m.words); assertEquals(2, m.turn); assertEquals(1, m.speaker2); assertEquals(listOf(2), m.doubt)
  assertEquals(listOf(0, 300, 350, 800), a.revised("نعم تماماً", 100, 1000).words)
  assertTrue(a.revised("نعم", 0, 1000).words.isEmpty())
 }

 @Test fun longCueSplitsOnRealWordTimes() {
  val words = (0 until 12).map { "كلمة$it" }
  val timing = (0 until 12).flatMap { listOf(it * 1000, it * 1000 + 800) }
  val cue = Cue(startMs = 10_000, endMs = 22_000, text = words.joinToString(" "), words = timing, speaker = 2)
  val parts = Srt.split(cue, 20, 1)
  assertTrue(parts.size > 1)
  assertEquals(10_000L, parts.first().startMs); assertEquals(22_000L, parts.last().endMs)
  // Each later piece starts exactly when its first word is spoken.
  for (p in parts.drop(1)) { val first = words.indexOf(p.text.split(" ").first()); assertEquals(10_000L + first * 1000, p.startMs) }
  assertTrue(parts.all { it.speaker == 2 && it.timed() })
 }
 @Test fun spokenWordIsFoundInsidePresentedText() {
  val a = Speakers.assign(listOf(dialogue), listOf(Turn(900, 2150, 0), Turn(2700, 5200, 1)))[0]
  for (style in listOf(Speakers.STYLE_NONE, Speakers.STYLE_DASHES, Speakers.STYLE_NAMES)) {
   val shown = Speakers.present(listOf(a), style, listOf(Speaker(0, "كيف", 0)))[0]
   val ranges = wordRanges(shown, a.text)!!
   assertEquals(Speakers.words(a.text), ranges.map { shown.text.substring(it.first, it.last + 1) })
   // The name "كيف" equals the first word: the word, not the name, is highlighted.
   if (style == Speakers.STYLE_NAMES) assertTrue(ranges[0].first > shown.text.indexOf(": "))
  }
  assertEquals(-1, a.wordAt(999)); assertEquals(0, a.wordAt(1000)); assertEquals(2, a.wordAt(2500)); assertEquals(3, a.wordAt(2900)); assertEquals(5, a.wordAt(4999))
 }
}
