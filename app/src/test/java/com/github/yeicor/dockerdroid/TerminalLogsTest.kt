package com.github.yeicor.dockerdroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TerminalLogsTest {
    @Test
    fun initialFetchReturnsAllLines() {
        assertEquals(
            listOf("one", "two"),
            computeLogNewLines("", "one\r\ntwo\r\n"),
        )
    }

    @Test
    fun unchangedOutputProducesNoLines() {
        val same = "a\nb\n"
        assertTrue(computeLogNewLines(same, same).isEmpty())
    }

    @Test
    fun appendsOnlyNewTailLines() {
        val previous = "alpha\nbeta\n"
        val current = "alpha\nbeta\ngamma\ndelta\n"
        assertEquals(listOf("gamma", "delta"), computeLogNewLines(previous, current))
    }

    @Test
    fun handlesRollingTailWithNoOverlapAtOneLine() {
        val previous = "beta\ngamma\n"
        val current = "gamma\ndelta\n"
        assertEquals(listOf("delta"), computeLogNewLines(previous, current))
    }

    @Test
    fun normalizesCarriageReturns() {
        assertEquals(
            listOf("line1", "line2"),
            computeLogNewLines("", "line1\rline2\r"),
        )
    }

    @Test
    fun repeatedIdenticalLinesAreNotDropped() {
        assertEquals(
            listOf("repeat"),
            computeLogNewLines("repeat\nrepeat\n", "repeat\nrepeat\nrepeat\n"),
        )
    }

    @Test
    fun treatsCompletelyDisjointBurstAsNewLines() {
        assertEquals(
            listOf("new1", "new2"),
            computeLogNewLines("old1\nold2\n", "new1\nnew2\n"),
        )
    }

    @Test
    fun colorizesEngineLogSeverityAndRootdLines() {
        assertEquals(
            "\u001B[1;31mlevel=error\u001B[0m msg=boom",
            colorizeEngineLogLine("level=error msg=boom"),
        )
        assertEquals(
            "\u001B[1;33mwarning: low storage\u001B[0m",
            colorizeEngineLogLine("warning: low storage"),
        )
        assertEquals(
            "\u001B[1;32mdockerd is ready on /var/run/docker.sock\u001B[0m",
            colorizeEngineLogLine("dockerd is ready on /var/run/docker.sock"),
        )
        assertEquals(
            "2026/12/30 \u001B[36m[rootd]\u001B[0m starting",
            colorizeEngineLogLine("2026/12/30 [rootd] starting"),
        )
        assertEquals("plain info line", colorizeEngineLogLine("plain info line"))
        val preColored = "\u001B[35mcontainer color\u001B[0m"
        assertEquals(preColored, colorizeEngineLogLine(preColored))
    }

    @Test
    fun engineLogLevelTakesPrecedenceOverMessageTokens() {
        val warning = "time=2026 level=warning msg=\"Could not get os-release\" error=\"open /usr/lib/os-release: no such file\""
        assertEquals(
            "time=2026 \u001B[1;33mlevel=warning\u001B[0m msg=\"Could not get os-release\" error=\"open /usr/lib/os-release: no such file\"",
            colorizeEngineLogLine(warning),
        )
        val jsonWarning = """{"level":"warning","msg":"disk almost full","error":"no space"}"""
        assertEquals(
            "{\u001B[1;33m\"level\":\"warning\"\u001B[0m,\"msg\":\"disk almost full\",\"error\":\"no space\"}",
            colorizeEngineLogLine(jsonWarning),
        )
        val info = "time=2026 level=info msg=\"Daemon has completed initialization\""
        assertEquals(
            "\u001B[1;32m$info\u001B[0m",
            colorizeEngineLogLine(info),
        )
        val infoWithErrorField = "time=2026 level=info msg=\"ignored optional probe\" error=\"not found\""
        assertEquals(infoWithErrorField, colorizeEngineLogLine(infoWithErrorField))
    }

    @Test
    fun streamBufferEmitsCompleteLinesAcrossChunks() {
        val buffer = LogStreamLineBuffer()
        assertEquals(emptyList<String>(), buffer.append("hel"))
        assertEquals(listOf("hello"), buffer.append("lo\nwor"))
        assertEquals(listOf("world", "line"), buffer.append("ld\nline\n"))
        assertEquals(emptyList<String>(), buffer.flush())
    }

    @Test
    fun streamBufferKeepsEmptyLinesAndFlushesPartialLine() {
        val buffer = LogStreamLineBuffer()
        assertEquals(listOf("a", ""), buffer.append("a\n\n"))
        assertEquals(emptyList<String>(), buffer.append("partial"))
        assertEquals(listOf("partial"), buffer.flush())
        assertEquals(emptyList<String>(), buffer.flush())
    }

    @Test
    fun streamBufferHandlesSplitCrlfAndCrLineEndings() {
        val buffer = LogStreamLineBuffer()
        assertEquals(emptyList<String>(), buffer.append("one\r"))
        assertEquals(listOf("one", "two"), buffer.append("\ntwo\rthree\r"))
        assertEquals(listOf("three"), buffer.append("four"))
        assertEquals(listOf("four"), buffer.flush())
    }

    @Test
    fun streamBufferResetDropsPendingLine() {
        val buffer = LogStreamLineBuffer()
        assertEquals(emptyList<String>(), buffer.append("stale"))
        buffer.reset()
        assertEquals(listOf("fresh"), buffer.append("fresh\n"))
        assertEquals(emptyList<String>(), buffer.flush())
    }

    @Test
    fun formatsTerminalLinesOnlyForEngineLogs() {
        val lines = listOf("level=error boom", "plain")
        assertEquals(
            listOf("\u001B[1;31mlevel=error\u001B[0m boom", "plain"),
            formatLogLinesForTerminal(TerminalLogKind.ENGINE, lines),
        )
        assertEquals(lines, formatLogLinesForTerminal(TerminalLogKind.CONTAINER, lines))
        assertEquals(lines, formatLogLinesForTerminal(TerminalLogKind.SECURE_SESSION, lines))
    }

    @Test
    fun suppressesBenignOsReleaseWarningInEngineLogs() {
        val warning = "time=2026 level=warning msg=\"Could not get operating system name\" " +
            "error=\"open /usr/lib/os-release: no such file or directory\""
        assertTrue(isSuppressedEngineLogLine(warning))
        assertEquals(
            listOf("\u001B[1;32mdockerd is ready\u001B[0m"),
            formatLogLinesForTerminal(
                TerminalLogKind.ENGINE,
                listOf(warning, "dockerd is ready"),
            ),
        )
        assertEquals(
            listOf(warning),
            formatLogLinesForTerminal(TerminalLogKind.CONTAINER, listOf(warning)),
        )
    }

    @Test
    fun engineLogPreviewDropsAnsiAndNoiseAndKeepsTail() {
        val raw = buildString {
            appendLine("\u001B[36m[rootd]\u001B[0m starting")
            appendLine("time=2026 level=warning msg=\"Could not get operating system name\" error=\"open /usr/lib/os-release: no such file or directory\"")
            appendLine("dockerd is ready")
            appendLine("API bridge listening")
        }
        assertEquals(
            "[rootd] starting\ndockerd is ready\nAPI bridge listening",
            engineLogPreview(raw),
        )
        assertEquals(
            "dockerd is ready\nAPI bridge listening",
            engineLogPreview(raw, maxLines = 2),
        )
        assertEquals("", engineLogPreview(""))
    }
}
