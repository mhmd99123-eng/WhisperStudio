package com.whisperstudio
import org.junit.Assert.*
import org.junit.Test

class LineBreaksTest {
 private fun lay(t: String, lang: String = "en") = Srt.twoLines(Speakers.words(t), 42, rules = true, lang = lang)

 @Test fun auxiliaryStaysWithItsVerbAndTheLongerLineGoesDown() {
  assertEquals("You know I don't think\nwe should be doing this right now, okay", lay("You know I don't think we should be doing this right now, okay"))
  assertEquals("The man who sold the world\nwas standing in the rain outside", lay("The man who sold the world was standing in the rain outside"))
  // Without the rules the old balanced break stays.
  assertEquals("You know I don't think we should\nbe doing this right now, okay", Srt.twoLines(Speakers.words("You know I don't think we should be doing this right now, okay"), 42))
 }

 @Test fun neverAfterAnArticleNorInsideAName() {
  for (t in listOf("She said that Mary Jane Watson was coming to the big party tonight", "They finally opened the door of the old house on the hill")) {
   val laid = lay(t)
   val top = laid.substringBefore('\n')
   assertFalse(laid, top.endsWith(" the") || top.endsWith(" a"))
   assertFalse(laid, laid.contains("Mary\nJane") || laid.contains("Jane\nWatson"))
   assertTrue(laid, laid.split('\n').all { it.length <= 42 })
   assertEquals(Speakers.words(t), Speakers.words(laid))
  }
 }

 @Test fun otherLanguagesGetOnlyTheShape() {
  // Equal halves either way: the longer line goes to the bottom.
  val laid = lay("один два три четыре пять шесть семь восемь девять десять", "ru")
  val (top, bottom) = laid.split('\n')
  assertTrue(laid, bottom.length >= top.length)
 }

 @Test fun rebreakKeepsOneLineAndDeliberateBreaks() {
  assertEquals("Short line", LineBreaks.rebreak("Short line", 42, "en"))
  assertEquals("Hi there\nfriend", LineBreaks.rebreak("Hi there\nfriend", 42, "en"))
  assertEquals("You know I don't think\nwe should be doing this right now, okay", LineBreaks.rebreak("You know I don't think we should\nbe doing this right now, okay", 42, "en"))
 }
}
