package com.whisperstudio
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*
class TimelineResamplerTest {
 @Test fun absolutePtsAndGapArePreserved() {
  val indexes=mutableListOf<Long>()
  val r=TimelineResampler(48000) {i,_->indexes.add(i)}
  for(i in 48000L until 96000) r.push(i,.1f)
  for(i in 480000L until 528000) r.push(i,.1f)
  r.finish()
  assertEquals(16000L,indexes.first());assertTrue(160000L in indexes)
  assertFalse(indexes.any {it in 32000L until 160000L})
  assertEquals(32000,indexes.size)
 }
 @Test fun filterHasNoTimestampDelay() {
  var peak=0f;var peakIndex=0L
  val r=TimelineResampler(48000) {i,v->if(abs(v)>peak){peak=abs(v);peakIndex=i}}
  for(i in 0L until 4800)r.push(i,if(i==2400L)1f else 0f)
  r.finish();assertEquals(800L,peakIndex)
 }
 @Test fun downsamplingRejectsUltrasonicAliasing() {
  fun rms(hz: Double): Double {
   var sum=0.0;var n=0
   val r=TimelineResampler(48000) {i,v->if(i in 100..15000){sum+=v*v;n++}}
   for(i in 0L until 48000)r.push(i,sin(2*PI*hz*i/48000).toFloat())
   r.finish();return sqrt(sum/n)
  }
  assertTrue(rms(440.0)>.65);assertTrue(rms(12000.0)<.025)
 }
 @Test fun nonIntegerConversionDoesNotAccumulateDrift() {
  var last=-1L;var count=0
  val r=TimelineResampler(44100) {i,_->last=i;count++}
  val origin=44100L*3600
  for(i in origin until origin+44100)r.push(i,.1f)
  r.finish();assertEquals(16000,count);assertEquals(57615999L,last)
 }
}
