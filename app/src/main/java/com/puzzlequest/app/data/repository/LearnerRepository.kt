package com.puzzlequest.app.data.repository

import android.content.Context
import androidx.core.database.sqlite.transaction
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.update
import com.puzzlequest.app.data.db.AttemptEntity
import com.puzzlequest.app.data.db.DailyChallengeRecord
import com.puzzlequest.app.data.db.ParentNoteRecord
import com.puzzlequest.app.data.db.PuzzleQuestDatabase
import com.puzzlequest.app.data.db.StudentRecord
import com.puzzlequest.app.data.history.HistoryImportResult
import com.puzzlequest.app.data.history.PracticeHistory
import com.puzzlequest.app.sync.OutboxEntry
import com.puzzlequest.app.sync.SyncCodec
import com.puzzlequest.app.sync.SyncDatabaseOps
import com.puzzlequest.app.sync.SyncRepository
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

class LearnerRepository(
    context: Context,
    private val db: PuzzleQuestDatabase = PuzzleQuestDatabase(context),
    private val syncRepository: SyncRepository? = null,
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _students = MutableStateFlow<List<StudentRecord>>(emptyList())
    val students: StateFlow<List<StudentRecord>> = _students.asStateFlow()

    private val _voiceOn = MutableStateFlow(prefs.getBoolean(KEY_VOICE_ON, true))
    val voiceOn: StateFlow<Boolean> = _voiceOn.asStateFlow()

    private val _dataVersion = MutableStateFlow(0L)
    val dataVersion: StateFlow<Long> = _dataVersion.asStateFlow()

    fun notifyExternalSync() {
        _students.value = db.getAllStudents()
        _dataVersion.update { it + 1 }
    }

    suspend fun refreshStudents() {
        val list = withContext(Dispatchers.IO) { db.getAllStudents() }
        _students.value = list
    }

    suspend fun addStudent(name: String, avatar: String): StudentRecord {
        val created = withContext(Dispatchers.IO) {
            db.writableDatabase.transaction {
                db.insertStudent(name, avatar).also { st ->
                    SyncDatabaseOps.enqueueOutbox(
                        this,
                        OutboxEntry(
                            id = "student:${st.id}",
                            kind = "student",
                            payloadJson = SyncCodec.studentItemJson(st).toString(),
                            createdAtMs = System.currentTimeMillis(),
                        ),
                    )
                }
            }
        }
        refreshStudents()
        syncRepository?.triggerAsyncIfOnline("student_add")
        return created
    }

    suspend fun getAttempts(studentId: String): List<AttemptEntity> = withContext(Dispatchers.IO) {
        db.getAttemptsForStudent(studentId)
    }

    suspend fun recordAttempt(attempt: AttemptEntity, sessionStartedAtMs: Long, daily: DailyChallengeRecord?) {
        withContext(Dispatchers.IO + NonCancellable) {
            val now = System.currentTimeMillis()
            db.writableDatabase.transaction {
                db.insertAttempt(attempt, sessionStartedAtMs)
                SyncDatabaseOps.enqueueOutbox(
                    this,
                    OutboxEntry(
                        id = "attempt:${SyncCodec.stripImportPrefix(attempt.id)}",
                        kind = "attempt",
                        payloadJson = SyncCodec.attemptItemJson(attempt, sessionStartedAtMs).toString(),
                        createdAtMs = now,
                    ),
                )
                if (daily != null) {
                    db.upsertDailyChallenge(daily)
                    SyncDatabaseOps.enqueueOutbox(
                        this,
                        OutboxEntry(
                            id = "dailyChallenge:${daily.id}",
                            kind = "dailyChallenge",
                            payloadJson = SyncCodec.dailyChallengeItemJson(daily).toString(),
                            createdAtMs = now,
                        ),
                    )
                }
            }
            _dataVersion.update { it + 1 }
            syncRepository?.triggerAsyncIfOnline("attempt")
        }
    }

    suspend fun importPracticeHistory(studentId: String, history: PracticeHistory): HistoryImportResult =
        withContext(Dispatchers.IO) {
            db.importPracticeHistory(studentId, history).also {
                _dataVersion.update { it + 1 }
            }
        }

    suspend fun endSession(sessionId: String, studentId: String, startedAtMs: Long, endedAtMs: Long) {
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            val cleanSessionId = SyncCodec.stripImportPrefix(sessionId)
            val deterministicEndId = UUID.nameUUIDFromBytes("sessionEnd:$cleanSessionId:$endedAtMs".toByteArray()).toString()
            db.writableDatabase.transaction {
                db.upsertSession(sessionId, studentId, startedAtMs, endedAtMs)
                SyncDatabaseOps.enqueueOutbox(
                    this,
                    OutboxEntry(
                        id = "sessionEnd:$cleanSessionId",
                        kind = "sessionEnd",
                        payloadJson = SyncCodec.sessionEndItemJson(
                            id = deterministicEndId,
                            studentId = studentId,
                            sessionId = cleanSessionId,
                            sessionStartedAtMs = startedAtMs,
                            endedAtMs = endedAtMs,
                        ).toString(),
                        createdAtMs = now,
                    ),
                )
            }
            syncRepository?.triggerAsyncIfOnline("session_end")
        }
    }

    suspend fun getNotes(studentId: String): List<ParentNoteRecord> = withContext(Dispatchers.IO) {
        db.getNotesForStudent(studentId)
    }

    suspend fun addNote(studentId: String, body: String): ParentNoteRecord {
        val authorLabel = syncRepository?.authManager?.currentEmail() ?: "Parent"
        val note = withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            db.writableDatabase.transaction {
                db.insertNote(studentId, body, authorLabel).also { created ->
                    SyncDatabaseOps.enqueueOutbox(
                        this,
                        OutboxEntry(
                            id = "noteUpsert:${created.id}",
                            kind = "noteUpsert",
                            payloadJson = SyncCodec.noteUpsertItemJson(created).toString(),
                            createdAtMs = now,
                        ),
                    )
                }
            }
        }
        _dataVersion.update { it + 1 }
        syncRepository?.triggerAsyncIfOnline("note_add")
        return note
    }

    suspend fun deleteNote(noteId: String) {
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            db.writableDatabase.transaction {
                db.deleteNote(noteId)
                SyncDatabaseOps.enqueueOutbox(
                    this,
                    OutboxEntry(
                        id = "noteDelete:$noteId",
                        kind = "noteDelete",
                        payloadJson = SyncCodec.noteDeleteItemJson(noteId, now).toString(),
                        createdAtMs = now,
                    ),
                )
            }
        }
        _dataVersion.update { it + 1 }
        syncRepository?.triggerAsyncIfOnline("note_delete")
    }

    suspend fun getDailyChallenges(studentId: String): List<DailyChallengeRecord> = withContext(Dispatchers.IO) {
        db.getDailyChallengesForStudent(studentId)
    }

    fun setVoiceOn(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_VOICE_ON, enabled).apply()
        _voiceOn.value = enabled
    }

    fun getParentPin(): String = prefs.getString(KEY_PARENT_PIN, DEFAULT_PIN) ?: DEFAULT_PIN

    fun setParentPin(newPin: String) {
        val clean = newPin.filter { it.isDigit() }.take(8)
        if (clean.length >= 4) {
            prefs.edit().putString(KEY_PARENT_PIN, clean).apply()
        }
    }

    fun getPinLockedUntilMs(): Long = prefs.getLong(KEY_PIN_LOCKED_UNTIL, 0L)

    fun recordPinFailure(nowMs: Long = System.currentTimeMillis()): Long {
        val tries = prefs.getInt(KEY_PIN_TRIES, 0) + 1
        return if (tries >= 5) {
            val until = nowMs + 5 * 60_000L
            prefs.edit().putInt(KEY_PIN_TRIES, 0).putLong(KEY_PIN_LOCKED_UNTIL, until).apply()
            until
        } else {
            prefs.edit().putInt(KEY_PIN_TRIES, tries).apply()
            0L
        }
    }

    fun clearPinFailures() {
        prefs.edit().remove(KEY_PIN_TRIES).remove(KEY_PIN_LOCKED_UNTIL).apply()
    }

    companion object {
        private const val PREFS_NAME = "puzzle_quest_prefs"
        private const val KEY_VOICE_ON = "voice_on"
        private const val KEY_PARENT_PIN = "parent_pin"
        private const val KEY_PIN_TRIES = "pin_tries"
        private const val KEY_PIN_LOCKED_UNTIL = "pin_locked_until_ms"
        const val DEFAULT_PIN = "1234"
    }
}
