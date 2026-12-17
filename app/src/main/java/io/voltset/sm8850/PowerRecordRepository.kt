package io.voltset.sm8850

import android.content.Context
import androidx.core.content.edit
import io.voltset.sm8850.core.QptPowerParser
import io.voltset.sm8850.core.SavedSetPowerRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class PowerRecordRepository(
    context: Context,
    private val backend: RootBackend,
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mutex = Mutex()

    fun loadLocal(): Map<Int, SavedSetPowerRecord> =
        QptPowerParser.deserializeRecords(prefs.getString(KEY_RECORDS, null))

    fun saveLocal(records: Map<Int, SavedSetPowerRecord>) {
        val serialized = QptPowerParser.serializeRecords(records)
        prefs.edit { putString(KEY_RECORDS, serialized) }
    }

    suspend fun syncOnRefresh(
        localRecordsProvider: () -> Map<Int, SavedSetPowerRecord>,
    ): Map<Int, SavedSetPowerRecord>? = mutex.withLock {
        val shared = attempt { backend.readPowerRecords() }.getOrNull() ?: return@withLock null
        if (shared.isNotEmpty()) {
            saveLocal(shared)
            return@withLock shared
        }
        val local = localRecordsProvider()
        if (local.isNotEmpty()) {
            attempt { backend.writePowerRecords(local) }
            return@withLock local
        }
        emptyMap()
    }

    suspend fun persistShared(
        latestRecordsProvider: () -> Map<Int, SavedSetPowerRecord>,
    ): Result<Unit> = mutex.withLock {
        val latest = latestRecordsProvider()
        saveLocal(latest)
        attempt { backend.writePowerRecords(latest) }
    }

    private suspend fun <T> attempt(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }

    companion object {
        private const val PREFS_NAME = "voltset_power_records"
        private const val KEY_RECORDS = "records_v1"
    }
}
