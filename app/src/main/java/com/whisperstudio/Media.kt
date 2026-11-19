package com.whisperstudio

import android.content.Context
import android.net.Uri

/** FFmpeg-backed media work inside the app (no per-frame trips to the system codec service). */
object NativeMedia {
 init { System.loadLibrary("whisperstudio") }
 fun interface Progress { fun onProgress(percent: Int) }
 external fun reset()
 external fun cancel()
 /** 16 kHz mono float PCM on the absolute timeline; returns null on success or an error. */
 external fun decode(fd: Int, out: String, callback: Progress): String?
 /** Copies audio/video and adds one or two subtitle tracks (MP4: mov_text, MKV: SRT). */
 external fun mux(fd: Int, out: String, starts: LongArray, ends: LongArray, texts: Array<ByteArray>, language: String,
                  starts2: LongArray?, ends2: LongArray?, texts2: Array<ByteArray>?, language2: String?, callback: Progress): String?
 /** Cleaned audio at the source rate as 16-bit WAV. preset: 0 none, 1 light, 2 whisper, 3 noisy. */
 external fun exportAudio(fd: Int, out: String, preset: Int, callback: Progress): String?

 /** Runs [block] with a readable file descriptor for [uri]. */
 fun <T> withFd(context: Context, uri: Uri, block: (Int) -> T): T =
  context.contentResolver.openFileDescriptor(uri, "r")!!.use { block(it.fd) }

 /** ISO 639-2 code for a Whisper language code ("ar" → "ara"), or "und". */
 fun iso3(code: String): String = runCatching { java.util.Locale(code).isO3Language }.getOrNull()?.takeIf { it.length == 3 } ?: "und"
}
