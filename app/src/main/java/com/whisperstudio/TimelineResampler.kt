package com.whisperstudio

import kotlin.math.*

/** Bounded-memory, centered polyphase FIR resampler on an absolute sample clock.
 * Filter look-ahead is not added to output timestamps. Gaps remain gaps.
 * 16 kHz input is passed through unchanged. Output is emitted in blocks. */
internal class TimelineResampler(private val rate: Int, private val sink: Sink) {
 /** Receives [count] consecutive 16 kHz samples starting at absolute index [start]. */
 fun interface Sink { fun write(start: Long, samples: FloatArray, count: Int) }

 /** Per-sample adapter kept for tests and simple callers. */
 constructor(rate: Int, emit: (Long, Float) -> Unit) : this(rate, Sink { start, samples, count ->
  for (i in 0 until count) emit(start + i, samples[i])
 })

 private val radius=16
 private val taps=radius*2
 private val phases=1024
 private val mask=255L
 private val history=FloatArray(256)
 private val passthrough = rate == 16000
 private val step = rate / 16000.0
 private val cutoff=min(1.0,16000.0/rate)*0.94
 // Flat table: phase * taps + tap. Integer ratios (48k, 32k) only ever use phase 0.
 private val weights = FloatArray(phases * taps).also { table ->
  for (phase in 0 until phases) {
   val fraction=phase.toDouble()/phases
   val values=DoubleArray(taps) { tap ->
    val distance=(tap-radius+1)-fraction
    val sinc=if(abs(distance)<1e-10) cutoff else sin(PI*cutoff*distance)/(PI*distance)
    val window=0.5+0.5*cos(PI*distance/radius)
    if(abs(distance)>=radius) 0.0 else sinc*window
   }
   val sum=values.sum()
   for (tap in 0 until taps) table[phase * taps + tap] = (values[tap] / sum).toFloat()
  }
 }
 private var first=0L
 private var last=Long.MIN_VALUE
 private var next=0L
 private val out = FloatArray(8192)
 private var outCount = 0
 private var outStart = 0L
 init { require(rate in 8000..384000) }

 fun push(index: Long, sample: Float) {
  single[0] = sample
  push(index, single, 0, 1)
 }
 private val single = FloatArray(1)

 /** Pushes [count] consecutive input samples, the first at absolute input index [index]. */
 fun push(index: Long, samples: FloatArray, offset: Int, count: Int) {
  if (count <= 0) return
  if (last != Long.MIN_VALUE && index != last + 1) finish()
  if (passthrough) {
   if (last == Long.MIN_VALUE) { first = index; next = index }
   for (i in 0 until count) emit(index + i, samples[offset + i])
   last = index + count - 1
   next = last + 1
   return
  }
  if (last == Long.MIN_VALUE) { first = index; next = ceil(index * 16000.0 / rate).toLong().coerceAtLeast(0) }
  var i = 0
  while (i < count) {
   // Fill history up to a safe look-ahead, then drain what is computable.
   val chunk = min(count - i, 96)
   for (k in 0 until chunk) {
    val at = index + i + k
    history[(at and mask).toInt()] = samples[offset + i + k]
   }
   last = index + i + chunk - 1
   i += chunk
   drain(false)
  }
 }

 private fun drain(final: Boolean) {
  if (last == Long.MIN_VALUE) return
  while (true) {
   // Multiplication starts in double, avoiding integer overflow on long media.
   val position = next * step
   if (position > last || (!final && position + radius > last)) break
   val center = floor(position).toLong()
   val phase = ((position - center) * phases).toInt().coerceIn(0, phases - 1)
   val base = phase * taps
   var value = 0f
   val lo = center - radius + 1
   if (lo >= first && center + radius <= last) {
    for (tap in 0 until taps) value += history[((lo + tap) and mask).toInt()] * weights[base + tap]
   } else {
    for (tap in 0 until taps) {
     val index = lo + tap
     if (index in first..last) value += history[(index and mask).toInt()] * weights[base + tap]
    }
   }
   emit(next, value)
   next++
  }
 }

 private fun emit(index: Long, value: Float) {
  if (outCount > 0 && (outStart + outCount != index || outCount == out.size)) flushOut()
  if (outCount == 0) outStart = index
  out[outCount++] = value
 }
 private fun flushOut() { if (outCount > 0) { sink.write(outStart, out, outCount); outCount = 0 } }

 fun finish() {
  if (!passthrough) drain(true)
  last = Long.MIN_VALUE
  flushOut()
 }
}
