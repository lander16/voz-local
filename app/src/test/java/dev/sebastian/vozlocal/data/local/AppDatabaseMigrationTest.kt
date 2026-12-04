package dev.sebastian.vozlocal.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AppDatabaseMigrationTest {

    @Test
    fun getDatabase_concurrentCallsReturnSingleInstance() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val threadCount = 8
        val startGate = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threadCount)
        try {
            val futures = (0 until threadCount).map {
                pool.submit(Callable {
                    startGate.await(5, TimeUnit.SECONDS)
                    AppDatabase.getDatabase(context)
                })
            }
            startGate.countDown()
            val instances = futures.map { it.get(10, TimeUnit.SECONDS) }
            val first = instances.first()
            instances.forEach { instance ->
                assertSame("Concurrent getDatabase() calls must return the same singleton", first, instance)
            }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun migration1To2_preservesPrePopulatedRows() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbName = "migration_test_v1_to_v2.db"
        context.deleteDatabase(dbName)

        // Create a v1 SQLite database matching schemas/.../1.json directly
        val v1Helper = object : SQLiteOpenHelper(context, dbName, null, 1) {
            override fun onCreate(db: SQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `dictation_models` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `sizeMb` REAL NOT NULL, `accuracySpanish` INTEGER NOT NULL, `accuracyEnglish` INTEGER NOT NULL, `speedMultiplier` REAL NOT NULL, `isDownloaded` INTEGER NOT NULL, `downloadProgress` REAL NOT NULL, `isDownloading` INTEGER NOT NULL, `isSelected` INTEGER NOT NULL, PRIMARY KEY(`id`))"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `transcription_history` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `text` TEXT NOT NULL, `timestamp` INTEGER NOT NULL, `durationSec` INTEGER NOT NULL, `modelUsed` TEXT NOT NULL, `type` TEXT NOT NULL, `fileName` TEXT)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `dictionary_words` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `word` TEXT NOT NULL, `replacement` TEXT NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `dictation_stats` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `timestamp` INTEGER NOT NULL, `wordCount` INTEGER NOT NULL, `durationSec` INTEGER NOT NULL, `wpm` REAL NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)"
                )
                db.execSQL(
                    "INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, '19c9f0ea792f92e942e21a8109dabcbd')"
                )
                db.execSQL(
                    "INSERT INTO dictation_models VALUES ('whisper_small', 'Whisper Small', 500.0, 90, 95, 1.0, 1, 1.0, 0, 1)"
                )
                db.execSQL(
                    "INSERT INTO transcription_history (text, timestamp, durationSec, modelUsed, type, fileName) VALUES ('Nota guardada en v1', 1700000000000, 12, 'whisper_small', 'dictation', NULL)"
                )
                db.execSQL(
                    "INSERT INTO dictionary_words (word, replacement) VALUES ('voz local', 'VozLocal')"
                )
                db.execSQL(
                    "INSERT INTO dictation_stats (timestamp, wordCount, durationSec, wpm) VALUES (1700000000000, 24, 12, 120.0)"
                )
            }

            override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
        }
        v1Helper.writableDatabase.close()
        v1Helper.close()

        val roomDb = Room.databaseBuilder(context, AppDatabase::class.java, dbName)
            .addMigrations(AppDatabase.MIGRATION_1_2)
            .allowMainThreadQueries()
            .build()
        try {
            val models = roomDb.modelDao().getAllModels().first()
            assertEquals(1, models.size)
            assertEquals("whisper_small", models.single().id)

            val history = roomDb.historyDao().getAllHistoryList()
            assertEquals(1, history.size)
            assertEquals("Nota guardada en v1", history.single().text)

            val words = roomDb.dictionaryDao().getAllWords().first()
            assertEquals(1, words.size)
            assertEquals("VozLocal", words.single().replacement)

            val stats = roomDb.statsDao().getAllStats().first()
            assertEquals(1, stats.size)
            assertEquals(24, stats.single().wordCount)
        } finally {
            roomDb.close()
            context.deleteDatabase(dbName)
        }
    }
}
