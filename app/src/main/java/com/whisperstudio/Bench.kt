package com.whisperstudio

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One model on the same clip: time to get ready (speech map + loading) and to transcribe. */
data class BenchResult(val model: String, val loadMs: Long, val runMs: Long, val audioMs: Long, val text: String, val error: String = "",val details: String = "") {
 /** Seconds of audio per second of work (×1 = real time). */
 val speed get() = if (runMs > 0) audioMs.toDouble() / runMs else 0.0
 /** Expected time for [minutes] of audio full of speech (pauses are skipped, so usually less). */
 fun estimateSeconds(minutes: Int) = if (speed > 0) ((loadMs + minutes * 60_000 / speed) / 1000).toLong() else -1L
}

/** Speed test of the installed models on 30 s of the open file, kept between launches. */
object Bench {
 const val CLIP_MS = 30_000L
 private val mutable = MutableStateFlow<List<BenchResult>>(emptyList())
 val results = mutable.asStateFlow()
 /** File the last test ran on. */
 var source = ""; private set
 private var loaded = false

 private fun file(context: Context) = File(context.filesDir, "bench.json")

 fun load(context: Context) {
  if (loaded) return
  loaded = true
  runCatching {
   val j = JSONObject(file(context).readText())
   source = j.optString("source")
   val a = j.getJSONArray("results")
   mutable.value = (0 until a.length()).map { i -> a.getJSONObject(i).let { r ->
    BenchResult(r.getString("model"), r.getLong("load"), r.getLong("run"), r.getLong("audio"), r.optString("text"), r.optString("error"),r.optString("details")) } }
  }
 }

 fun start(context: Context, name: String) { loaded = true; source = name; mutable.value = emptyList(); save(context) }

 /** Forgets the last test: its results, the name of its file and what was heard in it. */
 fun clear(context: Context) { loaded = true; source = ""; mutable.value = emptyList(); file(context).delete() }

 fun add(context: Context, r: BenchResult) { mutable.value = mutable.value.filterNot { it.model == r.model } + r; save(context) }

 private fun save(context: Context) = runCatching {
  file(context).writeText(JSONObject().put("source", source).put("results", JSONArray().apply {
   mutable.value.forEach { put(JSONObject().put("model", it.model).put("load", it.loadMs).put("run", it.runMs).put("audio", it.audioMs).put("text", it.text).put("error",it.error).put("details",it.details)) }
  }).toString())
 }

 /** Start of the 30 s with the most transcribed speech (or a tenth into the file). */
 fun clipStart(cues: List<Cue>, totalMs: Long): Long {
  if (totalMs <= CLIP_MS) return 0L
  val last = totalMs - CLIP_MS
  if (cues.isEmpty()) return (totalMs / 10).coerceAtMost(last)
  var best = 0L; var bestCovered = -1L
  val ordered=cues.sortedBy { it.startMs }
  // Two moving boundaries across non-overlapping cues, so a feature film does not
  // rescan its entire transcript for every possible 30-second start.
  var j=0; var sum=0L
  for ((i,c) in ordered.withIndex()) {
   val s=c.startMs.coerceIn(0L,last); val e=s+CLIP_MS
   while(j<ordered.size && ordered[j].startMs<e) { sum+=(ordered[j].endMs-ordered[j].startMs).coerceAtLeast(0); j++ }
   val covered=sum-(ordered.getOrNull(j-1)?.endMs?.minus(e) ?: 0L).coerceAtLeast(0)
   sum-=(c.endMs-c.startMs).coerceAtLeast(0)
   if (covered > bestCovered) { bestCovered = covered; best = s }
  }
  return best
 }
}
