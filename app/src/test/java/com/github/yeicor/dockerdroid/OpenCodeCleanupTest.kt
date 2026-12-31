package com.github.yeicor.dockerdroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenCodeCleanupTest {
    @Test
    fun parsesEmptyV267SessionList() {
        val page = parseOpenCodeSessionList(
            """{"data":[],"cursor":{"previous":null,"next":null}}"""
        )
        assertTrue(page.sessions.isEmpty())
        assertNull(page.nextCursor)
    }

    @Test
    fun parsesSessionItemsAndCursorShapes() {
        val raw = """
            {"cursor":{"previous":null,"next":"cursor-2"},"data":[
              {"id":"ses_one","time":{"created":1700000000000,"updated":1700000200000},"parentID":null},
              {"id":"ses_child","time":{"created":1700000000000,"updated":1700000100000},"parentID":"ses_one"},
              {"id":"ses_two","time":{"created":1700000000,"updated":1700000300},"parentId":"ses_parent"}
            ]}
        """.trimIndent()
        val page = parseOpenCodeSessionList(raw)
        assertEquals("cursor-2", page.nextCursor)
        assertEquals(3, page.sessions.size)
        assertEquals("ses_one", page.sessions[0].id)
        assertEquals(1700000000000L, page.sessions[0].createdAt)
        assertEquals(1700000200000L, page.sessions[0].updatedAt)
        assertNull(page.sessions[0].parentId)
        assertEquals("ses_one", page.sessions[1].parentId)
        assertEquals(1700000000000L, page.sessions[2].createdAt)
        assertEquals(1700000300000L, page.sessions[2].updatedAt)
        assertEquals("ses_parent", page.sessions[2].parentId)

        val stringCursor = parseOpenCodeSessionList(
            """{"data":[{"id":"ses_x","time":{"created":1,"updated":2}}],"cursor":"next-token"}"""
        )
        assertEquals("next-token", stringCursor.nextCursor)
        val arrayOnly = parseOpenCodeSessionList("""[{"id":"ses_y","time":{"created":10,"updated":20}}]""")
        assertEquals(listOf("ses_y"), arrayOnly.sessions.map { it.id })
        assertNull(arrayOnly.nextCursor)
    }

    @Test
    fun rejectsInvalidSessionJson() {
        assertThrows(IllegalArgumentException::class.java) { parseOpenCodeSessionList("not json") }
        assertThrows(IllegalArgumentException::class.java) { parseOpenCodeSessionList("""{"cursor":null}""") }
        assertThrows(IllegalArgumentException::class.java) { parseOpenCodeSessionList("   ") }
    }

    @Test
    fun buildsValidatedSessionCommands() {
        assertEquals(
            listOf("opencode", "api", "session.list", "--param", "limit=50"),
            openCodeSessionListCommand(50),
        )
        assertEquals(
            listOf(
                "opencode", "api", "session.list",
                "--param", "limit=100",
                "--param", "cursor=abc_123",
            ),
            openCodeSessionListCommand(cursor = " abc_123 "),
        )
        assertEquals(
            listOf("opencode", "api", "session.remove", "--param", "sessionID=ses_abc-123"),
            openCodeSessionDeleteCommand(" ses_abc-123 "),
        )
        assertThrows(IllegalArgumentException::class.java) {
            openCodeSessionDeleteCommand("ses bad")
        }
        assertThrows(IllegalArgumentException::class.java) {
            openCodeSessionDeleteCommand("")
        }
        assertTrue(isValidOpenCodeSessionId("ses_abc-123"))
        assertFalse(isValidOpenCodeSessionId("ses/../../bad"))
    }

    @Test
    fun filtersOldTopLevelSessionsByUpdatedTime() {
        val day = 24L * 60L * 60L * 1000L
        val now = 100 * day
        val sessions = listOf(
            OpenCodeSessionSummary("old", now - 40 * day, now - 31 * day, null),
            OpenCodeSessionSummary("recent-update", now - 40 * day, now - 10 * day, null),
            OpenCodeSessionSummary("new", now - 2 * day, now - day, null),
            OpenCodeSessionSummary("child-old", now - 50 * day, now - 50 * day, "old"),
            OpenCodeSessionSummary("unknown-time", 0, 0, null),
        )
        assertEquals(
            listOf("old"),
            filterOpenCodeSessionsForCleanup(sessions, OpenCodeCleanupAge.DAYS_30, now).map { it.id },
        )
        assertEquals(
            listOf("old", "recent-update"),
            filterOpenCodeSessionsForCleanup(sessions, OpenCodeCleanupAge.DAYS_7, now).map { it.id },
        )
        assertEquals(
            listOf("old", "recent-update", "new", "unknown-time"),
            filterOpenCodeSessionsForCleanup(sessions, OpenCodeCleanupAge.ALL, now).map { it.id },
        )
        assertEquals(
            listOf("old", "recent-update", "new", "unknown-time"),
            topLevelOpenCodeSessions(sessions).map { it.id },
        )
    }

    @Test
    fun paginatesDeduplicatesAndStopsRepeatedCursor() {
        val commands = ArrayList<List<String>>()
        val pages = ArrayDeque(
            listOf(
                """{"data":[{"id":"ses_a","time":{"created":1700000000000,"updated":1700000000000}}],"cursor":{"next":"p2"}}""",
                """{"data":[{"id":"ses_a","time":{"created":1700000000000,"updated":1700000000000}},{"id":"ses_b","time":{"created":1700000100000,"updated":1700000100000}}],"cursor":{"next":"p2"}}""",
            )
        )
        val sessions = loadOpenCodeSessions { cmd ->
            commands.add(cmd)
            ExecRunResult(pages.removeFirst(), 0, false)
        }
        assertEquals(listOf("ses_b", "ses_a"), sessions.map { it.id })
        assertEquals(2, commands.size)
        assertTrue(commands[1].contains("cursor=p2"))
    }

    @Test
    fun surfacesExecErrors() {
        val failure = assertThrows(IllegalStateException::class.java) {
            loadOpenCodeSessions { ExecRunResult("HTTP 404 Not Found", 1, false) }
        }
        assertEquals("HTTP 404 Not Found", failure.message)
        val jsonFailure = assertThrows(IllegalStateException::class.java) {
            loadOpenCodeSessions {
                ExecRunResult(
                    """{"_tag":"SessionNotFoundError","message":"Session not found: ses_x"}""" + "\nHTTP 404 Not Found",
                    1,
                    false,
                )
            }
        }
        assertEquals("Session not found: ses_x", jsonFailure.message)
        assertEquals(
            "Could not list OpenCode sessions",
            openCodeCommandError("", "Could not list OpenCode sessions"),
        )
        val longOutput = "x".repeat(300)
        assertEquals("x".repeat(240) + "…", openCodeCommandError(longOutput, "fallback"))
    }
}
