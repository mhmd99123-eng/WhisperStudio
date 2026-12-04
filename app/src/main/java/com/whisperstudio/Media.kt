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
 external fun decodeTrack(fd: Int, out: String, ordinal: Int, dialogue: Boolean, callback: Progress): String?
 external fun decode(fd: Int, out: String, callback: Progress): String?
 /** Like [decode], with the dialogue mix: 5.1/7.1 centre channel whole, a little of the fronts
  * and surrounds, no LFE; stereo: what both channels share (the middle) kept, what differs
  * lowered. Returns [NO_CENTRE] for a one-channel file. */
 external fun decodeDialogue(fd: Int, out: String, callback: Progress): String?
 const val NO_CENTRE = "no centre channel"
 /** Mono float PCM at [rate] Hz on the absolute timeline (e.g. 48 kHz for AI clean-up). */
 external fun decodeAt(fd: Int, out: String, rate: Int, callback: Progress): String?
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

/** Makes a shared file readable later (the queue may run after the sharing app is gone). */
object Shares {
 fun adopt(context: Context, shared: Uri): QueueItem {
  val resolver = context.contentResolver
  val name = runCatching { resolver.query(shared, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null } }.getOrNull() ?: "ملف مشارك"
  // 1) A grant that survives: keep the original.
  if (runCatching { resolver.takePersistableUriPermission(shared, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION) }.isSuccess) return QueueItem(shared.toString(), name)
  // 2) Gallery items (MediaStore), directly or wrapped by a gallery app's provider: readable with the media permission.
  val media = mediaStoreUri(shared)
  if (media != null && runCatching { resolver.openFileDescriptor(media, "r")?.close() }.isSuccess) return QueueItem(media.toString(), name)
  // 3) Otherwise keep a private copy.
  val folder = java.io.File(context.getExternalFilesDir(null), "shared").apply { mkdirs() }
  val copy = java.io.File(folder, "${System.currentTimeMillis()}-" + name.replace(Regex("[^\\p{L}\\p{N}._-]"), "_"))
  resolver.openInputStream(shared)!!.use { input -> copy.outputStream().use { input.copyTo(it, 1 shl 20) } }
  return QueueItem(Uri.fromFile(copy).toString(), name)
 }

 /** The gallery (MediaStore) item behind [source], to move it to the trash; null when there is
  * none that can be named safely (a private copy, the photo picker). */
 fun mediaUriOf(context: Context, source: Uri): Uri? {
  if (source.scheme != "content") return null
  if (source.authority == "media") return source.takeUnless { it.path.orEmpty().contains("/picker") }
  mediaStoreUri(source)?.let { return it }
  return if (android.provider.DocumentsContract.isDocumentUri(context, source)) runCatching { android.provider.MediaStore.getMediaUri(context, source) }.getOrNull() else null
 }

 private fun mediaStoreUri(uri: Uri): Uri? {
  if (uri.authority == "media") return uri
  // e.g. content://com.google.android.apps.photos.contentprovider/0/1/content%3A%2F%2Fmedia%2Fexternal%2Fvideo%2Fmedia%2F42/ORIGINAL/NONE/…
  return uri.pathSegments.firstOrNull { it.startsWith("content://media/") }?.let(Uri::parse)
 }
}
