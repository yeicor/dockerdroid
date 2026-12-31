package com.github.yeicor.dockerdroid

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DockerEventsTest {
    private fun sampleJson(): String = """
        {
          "events": [
            {
              "type": "container",
              "action": "die",
              "actorId": "abcdef0123456789",
              "actorName": "web",
              "image": "ghcr.io/example/web:2.4",
              "scope": "local",
              "time": 1800000000,
              "timeNano": 1800000000123456789,
              "attributes": {
                "name": "web",
                "image": "ghcr.io/example/web:2.4",
                "exitCode": "0",
                "signal": "TERM",
                "com.docker.compose.project": "demo-app",
                "com.docker.compose.service": "web"
              }
            },
            {
              "type": "image",
              "action": "pull",
              "actorId": "sha256:111111111111",
              "actorName": "alpine:3.20",
              "image": "alpine:3.20",
              "time": 1799999900,
              "timeNano": 1799999900000000000,
              "attributes": {"name": "alpine:3.20"}
            }
          ]
        }
    """.trimIndent()

    @Test
    fun parsesEventsWithComputedLabelsAndDetails() {
        val events = parseDockerEvents(JSONObject(sampleJson()))
        assertEquals(2, events.size)
        val container = events[0]
        assertEquals("container", container.type)
        assertEquals("die", container.action)
        assertEquals("web", container.actorLabel)
        assertEquals("abcdef012345", container.shortActorId)
        assertEquals(1_800_000_000_123L, container.timestampMillis)
        assertEquals("demo-app/web", container.composeLabel)
        val detail = container.detailText()
        assertTrue(detail.contains("ghcr.io/example/web:2.4"))
        assertTrue(detail.contains("exit 0"))
        assertTrue(detail.contains("signal TERM"))
        assertTrue(detail.contains("demo-app/web"))
        assertFalse(detail.contains("local"))

        val image = events[1]
        assertEquals("sha256:111111111111".removePrefix("sha256:"), image.shortActorId)
        assertEquals("alpine:3.20", image.actorLabel)
        assertFalse("duplicate image/actor text is hidden", image.detailText().contains("alpine:3.20"))

        val fallback = DockerEvent(
            type = "volume",
            action = "create",
            actorId = "sha256:222222222222",
            actorName = "",
            image = "",
            scope = "local",
            time = 0,
            timeNano = 0,
            attributes = emptyMap(),
        )
        assertEquals("222222222222", fallback.actorLabel)
        assertEquals(0L, fallback.timestampMillis)
    }

    @Test
    fun filtersByTypeAndQueryTokens() {
        val events = parseDockerEvents(JSONObject(sampleJson()))
        assertEquals(2, filterDockerEvents(events, "all", "").size)
        assertEquals(1, filterDockerEvents(events, "container", "").size)
        assertEquals(1, filterDockerEvents(events, "image", "").size)
        assertEquals(0, filterDockerEvents(events, "volume", "").size)
        assertEquals(0, filterDockerEvents(events, "other", "").size)
        assertEquals(1, filterDockerEvents(events, "all", "demo-app web").size)
        assertEquals(1, filterDockerEvents(events, "all", "ALPINE").size)
        assertEquals(1, filterDockerEvents(events, "all", "exitCode=0").size)
        assertEquals(0, filterDockerEvents(events, "container", "alpine").size)
    }

    @Test
    fun formatsRelativeTimesAndReports() {
        val now = 1_800_000_000_000L
        assertEquals("just now", formatDockerEventTime(now - 20_000L, now))
        assertEquals("5m ago", formatDockerEventTime(now - 5 * 60_000L, now))
        assertEquals("2h ago", formatDockerEventTime(now - 2 * 3_600_000L, now))
        assertTrue(formatDockerEventTime(now - 3 * 86_400_000L, now).isNotBlank())
        assertEquals("", formatDockerEventTime(0L, now))

        val events = parseDockerEvents(JSONObject(sampleJson()))
        val report = dockerEventsReport(events)
        assertTrue(report.contains("container die  web"))
        assertTrue(report.contains("exit 0"))
        assertTrue(report.contains("image pull  alpine:3.20"))
    }
}
