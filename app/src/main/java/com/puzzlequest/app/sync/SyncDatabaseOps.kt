package com.puzzlequest.app.sync

import android.content.ContentValues
import android.database.sqlite.SQLiteDatabase
import com.puzzlequest.app.data.db.AttemptEntity
import com.puzzlequest.app.data.db.DailyChallengeRecord
import com.puzzlequest.app.data.db.ParentNoteRecord
import com.puzzlequest.app.data.db.PuzzleQuestDatabase
import com.puzzlequest.app.data.db.StudentRecord
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID

data class LocalSessionSnapshot(
    val id: String,
    val studentId: String,
    val startedAtMs: Long,
    val endedAtMs: Long?,
)

data class LocalAttemptSnapshot(
    val attempt: AttemptEntity,
    val sessionStartedAtMs: Long,
)

data class LocalNoteSnapshot(
    val note: ParentNoteRecord,
    val deletedAtMs: Long?,
)

data class FirstSyncPlan(
    val studentIdRemap: Map<String, String>,
    val outboxItems: List<OutboxEntry>,
)

object FirstSyncPlanner {
    fun plan(
        localStudents: List<StudentRecord>,
        localSessions: List<LocalSessionSnapshot>,
        localAttempts: List<LocalAttemptSnapshot>,
        localDailyChallenges: List<DailyChallengeRecord>,
        localNotes: List<LocalNoteSnapshot>,
        serverState: SyncStateResponse,
        nowMs: Long = System.currentTimeMillis(),
    ): FirstSyncPlan {
        val serverStudentIds = serverState.students.map { it.id }.toSet()
        val claimedServerIds = localStudents.mapNotNull { st ->
            if (st.id in serverStudentIds) st.id else null
        }.toMutableSet()

        val studentIdRemap = LinkedHashMap<String, String>()
        for (local in localStudents) {
            if (local.id in serverStudentIds) continue
            val nameMatch = serverState.students.firstOrNull { remote ->
                remote.id !in claimedServerIds &&
                    remote.name.trim().equals(local.name.trim(), ignoreCase = true)
            }
            if (nameMatch != null) {
                studentIdRemap[local.id] = nameMatch.id
                claimedServerIds += nameMatch.id
            }
        }

        fun remapStudent(id: String): String = studentIdRemap[id] ?: id

        val outbox = ArrayList<OutboxEntry>()

        // 1. Students existing only locally
        for (st in localStudents) {
            val mapped = remapStudent(st.id)
            if (mapped == st.id && st.id !in serverStudentIds) {
                outbox += OutboxEntry(
                    id = "student:${st.id}",
                    kind = "student",
                    payloadJson = SyncCodec.studentItemJson(st).toString(),
                    createdAtMs = nowMs,
                )
            }
        }

        // 2. Local attempts missing on server (stripping web-import prefixes to prevent duplicates)
        val serverAttemptIds = serverState.attempts.map { it.id }.toSet()
        val serverAttemptKeys = serverState.attempts.map { "${it.sessionId}:${it.questionId}" }.toSet()
        val seenAttemptIds = HashSet<String>()
        for (entry in localAttempts) {
            val remappedStudent = remapStudent(entry.attempt.studentId)
            val cleanId = SyncCodec.stripImportPrefix(entry.attempt.id)
            val cleanSessionId = SyncCodec.stripImportPrefix(entry.attempt.sessionId)
            if (!seenAttemptIds.add(cleanId)) continue
            if (cleanId in serverAttemptIds || "$cleanSessionId:${entry.attempt.questionId}" in serverAttemptKeys) {
                continue
            }
            val cleaned = entry.attempt.copy(
                id = cleanId,
                studentId = remappedStudent,
                sessionId = cleanSessionId,
            )
            outbox += OutboxEntry(
                id = "attempt:$cleanId",
                kind = "attempt",
                payloadJson = SyncCodec.attemptItemJson(cleaned, entry.sessionStartedAtMs).toString(),
                createdAtMs = nowMs,
            )
        }

        // 3. Ended local sessions missing endedAt on server
        val serverSessionById = serverState.sessions.associateBy { it.id }
        val seenSessionIds = HashSet<String>()
        for (session in localSessions) {
            val endedAtMs = session.endedAtMs ?: continue
            val cleanSessionId = SyncCodec.stripImportPrefix(session.id)
            if (!seenSessionIds.add(cleanSessionId)) continue
            val remote = serverSessionById[cleanSessionId]
            if (remote == null || remote.endedAt == null) {
                val deterministicId = UUID.nameUUIDFromBytes("sessionEnd:$cleanSessionId".toByteArray()).toString()
                outbox += OutboxEntry(
                    id = "sessionEnd:$cleanSessionId",
                    kind = "sessionEnd",
                    payloadJson = SyncCodec.sessionEndItemJson(
                        id = deterministicId,
                        studentId = remapStudent(session.studentId),
                        sessionId = cleanSessionId,
                        sessionStartedAtMs = session.startedAtMs,
                        endedAtMs = endedAtMs,
                    ).toString(),
                    createdAtMs = nowMs,
                )
            }
        }

        // 4. Local daily challenges missing or more complete than server
        val serverDailyByKey = serverState.dailyChallenges.associateBy { "${it.studentId}|${it.localDate}" }
        for (challenge in localDailyChallenges) {
            val remappedStudent = remapStudent(challenge.studentId)
            val key = "$remappedStudent|${challenge.localDate}"
            val remote = serverDailyByKey[key]
            val shouldPush = remote == null || (challenge.completed && !remote.completed)
            if (shouldPush) {
                val cleanDaily = challenge.copy(
                    id = "${remappedStudent}_${challenge.localDate}",
                    studentId = remappedStudent,
                )
                outbox += OutboxEntry(
                    id = "dailyChallenge:${cleanDaily.id}",
                    kind = "dailyChallenge",
                    payloadJson = SyncCodec.dailyChallengeItemJson(cleanDaily).toString(),
                    createdAtMs = nowMs,
                )
            }
        }

        // 5. Local active notes missing on server
        val serverNoteIds = serverState.notes.map { it.id }.toSet()
        for (entry in localNotes) {
            if (entry.deletedAtMs != null) continue
            if (entry.note.id in serverNoteIds) continue
            val remapped = entry.note.copy(studentId = remapStudent(entry.note.studentId))
            outbox += OutboxEntry(
                id = "noteUpsert:${remapped.id}",
                kind = "noteUpsert",
                payloadJson = SyncCodec.noteUpsertItemJson(remapped).toString(),
                createdAtMs = nowMs,
            )
        }

        return FirstSyncPlan(studentIdRemap = studentIdRemap, outboxItems = outbox)
    }
}

object SyncDatabaseOps {
    const val META_FIRST_SYNC_DONE = "first_sync_done"
    const val META_LAST_SYNCED_AT = "last_synced_at"
    const val META_LAST_SUCCESS_MS = "last_success_ms"

    fun getMeta(db: PuzzleQuestDatabase, key: String): String? {
        db.readableDatabase.rawQuery("SELECT value FROM sync_meta WHERE key = ?", arrayOf(key)).use { c ->
            return if (c.moveToFirst()) c.getString(0) else null
        }
    }

    fun setMeta(sqlite: SQLiteDatabase, key: String, value: String) {
        val cv = ContentValues().apply {
            put("key", key)
            put("value", value)
        }
        sqlite.replaceOrThrow("sync_meta", null, cv)
    }

    fun enqueueOutbox(db: PuzzleQuestDatabase, entry: OutboxEntry) {
        enqueueOutbox(db.writableDatabase, entry)
    }

    fun enqueueOutbox(sqlite: SQLiteDatabase, entry: OutboxEntry) {
        val cv = ContentValues().apply {
            put("id", entry.id)
            put("kind", entry.kind)
            put("payload_json", entry.payloadJson)
            put("created_at_ms", entry.createdAtMs)
            put("attempts", entry.attempts)
            if (entry.lastError != null) put("last_error", entry.lastError) else putNull("last_error")
        }
        sqlite.replaceOrThrow("sync_outbox", null, cv)
    }

    fun pendingOutboxCount(db: PuzzleQuestDatabase): Int {
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM sync_outbox", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun totalAttemptsCount(db: PuzzleQuestDatabase): Int {
        db.readableDatabase.rawQuery("SELECT COUNT(*) FROM attempts", null).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    fun readOutboxBatch(db: PuzzleQuestDatabase, limit: Int = 50): List<OutboxEntry> {
        val rows = mutableListOf<OutboxEntry>()
        db.readableDatabase.rawQuery(
            """
            SELECT id, kind, payload_json, created_at_ms, attempts, last_error
            FROM sync_outbox
            ORDER BY created_at_ms ASC
            LIMIT ?
            """.trimIndent(),
            arrayOf(limit.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                rows += OutboxEntry(
                    id = c.getString(0),
                    kind = c.getString(1),
                    payloadJson = c.getString(2),
                    createdAtMs = c.getLong(3),
                    attempts = c.getInt(4),
                    lastError = if (c.isNull(5)) null else c.getString(5),
                )
            }
        }
        return rows
    }

    fun deleteOutboxEntries(db: PuzzleQuestDatabase, ids: Collection<String>) {
        if (ids.isEmpty()) return
        val sqlite = db.writableDatabase
        sqlite.beginTransaction()
        try {
            for (id in ids) {
                sqlite.delete("sync_outbox", "id = ?", arrayOf(id))
            }
            sqlite.setTransactionSuccessful()
        } finally {
            sqlite.endTransaction()
        }
    }

    fun markOutboxError(db: PuzzleQuestDatabase, ids: Collection<String>, error: String) {
        if (ids.isEmpty()) return
        val sqlite = db.writableDatabase
        sqlite.beginTransaction()
        try {
            for (id in ids) {
                sqlite.execSQL(
                    "UPDATE sync_outbox SET attempts = attempts + 1, last_error = ? WHERE id = ?",
                    arrayOf(error.take(400), id),
                )
            }
            sqlite.setTransactionSuccessful()
        } finally {
            sqlite.endTransaction()
        }
    }

    fun reconcileFirstSyncAndApply(db: PuzzleQuestDatabase, state: SyncStateResponse): FirstSyncPlan {
        val sqlite = db.writableDatabase
        sqlite.beginTransaction()
        try {
            val students = loadAllStudents(sqlite)
            val sessions = loadAllSessions(sqlite)
            val sessionStartedById = sessions.associate { it.id to it.startedAtMs }
            val attempts = loadAllAttempts(sqlite).map {
                LocalAttemptSnapshot(it, sessionStartedById[it.sessionId] ?: it.answeredAtMs)
            }
            val dailies = loadAllDailyChallenges(sqlite)
            val notes = loadAllNotesIncludingDeleted(sqlite)

            val plan = FirstSyncPlanner.plan(
                localStudents = students,
                localSessions = sessions,
                localAttempts = attempts,
                localDailyChallenges = dailies,
                localNotes = notes,
                serverState = state,
            )

            // 1. Remap local student IDs (FK-safe order: insert target -> move children -> delete old)
            for ((oldId, newId) in plan.studentIdRemap) {
                sqlite.execSQL(
                    "INSERT OR IGNORE INTO students (id, name, avatar, created_at_ms) " +
                        "SELECT ?, name, avatar, created_at_ms FROM students WHERE id = ?",
                    arrayOf(newId, oldId),
                )
                sqlite.execSQL(
                    "UPDATE practice_sessions SET student_id = ? WHERE student_id = ?",
                    arrayOf(newId, oldId),
                )
                sqlite.execSQL(
                    "UPDATE attempts SET student_id = ? WHERE student_id = ?",
                    arrayOf(newId, oldId),
                )
                sqlite.execSQL(
                    "UPDATE parent_notes SET student_id = ? WHERE student_id = ?",
                    arrayOf(newId, oldId),
                )
                remapDailyChallengesForStudent(sqlite, oldId, newId)
                remapQueuedOutboxStudent(sqlite, oldId, newId)
                sqlite.delete("students", "id = ?", arrayOf(oldId))
            }

            // 2. Strip any web-import prefixes from local session and attempt IDs
            stripLocalImportPrefixes(sqlite)

            // 3. Apply authoritative server state
            applyServerStateInTransaction(sqlite, state)

            // 4. Queue local-only deltas cleanly
            for (item in plan.outboxItems) {
                enqueueOutbox(sqlite, item)
            }
            setMeta(sqlite, META_FIRST_SYNC_DONE, "1")
            setMeta(sqlite, META_LAST_SYNCED_AT, state.serverTime)
            setMeta(sqlite, META_LAST_SUCCESS_MS, System.currentTimeMillis().toString())

            sqlite.setTransactionSuccessful()
            return plan
        } finally {
            sqlite.endTransaction()
        }
    }

    fun applyIncrementalServerState(db: PuzzleQuestDatabase, state: SyncStateResponse) {
        val sqlite = db.writableDatabase
        sqlite.beginTransaction()
        try {
            applyServerStateInTransaction(sqlite, state)
            setMeta(sqlite, META_LAST_SYNCED_AT, state.serverTime)
            setMeta(sqlite, META_LAST_SUCCESS_MS, System.currentTimeMillis().toString())
            sqlite.setTransactionSuccessful()
        } finally {
            sqlite.endTransaction()
        }
    }

    private fun remapDailyChallengesForStudent(sqlite: SQLiteDatabase, oldId: String, newId: String) {
        val moved = mutableListOf<DailyChallengeRecord>()
        sqlite.rawQuery(
            """
            SELECT id, student_id, local_date, question_id, strand, difficulty_band,
                   completed, is_correct, bonus_points, completed_at_ms
            FROM daily_challenges
            WHERE student_id = ?
            """.trimIndent(),
            arrayOf(oldId),
        ).use { c ->
            while (c.moveToNext()) {
                moved += DailyChallengeRecord(
                    id = "${newId}_${c.getString(2)}",
                    studentId = newId,
                    localDate = c.getString(2),
                    questionId = c.getString(3),
                    strand = c.getString(4),
                    difficultyBand = c.getInt(5),
                    completed = c.getInt(6) == 1,
                    isCorrect = c.getInt(7) == 1,
                    bonusPoints = c.getInt(8),
                    completedAtMs = if (c.isNull(9)) null else c.getLong(9),
                )
            }
        }
        if (moved.isEmpty()) return
        sqlite.delete("daily_challenges", "student_id = ?", arrayOf(oldId))
        for (rec in moved) {
            var existingCompleted = false
            sqlite.rawQuery(
                "SELECT completed FROM daily_challenges WHERE student_id = ? AND local_date = ?",
                arrayOf(newId, rec.localDate),
            ).use { c ->
                if (c.moveToFirst()) existingCompleted = c.getInt(0) == 1
            }
            if (!existingCompleted || rec.completed) {
                sqlite.delete(
                    "daily_challenges",
                    "student_id = ? AND local_date = ?",
                    arrayOf(newId, rec.localDate),
                )
                sqlite.replaceOrThrow("daily_challenges", null, dailyChallengeContentValues(rec))
            }
        }
    }

    private fun remapQueuedOutboxStudent(sqlite: SQLiteDatabase, oldId: String, newId: String) {
        val updates = mutableListOf<Pair<String, String>>()
        val removals = mutableListOf<String>()
        sqlite.rawQuery("SELECT id, kind, payload_json FROM sync_outbox", null).use { c ->
            while (c.moveToNext()) {
                val id = c.getString(0)
                val kind = c.getString(1)
                val raw = c.getString(2)
                if (raw.contains(oldId)) {
                    val obj = runCatching { SyncCodec.json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
                    if (obj != null) {
                        if (kind == "student" && (obj["id"] as? JsonPrimitive)?.content == oldId) {
                            removals += id
                            continue
                        }
                        val mutable = obj.toMutableMap()
                        if ((mutable["studentId"] as? JsonPrimitive)?.content == oldId) {
                            mutable["studentId"] = JsonPrimitive(newId)
                        }
                        if (kind == "dailyChallenge" && (mutable["id"] as? JsonPrimitive)?.content?.startsWith("${oldId}_") == true) {
                            val date = (mutable["localDate"] as? JsonPrimitive)?.content
                            if (date != null) mutable["id"] = JsonPrimitive("${newId}_$date")
                        }
                        updates += id to JsonObject(mutable).toString()
                    }
                }
            }
        }
        for (id in removals) {
            sqlite.delete("sync_outbox", "id = ?", arrayOf(id))
        }
        for ((id, newPayload) in updates) {
            val cv = ContentValues().apply { put("payload_json", newPayload) }
            sqlite.update("sync_outbox", cv, "id = ?", arrayOf(id))
        }
    }

    private fun stripLocalImportPrefixes(sqlite: SQLiteDatabase) {
        val sessions = loadAllSessions(sqlite)
        for (s in sessions) {
            val cleanId = SyncCodec.stripImportPrefix(s.id)
            if (cleanId == s.id) continue
            sqlite.execSQL(
                "INSERT OR IGNORE INTO practice_sessions (id, student_id, started_at_ms, ended_at_ms) VALUES (?, ?, ?, ?)",
                arrayOf<Any?>(cleanId, s.studentId, s.startedAtMs, s.endedAtMs),
            )
            sqlite.execSQL("UPDATE attempts SET session_id = ? WHERE session_id = ?", arrayOf(cleanId, s.id))
            sqlite.delete("practice_sessions", "id = ?", arrayOf(s.id))
        }

        val attempts = loadAllAttempts(sqlite)
        for (a in attempts) {
            val cleanId = SyncCodec.stripImportPrefix(a.id)
            val cleanSessionId = SyncCodec.stripImportPrefix(a.sessionId)
            if (cleanId == a.id && cleanSessionId == a.sessionId) continue
            var alreadyExists = false
            sqlite.rawQuery(
                "SELECT 1 FROM attempts WHERE id = ? AND id != ?",
                arrayOf(cleanId, a.id),
            ).use { c ->
                alreadyExists = c.moveToFirst()
            }
            if (alreadyExists) {
                sqlite.delete("attempts", "id = ?", arrayOf(a.id))
            } else {
                val cv = ContentValues().apply {
                    put("id", cleanId)
                    put("session_id", cleanSessionId)
                }
                sqlite.update("attempts", cv, "id = ?", arrayOf(a.id))
            }
        }
    }

    private fun applyServerStateInTransaction(sqlite: SQLiteDatabase, state: SyncStateResponse) {
        for (st in state.students) {
            var studentExists = false
            sqlite.rawQuery("SELECT 1 FROM students WHERE id = ? LIMIT 1", arrayOf(st.id)).use { c ->
                studentExists = c.moveToFirst()
            }
            val cv = ContentValues().apply {
                put("id", st.id)
                put("name", st.name)
                put("avatar", st.avatar)
                put("created_at_ms", SyncCodec.parseIsoMs(st.createdAt))
            }
            if (studentExists) {
                sqlite.update("students", cv, "id = ?", arrayOf(st.id))
            } else {
                sqlite.insertOrThrow("students", null, cv)
            }
        }

        for (session in state.sessions) {
            val startedMs = SyncCodec.parseIsoMs(session.startedAt)
            val serverEndedMs = session.endedAt?.let { SyncCodec.parseIsoMs(it) }
            var localEndedMs: Long? = null
            var exists = false
            sqlite.rawQuery(
                "SELECT ended_at_ms FROM practice_sessions WHERE id = ?",
                arrayOf(session.id),
            ).use { c ->
                if (c.moveToFirst()) {
                    exists = true
                    localEndedMs = if (c.isNull(0)) null else c.getLong(0)
                }
            }
            val localEndedSnapshot = localEndedMs
            val mergedEndedMs = when {
                serverEndedMs != null && localEndedSnapshot != null -> maxOf(serverEndedMs, localEndedSnapshot)
                else -> serverEndedMs ?: localEndedSnapshot
            }
            val cv = ContentValues().apply {
                put("id", session.id)
                put("student_id", session.studentId)
                put("started_at_ms", startedMs)
                if (mergedEndedMs != null) put("ended_at_ms", mergedEndedMs) else putNull("ended_at_ms")
            }
            if (exists) {
                sqlite.update("practice_sessions", cv, "id = ?", arrayOf(session.id))
            } else {
                sqlite.insertOrThrow("practice_sessions", null, cv)
            }
        }

        for (attempt in state.attempts) {
            var matchId: String? = null
            sqlite.rawQuery(
                "SELECT id FROM attempts WHERE id = ? OR (session_id = ? AND question_id = ?) LIMIT 1",
                arrayOf(attempt.id, attempt.sessionId, attempt.questionId),
            ).use { c ->
                if (c.moveToFirst()) matchId = c.getString(0)
            }
            val targetId = matchId ?: attempt.id
            val cv = ContentValues().apply {
                put("id", targetId)
                put("student_id", attempt.studentId)
                put("session_id", attempt.sessionId)
                put("question_id", attempt.questionId)
                put("response_json", attempt.response.toString())
                put("is_correct", if (attempt.isCorrect) 1 else 0)
                if (attempt.confidence != null) put("confidence", attempt.confidence) else putNull("confidence")
                if (attempt.firstActionMs != null) put("first_action_ms", attempt.firstActionMs) else putNull("first_action_ms")
                put("total_ms", attempt.totalMs)
                put("listen_count", attempt.listenCount)
                put("answered_at_ms", SyncCodec.parseIsoMs(attempt.answeredAt))
                put("local_date", attempt.localDate)
                if (attempt.selectionReason != null) put("selection_reason", attempt.selectionReason) else putNull("selection_reason")
                if (attempt.scratchpad != null) put("scratchpad", attempt.scratchpad) else putNull("scratchpad")
                if (attempt.scratchpadStrokes != null) put("scratchpad_strokes", attempt.scratchpadStrokes) else putNull("scratchpad_strokes")
            }
            sqlite.replaceOrThrow("attempts", null, cv)
        }

        for (dc in state.dailyChallenges) {
            var localCompleted = false
            sqlite.rawQuery(
                "SELECT completed FROM daily_challenges WHERE student_id = ? AND local_date = ?",
                arrayOf(dc.studentId, dc.localDate),
            ).use { c ->
                if (c.moveToFirst()) localCompleted = c.getInt(0) == 1
            }
            if (!localCompleted || dc.completed) {
                sqlite.delete(
                    "daily_challenges",
                    "student_id = ? AND local_date = ?",
                    arrayOf(dc.studentId, dc.localDate),
                )
                val rec = DailyChallengeRecord(
                    id = dc.id,
                    studentId = dc.studentId,
                    localDate = dc.localDate,
                    questionId = dc.questionId,
                    strand = dc.strand,
                    difficultyBand = dc.difficultyBand,
                    completed = dc.completed,
                    isCorrect = dc.isCorrect,
                    bonusPoints = dc.bonusPoints,
                    completedAtMs = dc.completedAt?.let { SyncCodec.parseIsoMs(it) },
                )
                sqlite.replaceOrThrow("daily_challenges", null, dailyChallengeContentValues(rec))
            }
        }

        for (note in state.notes) {
            val cv = ContentValues().apply {
                put("id", note.id)
                put("student_id", note.studentId)
                put("body", note.body)
                put("author_label", note.authorEmail)
                put("created_at_ms", SyncCodec.parseIsoMs(note.createdAt))
                if (note.deletedAt != null) {
                    put("deleted_at_ms", SyncCodec.parseIsoMs(note.deletedAt))
                } else {
                    putNull("deleted_at_ms")
                }
            }
            sqlite.replaceOrThrow("parent_notes", null, cv)
        }
    }

    private fun dailyChallengeContentValues(record: DailyChallengeRecord): ContentValues =
        ContentValues().apply {
            put("id", record.id)
            put("student_id", record.studentId)
            put("local_date", record.localDate)
            put("question_id", record.questionId)
            put("strand", record.strand)
            put("difficulty_band", record.difficultyBand)
            put("completed", if (record.completed) 1 else 0)
            put("is_correct", if (record.isCorrect) 1 else 0)
            put("bonus_points", record.bonusPoints)
            if (record.completedAtMs != null) {
                put("completed_at_ms", record.completedAtMs)
            } else {
                putNull("completed_at_ms")
            }
        }

    private fun loadAllStudents(sqlite: SQLiteDatabase): List<StudentRecord> {
        val list = mutableListOf<StudentRecord>()
        sqlite.rawQuery("SELECT id, name, avatar, created_at_ms FROM students ORDER BY created_at_ms ASC", null).use { c ->
            while (c.moveToNext()) {
                list += StudentRecord(
                    id = c.getString(0),
                    name = c.getString(1),
                    avatar = c.getString(2),
                    createdAtMs = c.getLong(3),
                )
            }
        }
        return list
    }

    private fun loadAllSessions(sqlite: SQLiteDatabase): List<LocalSessionSnapshot> {
        val list = mutableListOf<LocalSessionSnapshot>()
        sqlite.rawQuery("SELECT id, student_id, started_at_ms, ended_at_ms FROM practice_sessions", null).use { c ->
            while (c.moveToNext()) {
                list += LocalSessionSnapshot(
                    id = c.getString(0),
                    studentId = c.getString(1),
                    startedAtMs = c.getLong(2),
                    endedAtMs = if (c.isNull(3)) null else c.getLong(3),
                )
            }
        }
        return list
    }

    private fun loadAllAttempts(sqlite: SQLiteDatabase): List<AttemptEntity> {
        val list = mutableListOf<AttemptEntity>()
        sqlite.rawQuery(
            """
            SELECT id, student_id, session_id, question_id, response_json, is_correct,
                   confidence, first_action_ms, total_ms, listen_count, answered_at_ms,
                   local_date, selection_reason, scratchpad, scratchpad_strokes
            FROM attempts
            ORDER BY answered_at_ms ASC
            """.trimIndent(),
            null,
        ).use { c ->
            while (c.moveToNext()) {
                list += AttemptEntity(
                    id = c.getString(0),
                    studentId = c.getString(1),
                    sessionId = c.getString(2),
                    questionId = c.getString(3),
                    responseJson = c.getString(4),
                    isCorrect = c.getInt(5) == 1,
                    confidence = if (c.isNull(6)) null else c.getString(6),
                    firstActionMs = if (c.isNull(7)) null else c.getInt(7),
                    totalMs = c.getInt(8),
                    listenCount = c.getInt(9),
                    answeredAtMs = c.getLong(10),
                    localDate = c.getString(11),
                    selectionReason = if (c.isNull(12)) null else c.getString(12),
                    scratchpad = if (c.isNull(13)) null else c.getString(13),
                    scratchpadStrokes = if (c.isNull(14)) null else c.getInt(14),
                )
            }
        }
        return list
    }

    private fun loadAllDailyChallenges(sqlite: SQLiteDatabase): List<DailyChallengeRecord> {
        val list = mutableListOf<DailyChallengeRecord>()
        sqlite.rawQuery(
            """
            SELECT id, student_id, local_date, question_id, strand, difficulty_band,
                   completed, is_correct, bonus_points, completed_at_ms
            FROM daily_challenges
            """.trimIndent(),
            null,
        ).use { c ->
            while (c.moveToNext()) {
                list += DailyChallengeRecord(
                    id = c.getString(0),
                    studentId = c.getString(1),
                    localDate = c.getString(2),
                    questionId = c.getString(3),
                    strand = c.getString(4),
                    difficultyBand = c.getInt(5),
                    completed = c.getInt(6) == 1,
                    isCorrect = c.getInt(7) == 1,
                    bonusPoints = c.getInt(8),
                    completedAtMs = if (c.isNull(9)) null else c.getLong(9),
                )
            }
        }
        return list
    }

    private fun loadAllNotesIncludingDeleted(sqlite: SQLiteDatabase): List<LocalNoteSnapshot> {
        val list = mutableListOf<LocalNoteSnapshot>()
        sqlite.rawQuery(
            "SELECT id, student_id, body, author_label, created_at_ms, deleted_at_ms FROM parent_notes",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                list += LocalNoteSnapshot(
                    note = ParentNoteRecord(
                        id = c.getString(0),
                        studentId = c.getString(1),
                        body = c.getString(2),
                        authorLabel = c.getString(3),
                        createdAtMs = c.getLong(4),
                    ),
                    deletedAtMs = if (c.isNull(5)) null else c.getLong(5),
                )
            }
        }
        return list
    }
}
