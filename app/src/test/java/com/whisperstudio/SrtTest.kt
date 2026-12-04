package com.whisperstudio
import org.junit.Assert.*
import org.junit.Test
class SrtTest {
 @Test fun hourLongTimelineIsNotCompressed() {
  val cues=listOf(Cue(startMs=0,endMs=1200,text="Opening"),Cue(startMs=3600123,endMs=3602123,text="After a long silence"))
  val srt=Srt.render(cues)
  assertTrue(srt.contains("01:00:00,123 --> 01:00:02,123"))
  assertTrue(srt.startsWith("1\n00:00:00,000"))
 }
 @Test fun parserRejectsInvalidTimes() {
  assertNull(Srt.parse("00:60:00,000")); assertNull(Srt.parse("-1")); assertNull(Srt.parse("00:00:60,000"))
  assertEquals(3723123L,Srt.parse("01:02:03,123"))
 }
 @Test fun editsAreExportedInChronologicalOrder() {
  val s=Srt.render(listOf(Cue(startMs=2200,endMs=3000,text="معدل"),Cue(startMs=100,endMs=1100,text="First")))
  assertTrue(s.indexOf("First")<s.indexOf("معدل"));assertTrue(s.contains("2\n00:00:02,200"))
 }
 @Test fun zeroAndNegativeDurationAreInvalid() {
  assertFalse(Srt.validate(Cue(startMs=100,endMs=100,text="x")))
  assertFalse(Srt.validate(Cue(startMs=-1,endMs=100,text="x")))
  assertTrue(Srt.validate(Cue(startMs=100,endMs=200,text="x")))
 }
 @Test fun mergePreservesGapOnSourceTimeline() {
  val a=Cue(startMs=1000,endMs=2000,text="One"); val b=Cue(startMs=5000,endMs=7000,text="Two")
  Sessions.update { StudioState(cues=listOf(a,b)) }; Sessions.merge(a.id)
  val merged=Sessions.state.value.cues.single()
  assertEquals(1000L,merged.startMs); assertEquals(7000L,merged.endMs);assertEquals("One Two",merged.text)
  Sessions.delete(a.id);assertTrue(Sessions.state.value.cues.isEmpty())
 }
 @Test fun timestampRoundTrip() { listOf(0L,99L,100L,3599999L,3600000L,3600123L,86400000L).forEach { assertEquals(it,Srt.parse(Srt.time(it))) } }
 @org.junit.Test fun longArabicCueIsSplitIntoBalancedTimedLines() {
  val text="السلام عليكم ورحمة الله، اليوم نتكلم عن تاريخ ألعاب الفيديو وكيف بدأت أول لعبة في العالم قبل أكثر من خمسين سنة."
  val parts=Srt.split(Cue(startMs=10_000,endMs=20_500,text=text),42)
  org.junit.Assert.assertTrue(parts.size>=3)
  org.junit.Assert.assertEquals(text,parts.joinToString(" ") { it.text })
  org.junit.Assert.assertEquals(10_000L,parts.first().startMs); org.junit.Assert.assertEquals(20_500L,parts.last().endMs)
  parts.forEach { org.junit.Assert.assertTrue(it.text.codePointCount(0,it.text.length)<=42) }
  parts.zipWithNext { a,b -> org.junit.Assert.assertEquals(a.endMs,b.startMs); org.junit.Assert.assertTrue(b.startMs>a.startMs) }
  org.junit.Assert.assertTrue(parts.none { !it.text.contains(' ') })
 }
 @org.junit.Test fun shortCueIsKept() {
  val c=Cue(startMs=0,endMs=900,text="مرحبا بكم")
  org.junit.Assert.assertEquals(listOf(c),Srt.split(c,42))
 }
 @org.junit.Test fun twoLineLayoutKeepsSentenceTogether() {
  val text="No, I'm not okay, honestly. It's a long story, but basically I lost my job and my car broke down on the same day."
  val parts=Srt.split(Cue(startMs=0,endMs=12_000,text=text),42,2)
  parts.forEach { c ->
   val lines=c.text.lines()
   org.junit.Assert.assertTrue(lines.size<=2)
   lines.forEach { org.junit.Assert.assertTrue(it.length<=42) }
  }
  org.junit.Assert.assertEquals(text,parts.joinToString(" ") { it.text.replace('\n',' ') })
  org.junit.Assert.assertTrue(parts.size<=3)
 }
 @org.junit.Test fun textExportFlattensLines() {
  val t=Srt.renderText(listOf(Cue(startMs=0,endMs=1000,text="a b\nc d")))
  org.junit.Assert.assertEquals("a b c d\n",t)
 }
 @org.junit.Test fun importsSrtAndVtt() {
  val srt="1\r\n00:00:01,500 --> 00:00:03,000\r\n<i>مرحبا</i>\r\nبكم\r\n\r\n2\r\n00:01:00,000 --> 00:01:02,250\r\n{\\an8}Hello\r\n"
  val a=Srt.parseFile(srt)
  org.junit.Assert.assertEquals(2,a.size)
  org.junit.Assert.assertEquals(1500L,a[0].startMs); org.junit.Assert.assertEquals("مرحبا\nبكم",a[0].text)
  org.junit.Assert.assertEquals("Hello",a[1].text); org.junit.Assert.assertEquals(62250L,a[1].endMs)
  val vtt="WEBVTT\n\nintro\n00:05.000 --> 00:06.500 align:center\nHi there\n"
  val b=Srt.parseFile(vtt)
  org.junit.Assert.assertEquals(1,b.size); org.junit.Assert.assertEquals(5000L,b[0].startMs); org.junit.Assert.assertEquals(6500L,b[0].endMs)
 }
 @org.junit.Test fun decodesWindows1256() {
  val bytes="مرحبا".toByteArray(charset("windows-1256"))
  org.junit.Assert.assertEquals("مرحبا",Srt.decode(bytes))
  org.junit.Assert.assertEquals("مرحبا",Srt.decode("مرحبا".toByteArray()))
 }
}
