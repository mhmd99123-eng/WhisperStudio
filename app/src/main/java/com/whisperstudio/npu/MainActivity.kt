package com.whisperstudio.npu

import android.app.*
import android.content.*
import android.graphics.Color
import android.os.*
import android.system.Os
import android.view.*
import android.widget.*
import com.google.ai.edge.litert.*
import java.io.*
import java.net.*
import java.nio.*
import java.security.MessageDigest
import java.util.Locale
import kotlin.concurrent.thread

/** One question: how fast does the NPU of a Snapdragon 8 Gen 2 read with Parakeet Ultra, and does it
 * write the same words? Nothing leaves the phone; the result is text to copy. */
class MainActivity : Activity() {
 private val url = "https://huggingface.co/timmyboy26/parakeet-ultra-LiteRT-NPU/resolve/291615b16e648b262c3fa3538f9b95b73fd5a69c/parakeet_ultra_encoder_30s_f16_Qualcomm_SM8550.tflite"
 private val bytes = 1_246_028_096L
 private val sha = "b5db5b4e5ff014c9d6227ec21bb742421e04733259809cb2c8a351e46c12da37"
 private val model get() = File(filesDir, "encoder.tflite")
 private lateinit var status: TextView; private lateinit var result: TextView; private lateinit var bar: ProgressBar
 private lateinit var go: Button; private lateinit var copy: Button; private lateinit var delete: Button
 @Volatile private var busy = false

 override fun onCreate(saved: Bundle?) {
  super.onCreate(saved)
  val p = (16 * resources.displayMetrics.density).toInt()
  fun label(size: Float, color: Int = Color.WHITE) = TextView(this).apply { textSize = size; setTextColor(color); setPadding(0, p / 2, 0, p / 2); textDirection = View.TEXT_DIRECTION_FIRST_STRONG_RTL }
  status = label(16f, Color.rgb(140, 200, 255)); result = label(14f).apply { setTextIsSelectable(true) }
  bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
  go = Button(this).apply { setOnClickListener { start() } }
  copy = Button(this).apply { text = "نسخ النتيجة"; isEnabled = false; setOnClickListener { getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("NPU", result.text)); Toast.makeText(context, "انتسخت", Toast.LENGTH_SHORT).show() } }
  delete = Button(this).apply { text = "حذف النموذج (1.25 GB)"; setOnClickListener { if (!busy) { model.delete(); part.delete(); refresh() } } }
  setContentView(ScrollView(this).apply { layoutDirection = View.LAYOUT_DIRECTION_RTL; setBackgroundColor(Color.rgb(14, 17, 22)); fitsSystemWindows = true
   addView(LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(p, p, p, p)
    addView(label(22f).apply { text = "تجربة NPU · Ultra" })
    addView(label(14f).apply { text = "يقرأ مقطع كلام إنجليزي موجود داخل التطبيق على شريحة الذكاء في جوالك، ويحسب السرعة والأخطاء. ينزّل النموذج مرة وحدة (1.25 GB، الأفضل على الواي فاي). بعدها انسخ النتيجة وأرسلها." })
    addView(go); addView(bar); addView(status); addView(result); addView(copy); addView(delete) }) })
  result.text = saved?.getCharSequence("result") ?: ""
  copy.isEnabled = result.text.isNotEmpty()
  refresh()
 }
 override fun onSaveInstanceState(out: Bundle) { super.onSaveInstanceState(out); out.putCharSequence("result", result.text) }
 private val part get() = File(filesDir, "encoder.part")
 private fun refresh() { go.text = if (model.length() == bytes) "ابدأ التجربة" else if (part.length() > 0) "متابعة التنزيل ثم التجربة" else "نزّل وابدأ"; go.isEnabled = !busy; delete.isEnabled = !busy && (model.exists() || part.exists()) }
 private fun say(text: String, progress: Int = -1) = runOnUiThread { status.text = text; if (progress >= 0) bar.progress = progress }

 private fun start() {
  if (Build.SOC_MODEL.uppercase() != "SM8550" && !Build.SOC_MODEL.uppercase().startsWith("SM8550")) {
   result.text = "شريحة جوالك ${Build.SOC_MODEL}، وهذي التجربة مبنية لشريحة SM8550 فقط (Snapdragon 8 Gen 2)."; copy.isEnabled = true; return }
  busy = true; refresh(); result.text = ""; window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
  thread {
   val log = StringBuilder()
   try { fetch(); test(log); say("خلصت التجربة. انسخ النتيجة وأرسلها.", 1000) }
   catch (e: Throwable) { log.appendLine("توقفت: ${e.javaClass.simpleName}: ${e.message}").appendLine(e.stackTrace.take(6).joinToString("\n")); say(if (e is IOException) "انقطع التنزيل. اضغط متابعة." else "ما اشتغلت. انسخ النتيجة وأرسلها.") }
   runOnUiThread { busy = false; window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); result.text = log; copy.isEnabled = log.isNotEmpty(); refresh() }
  }
 }

 private fun fetch() {
  if (model.length() == bytes) return
  model.delete()
  check(filesDir.usableSpace + part.length() > bytes + 300_000_000) { "المساحة ما تكفي. التجربة تحتاج 1.6 GB فاضية." }
  if (part.length() > bytes) part.delete()
  if (part.length() < bytes) {
   val c = URL(url).openConnection() as HttpURLConnection
   c.connectTimeout = 20_000; c.readTimeout = 45_000; val have = part.length(); if (have > 0) c.setRequestProperty("Range", "bytes=$have-")
   val code = c.responseCode; check(code == 200 || code == 206) { "HTTP $code" }
   var done = if (code == 206) have else 0L
   c.inputStream.use { i -> FileOutputStream(part, code == 206).use { o -> val b = ByteArray(1 shl 18); var shown = 0L
    while (true) { val n = i.read(b); if (n < 0) break; o.write(b, 0, n); done += n; if (done - shown > 4_000_000) { shown = done; say("تنزيل · ${done / 1_000_000} من ${bytes / 1_000_000} MB", (done * 1000 / bytes).toInt()) } } } }
   if (part.length() < bytes) throw IOException("ناقص")
  }
  say("التحقق من الملف")
  val d = MessageDigest.getInstance("SHA-256"); part.inputStream().use { i -> val b = ByteArray(1 shl 20); while (true) { val n = i.read(b); if (n < 0) break; d.update(b, 0, n) } }
  if (d.digest().joinToString("") { "%02x".format(it) } != sha) { part.delete(); error("الملف تالف. نزّله من جديد.") }
  check(part.renameTo(model))
 }

 private fun asset(name: String) = assets.open(name).use { it.readBytes() }
 private fun copyAsset(name: String) = File(cacheDir, name).also { f -> if (!f.exists()) assets.open(name).use { i -> f.outputStream().use { i.copyTo(it) } } }.path
 private fun memory() = File("/proc/self/status").readLines().filter { it.startsWith("VmHWM") || it.startsWith("RssAnon") }.joinToString(" · ") { l -> l.substringBefore(':') + " " + (l.filter { it.isDigit() }.toLong() / 1024) + " MB" } + " · PSS ${Debug.getPss() / 1024} MB"
 private fun f(x: Double, digits: Int = 1) = String.format(Locale.US, "%.${digits}f", x)

 private fun test(log: StringBuilder) {
  val pm = getSystemService(PowerManager::class.java)
  log.appendLine("${Build.MODEL} · ${Build.SOC_MODEL} · Android ${Build.VERSION.RELEASE} · حرارة ${pm.currentThermalStatus}")
  val pcm = ByteBuffer.wrap(asset("speech.pcm16")).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().let { s -> FloatArray(s.remaining()) { s.get() / 32768f } }
  val seconds = pcm.size / 16000.0
  val reference = String(asset("speech.txt")); val vocab = String(asset("vocab.txt")).split('\n')
  val libs = applicationInfo.nativeLibraryDir
  Os.setenv("ADSP_LIBRARY_PATH", "$libs;/odm/lib/rfsa/adsp;/vendor/lib/rfsa/adsp;/vendor/dsp/cdsp;/vendor/dsp;/system/lib/rfsa/adsp", true)
  Os.setenv("LD_LIBRARY_PATH", libs, true)
  say("تحميل النموذج على الشريحة", 0)
  val env = Environment.create(mapOf(Environment.Option.DispatchLibraryDir to libs, Environment.Option.CompilerPluginLibraryDir to libs))
  log.appendLine("المتاح: ${env.getAvailableAccelerators()}")
  val key = "serving_default"
  val cpu = CompiledModel.Options(Accelerator.CPU).apply { cpuOptions = CompiledModel.CpuOptions(numThreads = 4) }
  val one = CompiledModel.Options(Accelerator.CPU).apply { cpuOptions = CompiledModel.CpuOptions(numThreads = 1) }
  var t = SystemClock.elapsedRealtimeNanos(); fun lap(): Double { val n = SystemClock.elapsedRealtimeNanos(); return ((n - t) / 1e6).also { t = n } }
  val encoder = CompiledModel.create(model.path, CompiledModel.Options(Accelerator.NPU).apply { qualcommOptions = CompiledModel.QualcommOptions(htpPerformanceMode = CompiledModel.QualcommOptions.HtpPerformanceMode.BURST) }, env)
  log.appendLine("تحميل النموذج: ${f(lap() / 1000)} ث")
  val mel = CompiledModel.create(copyAsset("mel_30s.tflite"), cpu, env); val small = CompiledModel.create(copyAsset("decoder_i8.tflite"), one, env)
  val mi = listOf("audio", "n_valid").associateWith { mel.createInputBuffer(it, key) }; val mo = listOf("features", "frame_mask", "mel_mask").associateWith { mel.createOutputBuffer(it, key) }
  val ei = listOf("features", "mel_mask").associateWith { encoder.createInputBuffer(it, key) }; val eo = mapOf("enc" to encoder.createOutputBuffer("enc", key))
  val pi = listOf("c", "h", "token").associateWith { small.createInputBuffer(it, "predict") }; val po = listOf("c_out", "dec_out", "h_out").associateWith { small.createOutputBuffer(it, "predict") }
  val ji = listOf("dec_out", "enc_frame").associateWith { small.createInputBuffer(it, "joint") }; val jo = mapOf("logits" to small.createOutputBuffer("logits", "joint"))
  val decoder = object : Reading.Decoder {
   var c = FloatArray(1280); var h = FloatArray(1280); val row = FloatArray(640)
   override fun predict(token: Int) {
    if (token < 0) { c = FloatArray(1280); h = FloatArray(1280) }
    pi.getValue("c").writeFloat(c); pi.getValue("h").writeFloat(h); pi.getValue("token").writeInt(intArrayOf(if (token < 0) 8192 else token))
    small.run(pi, po, "predict"); c = po.getValue("c_out").readFloat(); h = po.getValue("h_out").readFloat(); ji.getValue("dec_out").writeFloat(po.getValue("dec_out").readFloat())
   }
   override fun joint(encoded: FloatArray, frame: Int): FloatArray { System.arraycopy(encoded, frame * 640, row, 0, 640); ji.getValue("enc_frame").writeFloat(row); small.run(ji, jo, "joint"); return jo.getValue("logits").readFloat() }
  }
  val windows = Reading.windows(pcm); val audio = FloatArray(480_000)
  val times = DoubleArray(3) // mel, NPU, decoder
  fun window(w: IntRange): String {
   audio.fill(0f); System.arraycopy(pcm, w.first, audio, 0, w.last + 1 - w.first)
   lap(); mi.getValue("audio").writeFloat(audio); mi.getValue("n_valid").writeInt(intArrayOf(w.last + 1 - w.first)); mel.run(mi, mo, key)
   val frames = mo.getValue("frame_mask").readFloat().count { it > 0.5f }
   ei.getValue("features").writeFloat(mo.getValue("features").readFloat()); ei.getValue("mel_mask").writeFloat(mo.getValue("mel_mask").readFloat()); times[0] += lap()
   encoder.run(ei, eo, key); val out = eo.getValue("enc").readFloat(); times[1] += lap()
   check(out.all { it.isFinite() }) { "أرقام غير صالحة من الشريحة" }
   return Reading.text(Reading.decode(out, frames, decoder), vocab).also { times[2] += lap() }
  }
  var last = ""
  for (pass in 1..3) {
   times.fill(0.0); val texts = windows.mapIndexed { i, w -> say("قراءة $pass من 3 · مقطع ${i + 1}/${windows.size}", (pass * 100 - 100 + i * 100 / windows.size)); window(w) }
   last = texts.joinToString(" "); val all = times.sum() / 1000
   log.appendLine("القراءة $pass: ${f(seconds)} ث من الكلام في ${f(all, 2)} ث = أسرع من الوقت الحقيقي ${f(seconds / all)} مرة (الشريحة ${f(times[1] / windows.size, 0)} ms لكل مقطع، تجهيز ${f(times[0] / windows.size, 0)}، كتابة ${f(times[2] / windows.size, 0)})")
  }
  log.appendLine("الأخطاء: ${f(Reading.wer(reference, last), 2)}% من ${Reading.words(reference).size} كلمة")
  // Does it hold? The same clip for two minutes without a break.
  val started = SystemClock.elapsedRealtime(); var count = 0; var early = 0.0; var late = 0.0
  while (SystemClock.elapsedRealtime() - started < 120_000) { times.fill(0.0); for (w in windows) window(w); count++; if (count == 1) early = times.sum(); late = times.sum(); val s = (SystemClock.elapsedRealtime() - started) / 1000; say("ثبات السرعة · $s من 120 ث", 300 + (s * 700 / 120).toInt()) }
  log.appendLine("دقيقتين متواصلة: قرأ ${f(count * seconds / 60)} دقيقة، من ${f(seconds * 1000 / early)} إلى ${f(seconds * 1000 / late)} مرة، الحرارة ${pm.currentThermalStatus}")
  log.appendLine("الذاكرة: ${memory()}").appendLine().appendLine(last.take(400))
  (mi.values + mo.values + ei.values + eo.values + pi.values + po.values + ji.values + jo.values).forEach { it.close() }
  encoder.close(); mel.close(); small.close(); env.close()
 }
}
