package com.whisperstudio

import org.junit.Assert.*
import org.junit.Test

class SecondReaderTest {
 private val ultra = "ggml-parakeet-ultra-q8_0.bin"
 private val turbo = "ggml-large-v3-turbo-q8_0.bin"
 private val small = "ggml-small-q8_0.bin"
 private val o = Options()

 @Test fun turboComesBeforeSmall() = assertEquals(turbo, SecondReader.pick(listOf(small, ultra, turbo), o, ultra))
 @Test fun cohereComesFirstWhenItReadsTheLanguage() {
  val files = listOf(small, turbo, ultra, ModernCatalog.COHERE)
  assertEquals(ModernCatalog.COHERE, SecondReader.pick(files, o, ultra))
  assertEquals(ModernCatalog.COHERE, SecondReader.pick(files, o.copy(language = "ar"), ultra))
  assertEquals(turbo, SecondReader.pick(files, o.copy(language = "ru"), ultra))
  assertEquals(turbo, SecondReader.pick(files, o.copy(languages = listOf("en", "ru")), ultra))
 }
 @Test fun theChosenModelWinsAndTheMainOneIsNeverItsOwnSecond() {
  assertEquals(small, SecondReader.pick(listOf(small, turbo, ultra), o.copy(smartModel = small), ultra))
  assertEquals(turbo, SecondReader.pick(listOf(turbo, ultra), o.copy(smartModel = ultra), ultra))
  assertNull(SecondReader.pick(listOf(ultra), o, ultra))
 }
 @Test fun onlySilentReadersGetEmptyStretches() {
  assertTrue(SecondReader.readsSilence(ModernCatalog.COHERE))
  assertFalse(SecondReader.readsSilence(turbo))
 }
 private fun verdict(gap: String, heard: String) = Agreement.of(gap.split(' '), heard.split(' ').filter { it.isNotEmpty() })
 @Test fun wordsBothModelsHeardAreConfirmed() {
  assertEquals(Agreement.Verdict.Confirmed, verdict("Not what", "Ask not what you..."))
  assertEquals(Agreement.Verdict.Confirmed, verdict("over there, now!", "he is over there now"))
 }
 @Test fun silenceDropsAndDoubtStays() {
  assertEquals(Agreement.Verdict.Unheard, verdict("Thank you.", ""))
  assertEquals(Agreement.Verdict.Unheard, verdict("Thank you.", "…"))
  assertEquals(Agreement.Verdict.Unsure, verdict("number two", "My dream is to do it."))
  assertEquals(Agreement.Verdict.Unsure, verdict("got", "of God."))       // one word is never enough
  assertEquals(Agreement.Verdict.Unsure, verdict("go home", "go and then they all went back home"))
 }
}
