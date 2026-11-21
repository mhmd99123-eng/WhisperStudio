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
 @Test fun refineDropsRepeatedSentences() {
  val twice = listOf(Cue(startMs = 0, endMs = 3000, text = "we need two chairs we need two chairs"), Cue(startMs = 3000, endMs = 4000, text = "we need two chairs"))
  assertEquals(listOf("we need two chairs"), Refine.clean(twice).map { it.text })
 }
}
