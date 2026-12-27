package com.whisperstudio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FullTrackTest {
 private fun cue(start: Long, end: Long, text: String) = Cue(startMs = start, endMs = end, text = text)
 private val old = listOf(cue(0, 1000, "one two"), cue(2000, 3000, "three for"), cue(4000, 5000, "five six"))

 @Test fun comparedReadingsReplaceTheFirst() {
  val fresh = listOf(cue(0, 1000, "one two"), cue(2000, 3000, "three four"), cue(3200, 3800, "found"), cue(4000, 5000, "five six"))
  assertEquals(fresh.map { it.text }, FullTrack.replace(old, 0, fresh)!!.map { it.text })
 }
 @Test fun resumedRunKeepsWhatWasBefore() {
  val fresh = listOf(cue(2000, 3000, "three four"), cue(4000, 5000, "five six"))
  assertEquals(listOf("one two", "three four", "five six"), FullTrack.replace(old, 1000, fresh)!!.map { it.text })
 }
 @Test fun anIncompleteReadingNeverReplacesAGoodOne() {
  assertNull(FullTrack.replace(old, 0, emptyList()))
  assertNull(FullTrack.replace(old, 0, listOf(cue(0, 1000, "one two"))))
 }
}
