package com.whisperstudio

import kotlin.math.*

/** Bounded-memory, centered polyphase FIR resampler on an absolute sample clock.
 * Filter look-ahead is not added to output timestamps. Gaps remain gaps. */
internal class TimelineResampler(private val rate: Int, private val emit: (Long,Float)->Unit) {
 private val radius=16
 private val phases=1024
 private val history=FloatArray(128)
 private val cutoff=min(1.0,16000.0/rate)*0.94
 private val weights=Array(phases) { phase ->
  val fraction=phase.toDouble()/phases
  val values=DoubleArray(radius*2) { tap ->
   val distance=(tap-radius+1)-fraction
   val sinc=if(abs(distance)<1e-10) cutoff else sin(PI*cutoff*distance)/(PI*distance)
   val window=0.5+0.5*cos(PI*distance/radius)
   if(abs(distance)>=radius) 0.0 else sinc*window
  }
  val sum=values.sum(); FloatArray(values.size) { (values[it]/sum).toFloat() }
 }
 private var first=0L
 private var last=Long.MIN_VALUE
 private var next=0L
 init { require(rate in 8000..384000) }
 fun push(index: Long,sample: Float) {
  if(last!=Long.MIN_VALUE && index!=last+1) finish()
  if(last==Long.MIN_VALUE) { first=index; next=ceil(index*16000.0/rate).toLong().coerceAtLeast(0) }
  history[(index and 127).toInt()]=sample
  last=index
  drain(false)
 }
 private fun drain(final: Boolean) {
  while(last!=Long.MIN_VALUE) {
   // Multiplication starts in double, avoiding integer overflow on long media.
   val position=next*(rate/16000.0)
   if(position > last || (!final && position+radius>last)) break
   val center=floor(position).toLong()
   val phase=((position-center)*phases).toInt().coerceIn(0,phases-1)
   var value=0f
   for(tap in 0 until radius*2) {
    val index=center+tap-radius+1
    if(index in first..last) value+=history[(index and 127).toInt()]*weights[phase][tap]
   }
   emit(next,value);next++
  }
 }
 fun finish() { drain(true);last=Long.MIN_VALUE }
}
