package com.whisperstudio

import org.junit.Assert.*
import org.junit.Test

class AdaptiveEngineTest {
 @Test fun ambiguousLanguageStaysUnknown() {
  assertEquals("",AdaptiveLanguage.detect("Mark"))
  assertEquals("",AdaptiveLanguage.detect("New York City"))
  assertEquals("en",AdaptiveLanguage.detect("the train is there"))
  assertEquals("mul",AdaptiveLanguage.detect("the train is there mais vous arrivez"))
 }
 @Test fun scoresInsertionsDeletionsAndSilence() {
  assertEquals(RecognitionScore.Edits(missing=1),RecognitionScore.edits(listOf("a","b"),listOf("b")))
  assertEquals(RecognitionScore.Edits(added=1),RecognitionScore.edits(emptyList(),listOf("a")))
  assertEquals(RecognitionScore.Edits(changed=1),RecognitionScore.edits(listOf("a"),listOf("b")))
  assertTrue(RecognitionScore.report("أينَ القطار؟","أينَ القطار").contains("WER 0.0%"))
 }
 @Test fun selectiveModesAndBudget() {
  val o=Options()
  assertEquals("multi",o.language)
  assertTrue(o.engineFlags(gaps=true) and 32 != 0)
  assertEquals(0,o.copy(recoverySeconds=0).engineFlags(gaps=true) and 32)
  assertEquals(0,o.copy(quality=0).engineFlags(gaps=true) and 32)
 }
}
