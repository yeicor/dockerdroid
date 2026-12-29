package io.dockerdroid.ai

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
}
