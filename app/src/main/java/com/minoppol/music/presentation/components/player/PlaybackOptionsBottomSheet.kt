package com.minoppol.music.presentation.components.player

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.rounded.Notes
import androidx.compose.material.icons.rounded.Headphones
import androidx.compose.material.icons.rounded.Timer
import androidx.compose.material3.BottomSheetDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.minoppol.music.R
import com.minoppol.music.presentation.viewmodel.AudioOutputStateHolder
import kotlin.math.ceil

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PlaybackOptionsBottomSheet(
    sheetState: SheetState,
    onDismiss: () -> Unit,
    stateHolder: AudioOutputStateHolder,
    sleepTimerEndTimeMillis: Long?,
    isEndOfTrackTimerActive: Boolean,
    playCount: Float,
    onOpenAudioOutput: () -> Unit,
    onOpenSleepTimer: () -> Unit,
    onOpenLyricsRematch: () -> Unit,
    isLyricsIconVector: Boolean = true
) {
    val context = LocalContext.current
    val outputs by stateHolder.outputs.collectAsStateWithLifecycle()

    DisposableEffect(stateHolder) {
        stateHolder.setPickerActive(true)
        onDispose { stateHolder.setPickerActive(false) }
    }

    val activeOutputName = outputs.firstOrNull { it.isActive }?.name
        ?: outputs.firstOrNull()?.name
        ?: context.getString(R.string.player_audio_output_this_phone)

    val sleepSubtitle by produceState(
        initialValue = computeSleepSubtitle(
            context,
            sleepTimerEndTimeMillis,
            isEndOfTrackTimerActive,
            playCount
        ),
        sleepTimerEndTimeMillis,
        isEndOfTrackTimerActive,
        playCount
    ) {
        while (true) {
            value = computeSleepSubtitle(
                context,
                sleepTimerEndTimeMillis,
                isEndOfTrackTimerActive,
                playCount
            )
            kotlinx.coroutines.delay(5_000L)
        }
    }

    val colorScheme = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        dragHandle = {
            BottomSheetDefaults.DragHandle(
                color = colorScheme.onSurfaceVariant.copy(alpha = 0.4f)
            )
        },
        containerColor = colorScheme.surfaceContainerHigh,
        tonalElevation = 8.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 24.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                text = stringResource(R.string.player_playback_options_title),
                style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = colorScheme.onSurface,
                modifier = Modifier.semantics { heading() }
            )

            PlaybackOptionCard(
                icon = Icons.Rounded.Headphones,
                title = stringResource(R.string.player_audio_output_title),
                subtitle = activeOutputName,
                onClick = onOpenAudioOutput
            )
            PlaybackOptionCard(
                icon = Icons.Rounded.Timer,
                title = stringResource(R.string.player_playback_options_sleep_timer),
                subtitle = sleepSubtitle,
                onClick = onOpenSleepTimer
            )
            PlaybackOptionCard(
                icon = painterResource(R.drawable.rounded_lyrics_24),
                title = stringResource(R.string.player_playback_options_lyrics_rematch),
                subtitle = stringResource(R.string.player_playback_options_lyrics_rematch_hint),
                onClick = onOpenLyricsRematch
            )

            Spacer(modifier = Modifier.height(12.dp))
        }
    }
}

@Composable
private fun PlaybackOptionCard(
    icon: Any,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Card(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainer),
        shape = RoundedCornerShape(24.dp)
    ) {
        Row(
            modifier = Modifier
                .padding(14.dp)
                .fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .background(colors.primaryContainer, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                when (icon) {
                    is ImageVector -> Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = colors.onPrimaryContainer,
                        modifier = Modifier.size(20.dp)
                    )
                    is androidx.compose.ui.graphics.painter.Painter -> Icon(
                        painter = icon,
                        contentDescription = null,
                        tint = colors.onPrimaryContainer,
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold)
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Icon(
                imageVector = Icons.AutoMirrored.Rounded.KeyboardArrowRight,
                contentDescription = null,
                tint = colors.onSurfaceVariant,
                modifier = Modifier.size(18.dp)
            )
        }
    }
}

private fun computeSleepSubtitle(
    context: Context,
    endTimeMillis: Long?,
    isEndOfTrackActive: Boolean,
    playCount: Float
): String = when {
    isEndOfTrackActive -> context.getString(R.string.sleep_timer_display_eot)
    playCount > 1f -> context.getString(
        R.string.player_playback_options_remaining_tracks,
        playCount.toInt()
    )
    endTimeMillis != null && endTimeMillis > System.currentTimeMillis() -> {
        val minutes = ceil((endTimeMillis - System.currentTimeMillis()) / 60_000.0).toInt()
        context.getString(R.string.player_playback_options_sleep_remaining, minutes)
    }
    else -> context.getString(R.string.player_playback_options_state_off)
}
