// SPDX-License-Identifier: Apache-2.0

package io.chaldeaprjkt.gamespace.gamebar

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.chaldeaprjkt.gamespace.R
import io.github.miner7222.gamespace.gamebar.overlayInnerAlpha

/** Shown only while [MusicController] follows a session of another app. */
@Composable
fun MusicRow(music: MusicController, modifier: Modifier = Modifier) {
    if (!music.hasMedia.value) return
    val colors = MaterialTheme.colorScheme
    val playing = music.isPlaying.value
    val art = music.albumArt.value
    val icon = music.appIcon.value
    Row(modifier.fillMaxWidth().height(64.dp).clip(RoundedCornerShape(16.dp))
        .background(colors.surfaceContainerHighest.copy(alpha = overlayInnerAlpha()))
        .padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)).background(colors.surfaceContainer),
            contentAlignment = Alignment.Center) {
            if (art != null) {
                val bitmap = remember(art) { art.asImageBitmap() }
                Image(bitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else if (icon != null) {
                Image(rememberDrawablePainter(icon), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            } else {
                Icon(Icons.Rounded.MusicNote, null, Modifier.size(24.dp), tint = colors.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(music.title.value, style = MaterialTheme.typography.titleSmall, color = colors.onSurface,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            // The app label is left out when the title already fell back to it.
            val subtitle = music.artist.value.ifEmpty {
                music.appLabel.value.takeIf { it != music.title.value }.orEmpty()
            }
            if (subtitle.isNotEmpty()) {
                Text(subtitle, style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (music.canSkipPrevious.value) {
                MusicControl(stringResource(R.string.music_previous), music::skipToPrevious) {
                    Icon(Icons.Rounded.SkipPrevious, null, Modifier.size(24.dp), tint = colors.onSurface)
                }
            }
            MusicControl(stringResource(if (playing) R.string.music_pause else R.string.music_play),
                music::togglePlayPause) {
                Box(Modifier.size(40.dp).clip(CircleShape).background(colors.primary),
                    contentAlignment = Alignment.Center) {
                    Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, null,
                        Modifier.size(24.dp), tint = colors.onPrimary)
                }
            }
            if (music.canSkipNext.value) {
                MusicControl(stringResource(R.string.music_next), music::skipToNext) {
                    Icon(Icons.Rounded.SkipNext, null, Modifier.size(24.dp), tint = colors.onSurface)
                }
            }
        }
    }
}

@Composable
private fun MusicControl(label: String, onClick: () -> Unit, content: @Composable () -> Unit) {
    Box(Modifier.size(48.dp).clip(CircleShape).clickable(onClickLabel = label, role = Role.Button, onClick = onClick)
        .semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        content()
    }
}
