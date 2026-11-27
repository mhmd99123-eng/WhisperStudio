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

/** Everything that decides how burned subtitles look; built from [Options]. */
data class BurnStyle(
 /** Text size as a scale of the middle preset. */
 val scale: Float = 1f, val box: Boolean = false, val x: Float = 0f, val y: Float = 0.88f,
 val font: String = "", val color: Int = android.graphics.Color.WHITE, val outline: Int = android.graphics.Color.BLACK,
 val boxAlpha: Float = 0.66f, val secondColor: Int = 0xFFFFD700.toInt(), val secondScale: Float = 0.85f,
 /** Colour of the word being spoken (0 = off). */
 val karaoke: Int = 0,
 /** Box colour (RGB) and a box as wide as the frame. */
 val boxColor: Int = android.graphics.Color.BLACK, val boxWide: Boolean = false,
 /** One box around all the lines; a soft shadow behind the text (without a box). */
 val boxOne: Boolean = false, val shadow: Boolean = false) {
 companion object {
  fun of(o: Options) = BurnStyle(o.burnTextScale, o.burnBox, o.burnX, o.burnY, o.burnFont, o.burnColor, o.burnOutline, o.burnBoxAlpha, o.secondColor, o.secondScale,
   if (o.karaoke) o.karaokeColor else 0, o.burnBoxColor, o.burnBoxWide, o.burnBoxOne, o.burnShadow)
 }
}

data class BurnState(val running: Boolean = false, val progress: Int = 0, val message: String = "", val output: Uri? = null, val outputName: String = "",
                     /** The original (a media uri) waiting to go to the trash after a whole burn. */
                     val trash: String? = null)

object Burns {
 private val mutable = MutableStateFlow(BurnState())
 val state = mutable.asStateFlow()
 internal fun update(f: (BurnState) -> BurnState) = mutable.update(f)
}

/** One-shot settings for the next burn, set by the screen just before starting. */
internal object BurnRequest {
 /** Clip range in ms (end < 0: to the end). */
 var clipStart = 0L; var clipEnd = -1L
 /** Turn a landscape video into 9:16 with a blurred copy behind it. */
 var vertical = false
}

/** Shared by the burn and the preview so both produce the same picture. */
internal object SubtitleLook {
 val sizes = floatArrayOf(0.042f, 0.052f, 0.064f)
 /** Text size in video pixels for a frame of [width]×[height]; [scale] of the middle preset. */
 fun textPx(scale: Float, width: Int, height: Int) = min(width, height) * sizes[1] * scale.coerceIn(0.5f, 1.8f)
 /** The box colour at its opacity. */
 fun boxArgb(color: Int, alpha: Float) = Color.argb((alpha.coerceIn(0f, 1f) * 255).toInt(), Color.red(color), Color.green(color), Color.blue(color))
 const val maxWidth = 0.9f
 const val stroke = 0.14f
 /** Soft shadow: blur and offset as shares of the text size, and its colour. */
 const val shadowBlur = 0.10f; const val shadowX = 0.03f; const val shadowY = 0.06f
 const val SHADOW = 0xB4000000.toInt()
}

/** Bundled Arabic fonts plus fonts the user imported. */
object Fonts {
 data class Choice(val id: String, val label: String)
 val bundled = listOf(
  Choice("", "خط النظام"), Choice("asset:Tajawal-Bold.ttf", "تجوال"), Choice("asset:Almarai-Bold.ttf", "المراعي"),
  Choice("asset:Lalezar-Regular.ttf", "لاله‌زار"), Choice("asset:Amiri-Bold.ttf", "أميري"))
 fun folder(context: Context) = File(context.filesDir, "fonts").apply { mkdirs() }
 fun all(context: Context) = bundled + (folder(context).listFiles()?.filter { it.extension.lowercase() in setOf("ttf", "otf") }?.sortedBy { it.name }
  ?.map { Choice(it.absolutePath, it.nameWithoutExtension) } ?: emptyList())
 private val cache = HashMap<String, Typeface>()
 fun typeface(context: Context, id: String): Typeface = synchronized(cache) {
  cache.getOrPut(id) {
   runCatching {
    when {
     id.startsWith("asset:") -> Typeface.createFromAsset(context.assets, "fonts/" + id.removePrefix("asset:"))
     id.isNotBlank() && File(id).isFile -> Typeface.createFromFile(id)
     else -> null
    }
   }.getOrNull() ?: Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
  }
 }
 /** Copies a TTF/OTF the user picked; returns its id. */
 fun import(context: Context, uri: Uri, name: String): String {
  val clean = name.replace(Regex("[^\\p{L}\\p{N}._-]"), "_").let { if (it.lowercase().endsWith(".ttf") || it.lowercase().endsWith(".otf")) it else "$it.ttf" }
  val target = File(folder(context), clean)
  context.contentResolver.openInputStream(uri)!!.use { input -> target.outputStream().use { input.copyTo(it) } }
  Typeface.createFromFile(target) // throws if the file is not a font
  return target.absolutePath
 }
}

/** Draws the cue(s) on screen once into a bitmap (cached while unchanged); the
 * GPU composites it onto every frame. Android's text layout handles Arabic
 * shaping and right-to-left order. A second track (e.g. a translation) is drawn
 * under the first in its own colour and size. [offsetUs] maps clip time to cue time. */
@OptIn(UnstableApi::class)
internal class SubtitleOverlay(context: Context, cues: List<Cue>, second: List<Cue>, private val width: Int, private val height: Int,
                               private val look: BurnStyle, private val offsetUs: Long = 0,
                               /** Colour of each voice (speaker id → ARGB) when voices are coloured; null keeps one colour. */
                               private val voiceColor: ((Int) -> Int?)? = null,
                               /** Cue id → text before speaker names/dashes were added (for the spoken-word highlight). */
                               private val originals: Map<String, String> = emptyMap()) : BitmapOverlay() {
 private class Track(list: List<Cue>) {
  val cues = list.sortedBy { it.startMs }
  val starts = LongArray(cues.size) { cues[it].startMs * 1000 }
  fun at(timeUs: Long): List<Cue> {
   var low = 0; var high = starts.size
   while (low < high) { val m = (low + high) / 2; if (starts[m] <= timeUs) low = m + 1 else high = m }
   val shown = ArrayList<Cue>(2)
   var i = low - 1
   while (i >= 0 && shown.size < 3) {
    val c = cues[i]
    if (c.endMs * 1000 > timeUs) shown.add(0, c)
    if (timeUs - c.startMs * 1000 > 15_000_000) break
    i--
   }
   return shown
  }
 }
 /** Colour of every displayed line of [shown] (null: the normal text colour). */
 private fun colors(shown: List<Cue>): List<Int?> = shown.flatMap { c ->
  val lines = c.text.trim().split('\n').size
  val voices = Speakers.lineSpeakers(c.copy(text = c.text.trim()))
  List(lines) { k -> voices.getOrNull(k)?.takeIf { it >= 0 }?.let { v -> voiceColor?.invoke(v) } }
 }
 private val first = Track(cues)
 private val other = Track(second)
 private val empty = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
 private var key = ""
 private var current = empty
 private val textSize = SubtitleLook.textPx(look.scale, width, height)
 private val face = Fonts.typeface(context, look.font)
 private val fill = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = look.color; this.textSize = this@SubtitleOverlay.textSize; typeface = face }
 private val stroke = TextPaint(fill).apply {
  color = look.outline; this.style = Paint.Style.STROKE; strokeWidth = textSize * SubtitleLook.stroke; strokeJoin = Paint.Join.ROUND
 }
 private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = SubtitleLook.boxArgb(look.boxColor, look.boxAlpha) }
 init {
  // A soft shadow under the text (under the outline when there is one), not with a box.
  if (look.shadow && !look.box) (if (Color.alpha(look.outline) > 0) stroke else fill)
   .setShadowLayer(textSize * SubtitleLook.shadowBlur, textSize * SubtitleLook.shadowX, textSize * SubtitleLook.shadowY, SubtitleLook.SHADOW)
 }
 private var settings: OverlaySettings = place(1, 1)

 /** Centre of the text at the chosen point, kept fully inside the frame. */
 private fun place(bitmapWidth: Int, bitmapHeight: Int): OverlaySettings {
  val limitX = (1f - bitmapWidth.toFloat() / width).coerceAtLeast(0f)
  val limitY = (1f - bitmapHeight.toFloat() / height).coerceAtLeast(0f)
  return StaticOverlaySettings.Builder()
   .setOverlayFrameAnchor(0f, 0f)
   .setBackgroundFrameAnchor(look.x.coerceIn(-limitX, limitX), (1f - 2f * look.y).coerceIn(-limitY, limitY))
   .build()
 }

 override fun getBitmap(presentationTimeUs: Long): Bitmap {
  val time = presentationTimeUs + offsetUs
  val shown = first.at(time)
  val a = shown.joinToString("\n") { it.text.trim() }; val b = other.at(time).joinToString("\n") { it.text.trim() }
  val lineColors = if (voiceColor != null) colors(shown) else emptyList()
  val spoken = if (look.karaoke != 0) karaokeRanges(shown, originals, time / 1000) else emptyList()
  val text = a + "\u0000" + b + "\u0000" + lineColors.joinToString(",") + "\u0000" + spoken.joinToString(",") { "${it.first}" }
  if (text != key) {
   key = text
   current = if (a.isEmpty() && b.isEmpty()) empty else render(a, b, lineColors, spoken)
   settings = place(current.width, current.height)
  }
  return current
 }

 override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = settings

 private fun render(a: String, b: String, lineColors: List<Int?>, spoken: List<IntRange>): Bitmap {
  val maxWidth = (width * SubtitleLook.maxWidth).toInt()
  val joined = listOf(a, b).filter { it.isNotEmpty() }.joinToString("\n")
  fun text(colored: Boolean): CharSequence {
   val span = android.text.SpannableString(joined)
   // A colour per voice, line by line.
   if (colored && a.isNotEmpty() && lineColors.any { it != null }) {
    var at = 0
    a.split('\n').forEachIndexed { k, line ->
     lineColors.getOrNull(k)?.let { span.setSpan(android.text.style.ForegroundColorSpan(it), at, at + line.length, 0) }
     at += line.length + 1
    }
   }
   if (colored) for (r in spoken) if (r.last < a.length) span.setSpan(android.text.style.ForegroundColorSpan(look.karaoke), r.first, r.last + 1, 0)
   if (b.isNotEmpty()) {
    val from = joined.length - b.length
    span.setSpan(android.text.style.RelativeSizeSpan(look.secondScale), from, joined.length, 0)
    if (colored) span.setSpan(android.text.style.ForegroundColorSpan(look.secondColor), from, joined.length, 0)
   }
   return span
  }
  fun layout(content: CharSequence, paint: TextPaint) = StaticLayout.Builder.obtain(content, 0, content.length, paint, maxWidth)
   .setAlignment(Layout.Alignment.ALIGN_CENTER).setIncludePad(false).setLineSpacing(0f, 1.05f).build()
  val main = layout(text(true), fill)
  val pad = (textSize * 0.35f).toInt()
  // Bitmap as wide as the text itself, so it can be placed anywhere (a wide box: the whole
  // frame width, text centred).
  var contentWidth = 0f
  for (line in 0 until main.lineCount) contentWidth = maxOf(contentWidth, main.getLineWidth(line))
  val wide = look.box && look.boxWide
  val bitmapWidth = if (wide) width else (contentWidth + pad * 2).toInt().coerceIn(1, width)
  val bitmap = Bitmap.createBitmap(bitmapWidth, main.height + pad * 2, Bitmap.Config.ARGB_8888)
  val canvas = Canvas(bitmap)
  if (wide) canvas.drawRect(0f, 0f, bitmapWidth.toFloat(), bitmap.height.toFloat(), boxPaint)
  canvas.translate((bitmapWidth - maxWidth) / 2f, pad.toFloat())
  if (look.box && !wide && look.boxOne) {
   // One box around every line.
   var l = Float.MAX_VALUE; var r = 0f
   for (line in 0 until main.lineCount) { l = minOf(l, main.getLineLeft(line)); r = maxOf(r, main.getLineRight(line)) }
   canvas.drawRoundRect(RectF(l - pad, -pad * 0.4f, r + pad, main.height + pad * 0.4f), pad * 0.5f, pad * 0.5f, boxPaint)
  } else if (look.box && !wide) {
   // A box per line. Neighbouring boxes overlap a little: drawn solid on a layer that gets the
   // transparency once, so the overlap is not darker (no stripe between the lines).
   val alpha = Color.alpha(boxPaint.color)
   val solid = Paint(boxPaint).apply { color = boxPaint.color or (0xFF shl 24) }
   canvas.saveLayerAlpha(RectF(-pad * 2f, -pad * 2f, maxWidth + pad * 2f, main.height + pad * 2f), alpha)
   for (line in 0 until main.lineCount) {
    val r = RectF(main.getLineLeft(line) - pad, main.getLineTop(line).toFloat() - pad * 0.4f, main.getLineRight(line) + pad, main.getLineBottom(line) + pad * 0.4f)
    canvas.drawRoundRect(r, pad * 0.5f, pad * 0.5f, solid)
   }
   canvas.restore()
  } else if (!look.box && Color.alpha(look.outline) > 0) layout(text(false), stroke).draw(canvas)
  main.draw(canvas)
  return bitmap
 }
}

/** A logo or watermark in a corner of the frame. */
@OptIn(UnstableApi::class)
internal fun logoOverlay(context: Context, uri: Uri, width: Int, height: Int, o: Options): BitmapOverlay? = runCatching {
 val source = context.contentResolver.openInputStream(uri)!!.use { android.graphics.BitmapFactory.decodeStream(it) }!!
 val target = (width * o.logoSize).toInt().coerceAtLeast(16)
 val scaled = Bitmap.createScaledBitmap(source, target, (target * source.height / source.width.toFloat()).toInt().coerceAtLeast(1), true)
 val mx = 1f - 2f * (0.035f * min(width, height) / width) ; val my = 1f - 2f * (0.035f * min(width, height) / height)
 val (ax, ay) = when (o.logoCorner) { 1 -> -1f to 1f; 2 -> 1f to -1f; 3 -> -1f to -1f; else -> 1f to 1f }
 val settings = StaticOverlaySettings.Builder().setAlphaScale(o.logoAlpha).setOverlayFrameAnchor(ax, ay).setBackgroundFrameAnchor(ax * mx, ay * my).build()
 BitmapOverlay.createStaticBitmapOverlay(scaled, settings)
}.getOrNull()

/** Burns subtitles into a copy of the video with the hardware decoder and
 * encoder; the audio track is copied as is. Runs as a foreground service so it
 * keeps going with the screen off. */
@OptIn(UnstableApi::class)
class BurnService : Service() {
 companion object {
  private const val ACTION_CANCEL = "com.whisperstudio.CANCEL_BURN"
  private const val CHANNEL = "burn"
  private const val NOTIFICATION_ID = 3
  const val EXTRA_MODE = "mode"; const val MODE_MUX = "mux"; const val MODE_AUDIO = "audio"
  const val EXTRA_FORMAT = "format"; const val EXTRA_PRESET = "preset"; const val EXTRA_AI = "ai"
  fun start(context: Context) = runCatching {
   ContextCompat.startForegroundService(context, Intent(context, BurnService::class.java))
  }
  /** Instant: copies the video and adds the subtitles as switchable tracks (MP4 or MKV). */
  fun mux(context: Context, format: String) = runCatching {
   ContextCompat.startForegroundService(context, Intent(context, BurnService::class.java).putExtra(EXTRA_MODE, MODE_MUX).putExtra(EXTRA_FORMAT, format))
  }
  /** Cleaned audio of the current file as WAV at full quality. [flags]: Options.audioFlags();
   * [ai]: DPDFNet clean-up at 48 kHz instead. */
  fun exportAudio(context: Context, flags: Int, ai: Boolean) = runCatching {
   ContextCompat.startForegroundService(context, Intent(context, BurnService::class.java).putExtra(EXTRA_MODE, MODE_AUDIO).putExtra(EXTRA_PRESET, flags).putExtra(EXTRA_AI, ai))
  }
  fun cancel(context: Context) { context.startService(Intent(context, BurnService::class.java).setAction(ACTION_CANCEL)) }
 }

 private var transformer: Transformer? = null
 private var wakeLock: PowerManager.WakeLock? = null
 private val handler = Handler(Looper.getMainLooper())
 private var output: File? = null
 private var started = 0L
 @Volatile private var cancelled = false

 override fun onBind(intent: Intent?) = null

 override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
  if (intent?.action == ACTION_CANCEL) {
   cancelled = true
   NativeMedia.cancel()
   transformer?.cancel()
   output?.delete()
   Burns.update { BurnState(message = "أُلغي الحرق") }
   finish(); return START_NOT_STICKY
  }
  if (transformer != null || nativeJob != null) return START_NOT_STICKY
  val session = Sessions.state.value
  val source = session.uri?.let(Uri::parse)
  if (source == null || (session.cues.isEmpty() && intent?.getStringExtra(EXTRA_MODE) != MODE_AUDIO)) { Burns.update { BurnState(message = "لا يوجد فيديو أو ترجمة") }; stopSelf(); return START_NOT_STICKY }
  getSystemService(NotificationManager::class.java).createNotificationChannel(NotificationChannel(CHANNEL, "حرق الترجمة", NotificationManager.IMPORTANCE_LOW))
  try {
   startForeground(NOTIFICATION_ID, notification("تجهيز الحرق", 0),
    if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
   wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WhisperStudio:burn").apply { acquire(4 * 60 * 60 * 1000L) }
  } catch (e: RuntimeException) {
   Burns.update { BurnState(message = "تعذّر بدء الحرق: ${e.message.orEmpty()}") }; finish(); return START_NOT_STICKY
  }
  when (intent?.getStringExtra(EXTRA_MODE)) {
   MODE_MUX -> { mux(source, session, intent.getStringExtra(EXTRA_FORMAT) ?: "mp4"); return START_NOT_STICKY }
   MODE_AUDIO -> { audio(source, session.name, intent.getIntExtra(EXTRA_PRESET, 1), intent.getBooleanExtra(EXTRA_AI, false)); return START_NOT_STICKY }
  }
  val shown = Speakers.present(session.cues, session.options.speakerStyle, session.speakers)
  val voices = session.speakers
  val colorOf: (Int) -> Int? = { id -> Speakers.color(voices, id) }
  val voiceColor = colorOf.takeIf { session.options.speakerColors && shown.any { it.speaker >= 0 } }
  val originals = session.cues.associate { it.id to it.text }
  runCatching { begin(source, session.name, shown, session.second.toList(), session.options, voiceColor, originals) }.onFailure { e ->
   Burns.update { BurnState(message = "تعذّر الحرق: ${e.message.orEmpty()}") }; finish()
  }
  return START_NOT_STICKY
 }

 /** [plainDecoder]: without the decoder speed hint (the retry when a decoder refuses it). */
 private fun begin(source: Uri, name: String, cues: List<Cue>, second: List<Cue>, o: Options, voiceColor: ((Int) -> Int?)? = null, originals: Map<String, String> = emptyMap(),
                   plainDecoder: Boolean = false) {
  val style = BurnStyle.of(o)
  // Displayed size (rotation applied) and source bitrate, to keep quality.
  val retriever = MediaMetadataRetriever()
  var width = 1920; var height = 1080; var bitrate = 0; var durationMs = 0L
  try {
   retriever.setDataSource(this, source)
   val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull()
   val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull()
   val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
   require(w != null && h != null) { "الملف لا يحتوي فيديو" }
   if (rotation % 180 != 0) { width = h; height = w } else { width = w; height = h }
   bitrate = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toIntOrNull() ?: 0
   durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
  } finally { retriever.release() }
  // Output frame: optional 9:16 conversion, optional downscale (short side 1080/720).
  val effects = ArrayList<androidx.media3.common.Effect>()
  val vertical = BurnRequest.vertical && width > height
  var outW = width; var outH = height
  if (vertical) {
   outW = 1080; outH = 1920
   effects += androidx.media3.effect.Presentation.createForWidthAndHeight(outW, outH, androidx.media3.effect.Presentation.LAYOUT_STRETCH_TO_FIT)
   // The stretched frame is blurred as background; the sharp frame is drawn back at its true aspect.
   effects += androidx.media3.effect.GaussianBlurWithFrameOverlaid(28f, 1f, (outW.toFloat() * height / width) / outH)
  } else {
   val shortSide = when (o.burnRes) { 1 -> 1080; 2 -> 720; else -> 0 }
   if (shortSide > 0 && min(width, height) > shortSide) {
    val k = shortSide.toFloat() / min(width, height)
    outW = (width * k).toInt() / 2 * 2; outH = (height * k).toInt() / 2 * 2
    effects += androidx.media3.effect.Presentation.createForWidthAndHeight(outW, outH, androidx.media3.effect.Presentation.LAYOUT_SCALE_TO_FIT)
   }
  }
  val pixels = outW.toLong() * outH
  val fallback = (pixels * 30 * 0.12).toInt()
  val sourceShare = if (bitrate > 0) (bitrate - 192_000).toLong() * pixels / (width.toLong() * height) else fallback.toLong()
  // Re-encoding at the source rate loses a little detail; "highest" gives 1.5× and never
  // less than a clean rate for the frame size (about 12 Mb/s at 1080p H.264).
  val floor = (pixels * 30 * 0.2).toLong()
  val wanted = when (o.burnQuality) { 2 -> maxOf(sourceShare * 3 / 2, floor); 1 -> sourceShare; else -> sourceShare * 3 / 5 }
  val videoBitrate = (wanted * (if (o.burnHevc) 0.65 else 1.0)).toLong().coerceIn(1_500_000, 80_000_000).toInt()

  val base = name.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N}._-]"), "_").take(70).ifBlank { "video" }
  val clipStart = BurnRequest.clipStart.coerceAtLeast(0); val clipEnd = BurnRequest.clipEnd
  val tag = (if (clipEnd > 0) "clip" else "subtitled") + if (vertical) "-9x16" else ""
  val fileName = "$base-$tag-${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))}.mp4"
  // Written straight into Movies/WhisperStudio (no second copy of a large file).
  val folder = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES), "WhisperStudio")
  val shared = File(folder, fileName)
  val target = if ((folder.exists() || folder.mkdirs()) && runCatching { shared.createNewFile() }.getOrDefault(false)) shared
   else File(getExternalFilesDir(Environment.DIRECTORY_MOVIES), fileName)
  output = target

  // Clipped frames start at time 0; the overlay adds the clip start back to find the cues.
  val overlays = ArrayList<androidx.media3.effect.TextureOverlay>()
  overlays += SubtitleOverlay(this, cues, second, outW, outH, style, clipStart * 1000, voiceColor, originals)
  if (o.logo.isNotBlank()) logoOverlay(this, Uri.parse(o.logo), outW, outH, o)?.let { overlays += it }
  effects += OverlayEffect(ImmutableList.copyOf(overlays))
  // At most 30 frames a second, dropped first so they skip every other step; a video at
  // 30 fps or less keeps all its frames.
  if (o.burnFps30) effects.add(0, androidx.media3.effect.FrameDropEffect.createDefaultFrameDropEffect(30f))
  val mediaMs = ((if (clipEnd > clipStart) clipEnd else durationMs) - clipStart).coerceAtLeast(0L)
  val item = MediaItem.Builder().setUri(source).apply {
   if (clipStart > 0 || clipEnd > 0) setClippingConfiguration(MediaItem.ClippingConfiguration.Builder()
    .setStartPositionMs(clipStart).apply { if (clipEnd > clipStart) setEndPositionMs(clipEnd) }.build())
  }.build()
  val edited = EditedMediaItem.Builder(item)
   .setEffects(Effects(ImmutableList.of(), ImmutableList.copyOf(effects)))
   .build()
  val encoder = DefaultEncoderFactory.Builder(this)
   .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(videoBitrate)
    .setBitrateMode(android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR).build())
   .setEnableFallback(true)
   .build()
  val t = Transformer.Builder(this)
   .setVideoMimeType(if (o.burnHevc) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264)
   .setEncoderFactory(encoder)
   .apply {
    // Decoder asked for its highest operating rate (Media3's default leaves it unset); the
    // encoder already runs as fast as it can. Same pictures, only faster decoding.
    if (!plainDecoder) setAssetLoaderFactory(androidx.media3.transformer.DefaultAssetLoaderFactory(this@BurnService,
     androidx.media3.transformer.DefaultDecoderFactory.Builder(this@BurnService).setShouldConfigureOperatingRate(true).build(),
     androidx.media3.common.util.Clock.DEFAULT))
   }
   .addListener(object : Transformer.Listener {
    override fun onCompleted(composition: Composition, exportResult: ExportResult) {
     val seconds = (SystemClock.elapsedRealtime() - started) / 1000
     // How many times faster than the video's own length (to compare settings).
     val speed = if (seconds > 0 && mediaMs > 0) " · أسرع من مدة الفيديو ×" + String.format(java.util.Locale.US, "%.1f", mediaMs / 1000.0 / seconds) else ""
     // The original to the trash: only after a burn of the whole video whose result is as long
     // as the source (the screen asks; it comes back from the trash within 30 days).
     var trash: String? = null; var note = ""
     if (o.burnTrashSource) {
      val outMs = runCatching { MediaMetadataRetriever().let { r -> try { r.setDataSource(target.absolutePath); r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L } finally { r.release() } } }.getOrDefault(0L)
      when {
       clipStart > 0 || clipEnd > 0 -> note = " · الأصل باقٍ (حُرق مقطع منه فقط)"
       durationMs <= 0 || outMs <= 0 || kotlin.math.abs(outMs - durationMs) > maxOf(1500L, durationMs / 50) -> note = " · الأصل باقٍ (مدة الناتج تختلف عنه)"
       else -> Shares.mediaUriOf(this@BurnService, source)?.let { trash = it.toString() } ?: run { note = " · ما قدرت أوصل للأصل في الاستوديو لنقله للسلة" }
      }
     }
     Burns.update { BurnState(progress = 100, message = "تم الحرق في ${Models.duration(seconds)}$speed · Movies/WhisperStudio$note", outputName = target.name, trash = trash) }
     // A content:// address lets the user open or share the result.
     android.media.MediaScannerConnection.scanFile(this@BurnService, arrayOf(target.absolutePath), arrayOf("video/mp4")) { _, uri ->
      if (uri != null) Burns.update { it.copy(output = uri) }
     }
     notifyDone(target)
     finish()
    }
    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
     target.delete()
     // A decoder that refuses the speed hint: the same burn once more without it.
     if (!cancelled && !plainDecoder && exportException.errorCode in setOf(ExportException.ERROR_CODE_DECODER_INIT_FAILED,
       ExportException.ERROR_CODE_DECODING_FAILED, ExportException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED)) {
      handler.removeCallbacksAndMessages(null); transformer = null
      handler.post {
       runCatching { begin(source, name, cues, second, o, voiceColor, originals, plainDecoder = true) }
        .onFailure { e -> Burns.update { BurnState(message = "تعذّر الحرق: ${e.message.orEmpty()}") }; finish() }
      }
      return
     }
     if (!cancelled) Burns.update { BurnState(message = "فشل الحرق: ${exportException.errorCodeName}") }
     finish()
    }
   })
   .build()
  transformer = t
  started = SystemClock.elapsedRealtime()
  Burns.update { BurnState(running = true, message = "الحرق · ${outW}×${outH}" + if (o.burnHevc) " · HEVC" else "") }
  t.start(edited, target.absolutePath)
  poll()
 }

 private var nativeJob: Thread? = null

 /** A file in a shared folder (Movies/Music) the gallery sees, or the app's own folder if that fails. */
 private fun target(type: String, name: String): File {
  val folder = File(Environment.getExternalStoragePublicDirectory(type), "WhisperStudio")
  val shared = File(folder, name)
  return if ((folder.exists() || folder.mkdirs()) && runCatching { shared.createNewFile() }.getOrDefault(false)) shared
   else File(getExternalFilesDir(type), name)
 }
 private fun baseName(name: String) = name.substringBeforeLast('.').replace(Regex("[^\\p{L}\\p{N}._-]"), "_").take(70).ifBlank { "video" }
 private fun stamp() = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))

 /** Runs FFmpeg work off the main thread with progress, then publishes the file. */
 private fun native(label: String, file: File, mime: String, work: (NativeMedia.Progress) -> String?) {
  output = file
  started = SystemClock.elapsedRealtime()
  NativeMedia.reset()
  Burns.update { BurnState(running = true, message = label) }
  nativeJob = Thread {
   val error = runCatching { work(NativeMedia.Progress { p ->
    val elapsed = (SystemClock.elapsedRealtime() - started) / 1000
    val left = if (p in 3..99) elapsed * (100 - p) / p else -1
    val text = "$label · $p%" + if (left >= 0) " · متبقٍ ${Models.duration(left)}" else ""
    Burns.update { it.copy(running = true, progress = p, message = text) }
   }) }.getOrElse { it.message ?: "error" }
   handler.post {
    nativeJob = null
    if (error == null) {
     val seconds = (SystemClock.elapsedRealtime() - started) / 1000
     Burns.update { BurnState(progress = 100, message = "تم في ${Models.duration(seconds)} · ${file.parentFile?.name}/${file.name}", outputName = file.name) }
     android.media.MediaScannerConnection.scanFile(this, arrayOf(file.absolutePath), arrayOf(mime)) { _, uri -> if (uri != null) Burns.update { it.copy(output = uri) } }
     notifyDone(file)
    } else {
     file.delete()
     if (!cancelled) Burns.update { BurnState(message = "تعذّر: $error") }
    }
    finish()
   }
  }.apply { priority = Thread.MAX_PRIORITY; start() }
 }

 private fun mux(source: Uri, s: StudioState, format: String) {
  val file = target(Environment.DIRECTORY_MOVIES, "${baseName(s.name)}-subs-${stamp()}.$format")
  val lang = NativeMedia.iso3(s.cues.groupingBy { it.lang }.eachCount().maxByOrNull { it.value }?.key?.ifBlank { null } ?: s.options.language.takeIf { it.length == 2 } ?: "und")
  val first = Speakers.present(s.cues, s.options.speakerStyle, s.speakers).sortedBy { it.startMs }; val second = s.second.sortedBy { it.startMs }
  native("دمج الترجمة", file, if (format == "mkv") "video/x-matroska" else "video/mp4") { progress ->
   NativeMedia.withFd(this, source) { fd ->
    NativeMedia.mux(fd, file.absolutePath, LongArray(first.size) { first[it].startMs }, LongArray(first.size) { first[it].endMs },
     Array(first.size) { first[it].text.toByteArray() }, lang,
     second.takeIf { it.isNotEmpty() }?.let { l -> LongArray(l.size) { l[it].startMs } }, second.takeIf { it.isNotEmpty() }?.let { l -> LongArray(l.size) { l[it].endMs } },
     second.takeIf { it.isNotEmpty() }?.let { l -> Array(l.size) { l[it].text.toByteArray() } }, if (second.isNotEmpty()) "und" else null, progress)
   }
  }
 }

 private fun audio(source: Uri, name: String, flags: Int, ai: Boolean) {
  val file = target(Environment.DIRECTORY_MUSIC, "${baseName(name)}-clean-${stamp()}.wav")
  // AI clean-up at 48 kHz (DPDFNet HR), mono.
  if (ai) {
   native("تنقية الصوت بالذكاء الاصطناعي", file, "audio/wav") { progress ->
    val raw = File(cacheDir, "export-48k.pcm"); val clean = File(cacheDir, "export-48k.clean.pcm")
    try {
     NativeMedia.withFd(this, source) { fd -> NativeMedia.decodeAt(fd, raw.absolutePath, 48000) { p -> progress.onProgress(p / 10) } }?.let { return@native it }
     SpeechAi.denoise(this, raw, clean, SpeechAi.DENOISE_48K, 48000, Cpu.performanceCores, 0f, { cancelled }) { p -> progress.onProgress(10 + p * 85 / 100) }
     SpeechAi.writeWav(clean, file, 48000)
     progress.onProgress(100)
     null
    } finally { raw.delete(); clean.delete() }
   }
   return
  }
  native("تصدير الصوت المحسّن", file, "audio/wav") { progress ->
   NativeMedia.withFd(this, source) { fd -> NativeMedia.exportAudio(fd, file.absolutePath, flags, progress) }
  }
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
  if (transformer != null || nativeJob != null) { cancelled = true; NativeMedia.cancel(); transformer?.cancel(); output?.delete(); Burns.update { BurnState(message = "توقف العمل") } }
  wakeLock?.let { if (it.isHeld) it.release() }
  super.onDestroy()
 }
}

