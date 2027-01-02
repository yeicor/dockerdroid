package com.github.yeicor.dockerdroid

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.util.Locale
import kotlinx.coroutines.launch

/** Shared height for compact toolbar controls and action buttons. */
internal val CompactButtonHeight = 40.dp
internal val ActionPaddingHorizontal = 12.dp
internal val ActionContentWidth = 24.dp
internal val CompactActionPaddingHorizontal = 10.dp
internal val CompactActionContentWidth = 20.dp
private val FilterChipPaddingHorizontal = 4.dp
private val FilterChipContentWidth = 8.dp

internal val ActionLabelStyle = TextStyle(
    fontSize = 13.sp,
    lineHeight = 16.sp,
    fontWeight = FontWeight.Medium,
    letterSpacing = 0.sp,
)
internal val CompactActionLabelStyle = TextStyle(
    fontSize = 12.sp,
    lineHeight = 16.sp,
    fontWeight = FontWeight.Medium,
    letterSpacing = 0.sp,
)
private val FilterChipLabelStyle = TextStyle(
    fontSize = 11.sp,
    lineHeight = 15.sp,
    fontWeight = FontWeight.Medium,
    letterSpacing = 0.sp,
)
private val FilterChipSelectedLabelStyle = FilterChipLabelStyle.copy(fontWeight = FontWeight.SemiBold)

/**
 * Measures the exact width a single-line label needs, using the same style and
 * horizontal insets as the button that will render it.
 */
internal fun TextMeasurer.labelWidth(
    label: String,
    style: TextStyle,
    density: Density,
    contentWidth: Dp,
): Dp {
    val px = measure(label, style, maxLines = 1, softWrap = false).size.width
    return with(density) { px.toDp() } + contentWidth
}

/**
 * Compact Material 3 dialog used across resource screens. Unlike the stock
 * [androidx.compose.material3.AlertDialog] it uses edge-tight margins and small
 * internal padding so dense tool content fits on phones without wasted space.
 */
@Composable
fun CompactDialog(
    onDismissRequest: () -> Unit,
    title: @Composable () -> Unit,
    text: @Composable () -> Unit,
    confirmButton: @Composable () -> Unit,
    dismissButton: (@Composable () -> Unit)? = null,
) {
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .imePadding()
                .padding(horizontal = 8.dp, vertical = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(
                    1.dp,
                    MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.8f),
                ),
                tonalElevation = 3.dp,
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 620.dp),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                ) {
                    title()
                    Spacer(Modifier.height(6.dp))
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f, fill = false),
                    ) {
                        text()
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        dismissButton?.invoke()
                        confirmButton()
                    }
                }
            }
        }
    }
}

@Composable
fun ConfirmActionDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    destructive: Boolean = true,
) {
    CompactDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, style = MaterialTheme.typography.titleMedium) },
        text = { Text(message, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(
                    text = confirmLabel,
                    color = if (destructive) ErrRed else MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
fun ScreenHeader(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        trailing?.invoke()
    }
}

@Composable
fun SectionCard(
    title: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
        ),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                trailing?.invoke()
            }
            content()
        }
    }
}

@Composable
fun CollapsibleCard(
    title: String,
    modifier: Modifier = Modifier,
    initiallyExpanded: Boolean = false,
    trailing: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    Card(
        modifier = modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
        ),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                trailing?.invoke()
                Text(
                    text = if (expanded) "▾" else "▸",
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (expanded) {
                Column(
                    modifier = Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    content = content,
                )
            }
        }
    }
}

@Composable
fun CompactAction(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    color: Color = MaterialTheme.colorScheme.onSurface,
    fillWidth: Boolean = false,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (enabled) 0.75f else 0.28f),
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (enabled) 0.9f else 0.4f),
        ),
        modifier = modifier.height(CompactButtonHeight),
    ) {
        Box(
            modifier = Modifier
                .then(if (fillWidth) Modifier.fillMaxWidth() else Modifier)
                .height(CompactButtonHeight)
                .padding(horizontal = CompactActionPaddingHorizontal),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = text,
                style = CompactActionLabelStyle,
                color = if (enabled) color else color.copy(alpha = 0.38f),
                maxLines = 1,
                textAlign = if (fillWidth) TextAlign.Center else TextAlign.Start,
                overflow = TextOverflow.Ellipsis,
                modifier = if (fillWidth) Modifier.fillMaxWidth() else Modifier,
            )
        }
    }
}

@Composable
fun CompactMenuButton(
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    fillWidth: Boolean = false,
    content: @Composable (dismiss: () -> Unit) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        CompactAction(
            text = "$label ▾",
            enabled = enabled,
            fillWidth = fillWidth,
            modifier = if (fillWidth) Modifier.fillMaxWidth() else Modifier,
            onClick = { expanded = true },
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            content { expanded = false }
        }
    }
}

@Composable
private fun actionContentColor(color: Color?): Color = when (color) {
    OkGreen, WarnAmber, ErrRed -> color
    else -> MaterialTheme.colorScheme.onSurface
}

@Composable
private fun ActionOutlinedButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.height(CompactButtonHeight),
        shape = MaterialTheme.shapes.small,
        contentPadding = PaddingValues(horizontal = ActionPaddingHorizontal, vertical = 0.dp),
        border = BorderStroke(
            1.dp,
            if (enabled) {
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.9f)
            } else {
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
            },
        ),
        colors = ButtonDefaults.outlinedButtonColors(
            contentColor = contentColor,
            disabledContentColor = contentColor.copy(alpha = 0.38f),
        ),
    ) {
        Text(
            text = text,
            style = ActionLabelStyle,
            maxLines = 1,
            textAlign = TextAlign.Center,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun MenuActionItem(
    text: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    val contentColor = actionContentColor(color)
    DropdownMenuItem(
        text = {
            Text(
                text = text,
                fontSize = 13.sp,
                color = if (enabled) contentColor else contentColor.copy(alpha = 0.38f),
            )
        },
        enabled = enabled,
        onClick = onClick,
    )
}

@Composable
fun CompactIconAction(
    iconRes: Int,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    color: Color = MaterialTheme.colorScheme.onSurface,
) {
    val label = contentDescription
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = if (enabled) 0.75f else 0.28f),
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = if (enabled) 0.9f else 0.4f),
        ),
        modifier = modifier
            .size(CompactButtonHeight)
            .semantics { this.contentDescription = label },
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(
                painter = painterResource(iconRes),
                contentDescription = null,
                tint = if (enabled) color else color.copy(alpha = 0.38f),
                modifier = Modifier.size(20.dp),
            )
        }
    }
}

/**
 * Compact single-line filter field matching the 40 dp icon buttons used in
 * dense resource toolbars, so search rows stay aligned instead of inheriting
 * the taller Material text-field minimum height.
 */
@Composable
fun CompactTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    trailing: (@Composable () -> Unit)? = null,
) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        border = BorderStroke(
            1.dp,
            MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.9f),
        ),
        modifier = modifier.height(CompactButtonHeight),
    ) {
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    start = 10.dp,
                    end = if (trailing != null) 2.dp else 10.dp,
                ),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = TextStyle(
                    fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                ),
                cursorBrush = SolidColor(AccentBlue),
                modifier = Modifier.weight(1f),
                decorationBox = { innerTextField ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (value.isEmpty()) {
                            Text(
                                text = placeholder,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        innerTextField()
                    }
                },
            )
            trailing?.invoke()
        }
    }
}

data class ActionItem(
    val label: String,
    val onClick: () -> Unit,
    val enabled: Boolean = true,
    val color: Color? = null,
    val primary: Boolean = false,
)

/**
 * Shared action button matching the compact Material 3 look used across the
 * dense tool screens. Height and typography stay identical whether the button
 * is filled or outlined, so mixed action rows line up cleanly.
 */
@Composable
fun ActionButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    color: Color? = null,
    primary: Boolean = false,
) {
    // Secondary actions stay neutral so colored labels are reserved for
    // meaningful positive, warning and destructive actions.
    val contentColor = actionContentColor(color)
    if (primary) {
        Button(
            onClick = onClick,
            enabled = enabled,
            modifier = modifier.height(CompactButtonHeight),
            shape = MaterialTheme.shapes.small,
            contentPadding = PaddingValues(horizontal = ActionPaddingHorizontal, vertical = 0.dp),
        ) {
            Text(
                text = text,
                style = ActionLabelStyle,
                maxLines = 1,
                textAlign = TextAlign.Center,
                overflow = TextOverflow.Ellipsis,
            )
        }
    } else {
        ActionOutlinedButton(
            text = text,
            onClick = onClick,
            enabled = enabled,
            contentColor = contentColor,
            modifier = modifier,
        )
    }
}

@Composable
fun ActionMenuButton(
    label: String,
    actions: List<ActionItem>,
    modifier: Modifier = Modifier,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(modifier = modifier) {
        ActionOutlinedButton(
            text = "$label ▾",
            onClick = { expanded = true },
            enabled = actions.any { it.enabled },
            modifier = Modifier.fillMaxWidth(),
        )
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        ) {
            actions.forEach { action ->
                MenuActionItem(
                    text = action.label,
                    enabled = action.enabled,
                    color = action.color ?: MaterialTheme.colorScheme.onSurface,
                    onClick = {
                        expanded = false
                        action.onClick()
                    },
                )
            }
        }
    }
}

/**
 * Compact row of actions with width-aware overflow. Actions are ordered by
 * priority; as many as fit on one row stay visible with equal full-width
 * columns, and the rest collapse into the [overflowLabel] menu. On wide screens
 * or landscape all actions can appear directly, with no menu at all.
 */
@Composable
fun ActionBar(
    actions: List<ActionItem>,
    overflow: List<ActionItem> = emptyList(),
    overflowLabel: String = "More",
    modifier: Modifier = Modifier,
) {
    val all = actions + overflow
    if (all.isEmpty()) return
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val spacing = 6.dp
        fun requiredWidth(label: String): Dp =
            measurer.labelWidth(label, ActionLabelStyle, density, ActionContentWidth)
        // Keep measurements tied to density/font scale as well as labels so
        // resizing or rotating the window recomputes the inline/overflow split.
        val actionWidths = remember(all.map { it.label }, density) {
            all.map { requiredWidth(it.label) }
        }
        val menuWidth = remember(overflowLabel, density) { requiredWidth("$overflowLabel ▾") }
        val width = maxWidth
        fun fits(visible: Int, withMenu: Boolean): Boolean {
            val columns = visible + if (withMenu) 1 else 0
            if (columns <= 0) return true
            if (!width.value.isFinite()) return true
            val columnWidth = (width - spacing * (columns - 1)) / columns
            if (columnWidth <= 0.dp) return false
            for (i in 0 until visible) {
                if (actionWidths[i] > columnWidth) return false
            }
            return !withMenu || menuWidth <= columnWidth
        }
        val total = all.size
        val showAll = fits(total, withMenu = false)
        val visibleCount = if (showAll) {
            total
        } else {
            (total - 1 downTo 0).firstOrNull { fits(it, withMenu = true) } ?: 0
        }
        val hidden = if (showAll) emptyList() else all.drop(visibleCount)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(spacing),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            all.take(visibleCount).forEach { action ->
                ActionButton(
                    text = action.label,
                    onClick = action.onClick,
                    enabled = action.enabled,
                    color = action.color,
                    primary = action.primary,
                    modifier = Modifier.weight(1f),
                )
            }
            if (hidden.isNotEmpty()) {
                ActionMenuButton(
                    label = overflowLabel,
                    actions = hidden,
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun ScrollChevron(
    symbol: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier = modifier
            .size(26.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .border(
                BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.9f)),
                CircleShape,
            )
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = symbol,
            fontSize = 16.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}

/**
 * Action row that adapts to the available width: when every action label fits
 * the buttons stretch to equal full-width columns with centered labels; when
 * they do not fit the row scrolls horizontally with obvious edge chevrons.
 */
@Composable
fun ActionStrip(
    actions: List<ActionItem>,
    modifier: Modifier = Modifier,
    spacing: Dp = 6.dp,
) {
    if (actions.isEmpty()) return
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val widest = remember(actions.map { it.label }, density) {
            actions.maxOf { action ->
                measurer.labelWidth(action.label, ActionLabelStyle, density, ActionContentWidth)
            }
        }
        val required = widest * actions.size + spacing * (actions.size - 1).coerceAtLeast(0)
        val fits = required <= maxWidth
        if (fits) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(spacing),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                actions.forEach { action ->
                    ActionButton(
                        text = action.label,
                        onClick = action.onClick,
                        enabled = action.enabled,
                        color = action.color,
                        primary = action.primary,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        } else {
            val state = rememberScrollState()
            val scope = rememberCoroutineScope()
            val canScrollBackward by remember { derivedStateOf { state.value > 0 } }
            val canScrollForward by remember { derivedStateOf { state.value < state.maxValue } }
            val step = with(density) { 180.dp.toPx() }
            Box(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(state),
                    horizontalArrangement = Arrangement.spacedBy(spacing),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    actions.forEach { action ->
                        ActionButton(
                            text = action.label,
                            onClick = action.onClick,
                            enabled = action.enabled,
                            color = action.color,
                            primary = action.primary,
                        )
                    }
                }
                if (canScrollBackward) {
                    ScrollChevron(
                        symbol = "‹",
                        modifier = Modifier.align(Alignment.CenterStart),
                        onClick = { scope.launch { state.animateScrollBy(-step) } },
                    )
                }
                if (canScrollForward) {
                    ScrollChevron(
                        symbol = "›",
                        modifier = Modifier.align(Alignment.CenterEnd),
                        onClick = { scope.launch { state.animateScrollBy(step) } },
                    )
                }
            }
        }
    }
}

/**
 * Horizontally scrollable row of chips or compact controls. Overflowing rows
 * show tappable edge chevrons; rows that fit lay out normally.
 */
@Composable
fun OverflowRow(
    modifier: Modifier = Modifier,
    spacing: Dp = 6.dp,
    verticalAlignment: Alignment.Vertical = Alignment.CenterVertically,
    centerWhenFits: Boolean = false,
    content: @Composable RowScope.() -> Unit,
) {
    val state = rememberScrollState()
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val canScrollBackward by remember { derivedStateOf { state.value > 0 } }
    val canScrollForward by remember { derivedStateOf { state.value < state.maxValue } }
    val step = with(density) { 180.dp.toPx() }
    val arrangement = if (centerWhenFits) {
        Arrangement.spacedBy(spacing, Alignment.CenterHorizontally)
    } else {
        Arrangement.spacedBy(spacing)
    }
    Box(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(state),
            horizontalArrangement = arrangement,
            verticalAlignment = verticalAlignment,
            content = content,
        )
        if (canScrollBackward) {
            ScrollChevron(
                symbol = "‹",
                modifier = Modifier.align(Alignment.CenterStart),
                onClick = { scope.launch { state.animateScrollBy(-step) } },
            )
        }
        if (canScrollForward) {
            ScrollChevron(
                symbol = "›",
                modifier = Modifier.align(Alignment.CenterEnd),
                onClick = { scope.launch { state.animateScrollBy(step) } },
            )
        }
    }
}

/**
 * Full-width adaptive action grid: rows up to [maxPerRow] stretch their buttons
 * to fill the available width; longer lists wrap into balanced full-width rows.
 * The column count drops automatically when long labels would not fit.
 */
@Composable
fun AdaptiveActions(
    actions: List<ActionItem>,
    modifier: Modifier = Modifier,
    maxPerRow: Int = Int.MAX_VALUE,
) {
    if (actions.isEmpty()) return
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val spacing = 6.dp
        val widest = remember(actions.map { it.label }, density) {
            actions.maxOf { action ->
                measurer.labelWidth(action.label, ActionLabelStyle, density, ActionContentWidth)
            }
        }
        val perRow = if (maxWidth.value.isFinite()) {
            ((maxWidth + spacing) / (widest + spacing))
                .toInt()
                .coerceIn(1, minOf(maxPerRow, actions.size))
        } else {
            minOf(maxPerRow, actions.size)
        }
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            actions.chunked(perRow).forEach { rowActions ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(spacing),
                ) {
                    rowActions.forEach { action ->
                        ActionButton(
                            text = action.label,
                            onClick = action.onClick,
                            enabled = action.enabled,
                            color = action.color,
                            primary = action.primary,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    repeat(perRow - rowActions.size) {
                        Spacer(modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
fun NoticeBanner(
    text: String,
    color: Color,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = color.copy(alpha = 0.10f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.28f)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(color),
            )
            Text(
                text = text,
                fontSize = 12.sp,
                lineHeight = 17.sp,
                color = color,
                fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
fun StatTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    Column(
        modifier = modifier
            .clip(MaterialTheme.shapes.medium)
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = label,
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                modifier = Modifier.weight(1f),
            )
            if (onClick != null) {
                Text(
                    text = "›",
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            text = value,
            fontSize = 20.sp,
            lineHeight = 24.sp,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun KV(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            lineHeight = 18.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(0.38f),
        )
        Text(
            text = value,
            fontSize = 12.sp,
            lineHeight = 18.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End,
            color = MaterialTheme.colorScheme.onSurface,
            modifier = Modifier.weight(0.62f),
        )
    }
}

@Composable
fun StatusPill(status: EngineStatus) {
    val (label, color) = when (status) {
        is EngineStatus.Running -> "Running" to OkGreen
        is EngineStatus.Starting -> "Starting…" to WarnAmber
        is EngineStatus.Stopping -> "Stopping…" to WarnAmber
        is EngineStatus.Error -> "Error" to ErrRed
        EngineStatus.Stopped -> "Stopped" to DimText
    }
    Surface(
        shape = RoundedCornerShape(50),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.35f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(color),
            )
            Text(
                text = label,
                color = color,
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
fun CompactFilterChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val container = when {
        !enabled -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.28f)
        selected -> MaterialTheme.colorScheme.secondaryContainer
        else -> MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f)
    }
    val content = when {
        !enabled -> MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
        selected -> MaterialTheme.colorScheme.onSecondaryContainer
        else -> MaterialTheme.colorScheme.onSurface
    }
    val borderColor = when {
        !enabled -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)
        selected -> MaterialTheme.colorScheme.secondary.copy(alpha = 0.55f)
        else -> MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.8f)
    }
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(8.dp),
        color = container,
        border = BorderStroke(1.dp, borderColor),
        modifier = modifier.height(CompactButtonHeight),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = FilterChipPaddingHorizontal),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = if (selected) FilterChipSelectedLabelStyle else FilterChipLabelStyle,
                color = content,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

data class FilterOption(
    val label: String,
    val selected: Boolean,
    val enabled: Boolean = true,
    val onClick: () -> Unit,
)

/**
 * Shared row for filter/choice options. When every label fits, options stretch
 * to equal full-width columns; otherwise the row scrolls horizontally with
 * edge chevrons. Used for container state filters, dialog choices and other
 * mutually exclusive option rows so their overflow behavior stays consistent.
 */
@Composable
fun FilterOptionRow(
    options: List<FilterOption>,
    modifier: Modifier = Modifier,
    spacing: Dp = 5.dp,
) {
    if (options.isEmpty()) return
    BoxWithConstraints(modifier = modifier.fillMaxWidth()) {
        val density = LocalDensity.current
        val measurer = rememberTextMeasurer()
        val width = maxWidth
        val widths = remember(options.map { it.label to it.selected }, density) {
            options.map { option ->
                val style = if (option.selected) {
                    FilterChipSelectedLabelStyle
                } else {
                    FilterChipLabelStyle
                }
                measurer.labelWidth(option.label, style, density, FilterChipContentWidth)
            }
        }
        val total = widths.fold(0.dp) { acc, w -> acc + w } +
            spacing * (options.size - 1).coerceAtLeast(0)
        val fits = width.value.isFinite() && total <= width
        if (fits) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(spacing),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                options.forEach { option ->
                    CompactFilterChip(
                        label = option.label,
                        selected = option.selected,
                        enabled = option.enabled,
                        onClick = option.onClick,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        } else {
            OverflowRow(modifier = Modifier.fillMaxWidth(), spacing = spacing) {
                options.forEach { option ->
                    CompactFilterChip(
                        label = option.label,
                        selected = option.selected,
                        enabled = option.enabled,
                        onClick = option.onClick,
                    )
                }
            }
        }
    }
}

@Composable
fun SmallTag(text: String, color: Color) {
    Surface(
        shape = RoundedCornerShape(50),
        color = color.copy(alpha = 0.14f),
    ) {
        Text(
            text = text,
            color = color,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@Composable
fun EmptyState(
    title: String,
    subtitle: String? = null,
    action: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
        )
        if (!subtitle.isNullOrBlank()) {
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
        if (action != null) {
            Box(modifier = Modifier.padding(top = 10.dp)) { action() }
        }
    }
}

@Composable
fun EngineRequiredCard(
    status: EngineStatus,
    onStart: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val (title, detail, color) = when (status) {
        is EngineStatus.Running -> return
        is EngineStatus.Starting -> Triple(
            "Engine starting…",
            "Containers will appear when Docker is ready.",
            WarnAmber,
        )
        is EngineStatus.Stopping -> Triple(
            "Engine stopping…",
            "Waiting for the Docker daemon to stop.",
            WarnAmber,
        )
        is EngineStatus.Error -> Triple(
            "Engine error",
            status.message.ifBlank { "Docker did not start." },
            ErrRed,
        )
        EngineStatus.Stopped -> Triple(
            "Engine stopped",
            "Start Docker to continue.",
            DimText,
        )
    }
    val transitioning = status is EngineStatus.Starting || status is EngineStatus.Stopping
    Surface(
        shape = MaterialTheme.shapes.large,
        color = color.copy(alpha = 0.09f),
        border = BorderStroke(1.dp, color.copy(alpha = 0.28f)),
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (transitioning) {
                CircularProgressIndicator(
                    modifier = Modifier.size(24.dp),
                    strokeWidth = 2.dp,
                    color = color,
                )
            } else {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(color.copy(alpha = 0.16f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .size(10.dp)
                            .clip(CircleShape)
                            .background(color),
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = title,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = detail,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!transitioning) {
                Button(
                    onClick = onStart,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                ) {
                    Text(if (status is EngineStatus.Error) "Retry" else "Start")
                }
            }
        }
    }
}

fun composeStatusColor(status: String): Color = when (status) {
    "running" -> OkGreen
    "partial" -> WarnAmber
    "paused" -> WarnAmber
    else -> DimText
}

fun composeStatusLabel(status: String): String = when (status) {
    "running" -> "running"
    "partial" -> "partial"
    "paused" -> "paused"
    else -> "stopped"
}

fun stateColor(state: String): Color = when (state) {
    "running" -> OkGreen
    "paused" -> WarnAmber
    "created" -> AccentBlue
    "exited" -> DimText
    "dead" -> ErrRed
    else -> DimText
}

fun formatCount(count: Int, noun: String): String =
    "$count $noun${if (count == 1) "" else "s"}"

fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val units = arrayOf("B", "KiB", "MiB", "GiB", "TiB")
    var value = bytes.toDouble()
    var idx = 0
    while (value >= 1024.0 && idx < units.size - 1) {
        value /= 1024.0
        idx++
    }
    return if (idx == 0) "${bytes} B" else String.format(Locale.US, "%.1f %s", value, units[idx])
}

fun formatTimestamp(iso: String): String {
    if (iso.isBlank()) return ""
    return iso.replace('T', ' ').take(19)
}

fun formatEpochMillis(millis: Long): String {
    if (millis <= 0) return ""
    return java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
        .format(java.util.Date(millis))
}
