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
 @Test fun quickReviewTakesOnlyTheWordsOfTheLine() {
  // Read 0-5 s for context; the line (or the stretch the user widened it to) is 1-4 s.
  val fresh = listOf(Cue(startMs = 0, endMs = 5000, text = "so we went home early today", words = listOf(0, 400, 600, 900, 1100, 1500, 1600, 2000, 2100, 3800, 4200, 4900)))
  val heard = Refine.focus(fresh, 1000, 4000)!!
  assertEquals("went home early", heard.text)
  assertEquals(listOf(1100L, 1500L, 1600L, 2000L, 2100L, 3800L), heard.times)
  assertEquals("so we went home early", Refine.focus(fresh, 0, 4000)!!.text)
  assertNull(Refine.focus(fresh, 10_000, 12_000))
 }
 @Test fun quickReviewFindsTheLineByWordsAndTime() {
  // so(0-400) we(600-900) went(1100-1500) home(1600-2000) early(2100-3800) today(4200-4900)
  val fresh = listOf(Cue(startMs = 0, endMs = 5000, text = "so we went home early today", words = listOf(0, 400, 600, 900, 1100, 1500, 1600, 2000, 2100, 3800, 4200, 4900)))
  fun line(text: String) = Cue(startMs = 1000, endMs = 4000, text = text)
  // The line's words, neither the context before nor the next line's word after.
  assertEquals("went home early", Refine.match(line("went home early"), fresh, 1000, 4000)!!.text)
  // A word of the line the new reading timed just outside it is not lost…
  assertEquals("we went home early", Refine.match(line("we went home early"), fresh, 1000, 4000)!!.text)
  assertEquals("went home early", Refine.focus(fresh, 1000, 4000)!!.text)
  // …a wrong word is corrected, and seconds the user added are taken in.
  assertEquals("went home early", Refine.match(line("went hope early"), fresh, 1000, 4000)!!.text)
  assertEquals("so we went home early", Refine.match(line("went home early"), fresh, 0, 4000)!!.text)
  assertEquals(listOf(1100L, 1500L, 1600L, 2000L, 2100L, 3800L), Refine.match(line("went home early"), fresh, 1000, 4000)!!.times)
  assertNull(Refine.match(line("went home early"), fresh, 10_000, 12_000))
  // The neighbouring lines' edge words, timed into this line by the new reading, go back to them…
  val wide = Refine.match(line("went home early"), fresh, 0, 5000, previous = listOf("and", "so"), next = listOf("today", "we", "left"))!!
  assertEquals("we went home early", wide.text)
  // …unless this line itself has them.
  assertEquals("so we went home early today", Refine.match(line("so we went home early today"), fresh, 0, 5000, listOf("so"), listOf("today"))!!.text)
 }

 @Test fun answerWordByWord() {
  val old = listOf("I", "went", "hope,", "early")
  val new = listOf("I", "went", "home", "really", "early.")
  val segs = Refine.segments(old, new)
  // "early" vs "early." differ only in punctuation: unchanged, the line's own kept.
  assertEquals(listOf(Refine.Segment(listOf("I"), listOf("I")), Refine.Segment(listOf("went"), listOf("went")),
   Refine.Segment(listOf("hope,"), listOf("home", "really")), Refine.Segment(listOf("early"), listOf("early"))), segs)
  assertEquals(listOf("I", "went", "home", "really", "early"), Refine.choose(segs, segs.map { true }))
  assertEquals(old.map { it.trimEnd(',') }.let { listOf("I", "went", "hope,", "early") }, Refine.choose(segs, segs.map { false }))
  assertTrue(Refine.segments(listOf("Yes."), listOf("yes")).all { it.same })
  assertTrue(Refine.near("color", "colour")); assertFalse(Refine.near("cat", "car")); assertFalse(Refine.near("home", "hold"))
 }

 @Test fun refineStretchesJoinOnlyCloseCues() {
  val cues = listOf(Cue(startMs = 1000, endMs = 3000, text = "a"), Cue(startMs = 4000, endMs = 6000, text = "b"), Cue(startMs = 30000, endMs = 32000, text = "c"))
  assertArrayEquals(longArrayOf(600, 6400, 29600, 32400), Refine.ranges(cues))
  val worst = Refine.worstFirst(listOf(Cue(startMs = 0, endMs = 1, text = "x y z w", doubt = listOf(0)), Cue(startMs = 0, endMs = 1, text = "x y", doubt = listOf(0, 1))))
  assertEquals("x y", worst.first().text)
 }

 @Test fun missedBatchKeepsDistantGapsSeparateAndReadsTouchedCuesWhole() {
  val holes = listOf(Missed(12_000, 12_500, 0), Missed(4_900, 5_000, 0),
   Missed(3_100, 3_500, 0), Missed(200, 700, 0))
  val cues = listOf(Cue(startMs = 2_400, endMs = 2_750, text = "before"),
   Cue(startMs = 5_200, endMs = 5_900, text = "after"))
  assertArrayEquals(longArrayOf(0, 1_200, 2_400, 5_900, 11_500, 13_000), Refine.missedRanges(holes, cues, 500))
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
  // ...but not when it is unsure of what it heard (music, noise).
  assertTrue(Diagnosis.report(0, 5000, stats, 2, labels, listOf(2, 2, 7), listOf(50, 50, 30)).contains("غير مؤكد"))
  assertTrue(Diagnosis.report(0, 5000, null, 0, labels, listOf(0, 0, 0), listOf(-1, -1, -1)).contains("ولا نموذج سمع"))
 }

 @Test fun refineDropsRepeatedSentences() {
  val twice = listOf(Cue(startMs = 0, endMs = 3000, text = "we need two chairs we need two chairs"), Cue(startMs = 3000, endMs = 4000, text = "we need two chairs"))
  assertEquals(listOf("we need two chairs"), Refine.clean(twice).map { it.text })
 }
}
