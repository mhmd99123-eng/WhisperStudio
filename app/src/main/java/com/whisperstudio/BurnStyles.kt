package com.whisperstudio

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Saved subtitle looks for burning: font, colours, size, box and place, kept under a name
 * and applied in one tap. Only the look is saved (not the video quality or the logo). */
object BurnStyles {
 class Style(val name: String, val look: JSONObject)

 private val mutable = MutableStateFlow<List<Style>>(emptyList())
 val list = mutable.asStateFlow()
 private var file: File? = null

 fun init(context: Context) {
  val f = File(context.filesDir, "burn_styles.json"); file = f
  mutable.value = runCatching {
   if (!f.exists()) emptyList() else JSONArray(f.readText()).let { a ->
    (0 until a.length()).map { a.getJSONObject(it) }.map { Style(it.getString("name"), it.getJSONObject("look")) }
   }
  }.getOrDefault(emptyList())
 }

 fun lookOf(o: Options): JSONObject = JSONObject()
  .put("scale", o.burnTextScale.toDouble()).put("font", o.burnFont).put("color", o.burnColor).put("outline", o.burnOutline)
  .put("box", o.burnBox).put("boxAlpha", o.burnBoxAlpha.toDouble()).put("boxColor", o.burnBoxColor).put("boxWide", o.burnBoxWide).put("boxOne", o.burnBoxOne).put("shadow", o.burnShadow)
  .put("x", o.burnX.toDouble()).put("y", o.burnY.toDouble())
  .put("karaoke", o.karaoke).put("karaokeColor", o.karaokeColor)
  .put("secondColor", o.secondColor).put("secondScale", o.secondScale.toDouble()).put("speakerColors", o.speakerColors)

 /** [o] with the look of [style]; anything missing from it stays as it is. */
 fun applyTo(style: Style, o: Options): Options { val v = style.look; return o.copy(
  burnTextScale = v.optDouble("scale", o.burnTextScale.toDouble()).toFloat().coerceIn(0.5f, 1.8f),
  burnFont = v.optString("font", o.burnFont), burnColor = v.optInt("color", o.burnColor), burnOutline = v.optInt("outline", o.burnOutline),
  burnBox = v.optBoolean("box", o.burnBox), burnBoxAlpha = v.optDouble("boxAlpha", o.burnBoxAlpha.toDouble()).toFloat().coerceIn(0f, 1f),
  burnBoxColor = v.optInt("boxColor", o.burnBoxColor), burnBoxWide = v.optBoolean("boxWide", o.burnBoxWide),
  burnBoxOne = v.optBoolean("boxOne", o.burnBoxOne), burnShadow = v.optBoolean("shadow", o.burnShadow),
  burnX = v.optDouble("x", o.burnX.toDouble()).toFloat().coerceIn(-1f, 1f), burnY = v.optDouble("y", o.burnY.toDouble()).toFloat().coerceIn(0f, 1f),
  karaoke = v.optBoolean("karaoke", o.karaoke), karaokeColor = v.optInt("karaokeColor", o.karaokeColor),
  secondColor = v.optInt("secondColor", o.secondColor), secondScale = v.optDouble("secondScale", o.secondScale.toDouble()).toFloat().coerceIn(0.5f, 1f),
  speakerColors = v.optBoolean("speakerColors", o.speakerColors)) }

 /** Whether [o] already looks like [style]. */
 fun isOn(style: Style, o: Options) = applyTo(style, o) == o

 /** Saves the look of [o] as [name] (replacing a style of the same name). */
 fun save(name: String, o: Options) {
  val clean = name.trim().take(40)
  if (clean.isEmpty()) return
  write(mutable.value.filterNot { it.name == clean } + Style(clean, lookOf(o)))
 }

 fun delete(name: String) = write(mutable.value.filterNot { it.name == name })

 private fun write(styles: List<Style>) {
  mutable.value = styles
  val f = file ?: return
  runCatching {
   val a = JSONArray(); styles.forEach { a.put(JSONObject().put("name", it.name).put("look", it.look)) }
   val tmp = File(f.parentFile, f.name + ".tmp"); tmp.writeText(a.toString()); tmp.renameTo(f)
  }
 }
}
