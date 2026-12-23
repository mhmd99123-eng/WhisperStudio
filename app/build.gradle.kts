plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
 namespace = "com.whisperstudio.npu"
 compileSdk = 35
 defaultConfig { applicationId = "com.whisperstudio.npu"; minSdk = 31; targetSdk = 35; versionCode = 1; versionName = "1.0"; ndk { abiFilters += "arm64-v8a" } }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17); freeCompilerArgs.add("-Xskip-metadata-version-check") } }
 signingConfigs { getByName("debug") { storeFile = file("debug.keystore"); storePassword = "android"; keyAlias = "androiddebugkey"; keyPassword = "android" } }
 buildTypes { release { isMinifyEnabled = false; signingConfig = signingConfigs.getByName("debug") } }
 // The chip opens its own library (Skel) as a file, so the libraries are unpacked at install.
 packaging { jniLibs { useLegacyPackaging = true
  // Only Hexagon v73 (Snapdragon 8 Gen 2).
  excludes += listOf("V66", "V68", "V69", "V75", "V79", "V81").flatMap { v -> listOf("**/libQnnHtp${v}*.so", "**/libQnnDsp${v}*.so") } + listOf("**/libQnnDsp.so", "**/libQnnGpu.so") } }
 androidResources { noCompress += listOf("tflite", "pcm16") }
}
dependencies {
 implementation("com.google.ai.edge.litert:litert:2.3.0")
 implementation("com.google.ai.edge.litert:litert-npu-runtime-qualcomm:2.3.0")
 implementation("com.qualcomm.qti:qnn-runtime:2.50.0") // the version the encoder was compiled with
}
