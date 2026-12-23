import java.util.zip.ZipFile
import java.net.URI
import java.security.MessageDigest

plugins { id("com.android.application"); id("org.jetbrains.kotlin.android"); id("org.jetbrains.kotlin.plugin.compose") }
android {
 namespace = "com.whisperstudio"
 compileSdk = 35
 ndkVersion = "27.2.12479018"
 defaultConfig {
  applicationId = "com.whisperstudio"
  manifestPlaceholders["studioLabel"] = "WhisperStudio"
  minSdk = 31
  targetSdk = 35
  versionCode = 58
  versionName = "2.36.0"
  ndk { abiFilters += "arm64-v8a" }
  externalNativeBuild { cmake { arguments += listOf("-DWHISPER_VULKAN=OFF", "-DANDROID_STL=c++_shared", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"); cppFlags += "-std=c++17" } }
 }
 buildFeatures { compose = true }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
 externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
 // One fixed debug key for every build (CI runners otherwise generate a new one each
 // time, and Android refuses to install an update signed with a different key).
 // This is a debug key with the standard "android" password, not a store release key.
 signingConfigs {
  getByName("debug") {
   storeFile = file("debug.keystore")
   storePassword = "android"
   keyAlias = "androiddebugkey"
   keyPassword = "android"
  }
 }
 buildTypes {
  debug {
   signingConfig = signingConfigs.getByName("debug")
   // Allows a signed preview to coexist if the previous signing key is unavailable.
   if (providers.gradleProperty("studioParallelInstall").orNull == "true") {
    applicationIdSuffix = ".next"
    manifestPlaceholders["studioLabel"] = "WhisperStudio Next"
   }
  }
  // The published APK: not debuggable (faster interface), signed with the same key so it
  // installs over a debug build.
  release { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("debug") }
 }
 // Unpacked at install: the NPU opens its own library (libQnnHtpV73Skel.so) as a file.
 packaging { jniLibs {
  useLegacyPackaging = true
  // Only Hexagon v73 (Snapdragon 8 Gen 2), the chip NpuEncoder's model is compiled for.
  excludes += listOf("V66", "V68", "V69", "V75", "V79", "V81").flatMap { v -> listOf("**/libQnnHtp$v*.so", "**/libQnnDsp$v*.so") } + listOf("**/libQnnDsp.so", "**/libQnnGpu.so")
 } }
 // Models are memory-mapped/copied as is; compressing them only slows the build and install.
 androidResources { noCompress += listOf("bin", "onnx") }
}
dependencies {
 implementation(platform("androidx.compose:compose-bom:2025.04.01"))
 implementation("androidx.activity:activity-compose:1.10.1")
 implementation("androidx.compose.material3:material3")
 implementation("androidx.compose.material:material-icons-core")
 implementation("androidx.compose.ui:ui-tooling-preview")
 debugImplementation("androidx.compose.ui:ui-tooling")
 implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.0")
 implementation("androidx.core:core-ktx:1.16.0")
 implementation("androidx.media3:media3-exoplayer:1.6.1")
 implementation("androidx.media3:media3-ui:1.6.1")
 implementation("androidx.media3:media3-transformer:1.6.1")
 implementation("androidx.media3:media3-effect:1.6.1")
 implementation("androidx.media3:media3-common:1.6.1")
 implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
 // Parakeet Ultra's encoder on the NPU (NpuEncoder): LiteRT, its Qualcomm part, and Qualcomm's
 // runtime in the version the encoder was compiled with.
 implementation("com.google.ai.edge.litert:litert:2.3.0")
 implementation("com.google.ai.edge.litert:litert-npu-runtime-qualcomm:2.3.0")
 implementation("com.qualcomm.qti:qnn-runtime:2.50.0")
 testImplementation("junit:junit:4.13.2")
}


val speechDetectionAssets = layout.buildDirectory.dir("generated/studio-vad-assets")
val prepareSpeechDetection by tasks.registering {
 val revision = "9ffd54a1e1ee413ddf265af9913beaf518d1639b"
 // Silero VAD v6.2.0: far fewer false detections in noise than v5 (same size and format).
 val expectedHash = "2aa269b785eeb53a82983a20501ddf7c1d9c48e33ab63a41391ac6c9f7fb6987"
 val model = speechDetectionAssets.map { it.file("silero-v6.2.0.bin") }
 inputs.property("revision", revision)
 inputs.property("sha256", expectedHash)
 outputs.file(model)
 doLast {
  val destination = model.get().asFile
  val connection = URI("https://huggingface.co/ggml-org/whisper-vad/resolve/$revision/ggml-silero-v6.2.0.bin").toURL().openConnection()
  connection.connectTimeout = 20_000
  connection.readTimeout = 30_000
  val bytes = connection.getInputStream().use { it.readNBytes(900_000) }
  val actualHash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
  check(actualHash == expectedHash) { "Silero VAD model checksum mismatch: $actualHash" }
  destination.parentFile.mkdirs()
  destination.writeBytes(bytes)
 }
}
// ---------------------------------------------------------------------------
// Speaker diarization and AI noise reduction: sherpa-onnx (Apache-2.0) runtime
// plus its published ONNX models. Files with a known SHA-256 are verified;
// the others print their hash in the build log.
fun fetchVerified(url: String, destination: File, expected: String, log: org.gradle.api.logging.Logger) {
 destination.parentFile.mkdirs()
 val partial = File(destination.path + ".part")
 val digest = MessageDigest.getInstance("SHA-256")
 var tries = 0
 while (true) {
  try {
   val connection = URI(url).toURL().openConnection()
   connection.connectTimeout = 30_000; connection.readTimeout = 60_000
   connection.getInputStream().use { input -> partial.outputStream().buffered(1 shl 20).use { output ->
    val buffer = ByteArray(1 shl 20)
    while (true) { val n = input.read(buffer); if (n < 0) break; output.write(buffer, 0, n); digest.update(buffer, 0, n) }
   } }
   break
  } catch (e: java.io.IOException) { digest.reset(); if (++tries >= 3) throw e; Thread.sleep(3000L * tries) }
 }
 val actual = digest.digest().joinToString("") { "%02x".format(it) }
 if (expected.isNotBlank()) check(actual == expected) { "Checksum mismatch for $url: $actual" }
 else log.lifecycle("sha256 ${destination.name} = $actual (${partial.length()} bytes)")
 destination.delete(); check(partial.renameTo(destination))
}
fun untar(archive: File, into: File) {
 into.mkdirs()
 val process = ProcessBuilder("tar", "xjf", archive.absolutePath, "-C", into.absolutePath).redirectErrorStream(true).start()
 val output = process.inputStream.bufferedReader().readText()
 check(process.waitFor() == 0) { "tar failed: $output" }
}
// Built from this commit by .github/workflows/sherpa-android.yml: Cohere Transcribe 2 Nano is
// newer than sherpa-onnx's last release. SHA-256 printed by that workflow.
val sherpaCommit = "37c91a1"
val sherpaSha256 = "c146fe9dbeb3ea5cdf2812782f386cad15e021d10fef47a43b662bd71b2e4bd9"
val sherpaArchive = "sherpa-onnx-$sherpaCommit-android-arm64.tar.bz2"
val speechModelAssets = layout.buildDirectory.dir("generated/studio-speech-assets")
val prepareSpeechModels by tasks.registering {
 val release = "https://github.com/k2-fsa/sherpa-onnx/releases/download"
 inputs.property("models", "pyannote-3.0|wespeaker-CAM++|dpdfnet2|dpdfnet2_48khz_hr")
 outputs.dir(speechModelAssets)
 doLast {
  val out = speechModelAssets.get().asFile.resolve("speech")
  val work = temporaryDir
  val segmentation = File(work, "segmentation.tar.bz2")
  fetchVerified("$release/speaker-segmentation-models/sherpa-onnx-pyannote-segmentation-3-0.tar.bz2", segmentation,
   "24615ee884c897d9d2ba09bb4d30da6bb1b15e685065962db5b02e76e4996488", logger)
  untar(segmentation, File(work, "seg"))
  File(work, "seg/sherpa-onnx-pyannote-segmentation-3-0/model.onnx").copyTo(File(out, "segmentation.onnx"), overwrite = true)
  // Speaker embeddings (WeSpeaker CAM++, VoxCeleb: many languages and accents). sherpa-onnx
  // replaced this asset's bytes at the same URL on 2026-12-08 (no changelog entry found for why);
  // re-downloaded and checksummed by hand twice before pinning the new hash.
  fetchVerified("$release/speaker-recongition-models/wespeaker_en_voxceleb_CAM%2B%2B.onnx", File(out, "embedding.onnx"),
   "00eddc01af58afef93d870df1138e41711619b4b7c1c505b48106ee003daa833", logger)
  // DPDFNet speech enhancement: 16 kHz before recognition, 48 kHz for audio export.
  fetchVerified("$release/speech-enhancement-models/dpdfnet2.onnx", File(out, "denoise16k.onnx"),
   "ce35d6025fc71df0ef10d1540e1b7916837bbfe5f6896deb744508d2cad487a9", logger)
  fetchVerified("$release/speech-enhancement-models/dpdfnet2_48khz_hr.onnx", File(out, "denoise48k.onnx"),
   "0b399f8a58dc4d70d8cd97541f5c39869406145193b957d00a03b66070944928", logger)
 }
}
val sherpaLibraries = layout.buildDirectory.dir("generated/sherpa-jni")
val prepareSherpa by tasks.registering {
 inputs.property("commit", sherpaCommit)
 inputs.property("sha256", sherpaSha256)
 outputs.dir(sherpaLibraries)
 doLast {
  // CI puts the archive here first (with its token, so it also works in a private repository).
  val local = rootProject.file("libs/$sherpaArchive")
  val archive = File(temporaryDir, "sherpa-android.tar.bz2")
  fetchVerified(if (local.isFile) local.toURI().toString() else "https://github.com/mhmd99123-eng/WhisperStudio/releases/download/models/$sherpaArchive",
   archive, sherpaSha256, logger)
  val unpacked = File(temporaryDir, "unpacked").apply { deleteRecursively() }
  untar(archive, unpacked)
  val abi = unpacked.walkTopDown().first { it.isDirectory && it.name == "arm64-v8a" }
  val target = sherpaLibraries.get().asFile.resolve("arm64-v8a").apply { deleteRecursively(); mkdirs() }
  // libc++_shared.so comes from this app's own native build.
  abi.listFiles()!!.filter { it.extension == "so" && it.name != "libc++_shared.so" }.forEach {
   it.copyTo(File(target, it.name), overwrite = true); logger.lifecycle("sherpa-onnx: ${it.name} ${it.length()} bytes")
  }
  check(File(target, "libsherpa-onnx-jni.so").isFile) { "libsherpa-onnx-jni.so missing from $sherpaArchive" }
 }
}
android.sourceSets.getByName("main").assets.srcDir(speechDetectionAssets)
android.sourceSets.getByName("main").assets.srcDir(speechModelAssets)
android.sourceSets.getByName("main").jniLibs.srcDir(sherpaLibraries)
tasks.named("preBuild") { dependsOn(prepareSpeechDetection, prepareSpeechModels, prepareSherpa) }

// Moonshine's SDK uses ORT 1.23.2, while sherpa uses ORT 1.28.2. Keep each native dependency
// with its matching SONAME. Same-length dynstr names preserve ELF offsets and page alignment.
val moonshineOutput = layout.buildDirectory.dir("generated/moonshine")
val moonshineJar = moonshineOutput.map { it.file("classes.jar") }
val prepareMoonshine by tasks.registering {
 val source = "https://repo.maven.apache.org/maven2/ai/moonshine/moonshine-voice/0.1.6/moonshine-voice-0.1.6.aar"
 val sha = "65282ac1a1381ee99ecf1190f9059c9ef41684e8afb3fea90db8ca150865b52d"
 inputs.property("source",source)
 inputs.property("sha256",sha)
 outputs.dir(moonshineOutput)
 doLast {
  val archive = File(temporaryDir,"moonshine.aar")
  fetchVerified(source,archive,sha,logger)
  val out = moonshineOutput.get().asFile
  val libs = out.resolve("jni/arm64-v8a").apply { mkdirs() }
  val old = "libonnxruntime.so\u0000".toByteArray()
  val renamed = "libmoonort_123.so\u0000".toByteArray()
  check(old.size==renamed.size)
  ZipFile(archive).use { zip ->
   fun read(name: String) = zip.getInputStream(zip.getEntry(name)).use { it.readBytes() }
   File(out,"classes.jar").writeBytes(read("classes.jar"))
   for (name in listOf("libmoonshine-jni.so","libmoonshine.so","libonnxruntime.so")) {
    val bytes = read("jni/arm64-v8a/$name")
    var matches=0
    for (i in 0..bytes.size-old.size) if (bytes[i]==old[0] && old.indices.all { j -> bytes[i+j]==old[j] }) {
     renamed.copyInto(bytes,i);matches++
    }
    if(name!="libmoonshine-jni.so") check(matches>0) { "Moonshine ORT ABI changed" }
    File(libs,if(name=="libonnxruntime.so") "libmoonort_123.so" else name).writeBytes(bytes)
   }
  }
 }
}
android.sourceSets.getByName("main").jniLibs.srcDir(moonshineOutput.map { it.dir("jni") })
dependencies {
 implementation(files(moonshineJar).builtBy(prepareMoonshine))
 implementation("org.apache.commons:commons-compress:1.27.1")
}
tasks.named("preBuild") { dependsOn(prepareMoonshine) }
