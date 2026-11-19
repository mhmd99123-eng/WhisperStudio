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
}
