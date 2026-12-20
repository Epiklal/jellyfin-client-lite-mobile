package io.github.epiklal.jfclite.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Cast
import androidx.compose.material.icons.filled.CastConnected
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.epiklal.jfclite.R
import io.github.epiklal.jfclite.data.Track
import io.github.epiklal.jfclite.remote.DeviceList
import io.github.epiklal.jfclite.remote.RemoteSession

/** Knopf für die Geräteliste; leuchtet, solange ein anderes Gerät gesteuert wird. */
@Composable
fun DevicesButton(vm: PlayerViewModel, remote: RemoteSession?) {
    IconButton(onClick = vm::openDevices) {
        if (remote != null) {
            Icon(Icons.Default.CastConnected, stringResource(R.string.playing_on, remote.deviceName), tint = MaterialTheme.colorScheme.primary)
        } else {
            Icon(Icons.Default.Cast, stringResource(R.string.devices))
        }
    }
}

/** "Läuft auf ..." über dem Mini-Player; Tipp öffnet die Geräteliste */
@Composable
fun PlayingOnBadge(name: String, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier.clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Default.CastConnected, null, Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.width(6.dp))
        Text(
            stringResource(R.string.playing_on, name),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.primary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Wiedergabe auf: dieses Handy oder ein anderes Gerät mit Jellyfin, das sich steuern lässt. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DevicesSheet(vm: PlayerViewModel) {
    val devices by vm.devices.collectAsState()
    val play by vm.play.collectAsState()
    val local by vm.localPlay.collectAsState()
    val current = play.remote

    ModalBottomSheet(onDismissRequest = vm::closeDevices) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            Text(
                stringResource(R.string.devices_title),
                Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                style = MaterialTheme.typography.titleMedium,
            )
            DeviceRow(
                icon = Icons.Default.Smartphone,
                name = stringResource(R.string.this_phone),
                subtitle = local.track?.let(::describe),
                selected = current == null,
                onClick = vm::controlLocal,
            )
            when (val d = devices) {
                DeviceList.Loading -> Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(28.dp))
                }
                DeviceList.Failed -> Hint(stringResource(R.string.devices_failed))
                is DeviceList.Loaded -> {
                    // Das gesteuerte Gerät bleibt in der Liste, auch wenn eine Abfrage es kurz nicht kennt
                    val sessions = if (current != null && d.sessions.none { it.id == current.id }) listOf(current) + d.sessions else d.sessions
                    if (sessions.isEmpty()) Hint(stringResource(R.string.devices_empty))
                    for (s in sessions) {
                        val selected = current?.id == s.id
                        DeviceRow(
                            icon = Icons.Default.Devices,
                            name = s.deviceName,
                            subtitle = listOfNotNull(s.client.takeIf { it != s.deviceName }, s.track?.let(::describe))
                                .joinToString(" · ").ifEmpty { null },
                            selected = selected,
                            onClick = { vm.controlRemote(s) },
                            trailing = if (local.track != null && !selected) {
                                {
                                    IconButton(onClick = { vm.transferTo(s) }) {
                                        Icon(Icons.Default.SwapHoriz, stringResource(R.string.transfer_playback))
                                    }
                                }
                            } else null,
                        )
                    }
                }
            }
        }
    }
}

private fun describe(track: Track) = if (track.artist == "?") track.title else "${track.title} – ${track.artist}"

@Composable
private fun DeviceRow(
    icon: ImageVector,
    name: String,
    subtitle: String?,
    selected: Boolean,
    onClick: () -> Unit,
    trailing: (@Composable () -> Unit)? = null,
) {
    val accent = MaterialTheme.colorScheme.primary
    Row(
        Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .background(if (selected) accent.copy(alpha = 0.12f) else Color.Transparent)
            .heightIn(min = 64.dp)
            .padding(start = 24.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = if (selected) accent else MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(
                name,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                color = if (selected) accent else MaterialTheme.colorScheme.onSurface,
            )
            if (subtitle != null) {
                Text(
                    subtitle,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        trailing?.invoke()
    }
}

@Composable
private fun Hint(text: String) {
    Text(
        text,
        Modifier.padding(horizontal = 24.dp, vertical = 12.dp),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
