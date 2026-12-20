package com.whisperstudio

import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.core.app.ActivityOptionsCompat
import app.cash.paparazzi.DeviceConfig
import app.cash.paparazzi.Paparazzi
import org.junit.Rule
import org.junit.Test

/** Screens rendered on the JVM (tools/screenshots, copied in by the Screenshots workflow only),
 * so changes to the interface can be looked at without a phone. Not part of the app build. */
class ScreensTest {
 @get:Rule val paparazzi = Paparazzi(deviceConfig = DeviceConfig.PIXEL_6_PRO.copy(locale = "ar"), theme = "android:Theme.Material.NoActionBar", maxPercentDifference = 100.0)

 private val registry = object : ActivityResultRegistryOwner {
  override val activityResultRegistry = object : ActivityResultRegistry() {
   override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {}
  }
 }

 private fun shot(name: String, content: @Composable () -> Unit) = paparazzi.snapshot(name) {
  MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF9EBBFF), secondary = Color(0xFF83D4BC), background = Color(0xFF10131C), surface = Color(0xFF181D29), surfaceVariant = Color(0xFF222838))) {
   CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl, LocalActivityResultRegistryOwner provides registry) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) { Box { content() } }
   }
  }
 }

 private val cues = listOf(
  Cue(startMs = 61_200, endMs = 63_900, text = "I told you not to come back here."),
  Cue(startMs = 64_300, endMs = 66_100, text = "Where were you last night?", doubt = listOf(2)),
  Cue(startMs = 67_000, endMs = 69_400, text = "It doesn't matter now.\nJust stay with me."),
  Cue(startMs = 72_800, endMs = 74_000, text = "Okay."),
 )
 private val model = "ggml-parakeet-ultra-q8_0.bin"
 private val empty = StudioState(selectedModel = model)
 private val opened = StudioState(uri = "content://demo/video.mp4", name = "Movie.2026.1080p.WEB-DL.DDP5.1.mkv", selectedModel = model)
 private val done = opened.copy(cues = cues, missed = listOf(Missed(70_100, 71_500, 80), Missed(90_000, 91_200, 30)))
 private val running = opened.copy(running = true, progress = 42, status = "التفريغ · Parakeet · 6 أنوية", cues = cues.take(2))

 @Test fun transcribeEmpty() = shot("transcribe_empty") { TranscribeScreen(empty, Modifier.fillMaxSize(), {}, {}, {}) }
 @Test fun transcribeOpened() = shot("transcribe_opened") { TranscribeScreen(opened, Modifier.fillMaxSize(), {}, {}, {}) }
 @Test fun transcribeRunning() = shot("transcribe_running") { TranscribeScreen(running, Modifier.fillMaxSize(), {}, {}, {}) }
 @Test fun transcribeDone() = shot("transcribe_done") { TranscribeScreen(done, Modifier.fillMaxSize(), {}, {}, {}) }
 @Test fun transcribeSmart() = shot("transcribe_smart") { TranscribeScreen(opened.copy(options = opened.options.copy(smart = true)), Modifier.fillMaxSize(), {}, {}, {}) }
 @Test fun models() = shot("models") { ModelsScreen(Modifier.fillMaxSize(), opened) }
 @Test fun settings() = shot("settings") { SettingsScreen(opened, Modifier.fillMaxSize(), {}) }
 @Test fun missedCard() = shot("missed_card") { MissedCard(done, done.missed.first(), left = 2, {}, {}, {}, {}, {}, {}) }
 @Test fun cueList() = shot("cue_list") { CueList(done, Modifier.fillMaxSize(), editable = false, onSelect = {}) }
}
