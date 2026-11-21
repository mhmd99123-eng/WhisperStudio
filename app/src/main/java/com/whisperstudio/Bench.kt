package com.whisperstudio

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One model on the same clip: time to get ready (speech map + loading) and to transcribe. */
data class BenchResult(val model: String, val loadMs: Long, val runMs: Long, val audioMs: Long, val text: String, val error: String = "") {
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
    BenchResult(r.getString("model"), r.getLong("load"), r.getLong("run"), r.getLong("audio"), r.optString("text"), r.optString("error")) } }
  }
 }

 fun start(context: Context, name: String) { loaded = true; source = name; mutable.value = emptyList(); save(context) }

 fun add(context: Context, r: BenchResult) { mutable.value = mutable.value.filterNot { it.model == r.model } + r; save(context) }

 private fun save(context: Context) = runCatching {
  file(context).writeText(JSONObject().put("source", source).put("results", JSONArray().apply {
   mutable.value.forEach { put(JSONObject().put("model", it.model).put("load", it.loadMs).put("run", it.runMs).put("audio", it.audioMs).put("text", it.text).put("error", it.error)) }
  }).toString())
 }

 /** Start of the 30 s with the most transcribed speech (or a tenth into the file). */
 fun clipStart(cues: List<Cue>, totalMs: Long): Long {
  if (totalMs <= CLIP_MS) return 0L
  val last = totalMs - CLIP_MS
  if (cues.isEmpty()) return (totalMs / 10).coerceAtMost(last)
  var best = 0L; var bestCovered = -1L
  for (c in cues) {
   val s = c.startMs.coerceIn(0L, last); val e = s + CLIP_MS
   val covered = cues.sumOf { (minOf(it.endMs, e) - maxOf(it.startMs, s)).coerceAtLeast(0L) }
   if (covered > bestCovered) { bestCovered = covered; best = s }
  }
  return best
 }
}
