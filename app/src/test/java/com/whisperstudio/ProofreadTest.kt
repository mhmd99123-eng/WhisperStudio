package com.whisperstudio
import org.junit.Assert.*
import org.junit.Test

class ProofreadTest {
 private val lines = mapOf(5 to "كثير ناس يضنون إن الرسايل المشفره ما أحد يقدر يقرأها", 7 to "وشركة ميت أعلنت عن ميزة اسمها باسكي", 8 to "عن طريق بسمة الوجه؟")

 @Test fun replacementsApplyToWholeWordsOnly() {
  val r = Proofread.apply("5| يضنون → يظنون\n7| ⟦ميت⟧ -> ميتا\n8| بسمة → بصمة\n9| x → y\nnone", lines)
  assertEquals("كثير ناس يظنون إن الرسايل المشفره ما أحد يقدر يقرأها", r[5])
  assertEquals("وشركة ميتا أعلنت عن ميزة اسمها باسكي", r[7])
  assertEquals("عن طريق بصمة الوجه؟", r[8])
  assertFalse(9 in r)
  assertEquals("قال: الاجتماع؟ بكرة", Proofread.replaceWords("قال: الإجتماع؟ بكرة", "الإجتماع", "الاجتماع"))
 }

 @Test fun rewritesAreRejected() {
  assertTrue(Proofread.apply("5| نص مختلف تماما عن الأصل هنا", lines).isEmpty())
  assertTrue(Proofread.apply("5| كثير ناس يظنون إن الرسايل المشفره ما أحد يقدر يقرأها", lines)[5]!!.contains("يظنون"))
 }

 @Test fun wordDiffAndLayout() {
  val (removed, added) = Proofread.changed("a b c d".split(" "), "a x c d e".split(" "))
  assertEquals(setOf(1), removed); assertEquals(setOf(1, 4), added)
  assertEquals("a x\nc d", Proofread.layout("a b\nc d", "a x c d", 2, 42))
 }
 @Test fun refineStretchesJoinOnlyCloseCues() {
  val cues = listOf(Cue(startMs = 1000, endMs = 3000, text = "a"), Cue(startMs = 4000, endMs = 6000, text = "b"), Cue(startMs = 30000, endMs = 32000, text = "c"))
  assertArrayEquals(longArrayOf(600, 6400, 29600, 32400), Refine.ranges(cues))
  val worst = Refine.worstFirst(listOf(Cue(startMs = 0, endMs = 1, text = "x y z w", doubt = listOf(0)), Cue(startMs = 0, endMs = 1, text = "x y", doubt = listOf(0, 1))))
  assertEquals("x y", worst.first().text)
 }

 @Test fun refineSuggestionOnlyWhenTheWordsChange() {
  val old = listOf(Cue(startMs = 1000, endMs = 3000, text = "عن طريق بسمة الوجه"))
  assertNull(Refine.suggestion(old, listOf(Cue(startMs = 1000, endMs = 2900, text = "عن طريق\nبسمة الوجه")), 600, 3400, "Turbo"))
  assertNull(Refine.suggestion(old, emptyList(), 600, 3400, "Turbo"))
  val s = Refine.suggestion(old, listOf(Cue(startMs = 1000, endMs = 2900, text = "عن طريق بصمة الوجه")), 600, 3400, "Turbo")!!
  assertTrue(s.isRange); assertEquals("عن طريق بصمة الوجه", s.after); assertEquals("عن طريق بسمة الوجه", s.before)
 }
 @Test fun pickedStretchNeverCutsACue() {
  val cues = listOf(Cue(startMs = 1000, endMs = 3000, text = "a"), Cue(startMs = 5000, endMs = 9000, text = "b"), Cue(startMs = 20000, endMs = 22000, text = "c"))
  assertEquals(1000L to 9000L, Refine.cover(cues, 2000, 6000))
  assertEquals(10000L to 15000L, Refine.cover(cues, 15000, 10000))
  assertEquals(0L to 500L, Refine.cover(emptyList(), -300, 500))
 }
 @Test fun pickedStretchKeepsMuchLongerText() {
  val old = listOf(Cue(startMs = 1000, endMs = 3000, text = "نعم"))
  val fresh = listOf(Cue(startMs = 1000, endMs = 9000, text = "نعم قلت لك إننا بنروح بكرة الصبح بدري قبل الزحمة"))
  assertNull(Refine.suggestion(old, fresh, 600, 9400, "Turbo"))
  assertEquals("نعم قلت لك إننا بنروح بكرة الصبح بدري قبل الزحمة", Refine.suggestion(old, fresh, 600, 9400, "Turbo", strict = false)!!.after)
  val nothing = Refine.suggestion(emptyList(), listOf(Cue(startMs = 1000, endMs = 2000, text = "همس")), 0, 3000, "Turbo", strict = false)!!
  assertEquals("", nothing.before)
 }
 /** "I told her | because of work", the Spanish in between missed by the main pass. */
 private val mixedCue = Cue(startMs = 1000, endMs = 6000, text = "I told her because of work.",
  words = listOf(0, 200, 200, 500, 500, 800, 3400, 3800, 3800, 4000, 4000, 4500))

 @Test fun gapWordsGoIntoTheCueInTimeOrder() {
  val gap = Gap(2000, 3300, listOf("que", "no", "podía", "venir"), listOf(2000, 2200, 2200, 2500, 2500, 3000, 3000, 3300), listOf(90, 90, 30, 90))
  val s = Gaps.suggestions(listOf(mixedCue), listOf(gap), 42, 2).single()
  assertEquals("I told her because of work.", s.before)
  assertEquals("I told her que no podía venir because of work.", s.after)
  assertEquals(listOf(mixedCue), Refine.inside(listOf(mixedCue), s.start, s.end)) // exactly what accepting replaces
  assertTrue(s.cues.all { Srt.validate(it) && it.timed() })
  assertEquals(1000L, s.cues.first().startMs); assertEquals(6000L, s.cues.last().endMs)
  assertEquals(listOf("podía"), s.cues.flatMap { c -> c.doubt.map { c.wordList()[it] } }) // its low-confidence word stays marked
 }

 @Test fun gapBetweenCuesBecomesItsOwnCue() {
  val cues = listOf(Cue(startMs = 0, endMs = 2000, text = "Hello there"), Cue(startMs = 6000, endMs = 8000, text = "See you"))
  val s = Gaps.suggestions(cues, listOf(Gap(3000, 3500, listOf("hola", "amigo"), listOf(3000, 3200, 3200, 3500))), 42, 2).single()
  assertEquals("", s.before); assertEquals("hola amigo", s.after)
  assertTrue(Refine.inside(cues, s.start, s.end).isEmpty())
  val c = s.cues.single()
  assertEquals(3000L, c.startMs); assertEquals(3900L, c.endMs) // readable, and before the next cue
 }

 @Test fun gapWordsAlreadyWrittenAreNotAddedAgain() {
  val same = Gap(1200, 1900, listOf("told", "her"), listOf(1200, 1500, 1500, 1800))
  assertTrue(Gaps.suggestions(listOf(mixedCue), listOf(same), 42, 2).isEmpty())
  assertTrue(Gaps.suggestions(listOf(mixedCue), listOf(Gap(2000, 2400, emptyList())), 42, 2).isEmpty())
 }

 @Test fun gapsTouchingTheSameCueMakeOneSuggestion() {
  val a = Gap(2000, 2400, listOf("que", "no"), listOf(2000, 2200, 2200, 2400))
  val b = Gap(2600, 3000, listOf("podía"), listOf(2600, 3000))
  val s = Gaps.suggestions(listOf(mixedCue), listOf(b, a), 42, 2).single()
  assertEquals("I told her que no podía because of work.", s.after)
  // A long result is laid out like any cue: at most two lines of 42.
  val long = Gap(2000, 4300, "y compramos muchas frutas frescas en el mercado del pueblo con mi primo".split(" "))
  val laid = Gaps.suggestions(listOf(mixedCue), listOf(long), 42, 2).single().cues
  assertTrue(laid.all { c -> c.text.lines().size <= 2 && c.text.lines().all { it.length <= 42 } })
  assertTrue(laid.zipWithNext().all { (x, y) -> x.endMs <= y.startMs })
 }

 @Test fun fillerRemovalKeepsTheOtherWordsTiming() {
  val o = Options(fillers = true)
  assertEquals(listOf(1, 2, 4), Cleanup.wordMap("Um, so I uh think", "so I think", o))
  assertEquals(listOf(0, 1), Cleanup.wordMap("so so", "so so", o))
  assertNull(Cleanup.wordMap("New York city", "NYC city", o.copy(rules = listOf("New York" to "NYC"))))
  val cue = Cue(startMs = 0, endMs = 3000, text = "um so I\nuh think", doubt = listOf(3, 4), words = listOf(0, 200, 300, 500, 600, 700, 800, 1000, 1100, 1500))
  val clean = Cleanup.apply(cue, o)
  assertEquals("so I\nthink", clean.text)
  assertEquals(listOf(300, 500, 600, 700, 1100, 1500), clean.words)
  assertEquals(listOf(2), clean.doubt) // "think" stays marked, "uh" went with its mark
  assertTrue(clean.timed())
 }

 @Test fun smartStretchesJoinWhenCloseOrOverlapping() {
  assertEquals(listOf(1000L to 5000L, 9000L to 9500L), Refine.join(listOf(4000L to 5000L, 1000L to 3500L, 9000L to 9500L, 3000L to 3200L)))
  assertEquals(listOf(0L to 3000L), Refine.join(listOf(0L to 1000L, 1800L to 3000L)))
  assertTrue(Refine.join(listOf(500L to 500L)).isEmpty())
 }

 @Test fun smartMissingStretchKeepsOnlyNewSureWords() {
  // Written: "hello there" at 1.0–1.8 s; the hole is 2.0–3.0 s.
  val cues = listOf(Cue(startMs = 1000, endMs = 1800, text = "hello there", words = listOf(0, 300, 400, 800)))
  // The other model read 0.8–3.4 s for context: a written word again, two new ones (one
  // unsure), and one after the hole.
  val heard = listOf(Gap(800, 3400, listOf("hello", "quiet", "words", "later"),
   listOf(1000L, 1300L, 2100L, 2400L, 2500L, 2900L, 3100L, 3400L), listOf(90, 85, 40, 95)))
  val found = Gaps.newWords(listOf(2000L to 3000L), heard, cues, 70)
  assertEquals(1, found.size)
  assertEquals(listOf("quiet"), found[0].words)
  assertEquals(listOf(2100L, 2400L), found[0].times)
  assertEquals(listOf("quiet", "words"), Gaps.newWords(listOf(2000L to 3000L), heard, cues, 40)[0].words)
  assertTrue(Gaps.newWords(listOf(2000L to 3000L), heard, cues, 99).isEmpty())
  // As a suggestion: a cue of its own after the written one, which stays untouched.
  val s = Gaps.suggestions(cues, found, 42, 2, 40, "تفريغ ذكي · Turbo")
  assertEquals(1, s.size)
  assertEquals("", s[0].before)
  assertEquals("quiet", s[0].after)
  assertTrue(s[0].start >= 1800)
  assertEquals("تفريغ ذكي · Turbo", s[0].model)
 }

 @Test fun diagnosisReadsTheNumbers() {
  val stats = floatArrayOf(0.1f, 0.6f, 0.7f, 0.9f, -38f, -46f, 0.8f)
  val labels = listOf("Ultra", "Ultra + تقوية الهمس", "Turbo + تقوية الهمس")
  // Ultra hears it alone, the run wrote nothing, Silero did not call it speech.
  val silero = Diagnosis.report(60_000, 66_000, stats, 0, labels, listOf(9, 10, 11), listOf(80, 85, -1))
  assertTrue(silero.startsWith("تشخيص 00:01:00,000"))
  assertTrue(silero.contains("Silero ما اعتبره كلام"))
  assertTrue(silero.contains("الفرق 8 dB"))
  // Written already; only the boost hears clearly more.
  assertTrue(Diagnosis.report(0, 5000, stats, 9, labels, listOf(4, 9, 9), listOf(50, 80, 80)).contains("«تقوية الهمس»"))
  // Only the other model hears it.
  assertTrue(Diagnosis.report(0, 5000, stats, 2, labels, listOf(2, 2, 7), listOf(50, 50, 70)).contains("Turbo يسمع هنا أكثر"))
  assertTrue(Diagnosis.report(0, 5000, null, 0, labels, listOf(0, 0, 0), listOf(-1, -1, -1)).contains("ولا نموذج سمع"))
 }

 @Test fun refineDropsRepeatedSentences() {
  val twice = listOf(Cue(startMs = 0, endMs = 3000, text = "we need two chairs we need two chairs"), Cue(startMs = 3000, endMs = 4000, text = "we need two chairs"))
  assertEquals(listOf("we need two chairs"), Refine.clean(twice).map { it.text })
 }
}
