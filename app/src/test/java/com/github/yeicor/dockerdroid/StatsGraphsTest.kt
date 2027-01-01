package com.github.yeicor.dockerdroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StatsGraphsTest {
    private fun stats(
        cpu: Double = 0.0,
        memoryUsage: Long = 0,
        memoryLimit: Long = 0,
        networkRx: Long = 0,
        networkTx: Long = 0,
        blockRead: Long = 0,
        blockWrite: Long = 0,
        pids: Int = 0,
    ) = ContainerStats(
        cpuPercent = cpu,
        memoryUsage = memoryUsage,
        memoryLimit = memoryLimit,
        memoryPercent = if (memoryLimit > 0) memoryUsage * 100.0 / memoryLimit else 0.0,
        networkRx = networkRx,
        networkTx = networkTx,
        blockRead = blockRead,
        blockWrite = blockWrite,
        pids = pids,
    )

    @Test
    fun computesRatesFromCumulativeCounters() {
        val first = statsPoint(null, stats(cpu = 12.5, memoryUsage = 64, memoryLimit = 256, pids = 3), 3000)
        assertEquals(12.5, first.cpuPercent, 0.0)
        assertEquals(0.0, first.networkRxRate, 0.0)
        assertEquals(3, first.pids)

        val second = statsPoint(
            previous = stats(networkRx = 1024, networkTx = 512, blockRead = 100, blockWrite = 200),
            current = stats(networkRx = 3072, networkTx = 1536, blockRead = 700, blockWrite = 800),
            elapsedMillis = 2000,
        )
        assertEquals(1024.0, second.networkRxRate, 0.0)
        assertEquals(512.0, second.networkTxRate, 0.0)
        assertEquals(300.0, second.blockReadRate, 0.0)
        assertEquals(300.0, second.blockWriteRate, 0.0)
    }

    @Test
    fun ignoresCounterResetsAndInvalidDeltas() {
        val point = statsPoint(
            previous = stats(networkRx = 4096, blockRead = 4096),
            current = stats(networkRx = 100, blockRead = 100),
            elapsedMillis = 3000,
        )
        assertEquals(0.0, point.networkRxRate, 0.0)
        assertEquals(0.0, point.blockReadRate, 0.0)
        assertEquals(0.0, statsPoint(null, stats(), 0).networkTxRate, 0.0)
    }

    @Test
    fun aggregatesComposeProjectStats() {
        val aggregate = aggregateContainerStats(
            listOf(
                stats(cpu = 10.0, memoryUsage = 100, memoryLimit = 400, networkRx = 10, pids = 2),
                stats(cpu = 5.5, memoryUsage = 200, memoryLimit = 600, networkRx = 20, pids = 4),
            )
        )
        assertEquals(15.5, aggregate.cpuPercent, 0.0)
        assertEquals(300, aggregate.memoryUsage)
        assertEquals(1000, aggregate.memoryLimit)
        assertEquals(30.0, aggregate.memoryPercent, 0.0)
        assertEquals(30, aggregate.networkRx)
        assertEquals(6, aggregate.pids)
    }

    @Test
    fun capsHistoryAtLimit() {
        var history = emptyList<StatsPoint>()
        repeat(80) { index ->
            history = appendStatsPoint(
                history,
                StatsPoint(index.toDouble(), 0, 0, 0.0, 0.0, 0.0, 0.0, 0.0, 0),
                limit = STATS_HISTORY_LIMIT,
            )
        }
        assertEquals(STATS_HISTORY_LIMIT, history.size)
        assertEquals((80 - STATS_HISTORY_LIMIT).toDouble(), history.first().cpuPercent, 0.0)
        assertEquals(79.0, history.last().cpuPercent, 0.0)
    }

    @Test
    fun formatsRatesAndProcessTable() {
        assertEquals("0 B/s", formatRate(0.0))
        assertEquals("1.0 KiB/s", formatRate(1024.0))
        val table = formatProcessTable(
            ContainerProcesses(
                titles = listOf("PID", "CMD"),
                processes = listOf(listOf("1", "node server.js"), listOf("42", "sh")),
            )
        )
        assertTrue(table.startsWith("PID  CMD"))
        assertTrue(table.contains("1    node server.js"))
        assertEquals("No processes.", formatProcessTable(ContainerProcesses(emptyList(), emptyList())))
    }

    @Test
    fun resolvesDeveloperModeIntent() {
        assertTrue(AppPrefs.resolveDeveloperModeIntent(hasValue = true, value = true, current = false))
        assertFalse(AppPrefs.resolveDeveloperModeIntent(hasValue = true, value = false, current = true))
        assertTrue(AppPrefs.resolveDeveloperModeIntent(hasValue = false, value = false, current = false))
        assertFalse(AppPrefs.resolveDeveloperModeIntent(hasValue = false, value = false, current = true))
    }
}
