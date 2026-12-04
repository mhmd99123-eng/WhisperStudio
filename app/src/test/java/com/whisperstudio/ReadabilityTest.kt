package com.whisperstudio
import org.junit.Assert.*
import org.junit.Test

class ReadabilityTest {
 private fun cue(start: Long, end: Long, text: String, words: List<Int> = emptyList(), doubt: List<Int> = emptyList()) =
  Cue(startMs = start, endMs = end, text = text, words = words, doubt = doubt)

 @Test fun findsEachKindOfProblem() {
  val short = cue(0, 400, "نعم")
  val fast = cue(2000, 3000, "هذه جملة طويلة جداً تقال بسرعة كبيرة")
  val tight = cue(5000, 7000, "أول")
  val next = cue(7020, 9000, "ثاني")
  val long = cue(10_000, 18_000, "كلام كثير يستمر طويلاً على الشاشة")
  val fine = cue(20_000, 22_000, "سطر مريح")
  val found = Readability.issues(listOf(short, fast, tight, next, long, fine))
  assertEquals(setOf(Readability.Issue.SHORT), found[short.id])
  assertTrue(Readability.Issue.FAST in found[fast.id]!!)
  assertEquals(setOf(Readability.Issue.TIGHT), found[tight.id])
  assertEquals(setOf(Readability.Issue.LONG), found[long.id])
  assertNull(found[fine.id]); assertNull(found[next.id])
 }

 @Test fun twoVoicesAtOnceAreNotTight() {
  val a = cue(0, 4000, "صوت أول"); val b = cue(2000, 5000, "صوت ثاني")
  assertTrue(Readability.issues(listOf(a, b)).isEmpty())
  assertEquals(listOf(a, b), Readability.fix(listOf(a, b)).cues)
 }

 @Test fun shortLinesStayLongerButNeverReachTheNext() {
  val a = cue(0, 400, "نعم"); val b = cue(600, 2000, "ثم ماذا")
  val plan = Readability.fix(listOf(a, b))
  assertEquals(600 - Readability.GAP_MS, plan.cues[0].endMs)
  assertEquals(a.text, plan.cues[0].text)
  val alone = Readability.fix(listOf(cue(0, 400, "نعم"), cue(5000, 6000, "بعد")))
  assertEquals(Readability.MIN_MS, alone.cues[0].endMs)
  assertEquals(1, alone.extended)
 }

 @Test fun touchingLinesGetTheGap() {
  val plan = Readability.fix(listOf(cue(0, 2000, "أول سطر"), cue(2010, 4000, "ثاني سطر")))
  assertEquals(2010 - Readability.GAP_MS, plan.cues[0].endMs)
  assertEquals(1, plan.gapped)
  assertTrue(Readability.issues(plan.cues).isEmpty())
 }

 @Test fun longLinesSplitAtThePauseKeepingEveryWord() {
  // Six words; a clear pause between the third and fourth.
  val words = listOf(0, 800, 900, 1700, 1800, 3000, 4500, 5300, 5400, 6300, 6400, 7900)
  val c = cue(10_000, 18_000, "one two three four five six", words, doubt = listOf(1, 4))
  val plan = Readability.fix(listOf(c))
  assertEquals(1, plan.split)
  val (a, b) = plan.cues
  assertEquals("one two three", a.text); assertEquals("four five six", b.text)
  assertEquals(13_000L, a.endMs); assertEquals(14_500L, b.startMs); assertEquals(18_000L, b.endMs)
  assertEquals(listOf(1), a.doubt); assertEquals(listOf(1), b.doubt)
  assertEquals(listOf(0, 800, 900, 1700, 1800, 3000), a.words)
  assertEquals(listOf(0, 800, 900, 1800, 1900, 3400), b.words)
  assertNotEquals(a.id, b.id)
 }

 @Test fun splitWithoutTimingAndVoices() {
  val c = Cue(startMs = 0, endMs = 9000, text = "aa bb cc dd", speaker = 1, speaker2 = 2, turn = 3)
  val (a, b) = Readability.halves(c)!!
  assertEquals("aa bb", a.text); assertEquals("cc dd", b.text)
  assertEquals(0, a.turn); assertEquals(1, a.speaker)
  assertEquals(1, b.turn); assertEquals(2, b.speaker2); assertEquals(1, b.speaker)
  // An assistant correction is left whole, and so is a single word.
  assertNull(Readability.halves(c.copy(before = "x")))
  assertNull(Readability.halves(cue(0, 9000, "word")))
 }

 @Test fun limitsFollowTheLanguage() {
  // 35 letters in 2 s: 17.5 a second, fine in English (20), fast in Russian (17).
  val text = "абвгд ".repeat(6).trim()
  val ru = Cue(startMs = 0, endMs = 2000, text = text, lang = "ru")
  val unknown = Cue(startMs = 5000, endMs = 7000, text = text)
  assertTrue(Readability.Issue.FAST in Readability.issues(listOf(ru))[ru.id]!!)
  assertNull(Readability.issues(listOf(unknown))[unknown.id])
  assertTrue(Readability.Issue.FAST in Readability.issues(listOf(unknown), lang = "ru")[unknown.id]!!)
  // 40 letters on a line: over Russian's 39 with the standard setting, fine when the user chose 60.
  val line = Cue(startMs = 0, endMs = 4000, text = "а".repeat(40), lang = "ru")
  assertEquals(setOf(Readability.Issue.LINE), Readability.issues(listOf(line), 42)[line.id])
  assertNull(Readability.issues(listOf(line), 60)[line.id])
  assertNull(Readability.issues(listOf(line.copy(lang = "en")), 42)[line.id])
  assertNull(Readability.issues(listOf(line), 0)[line.id])
 }

 @Test fun longLineSpreadsOverTwo() {
  val c = cue(0, 6000, "This is a rather long single line that will not fit on one")
  val plan = Readability.fix(listOf(c), 42, 2)
  assertEquals(1, plan.reflowed)
  val laid = plan.cues[0].text
  assertEquals(2, laid.split('\n').size)
  assertTrue(laid.split('\n').all { it.length <= 42 })
  assertEquals(Speakers.words(c.text), Speakers.words(laid))
  assertEquals(c.startMs, plan.cues[0].startMs); assertEquals(c.endMs, plan.cues[0].endMs)
  // One line a cue: left to «ترتيب الجمل الطويلة».
  assertEquals(0, Readability.fix(listOf(c), 42, 1).reflowed)
 }

 @Test fun summaryLine() {
  assertEquals("", Readability.summary(emptyList()))
  assertEquals("سهولة القراءة: ممتازة", Readability.summary(listOf(cue(0, 2000, "سطر مريح"))))
  assertTrue(Readability.summary(listOf(cue(0, 300, "x"))).contains("قصير 1"))
 }

 @Test fun endsStopTwoFramesBeforeACut() {
  // 40 ms frames: an end 200 ms after a cut moves to 80 ms before it; one 200 ms before it too.
  val a = cue(0, 3200, "سطر أول هنا"); val b = cue(5000, 7800, "سطر ثاني")
  val snap = Readability.snapToShots(listOf(a, b), longArrayOf(3000, 8000), 40.0)
  assertEquals(2, snap.ends)
  assertEquals(3000L - Readability.GAP_MS, snap.cues[0].endMs); assertEquals(8000L - Readability.GAP_MS, snap.cues[1].endMs)
  assertEquals(listOf(a.text, b.text), snap.cues.map { it.text })
 }

 @Test fun startsMoveToTheCutButAreNotDelayedMuch() {
  // A start 300 ms after a cut moves back to it; 150 ms before a cut moves on to it; 400 ms
  // before a cut stays (the words are already being said).
  val a = cue(1300, 3000, "واحد", words = listOf(0, 400, 500, 900))
  val b = cue(4850, 6500, "اثنين"); val c = cue(8600, 10_500, "ثلاثة")
  val snap = Readability.snapToShots(listOf(a, b, c), longArrayOf(1000, 5000, 9000), 40.0)
  assertEquals(1000L, snap.cues[0].startMs); assertEquals(5000L, snap.cues[1].startMs); assertEquals(8600L, snap.cues[2].startMs)
  // Word times stay where they were on the clock.
  assertEquals(listOf(300, 700, 800, 1200), snap.cues[0].words)
  assertEquals(2, snap.starts)
 }

 @Test fun snappingNeverOverlapsOrBreaksReading() {
  // Next line starts right at the cut: the end cannot grow into it. A line that would be too
  // fast if shortened keeps its end.
  val a = cue(0, 2900, "سطر"); val b = cue(2950, 5000, "التالي")
  val fast = cue(10_000, 11_150, "كلام كثير جداً لازم يبقى وقت كافي لقراءته")
  val snap = Readability.snapToShots(listOf(a, b, fast), longArrayOf(3100, 11_000), 40.0)
  assertTrue(snap.cues[0].endMs <= snap.cues[1].startMs)
  assertEquals(11_150L, snap.cues[2].endMs)
  for (k in 1 until snap.cues.size) assertTrue(snap.cues[k - 1].endMs <= snap.cues[k].startMs)
 }

 @Test fun noCutsChangeNothing() {
  val list = listOf(cue(0, 2000, "أ"), cue(3000, 5000, "ب"))
  assertEquals(list, Readability.snapToShots(list, LongArray(0), 40.0).cues)
  assertEquals(0, Readability.snapToShots(list, longArrayOf(20_000), 40.0).changes)
 }

 @Test fun snappingAddsNoReadingProblems() {
  // Many lines and cuts at random (24 and 30 frames a second): never a new problem.
  val r = java.util.Random(7)
  for (fps in listOf(24.0, 30.0, 25.0)) {
   var t = 0L
   val cues = List(400) { k -> val start = t + 40 + r.nextInt(900); val end = start + 900 + r.nextInt(4500); t = end
    cue(start, end, List(2 + r.nextInt(9)) { "كلمة" }.joinToString(" ")) }
   val cuts = LongArray(300) { (r.nextDouble() * t).toLong() }.sortedArray()
   val before = Readability.issues(cues).values.sumOf { it.size }
   val snap = Readability.snapToShots(cues, cuts, 1000.0 / fps)
   assertTrue(snap.changes > 0)
   assertTrue(Readability.issues(snap.cues).values.sumOf { it.size } <= before)
   for (k in 1 until snap.cues.size) assertTrue(snap.cues[k - 1].endMs <= snap.cues[k].startMs)
  }
 }
}
