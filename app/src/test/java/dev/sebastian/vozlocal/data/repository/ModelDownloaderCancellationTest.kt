package dev.sebastian.vozlocal.data.repository

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import dev.sebastian.vozlocal.audio.AudioRecorder
import dev.sebastian.vozlocal.data.local.AppDatabase
import dev.sebastian.vozlocal.ui.viewmodel.MainViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ModelDownloaderCancellationTest {

    @Test
    fun cancellingDownloadAbortsOkHttpCallCleansPartFilesAndRethrowsCancellation() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val callStarted = CompletableDeferred<Unit>()
        val callCancelled = AtomicBoolean(false)
        val blockLatch = CountDownLatch(1)

        val blockingSource = object : ForwardingSource(Buffer().apply { write(ByteArray(1024)) }) {
            private var firstRead = true
            override fun read(sink: Buffer, byteCount: Long): Long {
                if (firstRead) {
                    firstRead = false
                    sink.write(ByteArray(1024))
                    callStarted.complete(Unit)
                    return 1024L
                }
                // Wait until cancelled or timed out
                blockLatch.await(10, TimeUnit.SECONDS)
                throw IOException("Call cancelled")
            }
        }.buffer()

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val call = chain.call()
                // Monitor call.isCanceled() in a listener-like poll on read
                val wrappedSource = object : ForwardingSource(blockingSource) {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        return super.read(sink, byteCount)
                    }
                }
                val body = object : ResponseBody() {
                    override fun contentType() = "application/octet-stream".toMediaType()
                    override fun contentLength() = 100_000_000L
                    override fun source(): BufferedSource = wrappedSource.buffer()
                }
                val checkCancel = Thread {
                    while (!call.isCanceled() && blockLatch.count > 0) {
                        try {
                            Thread.sleep(10)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                    if (call.isCanceled()) {
                        callCancelled.set(true)
                        blockLatch.countDown()
                    }
                }
                checkCancel.isDaemon = true
                checkCancel.start()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(body)
                    .build()
            }
            .build()

        val downloader = ModelDownloader(context, client)
        downloader.deleteVadModel()

        var caughtCancellation = false
        val job = launch(Dispatchers.IO) {
            try {
                downloader.downloadVadModel()
                fail("Expected CancellationException")
            } catch (e: CancellationException) {
                caughtCancellation = true
                throw e
            }
        }

        withTimeout(5_000) { callStarted.await() }
        job.cancel()
        job.join()

        assertTrue("Cancelling download coroutine must rethrow CancellationException", caughtCancellation)
        assertTrue("OkHttp Call.cancel() must be invoked upon coroutine cancellation", callCancelled.get())

        val modelsDir = File(context.filesDir, "models")
        val remainingParts = modelsDir.listFiles { f -> f.name.endsWith(".part") }.orEmpty()
        assertEquals("Cancelled download must delete partial .part files", 0, remainingParts.size)
    }

    @Test
    fun progressDoesNotEmitOnePointZeroBeforeSha256VerificationAndPromotion() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val validSizePayload = ByteArray(850_000) { 0x42.toByte() }
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(validSizePayload.toResponseBody("application/octet-stream".toMediaType()))
                    .build()
            }
            .build()

        val downloader = ModelDownloader(context, client)
        downloader.deleteVadModel()

        val progressValues = mutableListOf<Float>()
        val result = downloader.downloadVadModel(onProgress = { progressValues.add(it) })

        assertNull("Mismatched SHA-256 payload must fail download", result)
        assertTrue("Transfer progress should have been reported", progressValues.isNotEmpty())
        assertTrue(
            "Progress must remain strictly < 1.0f before SHA-256 verification and promotion (max=${progressValues.maxOrNull()})",
            progressValues.all { it < 1.0f }
        )
        assertFalse("Unverified payload must not be promoted", downloader.vadModelFile().exists())
    }

    @Test
    fun viewModelClearsStuckDownloadingUiAndDoesNotClaimVerifiedBeforeCompletion() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val failingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(500)
                    .message("Server Error")
                    .body(ByteArray(0).toResponseBody("text/plain".toMediaType()))
                    .build()
            }
            .build()
        val repository = DictationRepository(context, modelDownloader = ModelDownloader(context, failingClient))
        repository.initializeModels()
        val dao = AppDatabase.getDatabase(context).modelDao()
        dao.setDownloadState("whisper_tiny", downloaded = false, downloading = false, progress = 0f)

        val viewModel = MainViewModel(repository, AudioRecorder())
        val modelsSubscription = launch { viewModel.modelsList.collect {} }
        withTimeout(5_000) {
            while (viewModel.modelsList.value.none { it.id == "whisper_tiny" }) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                kotlinx.coroutines.delay(10)
            }
        }

        val observedLabelsDuringDownload = mutableListOf<String>()
        val collectorJob = launch {
            viewModel.downloadUiStateMap.collect { map ->
                map["whisper_tiny"]?.verificationLabel?.let { observedLabelsDuringDownload.add(it) }
            }
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()

        viewModel.downloadModel("whisper_tiny")

        withTimeout(5_000) {
            while (viewModel.downloadUiStateMap.value.containsKey("whisper_tiny")) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                kotlinx.coroutines.delay(10)
            }
        }
        collectorJob.cancel()
        modelsSubscription.cancel()

        assertFalse(
            "Incomplete download must never display 'Verified (SHA-256)'",
            observedLabelsDuringDownload.any { it.contains("SHA-256") }
        )
        assertNotEquals(
            "Download state must not remain stuck with a Downloading label after failure",
            "Downloading",
            viewModel.downloadUiStateMap.value["whisper_tiny"]?.statusLabel
        )
        assertNull(viewModel.downloadUiStateMap.value["whisper_tiny"])
    }
}
