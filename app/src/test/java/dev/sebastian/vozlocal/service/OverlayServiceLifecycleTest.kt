package dev.sebastian.vozlocal.service

import android.app.Application
import android.content.Context
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.FrameLayout
import dev.sebastian.vozlocal.data.model.DictionaryWord
import dev.sebastian.vozlocal.data.repository.DictationRepository
import dev.sebastian.vozlocal.polish.TextPolishEngine.CleanupMode
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercise service entrypoints without initializing a native ASR engine or opening a microphone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OverlayServiceLifecycleTest {
    private fun set(service: DictationAccessibilityService, name: String, value: Any?) {
        service.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(service, value)
    }

    private fun get(service: DictationAccessibilityService, name: String): Any? =
        service.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(service)

    @Test fun interruptHidesOverlayAndCancelsTimerAndProcessing() {
        val service = Robolectric.buildService(DictationAccessibilityService::class.java).get()
        val overlay = FrameLayout(service).apply { visibility = View.VISIBLE }
        val timer = Job()
        val processing = Job()
        set(service, "floatingView", overlay)
        set(service, "timerJob", timer)
        set(service, "processingJob", processing)
        set(service, "isRecording", true)

        service.onInterrupt()

        assertEquals(View.GONE, overlay.visibility)
        assertTrue(timer.isCancelled)
        assertTrue(processing.isCancelled)
        assertEquals(false, get(service, "isRecording"))
    }

    @Test fun windowEventWithoutEligibleInputHidesPreviouslyVisibleOverlay() {
        val service = Robolectric.buildService(DictationAccessibilityService::class.java).get()
        val overlay = FrameLayout(service).apply { visibility = View.VISIBLE }
        set(service, "floatingView", overlay)
        val event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_WINDOWS_CHANGED)
        // A keyboard package event is not evidence of an eligible app editor.
        event.packageName = "com.example.keyboard"
        service.onAccessibilityEvent(event)
        assertEquals(View.GONE, overlay.visibility)
        assertNull(get(service, "currentTarget"))
    }

    @Test fun staleTapWithoutWindowsCannotStartRecording() {
        val service = Robolectric.buildService(DictationAccessibilityService::class.java).get()
        service.javaClass.getDeclaredMethod("toggleDictation").apply { isAccessible = true }.invoke(service)
        assertEquals(false, get(service, "isRecording"))
        assertEquals(false, get(service, "ownsRecorderSession"))
        assertNull(get(service, "activeSession"))
    }

    @Test fun staleResultWithoutWindowsCannotInsert() {
        val service = Robolectric.buildService(DictationAccessibilityService::class.java).get()
        val original = AccessibilityTarget("com.example.notes", 12, true, true, false, false, "view:editor")
        val inserted = service.javaClass.getDeclaredMethod(
            "pasteTextToActiveInput", AccessibilityTarget::class.java, String::class.java
        ).apply { isAccessible = true }.invoke(service, original, "Dictated text")
        assertEquals(false, inserted)
    }

    @Test fun interruptDetachesAttachedOverlayView() {
        val service = Robolectric.buildService(DictationAccessibilityService::class.java).get()
        val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val overlay = FrameLayout(service).apply { visibility = View.VISIBLE }
        val params = WindowManager.LayoutParams(
            100,
            100,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            android.graphics.PixelFormat.TRANSLUCENT
        )
        windowManager.addView(overlay, params)
        set(service, "windowManager", windowManager)
        set(service, "floatingView", overlay)
        set(service, "floatingLayoutParams", params)
        set(service, "isOverlayAttached", true)

        service.onInterrupt()

        assertEquals(View.GONE, overlay.visibility)
        assertEquals(false, get(service, "isOverlayAttached"))
        assertFalse(overlay.isAttachedToWindow)
    }

    @Test fun requestDisableServiceCancelsRecordingDetachesOverlayAndClearsRunningState() {
        val companionField = DictationAccessibilityService::class.java.getDeclaredField("activeInstance")
            .apply { isAccessible = true }
        companionField.set(null, null)
        assertFalse(DictationAccessibilityService.requestDisableService())

        val service = Robolectric.buildService(DictationAccessibilityService::class.java).get()
        val windowManager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val overlay = FrameLayout(service).apply { visibility = View.VISIBLE }
        val params = WindowManager.LayoutParams(
            100,
            100,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            android.graphics.PixelFormat.TRANSLUCENT
        )
        windowManager.addView(overlay, params)
        val timer = Job()
        val processing = Job()
        set(service, "windowManager", windowManager)
        set(service, "floatingView", overlay)
        set(service, "floatingLayoutParams", params)
        set(service, "isOverlayAttached", true)
        set(service, "timerJob", timer)
        set(service, "processingJob", processing)
        set(service, "isRecording", true)

        companionField.set(null, java.lang.ref.WeakReference(service))
        val stateFlow = DictationAccessibilityService::class.java.getDeclaredField("_isServiceRunning")
            .apply { isAccessible = true }
            .get(null) as kotlinx.coroutines.flow.MutableStateFlow<Boolean>
        stateFlow.value = true

        assertTrue(DictationAccessibilityService.requestDisableService())
        assertFalse(DictationAccessibilityService.isRunning())
        assertEquals(false, get(service, "isRecording"))
        assertEquals(false, get(service, "isOverlayAttached"))
        assertEquals(View.GONE, overlay.visibility)
        assertTrue(timer.isCancelled)
        assertTrue(processing.isCancelled)
    }

    @Test fun overlayPostProcessAndPersistRespectSettingsAndRecordSampleDurationStats() = runBlocking {
        val service = Robolectric.buildService(DictationAccessibilityService::class.java).get()
        val repository = DictationRepository(service.applicationContext)
        repository.clearHistory()
        repository.clearStats()
        repository.saveLanguage("en")
        repository.insertWord(DictionaryWord(word = "BAR", replacement = "foo"))
        set(service, "repository", repository)

        // With applyDictionary = false and CleanupMode.MINIMAL, neither dictionary replacement nor filler removal runs
        val processedMinimalNoDict = service.postProcessOverlayText(
            rawText = "um foo hello",
            smartPunctuation = true,
            autoCapitalize = true,
            applyDictionary = false,
            useAiPolisher = true,
            cleanupMode = CleanupMode.MINIMAL,
            modelId = "whisper_small"
        )
        assertEquals("Um foo hello.", processedMinimalNoDict)

        // With applyDictionary = true and CleanupMode.BALANCED, both dictionary replacement and filler removal apply
        val processedBalancedWithDict = service.postProcessOverlayText(
            rawText = "um foo hello",
            smartPunctuation = true,
            autoCapitalize = true,
            applyDictionary = true,
            useAiPolisher = true,
            cleanupMode = CleanupMode.BALANCED,
            modelId = "whisper_small"
        )
        assertEquals("BAR hello.", processedBalancedWithDict)

        // Sample-based audio duration (3s for 48,000 samples @ 16kHz) records both history and dictation stats
        val sampleDurationSec = (48_000 / 16_000).coerceAtLeast(1)
        service.persistOverlayResult(
            processedText = "One two three four five six.",
            audioDurationSec = sampleDurationSec,
            modelName = "Whisper Small"
        )

        val history = repository.getAllHistoryForExport()
        assertEquals(1, history.size)
        assertEquals(3, history.single().durationSec)
        assertEquals("One two three four five six.", history.single().text)

        val stats = repository.allStats.first()
        assertEquals(1, stats.size)
        assertEquals(6, stats.single().wordCount)
        assertEquals(3, stats.single().durationSec)
        assertEquals(120f, stats.single().wpm, 0.01f)

        repository.clearHistory()
        repository.clearStats()
        repository.getWordsList().forEach { repository.deleteWordById(it.id) }
    }
}
