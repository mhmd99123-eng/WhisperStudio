package com.whisperstudio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SuggestionKindTest {
 @Test fun replacedWordIsACorrection() {
  val k = SuggestionKind.of("I told you not to come bag here", "I told you not to come back here")
  assertFalse(k.newSpeech); assertTrue(k.corrects)
 }
 @Test fun removedWordIsACorrection() {
  val k = SuggestionKind.of("Where were were you", "Where were you")
  assertFalse(k.newSpeech); assertTrue(k.corrects)
 }
 @Test fun punctuationOnlyIsNeither() {
  val k = SuggestionKind.of("okay, fine", "Okay fine.")
  assertFalse(k.newSpeech); assertFalse(k.corrects)
 }
 @Test fun insertedWordsAreNewSpeech() {
  val k = SuggestionKind.of("stay with me", "just stay here with me")
  assertTrue(k.newSpeech); assertEquals(2, k.added); assertFalse(k.corrects)
 }
 @Test fun emptyLineIsNewSpeech() {
  val k = SuggestionKind.of("", "where are you going")
  assertTrue(k.newSpeech); assertEquals(4, k.added)
 }
 @Test fun longerReplacementIsNewSpeechThatAlsoCorrects() {
  val k = SuggestionKind.of("I gonna go", "I am going to go")
  assertTrue(k.newSpeech); assertTrue(k.corrects)
 }
}
