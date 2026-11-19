package com.whisperstudio

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.OverlaySettings
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import com.google.common.collect.ImmutableList
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.min

/** Look of burned-in subtitles. size: 0 small, 1 medium, 2 large.
 * x: -1 left … 1 right, y: 0 top … 1 bottom — the centre of the text block. */
data class BurnStyle(val size: Int = 1, val box: Boolean = false, val x: Float = 0f, val y: Float = 0.88f)

/** Shared by the burn and the preview so both produce the same picture. */
internal object SubtitleLook {
 val sizes = floatArrayOf(0.042f, 0.052f, 0.064f)
 /** Text size in video pixels for a frame of [width]×[height]. */
 fun textPx(size: Int, width: Int, height: Int) = min(width, height) * sizes[size.coerceIn(0, 2)]
 const val maxWidth = 0.9f
 const val stroke = 0.14f
}

data class BurnState(val running: Boolean = false, val progress: Int = 0, val message: String = "", val output: Uri? = null, val outputName: String = "")

object Burns {
 private val mutable = MutableStateFlow(BurnState())
 val state = mutable.asStateFlow()
 internal fun update(f: (BurnState) -> BurnState) = mutable.update(f)
}

/** Draws each cue once into a bitmap (cached while the cue is on screen); the
 * GPU composites it onto every frame. Android's text layout handles Arabic
 * shaping and right-to-left order. */
@OptIn(UnstableApi::class)
internal class SubtitleOverlay(cues: List<Cue>, private val width: Int, private val height: Int, private val style: BurnStyle) : BitmapOverlay() {
 private val cues = cues.sortedBy { it.startMs }
 private val starts = LongArray(this.cues.size) { this.cues[it].startMs * 1000 }
 private val empty = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
 private var key = ""
 private var current = empty
 private val textSize = SubtitleLook.textPx(style.size, width, height)
 private val fill = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
  color = Color.WHITE; this.textSize = this@SubtitleOverlay.textSize
  typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
 }
 private val stroke = TextPaint(fill).apply {
  color = Color.BLACK; this.style = Paint.Style.STROKE; strokeWidth = textSize * SubtitleLook.stroke; strokeJoin = Paint.Join.ROUND
 }
 private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(170, 0, 0, 0) }
 private var settings: OverlaySettings = place(1, 1)

 /** Centre of the text at the chosen point, kept fully inside the frame. */
 private fun place(bitmapWidth: Int, bitmapHeight: Int): OverlaySettings {
  val limitX = (1f - bitmapWidth.toFloat() / width).coerceAtLeast(0f)
  val limitY = (1f - bitmapHeight.toFloat() / height).coerceAtLeast(0f)
  return StaticOverlaySettings.Builder()
   .setOverlayFrameAnchor(0f, 0f)
   .setBackgroundFrameAnchor(style.x.coerceIn(-limitX, limitX), (1f - 2f * style.y).coerceIn(-limitY, limitY))
   .build()
 }

 private fun activeText(timeUs: Long): String {
  var low = 0; var high = starts.size
  while (low < high) { val m = (low + high) / 2; if (starts[m] <= timeUs) low = m + 1 else high = m }
  val shown = ArrayList<String>(2)
  var i = low - 1
  // Cues can overlap; show every cue that is on screen at this time.
  while (i >= 0 && shown.size < 3) {
   val c = cues[i]
   if (c.endMs * 1000 > timeUs) shown.add(0, c.text.trim())
   if (timeUs - c.startMs * 1000 > 15_000_000) break
   i--
  }
  return shown.joinToString("\n")
 }

 override fun getBitmap(presentationTimeUs: Long): Bitmap {
  val text = activeText(presentationTimeUs)
  if (text != key) { key = text; current = if (text.isEmpty()) empty else render(text); settings = place(current.width, current.height) }
  return current
 }

 override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = settings

 private fun render(text: String): Bitmap {
  val maxWidth = (width * SubtitleLook.maxWidth).toInt()
  fun layout(paint: TextPaint) = StaticLayout.Builder.obtain(text, 0, text.length, paint, maxWidth)
   .setAlignment(Layout.Alignment.ALIGN_CENTER).setIncludePad(false).setLineSpacing(0f, 1.05f).build()
  val main = layout(fill)
  val pad = (textSize * 0.35f).toInt()
  // Bitmap as wide as the text itself, so it can be placed anywhere.
  var contentWidth = 0f
  for (line in 0 until main.lineCount) contentWidth = maxOf(contentWidth, main.getLineWidth(line))
  val bitmapWidth = (contentWidth + pad * 2).toInt().coerceIn(1, width)
  val bitmap = Bitmap.createBitmap(bitmapWidth, main.height + pad * 2, Bitmap.Config.ARGB_8888)
  val canvas = Canvas(bitmap)
  canvas.translate((bitmapWidth - maxWidth) / 2f, pad.toFloat())
  if (style.box) {
   for (line in 0 until main.lineCount) {
    val r = RectF(main.getLineLeft(line) - pad, main.getLineTop(line).toFloat() - pad * 0.4f, main.getLineRight(line) + pad, main.getLineBottom(line) + pad * 0.4f)
    canvas.drawRoundRect(r, pad * 0.5f, pad * 0.5f, boxPaint)
   }
  } else layout(stroke).draw(canvas)
  main.draw(canvas)
  return bitmap
 }
}

/** Burns subtitles into a copy of the video with the hardware decoder and
 * encoder; the audio track is copied as is. Runs as a foreground service so it
 * keeps going with the screen off. */
@OptIn(UnstableApi::class)
class BurnService : Service() {
 companion object {
  const val EXTRA_SIZE = "size"; const val EXTRA_BOX = "box"; const val EXTRA_X = "x"; const val EXTRA_Y = "y"
  private const val ACTION_CANCEL = "com.whisperstudio.CANCEL_BURN"
  private const val CHANNEL = "burn"
  private const val NOTIFICATION_ID = 3
  fun start(context: Context, style: BurnStyle) = runCatching {
   ContextCompat.startForegroundService(context, Intent(context, BurnService::class.java)
    .putExtra(EXTRA_SIZE, style.size).putExtra(EXTRA_BOX, style.box).putExtra(EXTRA_X, style.x).putExtra(EXTRA_Y, style.y))
  }
  fun cancel(context: Context) { context.startService(Intent(context, BurnService::class.java).setAction(ACTION_CANCEL)) }
 }

 private var transformer: Transformer? = null
 private var wakeLock: PowerManager.WakeLock? = null
 private val handler = Handler(Looper.getMainLooper())
 private var output: File? = null
 private var started = 0L
 private var cancelled = false

 override fun onBind(intent: Intent?) = null

 override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
  if (intent?.action == ACTION_CANCEL) {
   cancelled = true
   transformer?.cancel()
   output?.delete()
   Burns.update { BurnState(message = "أُلغي الحرق") }
   finish(); return START_NOT_STICKY
  }
  if (transformer != null) return START_NOT_STICKY
  val session = Sessions.state.value
  val source = session.uri?.let(Uri::parse)
  if (source == null || session.cues.isEmpty()) { Burns.update { BurnState(message = "لا يوجد فيديو أو ترجمة") }; stopSelf(); return START_NOT_STICKY }
  getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "حرق الترجمة", NotificationManager.IMPORTANCE_LOW))
  try {
   startForeground(NOTIFICATION_ID, notification("تجهيز الحرق", 0),
    if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
   wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WhisperStudio:burn").apply { acquire(4 * 60 * 60 * 1000L) }
  } catch (e: RuntimeException) {
   Burns.update { BurnState(message = "تعذّر بدء الحرق: ${e.message.orEmpty()}") }; finish(); return START_NOT_STICKY
  }
  val style = BurnStyle(intent?.getIntExtra(EXTRA_SIZE, 1) ?: 1, intent?.getBooleanExtra(EXTRA_BOX, false) ?: false,
   intent?.getFloatExtra(EXTRA_X, 0f) ?: 0f, intent?.getFloatExtra(EXTRA_Y, 0.88f) ?: 0.88f)
  runCatching { begin(source, session.name, session.cues.toList(), style) }.onFailure { e ->
   Burns.update { BurnState(message = "تعذّر الحرق: ${e.message.orEmpty()}") }; finish()
  }
  return START_NOT_STICKY
 }

 private fun begin(source: Uri, name: String, cues: List<Cue>, style: BurnStyle) {
  // Displayed size (rotation applied) and source bitrate, to keep quality.
  val retriever = MediaMetadataRetriever()
  var width = 1920; var height = 1080; var bitrate = 0
  try {
   retriever.setDataSource(this, source)
   val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
   val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
   val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
   require(w != null && h != null) { "الملف لا يحتوي فيديو" }
   if (rotation % 180 != 0) { width = h; height = w } else { width = w; height = h }
   bitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0
  } finally { retriever.release() }
  val pixels = width.toLong() * height
  val fallback = (pixels * 30 * 0.12).toInt()
  val videoBitrate = (if (bitrate > 0) bitrate - 192_000 else fallback).coerceIn(2_000_000, 50_000_000)

  val base = name.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N}._-]"), "_").take(70).ifBlank { "video" }
  val fileName = "$base-subtitled-${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}.mp4"
  // Written straight into Movies/WhisperStudio (no second copy of a large file).
  val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "WhisperStudio")
  val shared = File(folder, fileName)
  val target = if ((folder.exists() || folder.mkdirs()) && runCatching { shared.createNewFile() }.getOrDefault(false)) shared
   else File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), fileName)
  output = target

  val overlay = SubtitleOverlay(cues, width, height, style)
  val edited = EditedMediaItem.Builder(MediaItem.fromUri(source))
   .setEffects(Effects(ImmutableList.of(), ImmutableList.of<androidx.media3.common.Effect>(OverlayEffect(ImmutableList.of<androidx.media3.effect.TextureOverlay>(overlay)))))
   .build()
  val encoder = DefaultEncoderFactory.Builder(this)
   .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(videoBitrate).build())
   .setEnableFallback(true)
   .build()
  val t = Transformer.Builder(this)
   .setVideoMimeType(MimeTypes.VIDEO_H264)
   .setEncoderFactory(encoder)
   .addListener(object : Transformer.Listener {
    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
     val seconds = (SystemClock.elapsedRealtime() - started) / 1000
     Burns.update { BurnState(progress = 100, message = "تم الحرق في ${Models.duration(seconds)} · Movies/WhisperStudio", outputName = target.name) }
     // A content:// address lets the user open or share the result.
     android.media.MediaScannerConnection.scanFile(this@BurnService, arrayOf(target.absolutePath), arrayOf("video/mp4")) { _, uri ->
      if (uri != null) Burns.update { it.copy(output = uri) }
     }
     notifyDone(target)
     finish()
    }
    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
     target.delete()
     if (!cancelled) Burns.update { BurnState(message = "فشل الحرق: ${exportException.errorCodeName}") }
     finish()
    }
   })
   .build()
  transformer = t
  started = SystemClock.elapsedRealtime()
  Burns.update { BurnState(running = true, message = "الحرق · ${width}×${height}") }
  t.start(edited, target.absolutePath)
  poll()
 }

 private val holder = ProgressHolder()
 private fun poll() {
  val t = transformer ?: return
  if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
   val p = holder.progress
   val elapsed = (SystemClock.elapsedRealtime() - started) / 1000
   val left = if (p in 3..99) elapsed * (100 - p) / p else -1
   val text = "الحرق · $p%" + if (left >= 0) " · متبقٍ ${Models.duration(left)}" else ""
   Burns.update { it.copy(running = true, progress = p, message = text) }
   if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
    getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, notification(text, p))
  }
  handler.postDelayed(::poll, 500)
 }

 private fun notification(text: String, progress: Int): Notification {
  val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
  val cancel = PendingIntent.getService(this, 4, Intent(this, BurnService::class.java).setAction(ACTION_CANCEL), PendingIntent.FLAG_IMMUTABLE)
  return NotificationCompat.Builder(this, CHANNEL)
   .setSmallIcon(android.R.drawable.ic_menu_slideshow).setContentTitle("WhisperStudio · حرق الترجمة").setContentText(text)
   .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true).setProgress(100, progress, progress <= 0)
   .addAction(0, "إلغاء", cancel).build()
 }

 private fun notifyDone(file: File) {
  if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
  val open = PendingIntent.getActivity(this, 5, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
  getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID + 10, NotificationCompat.Builder(this, CHANNEL)
   .setSmallIcon(android.R.drawable.ic_menu_slideshow).setContentTitle("اكتمل حرق الترجمة").setContentText(file.name)
   .setContentIntent(open).setAutoCancel(true).build())
 }

 private fun finish() {
  handler.removeCallbacksAndMessages(null)
  transformer = null
  wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
  stopForeground(STOP_FOREGROUND_REMOVE)
  stopSelf()
 }

 override fun onTimeout(startId: Int, fgsType: Int) {
  cancelled = true; transformer?.cancel(); output?.delete()
  Burns.update { BurnState(message = "بلغ أندرويد حدّ وقت الخلفية") }
  finish()
 }

 override fun onDestroy() {
  handler.removeCallbacksAndMessages(null)
  if (transformer != null) { cancelled = true; transformer?.cancel(); output?.delete(); Burns.update { BurnState(message = "توقف الحرق") } }
  wakeLock?.let { if (it.isHeld) it.release() }
  super.onDestroy()
 }
}

