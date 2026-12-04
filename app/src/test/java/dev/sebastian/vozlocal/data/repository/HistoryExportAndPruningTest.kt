package dev.sebastian.vozlocal.data.repository

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import dev.sebastian.vozlocal.audio.AudioRecorder
import dev.sebastian.vozlocal.data.local.AppDatabase
import dev.sebastian.vozlocal.data.model.DictationStat
import dev.sebastian.vozlocal.data.model.TranscriptionHistory
import dev.sebastian.vozlocal.ui.viewmodel.MainViewModel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class HistoryExportAndPruningTest {

    @Test
    fun exportHistoryToFile_exportsMoreThan200RowsAndReturnsReadableFileProviderUri() = runBlocking<Unit> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = DictationRepository(context)
        repository.clearHistory()
        repository.saveHistoryLimit(-1)

        val totalRows = 215
        for (i in 1..totalRows) {
            repository.insertHistory(
                TranscriptionHistory(
                    text = "Transcript entry $i",
                    timestamp = 1_700_000_000_000L + i * 1_000L,
                    durationSec = 5,
                    modelUsed = "whisper_small",
                    type = "dictation"
                )
            )
        }

        val paged = repository.pagedHistory(limit = 200).first()
        assertEquals(200, paged.size)

        val fullExportRows = repository.getAllHistoryForExport()
        assertEquals(totalRows, fullExportRows.size)

        val viewModel = MainViewModel(repository, AudioRecorder())
        val uri = viewModel.exportHistoryToFile(context)
        assertNotNull(uri)
        assertEquals("content", uri!!.scheme)

        val exportedText = context.contentResolver.openInputStream(uri)!!.bufferedReader().use { it.readText() }
        assertTrue(exportedText.contains("Total items: $totalRows"))
        assertTrue(exportedText.contains("Transcript entry 1"))
        assertTrue(exportedText.contains("Transcript entry $totalRows"))

        repository.clearHistory()
    }

    @Test
    fun exportHistoryToFile_returnsNullWhenEmpty() = runBlocking<Unit> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = DictationRepository(context)
        repository.clearHistory()
        val viewModel = MainViewModel(repository, AudioRecorder())
        assertNull(viewModel.exportHistoryToFile(context))
    }

    @Test
    fun sameTimestampOrdering_usesIdDescTieBreakerAcrossHistoryAndStats() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val sharedTs = 1_700_000_123_000L
            db.historyDao().insertHistory(
                TranscriptionHistory(text = "First", timestamp = sharedTs, durationSec = 2, modelUsed = "m", type = "dictation")
            )
            db.historyDao().insertHistory(
                TranscriptionHistory(text = "Second", timestamp = sharedTs, durationSec = 2, modelUsed = "m", type = "dictation")
            )
            val orderedHistory = db.historyDao().getAllHistoryList()
            assertEquals(listOf("Second", "First"), orderedHistory.map { it.text })

            val pagedHistory = db.historyDao().getHistoryPaged(1).first()
            assertEquals(listOf("Second"), pagedHistory.map { it.text })

            db.statsDao().insertStat(DictationStat(timestamp = sharedTs, wordCount = 10, durationSec = 5, wpm = 120f))
            db.statsDao().insertStat(DictationStat(timestamp = sharedTs, wordCount = 20, durationSec = 5, wpm = 240f))
            val orderedStats = db.statsDao().getAllStats().first()
            assertEquals(listOf(20, 10), orderedStats.map { it.wordCount })
        } finally {
            db.close()
        }
    }

    @Test
    fun pruning_keepsNewestRowsForHistoryAndBoundedStats() = runBlocking<Unit> {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = DictationRepository(context)
        repository.clearHistory()
        repository.saveHistoryLimit(5)

        for (i in 1..10) {
            repository.insertHistory(
                TranscriptionHistory(
                    text = "Item $i",
                    timestamp = 1_700_000_000_000L + i * 100L,
                    durationSec = 1,
                    modelUsed = "whisper_small",
                    type = "dictation"
                )
            )
        }
        val remainingHistory = repository.getAllHistoryForExport()
        assertEquals(5, remainingHistory.size)
        assertEquals((10 downTo 6).map { "Item $it" }, remainingHistory.map { it.text })

        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            for (i in 1..8) {
                db.statsDao().insertStat(
                    DictationStat(timestamp = 1_700_000_000_000L + i * 100L, wordCount = i, durationSec = 1, wpm = 60f)
                )
            }
            db.statsDao().pruneStatsToLimit(4)
            val remainingStats = db.statsDao().getAllStats().first()
            assertEquals(listOf(8, 7, 6, 5), remainingStats.map { it.wordCount })
        } finally {
            db.close()
            repository.clearHistory()
            repository.saveHistoryLimit(-1)
        }
    }
}
