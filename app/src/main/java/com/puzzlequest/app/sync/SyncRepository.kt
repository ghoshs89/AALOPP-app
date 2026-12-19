package com.puzzlequest.app.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.puzzlequest.app.BuildConfig
import com.puzzlequest.app.data.db.PuzzleQuestDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.HttpsURLConnection

enum class SyncPhase {
    IDLE,
    SYNCING,
    ERROR,
}

data class SyncStatusSnapshot(
    val phase: SyncPhase = SyncPhase.IDLE,
    val lastSyncedAtMs: Long? = null,
    val pendingCount: Int = 0,
    val lastError: String? = null,
    val isSignedIn: Boolean = false,
    val userEmail: String? = null,
)

sealed interface SyncOutcome {
    data object Success : SyncOutcome
    data object NotSignedIn : SyncOutcome
    data class Failure(val message: String, val retryable: Boolean) : SyncOutcome
}

class SyncRepository(
    private val context: Context,
    private val db: PuzzleQuestDatabase,
    val authManager: SupabaseAuthManager,
    private val onDataChanged: () -> Unit,
    private val baseUrl: String = BuildConfig.SYNC_BASE_URL.trimEnd('/'),
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutex = Mutex()

    private val _status = MutableStateFlow(readInitialSnapshot())
    val status: StateFlow<SyncStatusSnapshot> = _status.asStateFlow()

    private fun readInitialSnapshot(): SyncStatusSnapshot {
        val lastMs = runCatching {
            SyncDatabaseOps.getMeta(db, SyncDatabaseOps.META_LAST_SUCCESS_MS)?.toLongOrNull()
        }.getOrNull()
        val pending = runCatching { SyncDatabaseOps.pendingOutboxCount(db) }.getOrElse { 0 }
        return SyncStatusSnapshot(
            phase = SyncPhase.IDLE,
            lastSyncedAtMs = lastMs,
            pendingCount = pending,
            isSignedIn = authManager.isSignedIn(),
            userEmail = authManager.currentEmail(),
        )
    }

    fun refreshSnapshot() {
        val pending = runCatching { SyncDatabaseOps.pendingOutboxCount(db) }.getOrElse { 0 }
        val lastMs = runCatching {
            SyncDatabaseOps.getMeta(db, SyncDatabaseOps.META_LAST_SUCCESS_MS)?.toLongOrNull()
        }.getOrNull()
        _status.value = _status.value.copy(
            pendingCount = pending,
            lastSyncedAtMs = lastMs ?: _status.value.lastSyncedAtMs,
            isSignedIn = authManager.isSignedIn(),
            userEmail = authManager.currentEmail(),
        )
    }

    fun enqueueAndTriggerAsync(entry: OutboxEntry, reason: String) {
        scope.launch {
            runCatching {
                SyncDatabaseOps.enqueueOutbox(db, entry)
            }
            refreshSnapshot()
            if (authManager.isSignedIn()) {
                if (isNetworkConnected()) {
                    val outcome = syncNow(reason)
                    if (outcome is SyncOutcome.Failure && outcome.retryable) {
                        SyncWorker.enqueueOneShot(context)
                    }
                } else {
                    SyncWorker.enqueueOneShot(context)
                }
            }
        }
    }

    fun triggerAsyncIfOnline(reason: String) {
        scope.launch {
            refreshSnapshot()
            if (!authManager.isSignedIn()) return@launch
            if (isNetworkConnected()) {
                syncNow(reason)
            } else if (SyncDatabaseOps.pendingOutboxCount(db) > 0) {
                SyncWorker.enqueueOneShot(context)
            }
        }
    }

    suspend fun syncNow(reason: String): SyncOutcome = withContext(Dispatchers.IO) {
        mutex.withLock {
            val token = authManager.validAccessToken()
            if (token == null) {
                refreshSnapshot()
                return@withLock SyncOutcome.NotSignedIn
            }

            _status.value = _status.value.copy(
                phase = SyncPhase.SYNCING,
                lastError = null,
                isSignedIn = true,
                userEmail = authManager.currentEmail(),
            )

            return@withLock try {
                val outcome = runSyncWithToken(token, allowRetryAfterRefresh = true, reason = reason)
                outcome
            } catch (e: Exception) {
                val msg = e.message ?: "Sync failed"
                _status.value = _status.value.copy(
                    phase = SyncPhase.ERROR,
                    pendingCount = SyncDatabaseOps.pendingOutboxCount(db),
                    lastError = msg,
                )
                SyncOutcome.Failure(msg, retryable = true)
            }
        }
    }

    private suspend fun runSyncWithToken(
        accessToken: String,
        allowRetryAfterRefresh: Boolean,
        reason: String,
    ): SyncOutcome {
        try {
            val firstSyncDone = SyncDatabaseOps.getMeta(db, SyncDatabaseOps.META_FIRST_SYNC_DONE) == "1" &&
                (SyncDatabaseOps.totalAttemptsCount(db) > 0 || SyncDatabaseOps.pendingOutboxCount(db) > 0)
            var dataChanged = false

            if (!firstSyncDone) {
                val fullState = getSyncState(accessToken, since = null)
                val plan = SyncDatabaseOps.reconcileFirstSyncAndApply(db, fullState)
                dataChanged = true
                if (plan.outboxItems.isNotEmpty()) {
                    flushOutbox(accessToken)
                }
            } else {
                flushOutbox(accessToken)
                val since = SyncDatabaseOps.getMeta(db, SyncDatabaseOps.META_LAST_SYNCED_AT)
                val delta = getSyncState(accessToken, since = since)
                SyncDatabaseOps.applyIncrementalServerState(db, delta)
                if (
                    delta.students.isNotEmpty() ||
                    delta.sessions.isNotEmpty() ||
                    delta.attempts.isNotEmpty() ||
                    delta.dailyChallenges.isNotEmpty() ||
                    delta.notes.isNotEmpty()
                ) {
                    dataChanged = true
                }
            }

            if (dataChanged) {
                onDataChanged()
            }

            val pending = SyncDatabaseOps.pendingOutboxCount(db)
            val nowMs = SyncDatabaseOps.getMeta(db, SyncDatabaseOps.META_LAST_SUCCESS_MS)?.toLongOrNull()
                ?: System.currentTimeMillis()
            _status.value = SyncStatusSnapshot(
                phase = SyncPhase.IDLE,
                lastSyncedAtMs = nowMs,
                pendingCount = pending,
                lastError = null,
                isSignedIn = authManager.isSignedIn(),
                userEmail = authManager.currentEmail(),
            )
            return SyncOutcome.Success
        } catch (e: UnauthorizedHttpException) {
            if (allowRetryAfterRefresh) {
                val refreshed = authManager.validAccessToken(forceRefresh = true)
                if (refreshed != null) {
                    return runSyncWithToken(refreshed, allowRetryAfterRefresh = false, reason = "$reason:refresh")
                }
            }
            val msg = e.message ?: "Sign-in is not authorized for sync."
            _status.value = _status.value.copy(
                phase = SyncPhase.ERROR,
                pendingCount = SyncDatabaseOps.pendingOutboxCount(db),
                lastError = msg,
                isSignedIn = authManager.isSignedIn(),
                userEmail = authManager.currentEmail(),
            )
            return SyncOutcome.Failure(msg, retryable = false)
        }
    }

    private fun flushOutbox(accessToken: String) {
        var batches = 0
        while (batches < MAX_BATCHES_PER_RUN) {
            batches += 1
            val batch = SyncDatabaseOps.readOutboxBatch(db, BATCH_SIZE)
            if (batch.isEmpty()) break

            val ok = tryPostBatch(accessToken, batch)
            if (!ok) {
                // Retry items one by one in case one legacy entry failed validation.
                var anySaved = false
                for (entry in batch) {
                    if (tryPostBatch(accessToken, listOf(entry))) {
                        anySaved = true
                    }
                }
                if (!anySaved) break
            }
        }
    }

    private fun tryPostBatch(accessToken: String, batch: List<OutboxEntry>): Boolean {
        val body = SyncCodec.encodeItemsBatch(batch.map { it.payloadJson })
        val conn = (URL("$baseUrl/api/sync").openConnection() as HttpsURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "PuzzleQuest-Android/${BuildConfig.VERSION_NAME}")
        }
        return try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val raw = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (status == 401 || status == 403) {
                throw UnauthorizedHttpException(extractErrorMessage(raw) ?: "Unauthorized ($status)")
            }
            if (status == 400 && batch.size > 1) {
                return false
            }
            if (status !in 200..299) {
                val err = extractErrorMessage(raw) ?: "HTTP $status"
                SyncDatabaseOps.markOutboxError(db, batch.map { it.id }, err)
                error("Upload failed: $err")
            }

            val parsed = SyncCodec.json.decodeFromString<SyncBatchResponse>(raw)
            val savedIdsSet = parsed.saved.toSet()
            val outboxIdsToDelete = batch.mapNotNull { entry ->
                val itemId = runCatching {
                    SyncCodec.json.parseToJsonElement(entry.payloadJson).jsonObject["id"]?.jsonPrimitive?.content
                }.getOrNull()
                if (itemId != null && itemId in savedIdsSet) entry.id else null
            }
            SyncDatabaseOps.deleteOutboxEntries(db, outboxIdsToDelete)

            if (parsed.failed.isNotEmpty()) {
                val errByItemId = parsed.failed.associate { (it.id ?: "") to (it.error ?: "Rejected") }
                val failedOutboxIds = batch.mapNotNull { entry ->
                    val itemId = runCatching {
                        SyncCodec.json.parseToJsonElement(entry.payloadJson).jsonObject["id"]?.jsonPrimitive?.content
                    }.getOrNull()
                    if (itemId != null && itemId in errByItemId && entry.id !in outboxIdsToDelete) entry.id else null
                }
                SyncDatabaseOps.markOutboxError(
                    db,
                    failedOutboxIds,
                    parsed.failed.firstOrNull()?.error ?: "Item rejected by server",
                )
            }
            true
        } finally {
            conn.disconnect()
        }
    }

    private fun getSyncState(accessToken: String, since: String?): SyncStateResponse {
        val url = if (!since.isNullOrBlank()) {
            "$baseUrl/api/sync/state?since=${URLEncoder.encode(since, Charsets.UTF_8.name())}"
        } else {
            "$baseUrl/api/sync/state"
        }
        val conn = (URL(url).openConnection() as HttpsURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 30_000
            setRequestProperty("Authorization", "Bearer $accessToken")
            setRequestProperty("Accept", "application/json")
            setRequestProperty("User-Agent", "PuzzleQuest-Android/${BuildConfig.VERSION_NAME}")
        }
        return try {
            val status = conn.responseCode
            val stream = if (status in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val raw = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            if (status == 401 || status == 403) {
                throw UnauthorizedHttpException(extractErrorMessage(raw) ?: "Unauthorized ($status)")
            }
            if (status !in 200..299) {
                error(extractErrorMessage(raw) ?: "Sync pull failed (HTTP $status)")
            }
            SyncCodec.json.decodeFromString<SyncStateResponse>(raw)
        } finally {
            conn.disconnect()
        }
    }

    private fun extractErrorMessage(raw: String): String? = runCatching {
        val obj = SyncCodec.json.parseToJsonElement(raw).jsonObject
        obj["error"]?.jsonPrimitive?.content ?: obj["message"]?.jsonPrimitive?.content
    }.getOrNull()

    private fun isNetworkConnected(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private class UnauthorizedHttpException(message: String) : IllegalStateException(message)

    companion object {
        private const val BATCH_SIZE = 50
        private const val MAX_BATCHES_PER_RUN = 40
    }
}
