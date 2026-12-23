package com.whisperstudio

import java.io.File

/** The models of [Overlap] (voices_jni.cpp). Its library is loaded on first use: a phone it does
 * not fit loses this pass only, never the app. */
internal object OverlapNative {
 init { System.loadLibrary("voices") }
 external fun open(folder: String, threads: Int, reader: Boolean): Long
 external fun voices(handle: Long, samples: FloatArray): ByteArray
 external fun read(handle: Long, samples: FloatArray, voices: ByteArray): ByteArray
 external fun close(handle: Long)
}

internal object OverlapModels {
 class Finder(folder: File, threads: Int) : Overlap.Finder {
  private var handle = OverlapNative.open(folder.path, threads, false)
  override fun voices(samples: FloatArray) = OverlapNative.voices(handle, samples)
  override fun close() { val h = handle; handle = 0; if (h != 0L) OverlapNative.close(h) }
 }
 class Reader(folder: File, threads: Int) : Overlap.Reader {
  private var handle = OverlapNative.open(folder.path, threads, true)
  override fun read(samples: FloatArray, voices: ByteArray) = String(OverlapNative.read(handle, samples, voices), Charsets.UTF_8).lineSequence().mapNotNull { row ->
   val p = row.split('\t', limit = 5)
   if (p.size < 5 || p[4].isBlank()) null else Overlap.Word(p[0].toInt(), p[1].toLong(), p[2].toLong(), p[3].toInt() / 1000f, p[4])
  }.toList()
  override fun close() { val h = handle; handle = 0; if (h != 0L) OverlapNative.close(h) }
 }
 /** Both models must work on this phone: one hears the talk, the other writes it. */
 fun validate(folder: File, samples: FloatArray) {
  val voices = Finder(folder, 3).use { it.voices(samples) }
  require(voices.count { it.toInt() != 0 } > 20) { "نموذج كشف الأصوات ما سمع الكلام في اختبار التشغيل." }
  val words = Reader(folder, 3).use { it.read(samples, voices) }
  require(words.any { w -> w.text.any { it.isLetter() } }) { "النموذج فتح لكن ما كتب نصاً في اختبار التشغيل." }
 }
}
