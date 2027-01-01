package com.github.yeicor.dockerdroid

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.max

const val STATS_HISTORY_LIMIT = 60

data class StatsPoint(
    val cpuPercent: Double,
    val memoryUsage: Long,
    val memoryLimit: Long,
    val memoryPercent: Double,
    val networkRxRate: Double,
    val networkTxRate: Double,
    val blockReadRate: Double,
    val blockWriteRate: Double,
    val pids: Int,
)

/**
 * Converts one polled [ContainerStats] snapshot into a graph point. Network
 * and block counters are cumulative, so their chart values are per-second
 * deltas from the previous sample.
 */
fun statsPoint(
    previous: ContainerStats?,
    current: ContainerStats,
    elapsedMillis: Long,
): StatsPoint {
    val seconds = elapsedMillis.coerceAtLeast(0L) / 1000.0
    fun rate(prev: Long, now: Long): Double {
        if (previous == null || seconds <= 0.0) return 0.0
        val delta = now - prev
        if (delta <= 0L) return 0.0
        return delta / seconds
    }
    return StatsPoint(
        cpuPercent = current.cpuPercent.coerceAtLeast(0.0),
        memoryUsage = current.memoryUsage.coerceAtLeast(0L),
        memoryLimit = current.memoryLimit.coerceAtLeast(0L),
        memoryPercent = current.memoryPercent.coerceAtLeast(0.0),
        networkRxRate = rate(previous?.networkRx ?: 0L, current.networkRx),
        networkTxRate = rate(previous?.networkTx ?: 0L, current.networkTx),
        blockReadRate = rate(previous?.blockRead ?: 0L, current.blockRead),
        blockWriteRate = rate(previous?.blockWrite ?: 0L, current.blockWrite),
        pids = current.pids.coerceAtLeast(0),
    )
}

/** Sums a Compose project's running containers into one aggregate snapshot. */
fun aggregateContainerStats(stats: List<ContainerStats>): ContainerStats {
    val memoryUsage = stats.sumOf { it.memoryUsage.coerceAtLeast(0L) }
    val memoryLimit = stats.sumOf { it.memoryLimit.coerceAtLeast(0L) }
    val memoryPercent = if (memoryLimit > 0L) memoryUsage * 100.0 / memoryLimit else 0.0
    return ContainerStats(
        cpuPercent = stats.sumOf { it.cpuPercent.coerceAtLeast(0.0) },
        memoryUsage = memoryUsage,
        memoryLimit = memoryLimit,
        memoryPercent = memoryPercent,
        networkRx = stats.sumOf { it.networkRx.coerceAtLeast(0L) },
        networkTx = stats.sumOf { it.networkTx.coerceAtLeast(0L) },
        blockRead = stats.sumOf { it.blockRead.coerceAtLeast(0L) },
        blockWrite = stats.sumOf { it.blockWrite.coerceAtLeast(0L) },
        pids = stats.sumOf { it.pids.coerceAtLeast(0) },
    )
}

fun appendStatsPoint(
    history: List<StatsPoint>,
    point: StatsPoint,
    limit: Int = STATS_HISTORY_LIMIT,
): List<StatsPoint> = (history + point).takeLast(limit.coerceAtLeast(1))

fun formatRate(bytesPerSecond: Double): String {
    if (bytesPerSecond <= 0.0 || bytesPerSecond.isNaN()) return "0 B/s"
    return "${formatBytes(bytesPerSecond.toLong())}/s"
}

fun formatProcessTable(p: ContainerProcesses): String {
    if (p.titles.isEmpty() || p.processes.isEmpty()) return "No processes."
    val rows = p.processes.take(60)
    val widths = p.titles.indices.map { i ->
        maxOf(p.titles[i].length, rows.maxOfOrNull { it.getOrElse(i) { "" }.length } ?: 0)
    }
    fun line(cells: List<String>): String =
        cells.mapIndexed { i, cell -> cell.padEnd(widths.getOrElse(i) { cell.length }) }
            .joinToString("  ")
            .trimEnd()
    val lines = ArrayList<String>()
    lines.add(line(p.titles))
    rows.forEach { row ->
        lines.add(line(p.titles.indices.map { row.getOrElse(it) { "" } }))
    }
    if (p.processes.size > rows.size) lines.add("… ${p.processes.size - rows.size} more")
    return lines.joinToString("\n")
}

private data class GraphSeries(
    val values: List<Double>,
    val color: Color,
)

@Composable
fun MonitorGraphs(
    samples: List<StatsPoint>,
    loading: Boolean = false,
    error: String? = null,
    processes: ContainerProcesses? = null,
    perContainer: List<Pair<String, ContainerStats>> = emptyList(),
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        if (loading && samples.isEmpty()) {
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
        }
        error?.let { NoticeBanner(it, ErrRed) }
        val latest = samples.lastOrNull()
        if (latest == null) {
            if (!loading && error == null) {
                Text(
                    text = "Collecting live stats…",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            return@Column
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            MetricGraphTile(
                title = "CPU",
                value = String.format(Locale.US, "%.1f%%", latest.cpuPercent),
                series = listOf(
                    GraphSeries(samples.map { it.cpuPercent }, AccentBlue),
                ),
                modifier = Modifier.weight(1f),
            )
            MetricGraphTile(
                title = "Memory",
                value = "${formatBytes(latest.memoryUsage)} / ${formatBytes(latest.memoryLimit)} " +
                    String.format(Locale.US, "(%.1f%%)", latest.memoryPercent),
                series = listOf(
                    GraphSeries(samples.map { it.memoryUsage.toDouble() }, OkGreen),
                ),
                modifier = Modifier.weight(1f),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            MetricGraphTile(
                title = "Network",
                value = "↓ ${formatRate(latest.networkRxRate)} · ↑ ${formatRate(latest.networkTxRate)}",
                series = listOf(
                    GraphSeries(samples.map { it.networkRxRate }, AccentBlue),
                    GraphSeries(samples.map { it.networkTxRate }, WarnAmber),
                ),
                modifier = Modifier.weight(1f),
            )
            MetricGraphTile(
                title = "Block I/O",
                value = "R ${formatRate(latest.blockReadRate)} · W ${formatRate(latest.blockWriteRate)}",
                series = listOf(
                    GraphSeries(samples.map { it.blockReadRate }, OkGreen),
                    GraphSeries(samples.map { it.blockWriteRate }, ErrRed),
                ),
                modifier = Modifier.weight(1f),
            )
        }
        Text(
            text = "PIDs ${latest.pids} · ${samples.size} sample${if (samples.size == 1) "" else "s"}",
            fontSize = 10.sp,
            lineHeight = 13.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (perContainer.isNotEmpty()) {
            Text(
                text = "Containers",
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            perContainer.forEach { (name, stats) ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = name,
                        fontSize = 11.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        text = String.format(Locale.US, "%.1f%% CPU", stats.cpuPercent) +
                            " · ${formatBytes(stats.memoryUsage)}",
                        fontSize = 10.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
            }
        }
        processes?.let { p ->
            Text(
                text = "Processes (${p.processes.size})",
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
                border = BorderStroke(
                    1.dp,
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                ),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = formatProcessTable(p),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    lineHeight = 13.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(7.dp),
                )
            }
        }
    }
}

@Composable
private fun MetricGraphTile(
    title: String,
    value: String,
    series: List<GraphSeries>,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f),
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
        ),
        modifier = modifier,
    ) {
        Column(
            modifier = Modifier.padding(7.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Text(
                text = title,
                fontSize = 10.sp,
                lineHeight = 12.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = value,
                fontSize = 10.sp,
                lineHeight = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                minLines = 2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(40.dp),
            ) {
                val count = series.maxOfOrNull { it.values.size } ?: 0
                if (count == 0) return@Canvas
                val maxValue = max(
                    1.0,
                    series.flatMap { it.values }.maxOrNull()?.coerceFinite()?.times(1.15) ?: 1.0,
                )
                val midY = size.height / 2f
                drawLine(
                    color = gridColor,
                    start = Offset(0f, midY),
                    end = Offset(size.width, midY),
                    strokeWidth = 1f,
                )
                series.forEach { line ->
                    if (line.values.isEmpty()) return@forEach
                    val stepX = if (line.values.size <= 1) {
                        0f
                    } else {
                        size.width / (line.values.size - 1)
                    }
                    val path = Path()
                    line.values.forEachIndexed { index, raw ->
                        val value = raw.coerceFinite().coerceAtLeast(0.0)
                        val x = if (line.values.size <= 1) size.width else index * stepX
                        val y = size.height - (value / maxValue).toFloat().coerceIn(0f, 1f) * size.height
                        if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
                    }
                    if (line.values.size > 1) {
                        drawPath(
                            path = path,
                            color = line.color,
                            style = Stroke(
                                width = 1.5.dp.toPx(),
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round,
                            ),
                        )
                    }
                    val last = line.values.last().coerceFinite().coerceAtLeast(0.0)
                    val radius = 2.dp.toPx()
                    val lastY = (size.height - (last / maxValue).toFloat().coerceIn(0f, 1f) * size.height)
                        .coerceIn(radius, size.height - radius)
                    drawCircle(
                        color = line.color,
                        radius = radius,
                        center = Offset(size.width - radius, lastY),
                    )
                }
            }
        }
    }
}

private fun Double.coerceFinite(): Double = if (isFinite()) this else 0.0
