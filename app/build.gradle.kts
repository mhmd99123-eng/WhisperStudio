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
  versionCode = 10
  versionName = "2.6.0"
  ndk { abiFilters += "arm64-v8a" }
  externalNativeBuild { cmake { arguments += listOf("-DWHISPER_VULKAN=ON", "-DANDROID_STL=c++_shared", "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON"); cppFlags += "-std=c++17" } }
 }
 buildFeatures { compose = true }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 kotlinOptions { jvmTarget = "17" }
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
  release { isMinifyEnabled = false }
 }
 packaging { jniLibs { useLegacyPackaging = false } }
 // Models are memory-mapped/copied as is; compressing them only slows the build and install.
 androidResources { noCompress += listOf("bin") }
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
 testImplementation("junit:junit:4.13.2")
}


val speechDetectionAssets = layout.buildDirectory.dir("generated/studio-vad-assets")
val prepareSpeechDetection by tasks.registering {
 val revision = "9ffd54a1e1ee413ddf265af9913beaf518d1639b"
 val expectedHash = "29940d98d42b91fbd05ce489f3ecf7c72f0a42f027e4875919a28fb4c04ea2cf"
 val model = speechDetectionAssets.map { it.file("silero-v5.1.2.bin") }
 inputs.property("revision", revision)
 inputs.property("sha256", expectedHash)
 outputs.file(model)
 doLast {
  val destination = model.get().asFile
  val connection = URI("https://huggingface.co/ggml-org/whisper-vad/resolve/$revision/ggml-silero-v5.1.2.bin").toURL().openConnection()
  connection.connectTimeout = 20_000
  connection.readTimeout = 30_000
  val bytes = connection.getInputStream().use { it.readNBytes(900_000) }
  val actualHash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
  check(actualHash == expectedHash) { "Silero VAD model checksum mismatch" }
  destination.parentFile.mkdirs()
  destination.writeBytes(bytes)
 }
}
// Full-precision multilingual Small, shipped inside the APK so the app works on first launch.
val bundledModelAssets = layout.buildDirectory.dir("generated/studio-model-assets")
val prepareBundledModel by tasks.registering {
 val revision = "5359861c739e955e79d9a303bcbc70fb988958b1"
 val expectedHash = "1be3a9b2063867b937e64e2ec7483364a79917e157fa98c5d94b5c1fffea987b"
 val model = bundledModelAssets.map { it.file("models/ggml-small.bin") }
 inputs.property("revision", revision)
 inputs.property("sha256", expectedHash)
 outputs.file(model)
 doLast {
  val destination = model.get().asFile
  destination.parentFile.mkdirs()
  val partial = File(destination.path + ".part")
  val digest = MessageDigest.getInstance("SHA-256")
  val connection = URI("https://huggingface.co/ggerganov/whisper.cpp/resolve/$revision/ggml-small.bin").toURL().openConnection()
  connection.connectTimeout = 30_000
  connection.readTimeout = 60_000
  connection.getInputStream().use { input -> partial.outputStream().buffered(1 shl 20).use { output ->
   val buffer = ByteArray(1 shl 20)
   while (true) { val n = input.read(buffer); if (n < 0) break; output.write(buffer, 0, n); digest.update(buffer, 0, n) }
  } }
  val actualHash = digest.digest().joinToString("") { "%02x".format(it) }
  check(actualHash == expectedHash) { "Bundled model checksum mismatch: $actualHash" }
  check(partial.renameTo(destination))
 }
}
android.sourceSets.getByName("main").assets.srcDir(speechDetectionAssets)
android.sourceSets.getByName("main").assets.srcDir(bundledModelAssets)
tasks.named("preBuild") { dependsOn(prepareSpeechDetection, prepareBundledModel) }
