package com.puzzlequest.app

import com.puzzlequest.app.data.db.AttemptEntity
import com.puzzlequest.app.data.db.DailyChallengeRecord
import com.puzzlequest.app.data.db.ParentNoteRecord
import com.puzzlequest.app.data.db.StudentRecord
import com.puzzlequest.app.engine.Grading
import com.puzzlequest.app.engine.PlayerResponse
import com.puzzlequest.app.sync.FirstSyncPlanner
import com.puzzlequest.app.sync.LocalAttemptSnapshot
import com.puzzlequest.app.sync.LocalNoteSnapshot
import com.puzzlequest.app.sync.LocalSessionSnapshot
import com.puzzlequest.app.sync.RemoteAttempt
import com.puzzlequest.app.sync.RemoteDailyChallenge
import com.puzzlequest.app.sync.RemoteNote
import com.puzzlequest.app.sync.RemoteSession
import com.puzzlequest.app.sync.RemoteStudent
import com.puzzlequest.app.sync.SyncCodec
import com.puzzlequest.app.sync.SyncStateResponse
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncTest {

    @Test
    fun sanitizeResponseJsonDropsNullOptionalFields() {
        val rawChoice = Grading.encodeResponse(PlayerResponse.Choice(index = 1, value = null))
        val cleanChoice = SyncCodec.sanitizeResponseJson(rawChoice)
        assertEquals("choice", cleanChoice["type"]?.jsonPrimitive?.content)
        assertEquals("1", cleanChoice["index"]?.jsonPrimitive?.content)
        assertFalse(cleanChoice.containsKey("value"))

        val rawStep = Grading.encodeResponse(PlayerResponse.Step(index = 2, secondIndex = null))
        val cleanStep = SyncCodec.sanitizeResponseJson(rawStep)
        assertEquals("step", cleanStep["type"]?.jsonPrimitive?.content)
        assertFalse(cleanStep.containsKey("secondIndex"))
    }

    @Test
    fun stripImportPrefixUnwrapsRepeatedWebPrefixes() {
        val uuid = "7d0f7a3e-9a51-4c1e-8f7a-2b8d8f6a1c01"
        assertEquals(uuid, SyncCodec.stripImportPrefix("web:local1:server1:$uuid"))
        assertEquals(uuid, SyncCodec.stripImportPrefix("web:l1:s1:web:l2:s2:$uuid"))
        assertEquals("$uuid:q-1", SyncCodec.stripImportPrefix("$uuid:q-1"))
    }

    @Test
    fun firstSyncPlannerRemapsAishikStripsImportsAndQueuesAndroidDeltas() {
        val localAishikId = "a1541600-0000-4000-8000-000000000001"
        val canonicalAishikId = "3440aa3f-05a1-4433-bf39-3580e761e155"
        val serverSessionId = "0b7f5e0e-2f0d-4a57-9d2b-3c1a8e7d9f10"
        val serverAttemptId = "7d0f7a3e-9a51-4c1e-8f7a-2b8d8f6a1c01"
        val androidSessionId = "99999999-1111-4111-8111-111111111111"

        val localStudents = listOf(
            StudentRecord(id = localAishikId, name = "Aishik", avatar = "🏎️", createdAtMs = 1_700_000_000_000L),
        )
        val importedSessionId = "web:$localAishikId:$canonicalAishikId:$serverSessionId"
        val localSessions = listOf(
            LocalSessionSnapshot(importedSessionId, localAishikId, 1_795_743_000_000L, 1_795_743_584_000L),
            LocalSessionSnapshot(androidSessionId, localAishikId, 1_797_600_000_000L, 1_797_600_300_000L),
        )
        val localAttempts = listOf(
            // Web-imported attempt already on server (should NOT be queued)
            LocalAttemptSnapshot(
                AttemptEntity(
                    id = "web:$localAishikId:$canonicalAishikId:$serverAttemptId",
                    studentId = localAishikId,
                    sessionId = importedSessionId,
                    questionId = "md-car-wash-change",
                    responseJson = """{"type":"numeric","value":12.0}""",
                    isCorrect = true,
                    confidence = "HIGH",
                    firstActionMs = 3000,
                    totalMs = 8000,
                    listenCount = 0,
                    answeredAtMs = 1_795_743_584_000L,
                    localDate = "2026-11-27",
                    selectionReason = null,
                    scratchpad = null,
                    scratchpadStrokes = null,
                ),
                sessionStartedAtMs = 1_795_743_000_000L,
            ),
            // Android-only attempt played on 2026-12-18 (MUST be queued with canonical Aishik ID)
            LocalAttemptSnapshot(
                AttemptEntity(
                    id = "$androidSessionId:ixl-round10-43",
                    studentId = localAishikId,
                    sessionId = androidSessionId,
                    questionId = "ixl-round10-43",
                    responseJson = """{"type":"choice","index":1,"value":"40"}""",
                    isCorrect = true,
                    confidence = null,
                    firstActionMs = 2100,
                    totalMs = 5400,
                    listenCount = 1,
                    answeredAtMs = 1_797_600_120_000L,
                    localDate = "2026-12-18",
                    selectionReason = "Today's mix",
                    scratchpad = "DIGITAL",
                    scratchpadStrokes = 5,
                ),
                sessionStartedAtMs = 1_797_600_000_000L,
            ),
        )
        val localDaily = listOf(
            DailyChallengeRecord(
                id = "${localAishikId}_2026-12-18",
                studentId = localAishikId,
                localDate = "2026-12-18",
                questionId = "ixl-round10-43",
                strand = "NUMBER_BASE_TEN",
                difficultyBand = 3,
                completed = true,
                isCorrect = true,
                bonusPoints = 20,
                completedAtMs = 1_797_600_120_000L,
            ),
        )
        val activeNoteId = "8d0f7a3e-9a51-4c1e-8f7a-2b8d8f6a1c02"
        val deletedLocalNoteId = "8d0f7a3e-9a51-4c1e-8f7a-2b8d8f6a1c03"
        val localNotes = listOf(
            LocalNoteSnapshot(
                ParentNoteRecord(activeNoteId, localAishikId, "Solved quickly!", "Parent", 1_797_600_400_000L),
                deletedAtMs = null,
            ),
            LocalNoteSnapshot(
                ParentNoteRecord(deletedLocalNoteId, localAishikId, "Scratch note", "Parent", 1_797_600_450_000L),
                deletedAtMs = 1_797_600_460_000L,
            ),
        )

        val serverState = SyncStateResponse(
            serverTime = "2026-12-19T00:00:00.000Z",
            incremental = false,
            students = listOf(
                RemoteStudent(canonicalAishikId, "Aishik", "🏎️", "2026-09-01T10:00:00.000Z"),
            ),
            sessions = listOf(
                RemoteSession(serverSessionId, canonicalAishikId, "2026-11-27T01:30:00.000Z", "2026-11-27T01:39:44.000Z"),
            ),
            attempts = listOf(
                RemoteAttempt(
                    id = serverAttemptId,
                    studentId = canonicalAishikId,
                    sessionId = serverSessionId,
                    questionId = "md-car-wash-change",
                    response = SyncCodec.sanitizeResponseJson("""{"type":"numeric","value":12}"""),
                    isCorrect = true,
                    totalMs = 8000,
                    listenCount = 0,
                    answeredAt = "2026-11-27T01:39:44.000Z",
                    localDate = "2026-11-27",
                ),
            ),
        )

        val plan = FirstSyncPlanner.plan(
            localStudents = localStudents,
            localSessions = localSessions,
            localAttempts = localAttempts,
            localDailyChallenges = localDaily,
            localNotes = localNotes,
            serverState = serverState,
        )

        assertEquals(mapOf(localAishikId to canonicalAishikId), plan.studentIdRemap)
        // Expected 4 queued deltas: 1 Android attempt, 1 Android sessionEnd, 1 dailyChallenge, 1 active note
        assertEquals(4, plan.outboxItems.size)
        val kinds = plan.outboxItems.map { it.kind }.toSet()
        assertEquals(setOf("attempt", "sessionEnd", "dailyChallenge", "noteUpsert"), kinds)

        val attemptItem = plan.outboxItems.first { it.kind == "attempt" }
        val attemptJson = SyncCodec.json.parseToJsonElement(attemptItem.payloadJson).jsonObject
        assertEquals(canonicalAishikId, attemptJson["studentId"]?.jsonPrimitive?.content)
        assertEquals("$androidSessionId:ixl-round10-43", attemptJson["id"]?.jsonPrimitive?.content)
        assertFalse(attemptJson.containsKey("isCorrect"))

        val dcItem = plan.outboxItems.first { it.kind == "dailyChallenge" }
        val dcJson = SyncCodec.json.parseToJsonElement(dcItem.payloadJson).jsonObject
        assertEquals("${canonicalAishikId}_2026-12-18", dcJson["id"]?.jsonPrimitive?.content)
        assertTrue(dcJson["isCorrect"]?.jsonPrimitive?.boolean == true)
    }

    @Test
    fun syncStateResponseDeserializesWebApiPayload() {
        val raw = """
            {
              "serverTime": "2026-12-19T03:50:00.000Z",
              "incremental": true,
              "students": [
                { "id": "3440aa3f-05a1-4433-bf39-3580e761e155", "name": "Aishik", "avatar": "🏎️", "createdAt": "2026-09-01T10:00:00.000Z" }
              ],
              "sessions": [],
              "attempts": [],
              "dailyChallenges": [
                {
                  "id": "3440aa3f-05a1-4433-bf39-3580e761e155_2026-12-19",
                  "studentId": "3440aa3f-05a1-4433-bf39-3580e761e155",
                  "localDate": "2026-12-19",
                  "questionId": "q1",
                  "strand": "MEASUREMENT_DATA",
                  "difficultyBand": 3,
                  "completed": true,
                  "isCorrect": true,
                  "bonusPoints": 20,
                  "completedAt": "2026-12-19T03:45:00.000Z"
                }
              ],
              "notes": [
                {
                  "id": "8d0f7a3e-9a51-4c1e-8f7a-2b8d8f6a1c02",
                  "studentId": "3440aa3f-05a1-4433-bf39-3580e761e155",
                  "body": "Great work",
                  "authorEmail": "parent@example.com",
                  "createdAt": "2026-12-19T03:40:00.000Z",
                  "deletedAt": "2026-12-19T03:41:00.000Z"
                }
              ]
            }
        """.trimIndent()
        val parsed = SyncCodec.json.decodeFromString<SyncStateResponse>(raw)
        assertTrue(parsed.incremental)
        assertEquals(1, parsed.students.size)
        assertEquals(1, parsed.dailyChallenges.size)
        assertEquals("2026-12-19T03:41:00.000Z", parsed.notes.single().deletedAt)

        val encodedBatch = SyncCodec.encodeItemsBatch(
            listOf(
                SyncCodec.noteDeleteItemJson("8d0f7a3e-9a51-4c1e-8f7a-2b8d8f6a1c02", 1_797_600_500_000L).toString(),
            ),
        )
        val batchObj = SyncCodec.json.parseToJsonElement(encodedBatch).jsonObject
        assertEquals("noteDelete", batchObj["items"]!!.jsonArray[0].jsonObject["kind"]!!.jsonPrimitive.content)
        assertFalse(batchObj["items"]!!.jsonArray[0].jsonObject["deletedAt"] is JsonNull)
    }
}
