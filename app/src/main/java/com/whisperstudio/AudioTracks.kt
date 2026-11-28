package com.whisperstudio

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri

object AudioTracks {
 private fun prefs(context: Context) = context.getSharedPreferences("audio-tracks", Context.MODE_PRIVATE)
 fun selected(context: Context, uri: Uri) = prefs(context).getInt(uri.toString(), -1)
 fun choose(context: Context, uri: Uri, ordinal: Int) {
  prefs(context).edit().putInt(uri.toString(), ordinal).apply()
 }
 fun names(context: Context, uri: Uri): List<String> {
  val reader = MediaExtractor()
  return try {
   reader.setDataSource(context,uri,null)
   (0 until reader.trackCount).map(reader::getTrackFormat)
    .filter { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/")==true }
    .mapIndexed { i, f -> "${i+1} · ${f.getString(MediaFormat.KEY_LANGUAGE) ?: "؟"} · ${f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)} قنوات" }
  } catch (_: Exception) { emptyList() } finally { reader.release() }
 }
}
