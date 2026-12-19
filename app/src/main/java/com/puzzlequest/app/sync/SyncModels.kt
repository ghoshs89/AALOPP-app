package com.puzzlequest.app.sync

import com.puzzlequest.app.data.db.AttemptEntity
import com.puzzlequest.app.data.db.DailyChallengeRecord
import com.puzzlequest.app.data.db.ParentNoteRecord
import com.puzzlequest.app.data.db.StudentRecord
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.time.Instant

@Serializable
data class SyncStateResponse(
    val serverTime: String,
    val incremental: Boolean,
    val students: List<RemoteStudent> = emptyList(),
    val sessions: List<RemoteSession> = emptyList(),
    val attempts: List<RemoteAttempt> = emptyList(),
    val dailyChallenges: List<RemoteDailyChallenge> = emptyList(),
    val notes: List<RemoteNote> = emptyList(),
)

@Serializable
data class RemoteStudent(
    val id: String,
    val name: String,
    val avatar: String,
    val createdAt: String,
)

@Serializable
data class RemoteSession(
    val id: String,
    val studentId: String,
    val startedAt: String,
    val endedAt: String? = null,
)

@Serializable
data class RemoteAttempt(
    val id: String,
    val studentId: String,
    val sessionId: String,
    val questionId: String,
    val response: JsonObject,
    val isCorrect: Boolean,
    val confidence: String? = null,
    val firstActionMs: Int? = null,
    val totalMs: Int,
    val listenCount: Int,
    val answeredAt: String,
    val localDate: String,
    val selectionReason: String? = null,
    val scratchpad: String? = null,
    val scratchpadStrokes: Int? = null,
)

@Serializable
data class RemoteDailyChallenge(
    val id: String,
    val studentId: String,
    val localDate: String,
    val questionId: String,
    val strand: String,
    val difficultyBand: Int,
    val completed: Boolean,
    val isCorrect: Boolean,
    val bonusPoints: Int,
    val completedAt: String? = null,
)

@Serializable
data class RemoteNote(
    val id: String,
    val studentId: String,
    val body: String,
    val authorEmail: String,
    val createdAt: String,
    val deletedAt: String? = null,
)

@Serializable
data class OutboxEntry(
    val id: String,
    val kind: String,
    val payloadJson: String,
    val createdAtMs: Long,
    val attempts: Int = 0,
    val lastError: String? = null,
)

@Serializable
data class SyncBatchResponse(
    val saved: List<String> = emptyList(),
    val failed: List<FailedSyncItem> = emptyList(),
)

@Serializable
data class FailedSyncItem(
    val id: String? = null,
    val kind: String? = null,
    val error: String? = null,
)

object SyncCodec {
    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val webImportPrefixRegex = Regex("""^(?:web:[^:]+:[^:]+:)+""")

    fun stripImportPrefix(id: String): String = webImportPrefixRegex.replace(id, "")

    fun iso(epochMs: Long): String = Instant.ofEpochMilli(epochMs).toString()

    fun parseIsoMs(iso: String): Long = Instant.parse(iso).toEpochMilli()

    fun sanitizeResponseJson(rawJson: String): JsonObject {
        val obj = runCatching { json.parseToJsonElement(rawJson).jsonObject }.getOrNull()
            ?: return buildJsonObject {}
        val clean = LinkedHashMap<String, JsonElement>()
        for ((k, v) in obj) {
            if (v is JsonNull) continue
            if (k == "value" && v.toString() == "\"\"") continue
            clean[k] = v
        }
        return JsonObject(clean)
    }

    fun studentItemJson(student: StudentRecord): JsonObject = buildJsonObject {
        put("kind", "student")
        put("id", student.id)
        put("name", student.name)
        put("avatar", student.avatar)
        put("createdAt", iso(student.createdAtMs))
    }

    fun attemptItemJson(attempt: AttemptEntity, sessionStartedAtMs: Long): JsonObject = buildJsonObject {
        put("kind", "attempt")
        put("id", stripImportPrefix(attempt.id))
        put("studentId", attempt.studentId)
        put("sessionId", stripImportPrefix(attempt.sessionId))
        put("sessionStartedAt", iso(sessionStartedAtMs))
        put("questionId", attempt.questionId)
        put("response", sanitizeResponseJson(attempt.responseJson))
        val conf = attempt.confidence?.trim()?.uppercase()?.takeIf { it in setOf("LOW", "MEDIUM", "HIGH") }
        put("confidence", conf?.let { kotlinx.serialization.json.JsonPrimitive(it) } ?: JsonNull)
        put("firstActionMs", attempt.firstActionMs?.let { kotlinx.serialization.json.JsonPrimitive(it) } ?: JsonNull)
        put("totalMs", attempt.totalMs)
        put("listenCount", attempt.listenCount)
        put("answeredAt", iso(attempt.answeredAtMs))
        if (attempt.localDate.isNotBlank()) put("localDate", attempt.localDate)
        attempt.selectionReason?.takeIf { it.isNotBlank() }?.let { put("selectionReason", it.take(200)) }
        attempt.scratchpad?.trim()?.uppercase()?.takeIf { it in setOf("NONE", "DIGITAL", "PAPER") }
            ?.let { put("scratchpad", it) }
        attempt.scratchpadStrokes?.takeIf { it >= 0 }?.let { put("scratchpadStrokes", it) }
    }

    fun sessionEndItemJson(
        id: String,
        studentId: String,
        sessionId: String,
        sessionStartedAtMs: Long,
        endedAtMs: Long,
    ): JsonObject = buildJsonObject {
        put("kind", "sessionEnd")
        put("id", id)
        put("studentId", studentId)
        put("sessionId", stripImportPrefix(sessionId))
        put("sessionStartedAt", iso(sessionStartedAtMs))
        put("endedAt", iso(endedAtMs))
    }

    fun dailyChallengeItemJson(challenge: DailyChallengeRecord): JsonObject = buildJsonObject {
        put("kind", "dailyChallenge")
        put("id", challenge.id)
        put("studentId", challenge.studentId)
        put("localDate", challenge.localDate)
        put("questionId", challenge.questionId)
        put("strand", challenge.strand)
        put("difficultyBand", challenge.difficultyBand)
        put("completed", challenge.completed)
        put("isCorrect", challenge.isCorrect)
        put("bonusPoints", challenge.bonusPoints)
        put(
            "completedAt",
            challenge.completedAtMs?.let { kotlinx.serialization.json.JsonPrimitive(iso(it)) } ?: JsonNull,
        )
    }

    fun noteUpsertItemJson(note: ParentNoteRecord): JsonObject = buildJsonObject {
        put("kind", "noteUpsert")
        put("id", note.id)
        put("studentId", note.studentId)
        put("body", note.body)
        note.authorLabel.takeIf { it.isNotBlank() }?.let { put("authorEmail", it.take(200)) }
        put("createdAt", iso(note.createdAtMs))
    }

    fun noteDeleteItemJson(noteId: String, deletedAtMs: Long): JsonObject = buildJsonObject {
        put("kind", "noteDelete")
        put("id", noteId)
        put("deletedAt", iso(deletedAtMs))
    }

    fun encodeItemsBatch(payloadJsonStrings: List<String>): String {
        val elements = payloadJsonStrings.map { json.parseToJsonElement(it) }
        return buildJsonObject {
            put("items", JsonArray(elements))
        }.toString()
    }
}
