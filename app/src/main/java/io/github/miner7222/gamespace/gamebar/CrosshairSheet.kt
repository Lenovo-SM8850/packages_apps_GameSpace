// SPDX-License-Identifier: Apache-2.0

package io.github.miner7222.gamespace.gamebar

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.chaldeaprjkt.gamespace.R
import io.chaldeaprjkt.gamespace.data.AppSettings
import io.chaldeaprjkt.gamespace.gamebar.CrosshairController
import kotlin.math.abs
import kotlin.math.roundToInt

private val CrosshairColors = listOf(
    0xFF00FF00, 0xFFFF1744, 0xFF00E5FF, 0xFFFFEA00, 0xFFFFFFFF, 0xFFFF4081,
).map { it.toInt() }

private const val SIZE_MIN = 16
private const val SIZE_MAX = 96
private const val OPACITY_MIN = 20
private const val OPACITY_MAX = 100
private const val OFFSET_MAX = 150
private const val OFFSET_SNAP = 4

/**
 * The crosshair's look. Every change is saved at once and moves the live crosshair, which shows
 * on the game while this page is open even when the tile is off.
 */
@Composable
fun BoxScope.CrosshairSheet(appSettings: AppSettings, onDismiss: () -> Unit) {
    DisposableEffect(appSettings) {
        appSettings.crosshairEditing = true
        onDispose { appSettings.crosshairEditing = false }
    }
    var style by remember { mutableIntStateOf(appSettings.crosshairStyle) }
    var color by remember { mutableIntStateOf(appSettings.crosshairColor) }
    var size by remember {
        mutableIntStateOf(appSettings.crosshairSize.coerceIn(SIZE_MIN, SIZE_MAX))
    }
    var opacity by remember {
        mutableIntStateOf((appSettings.crosshairOpacity * 100).roundToInt()
            .coerceIn(OPACITY_MIN, OPACITY_MAX))
    }
    var offsetX by remember {
        mutableIntStateOf(appSettings.crosshairOffsetX.coerceIn(-OFFSET_MAX, OFFSET_MAX))
    }
    var offsetY by remember {
        mutableIntStateOf(appSettings.crosshairOffsetY.coerceIn(-OFFSET_MAX, OFFSET_MAX))
    }
    DashboardDetailSheet(stringResource(R.string.tile_crosshair), onBack = onDismiss) {
        SectionTitle(stringResource(R.string.crosshair_style))
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CrosshairController.STYLES.withIndex().chunked(4).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    row.forEach { (index, res) ->
                        val selected = index == style
                        val name = stringResource(R.string.crosshair_style_option, index + 1)
                        Box(Modifier.weight(1f).height(48.dp)
                            .clip(RoundedCornerShape(if (selected) 24.dp else 12.dp))
                            .background(if (selected) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceContainerHighest)
                            .selectable(selected = selected, role = Role.RadioButton) {
                                if (style != index) {
                                    style = index
                                    appSettings.crosshairStyle = index
                                }
                            }
                            .semantics { contentDescription = name },
                            contentAlignment = Alignment.Center) {
                            Icon(painterResource(res), null, Modifier.size(28.dp),
                                tint = Color(color))
                        }
                    }
                }
            }
        }

        SectionTitle(stringResource(R.string.crosshair_color))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            CrosshairColors.forEachIndexed { index, preset ->
                val selected = preset == color
                val swatch = Color(preset)
                val name = stringResource(R.string.crosshair_color_option, index + 1)
                Box(Modifier.size(48.dp).selectable(selected = selected, role = Role.RadioButton) {
                    if (color != preset) {
                        color = preset
                        appSettings.crosshairColor = preset
                    }
                }.semantics { contentDescription = name }, contentAlignment = Alignment.Center) {
                    Box(Modifier.size(32.dp).clip(CircleShape).background(swatch)
                        .border(2.dp, MaterialTheme.colorScheme.outline, CircleShape),
                        contentAlignment = Alignment.Center) {
                        if (selected) Icon(Icons.Rounded.Check, null, Modifier.size(20.dp),
                            tint = if (swatch.luminance() > 0.5f) MaterialTheme.colorScheme.surface
                                else MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        ValueSlider(stringResource(R.string.crosshair_size),
            stringResource(R.string.crosshair_value_dp, size), size, SIZE_MIN, SIZE_MAX) {
            if (it != size) {
                size = it
                appSettings.crosshairSize = it
            }
        }
        ValueSlider(stringResource(R.string.crosshair_opacity),
            stringResource(R.string.crosshair_value_percent, opacity), opacity,
            OPACITY_MIN, OPACITY_MAX) {
            if (it != opacity) {
                opacity = it
                appSettings.crosshairOpacity = it / 100f
            }
        }

        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.crosshair_position), Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary)
            TextButton(onClick = {
                if (offsetX != 0) {
                    offsetX = 0
                    appSettings.crosshairOffsetX = 0
                }
                if (offsetY != 0) {
                    offsetY = 0
                    appSettings.crosshairOffsetY = 0
                }
            }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(stringResource(R.string.crosshair_center))
            }
        }
        ValueSlider(stringResource(R.string.crosshair_horizontal),
            stringResource(R.string.crosshair_value_dp, offsetX), offsetX,
            -OFFSET_MAX, OFFSET_MAX) { raw ->
            val value = if (abs(raw) <= OFFSET_SNAP) 0 else raw
            if (value != offsetX) {
                offsetX = value
                appSettings.crosshairOffsetX = value
            }
        }
        ValueSlider(stringResource(R.string.crosshair_vertical),
            stringResource(R.string.crosshair_value_dp, offsetY), offsetY,
            -OFFSET_MAX, OFFSET_MAX) { raw ->
            val value = if (abs(raw) <= OFFSET_SNAP) 0 else raw
            if (value != offsetY) {
                offsetY = value
                appSettings.crosshairOffsetY = value
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 8.dp),
        style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
}

/** A label with its value on the right above a full-width slider of whole values. */
@Composable
private fun ValueSlider(label: String, valueText: String, value: Int, min: Int, max: Int,
    onChange: (Int) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(label, style = MaterialTheme.typography.bodyLarge)
            Text(valueText, style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Slider(value = value.toFloat(), onValueChange = { onChange(it.roundToInt()) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .semantics { contentDescription = label },
            valueRange = min.toFloat()..max.toFloat())
    }
}
