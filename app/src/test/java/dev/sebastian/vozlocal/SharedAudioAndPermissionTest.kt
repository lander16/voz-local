package dev.sebastian.vozlocal

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Looper
import android.provider.OpenableColumns
import androidx.test.core.app.ApplicationProvider
import dev.sebastian.vozlocal.audio.AudioRecorder
import dev.sebastian.vozlocal.data.repository.DictationRepository
import dev.sebastian.vozlocal.ui.viewmodel.MainViewModel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SharedAudioAndPermissionTest {

    @Test
    fun actionSendAudioDoesNotPromptForMicrophonePermissionOnLaunch() {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "audio/mpeg"
            putExtra(Intent.EXTRA_STREAM, Uri.parse("content://dev.sebastian.vozlocal.test/audio/note.mp3"))
        }
        val controller = Robolectric.buildActivity(MainActivity::class.java, shareIntent).setup()
        val activity = controller.get()
        val shadowActivity = Shadows.shadowOf(activity)
        val requested = shadowActivity.lastRequestedPermission
        assertNull(
            "Launching via ACTION_SEND audio/* must defer RECORD_AUDIO permission request",
            requested
        )
    }

    @Test
    fun normalLaunchRequestsMicrophonePermissionWhenNotGranted() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        val shadowActivity = Shadows.shadowOf(activity)
        val requested = shadowActivity.lastRequestedPermission
        assertTrue(
            "Normal launch without RECORD_AUDIO permission must request RECORD_AUDIO",
            requested?.requestedPermissions?.contains(Manifest.permission.RECORD_AUDIO) == true
        )
    }

    @Test
    fun setSharedAudioHandlesMissingColumnsEmptyCursorSecurityExceptionAndStaleUpdatesOffMainThread() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val authority = "dev.sebastian.vozlocal.sharedtest"
        val slowUri = Uri.parse("content://$authority/slow")
        val fastUri = Uri.parse("content://$authority/fast")
        val emptyUri = Uri.parse("content://$authority/empty")
        val missingColsUri = Uri.parse("content://$authority/missing_cols")
        val revokedUri = Uri.parse("content://$authority/revoked")

        val slowStarted = CountDownLatch(1)
        val releaseSlow = CountDownLatch(1)

        val provider = object : ContentProvider() {
            override fun onCreate() = true
            override fun query(
                uri: Uri,
                projection: Array<out String>?,
                selection: String?,
                selectionArgs: Array<out String>?,
                sortOrder: String?
            ): Cursor {
                return when (uri) {
                    slowUri -> {
                        slowStarted.countDown()
                        releaseSlow.await(5, TimeUnit.SECONDS)
                        MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
                            addRow(arrayOf<Any>("stale_old.mp3", 1234L))
                        }
                    }
                    fastUri -> MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)).apply {
                        addRow(arrayOf<Any>("fresh_note.m4a", 2048L))
                    }
                    emptyUri -> MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
                    missingColsUri -> MatrixCursor(arrayOf("unrelated_column")).apply {
                        addRow(arrayOf("ignored"))
                    }
                    revokedUri -> throw SecurityException("Permission revoked")
                    else -> MatrixCursor(emptyArray())
                }
            }

            override fun getType(uri: Uri) = "audio/*"
            override fun insert(uri: Uri, values: ContentValues?) = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
        }
        provider.onCreate()
        Shadows.shadowOf(context.contentResolver)
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(authority, provider)

        val viewModel = MainViewModel(DictationRepository(context), AudioRecorder())

        // 1. Stale query must not overwrite a newer shared audio URI
        viewModel.setSharedAudio(context, slowUri)
        assertTrue(slowStarted.await(3, TimeUnit.SECONDS))
        viewModel.setSharedAudio(context, fastUri)
        withTimeout(3_000) {
            while (viewModel.sharedAudioName.value != "fresh_note.m4a") {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                kotlinx.coroutines.delay(10)
            }
        }
        releaseSlow.countDown()
        kotlinx.coroutines.delay(100)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("fresh_note.m4a", viewModel.sharedAudioName.value)
        assertEquals("2.0 KB", viewModel.sharedAudioSize.value)

        // 2. Empty cursor resets safely to defaults
        viewModel.setSharedAudio(context, emptyUri)
        kotlinx.coroutines.delay(100)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(context.getString(R.string.shared_audio_default_name), viewModel.sharedAudioName.value)
        assertEquals(context.getString(R.string.shared_audio_unknown_size), viewModel.sharedAudioSize.value)

        // 3. Cursor missing OpenableColumns does not throw -1 column error
        viewModel.setSharedAudio(context, missingColsUri)
        kotlinx.coroutines.delay(100)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(context.getString(R.string.shared_audio_default_name), viewModel.sharedAudioName.value)
        assertEquals(context.getString(R.string.shared_audio_unknown_size), viewModel.sharedAudioSize.value)

        // 4. Expired URI permission surfaces localized re-pick message
        viewModel.setSharedAudio(context, revokedUri)
        withTimeout(3_000) {
            while (viewModel.sharedStatusText.value != context.getString(R.string.shared_audio_permission_expired)) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                kotlinx.coroutines.delay(10)
            }
        }
    }
}
