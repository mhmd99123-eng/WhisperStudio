package com.whisperstudio

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.pdf.PdfDocument
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.io.OutputStream
import java.util.Locale

/** Quality report shown when a run finishes: what may need attention, and what to try. */
object Reports {
 fun of(cues: List<Cue>, nativeStatus: String, o: Options? = null): String {
  if (cues.isEmpty()) return "لم تُكتب أي مقاطع. ارفع الحساسية أو اختر «همس» في تحسين الصوت."
  val words = cues.sumOf { it.text.split(Regex("\\s+")).count(String::isNotBlank) }
  val doubtful = cues.sumOf { it.doubt.size }
  val doubtCues = cues.count { it.doubt.isNotEmpty() }
  val share = if (words > 0) doubtful * 100.0 / words else 0.0
  val spoken = cues.sumOf { it.endMs - it.startMs } / 1000
  val languages = nativeStatus.substringAfter("اكتمل التفريغ", "").removePrefix(" · ").trim()
  return buildString {
   append("${cues.size} مقطع · $words كلمة · ${Models.duration(spoken)} من الكلام")
   if (languages.isNotEmpty()) append("\nاللغات: $languages")
   append(String.format(Locale.US, "\nكلمات مشكوك فيها: %d (%.1f%%) في %d مقطع", doubtful, share, doubtCues))
   when {
    share >= 12 -> append("\nالنتيجة تحتاج مراجعة: «تحسين المشكوك فيها» بنموذج أكبر، أو خيار «همس» أو «ضوضاء» حسب الصوت.")
    share >= 4 -> append("\nنتيجة جيدة. راجع المقاطع المعلَّمة بزر «مراجعة»، أو حسّنها بنموذج أكبر.")
    else -> append("\nنتيجة ممتازة.")
   }
   append("\n").append(Readability.summary(cues, o?.maxChars ?: 0, o?.let(Readability::language).orEmpty()))
  }
 }
}

/** Extra export formats. */
object Exporters {
 private fun assTime(ms: Long): String { val cs = ms.coerceAtLeast(0) / 10; return String.format(Locale.US, "%d:%02d:%02d.%02d", cs / 360000, cs / 6000 % 60, cs / 100 % 60, cs % 100) }

 /** Advanced SubStation Alpha: keeps the chosen size, outline/box and position for editors that read ASS. */
 fun ass(cues: List<Cue>, o: Options, speakers: List<Speaker>? = null, originals: Map<String, String>? = null, width: Int = 1920, height: Int = 1080): String = buildString {
  val size = (SubtitleLook.textPx(o.burnTextScale, width, height)).toInt()
  // ASS colours are &HAABBGGRR with AA the transparency.
  val back = String.format(Locale.US, "&H%02X%02X%02X%02X", ((1f - o.burnBoxAlpha.coerceIn(0f, 1f)) * 255).toInt(),
   android.graphics.Color.blue(o.burnBoxColor), android.graphics.Color.green(o.burnBoxColor), android.graphics.Color.red(o.burnBoxColor))
  val border = if (o.burnBox) 3 else 1
  val outline = if (o.burnBox) (size * 0.25f).toInt() else (size * SubtitleLook.stroke).toInt().coerceAtLeast(2)
  val x = ((o.burnX + 1f) / 2f * width).toInt(); val y = (o.burnY * height).toInt()
  append("[Script Info]\nScriptType: v4.00+\nPlayResX: $width\nPlayResY: $height\nWrapStyle: 0\nScaledBorderAndShadow: yes\n\n")
  append("[V4+ Styles]\nFormat: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding\n")
  append("Style: Default,Arial,$size,&H00FFFFFF,&H00FFFFFF,&H00000000,$back,-1,0,0,0,100,100,0,0,$border,$outline,0,5,40,40,40,1\n\n")
  append("[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
  fun tag(argb: Int) = "{\\c&H%02X%02X%02X&}".format(argb and 0xFF, (argb shr 8) and 0xFF, (argb shr 16) and 0xFF)
  // Text of one event: a colour per voice (line by line) when [speakers] is given, and the
  // spoken word [spoken] (character range) in the karaoke colour.
  fun body(c: Cue, spoken: IntRange?): String {
   val trimmed = c.text.trim().replace("{", "(").replace("}", ")")
   val voices = Speakers.lineSpeakers(c.copy(text = trimmed))
   val out = StringBuilder(); var lineStart = 0
   trimmed.split('\n').forEachIndexed { k, line ->
    if (k > 0) out.append("\\N")
    val v = voices.getOrNull(k) ?: -1
    val lineTag = if (speakers != null && v >= 0) tag(Speakers.color(speakers, v)) else null
    lineTag?.let(out::append)
    val a = spoken?.let { it.first - lineStart } ?: -1; val b = spoken?.let { it.last - lineStart } ?: -1
    if (a >= 0 && b < line.length) out.append(line, 0, a).append(tag(o.karaokeColor)).append(line, a, b + 1).append(lineTag ?: tag(-1)).append(line, b + 1, line.length)
    else out.append(line)
    lineStart += line.length + 1
   }
   return out.toString()
  }
  fun event(from: Long, to: Long, text: String) { if (to > from) append("Dialogue: 0,${assTime(from)},${assTime(to)},Default,,0,0,0,,{\\pos($x,$y)}$text\n") }
  cues.sortedBy { it.startMs }.forEach { c ->
   val original = originals?.get(c.id) ?: c.text
   val count = Speakers.words(original).size
   val ranges = if (o.karaoke && originals != null && c.words.size == count * 2 && count > 0) wordRanges(c.copy(text = c.text.trim()), original) else null
   if (ranges == null) { event(c.startMs, c.endMs, body(c, null)); return@forEach }
   // Karaoke: one event per spoken word, that word in its colour.
   event(c.startMs, c.startMs + c.words[0], body(c, null))
   for (i in 0 until count) {
    val from = c.startMs + c.words[2 * i]
    val to = if (i + 1 < count) c.startMs + c.words[2 * (i + 1)] else c.endMs
    event(from, to, body(c, ranges[i]))
   }
  }
 }

 /** A readable transcript document with timestamps (A4, Arabic and Latin shaped by Android). */
 fun pdf(cues: List<Cue>, title: String, out: OutputStream) {
  val doc = PdfDocument()
  val pageWidth = 595; val pageHeight = 842; val margin = 48
  val body = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply { textSize = 11f; color = Color.BLACK }
  val time = TextPaint(body).apply { textSize = 8.5f; color = Color.rgb(90, 110, 140) }
  val head = TextPaint(body).apply { textSize = 16f; typeface = Typeface.DEFAULT_BOLD }
  val width = pageWidth - margin * 2
  fun layout(text: String, paint: TextPaint, align: Layout.Alignment = Layout.Alignment.ALIGN_NORMAL) =
   StaticLayout.Builder.obtain(text, 0, text.length, paint, width).setAlignment(align).setIncludePad(false).build()
  var number = 1
  var page = doc.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, number).create())
  var y = margin.toFloat()
  fun draw(l: StaticLayout) {
   if (y + l.height > pageHeight - margin) {
    doc.finishPage(page); number++
    page = doc.startPage(PdfDocument.PageInfo.Builder(pageWidth, pageHeight, number).create()); y = margin.toFloat()
   }
   page.canvas.save(); page.canvas.translate(margin.toFloat(), y); l.draw(page.canvas); page.canvas.restore()
   y += l.height
  }
  draw(layout(title, head)); y += 14
  cues.sortedBy { it.startMs }.forEach { c ->
   draw(layout("${Srt.time(c.startMs)} → ${Srt.time(c.endMs)}", time)); y += 2
   draw(layout(c.text.trim(), body)); y += 9
  }
  doc.finishPage(page)
  doc.writeTo(out)
  doc.close()
 }
}
