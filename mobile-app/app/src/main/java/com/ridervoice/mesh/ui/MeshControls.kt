package com.ridervoice.mesh.ui

import com.ridervoice.ui.theme.RvTypography
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.ridervoice.ui.theme.RideErgonomicsSettings
import com.ridervoice.ui.theme.rememberRvHapticsController
import com.ridervoice.ui.theme.ZeroWindowInsets
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ridervoice.R
import com.ridervoice.mesh.diagnostics.MeshDiagnosticsSnapshot
import com.ridervoice.mesh.switching.AutoSwitchState
import com.ridervoice.mesh.transport.AudioRoute
import com.ridervoice.mesh.transport.MicState
import com.ridervoice.mesh.transport.UnifiedVoicePeer
import com.ridervoice.mesh.transport.VoiceTransportState
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.traversalIndex
import com.ridervoice.ui.theme.RvIcons
import com.ridervoice.ui.theme.rvBottomSafeArea
import com.ridervoice.ui.theme.rvTopSafeArea

@Composable
fun MeshDiagnosticsDialog(
    snapshot: MeshDiagnosticsSnapshot?,
    onDismiss: () -> Unit
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                text = stringResource(R.string.mesh_diag_title),
                fontWeight = FontWeight.Bold,
                color = MeshColors.Ink
            )
        },
        text = {
            if (snapshot == null) {
                Text(stringResource(R.string.mesh_diag_empty), color = MeshColors.Slate)
            } else {
                Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    DiagRow(stringResource(R.string.mesh_diag_device_id), snapshot.selfDeviceId.take(8))
                    DiagRow(stringResource(R.string.mesh_diag_session_id), snapshot.sessionId.take(8))
                    DiagRow(stringResource(R.string.mesh_diag_members), "${snapshot.memberCount}")
                    DiagRow(stringResource(R.string.mesh_diag_direct_neighbors), "${snapshot.directNeighborCount}")
                    DiagRow(stringResource(R.string.mesh_diag_routes), "${snapshot.routeCount}")
                    DiagRow(stringResource(R.string.mesh_diag_max_hops), "${snapshot.maxHopCount}")
                    DiagRow(stringResource(R.string.mesh_diag_rx_frames), "${snapshot.receivedVoiceFrames}")
                    DiagRow(stringResource(R.string.mesh_diag_fwd_frames), "${snapshot.forwardedVoiceFrames}")
                    DiagRow(stringResource(R.string.mesh_diag_dropped_dups), "${snapshot.droppedDuplicates}")
                    DiagRow(stringResource(R.string.mesh_diag_dropped_invalid), "${snapshot.droppedInvalid}")
                    DiagRow(stringResource(R.string.mesh_diag_dropped_ttl), "${snapshot.droppedTtl}")
                    DiagRow(stringResource(R.string.mesh_diag_stale_timestamps), "${snapshot.droppedStaleTimestamp}")
                    DiagRow(stringResource(R.string.mesh_diag_dropped_buffer), "${snapshot.droppedAtLinkBuffer}")
                    DiagRow(stringResource(R.string.mesh_diag_graph_version), "${snapshot.graphVersion}")
                    DiagRow(stringResource(R.string.mesh_diag_tx_rate), "${snapshot.txDatagramsPerSec} /s")
                    DiagRow(stringResource(R.string.mesh_diag_rx_rate), "${snapshot.rxDatagramsPerSec} /s")
                    DiagRow(stringResource(R.string.mesh_diag_tx_bytes_rate), "${snapshot.txBytesPerSec} B/s")
                    DiagRow(stringResource(R.string.mesh_diag_rx_bytes_rate), "${snapshot.rxBytesPerSec} B/s")
                    DiagRow(stringResource(R.string.mesh_diag_last_voice_datagram), "${snapshot.lastVoiceDatagramBytes} B")
                    DiagRow(stringResource(R.string.mesh_diag_avg_voice_datagram), "${snapshot.avgVoiceDatagramBytes} B")
                    DiagRow(stringResource(R.string.mesh_diag_jitter_depth), "${snapshot.jitterDepthFrames} frames")
                    DiagRow(stringResource(R.string.mesh_diag_jitter_target), "${snapshot.jitterTargetFrames} frames")
                    DiagRow(stringResource(R.string.mesh_diag_jitter_late), "${snapshot.jitterLateDropped}")
                    DiagRow(stringResource(R.string.mesh_diag_jitter_overflow), "${snapshot.jitterOverflowDropped}")
                    DiagRow(stringResource(R.string.mesh_diag_jitter_concealed), "${snapshot.jitterConcealed}")
                    DiagRow(stringResource(R.string.mesh_diag_concealed_mid_talkspurt), "${snapshot.concealedMidTalkspurt}")
                    DiagRow(stringResource(R.string.mesh_diag_playout_underruns), "${snapshot.playoutUnderruns}")
                    DiagRow(stringResource(R.string.mesh_diag_track_underruns), "${snapshot.trackUnderrunCount}")
                    DiagRow(stringResource(R.string.mesh_diag_capture_to_send), "${"%.1f".format(snapshot.captureToSendMs)} ms")
                    DiagRow(stringResource(R.string.mesh_diag_rx_to_playout), "${"%.1f".format(snapshot.rxToPlayoutMs)} ms")
                    DiagRow(stringResource(R.string.mesh_diag_active_sources), "${snapshot.activeSourceCount}")
                    DiagRow(stringResource(R.string.mesh_diag_link_state), snapshot.linkState)
                    DiagRow(stringResource(R.string.mesh_diag_local_ip), if (snapshot.localIp.isNotBlank()) snapshot.localIp else stringResource(R.string.mesh_value_none))
                    DiagRow(stringResource(R.string.mesh_diag_broadcast), if (snapshot.broadcastAddress.isNotBlank()) snapshot.broadcastAddress else stringResource(R.string.mesh_value_none))
                    DiagRow(stringResource(R.string.mesh_diag_link_level), if (snapshot.linkLevel.isNotBlank()) snapshot.linkLevel else stringResource(R.string.mesh_value_none))
                    DiagRow(stringResource(R.string.mesh_diag_aware_capability), if (snapshot.awareCapability.isNotBlank()) snapshot.awareCapability else stringResource(R.string.mesh_value_none))
                    DiagRow(stringResource(R.string.mesh_diag_aware_status), if (snapshot.awareStatus.isNotBlank()) snapshot.awareStatus else stringResource(R.string.mesh_value_none))
                    DiagRow(stringResource(R.string.mesh_diag_active_transport), if (snapshot.activeTransportMode.isNotBlank()) snapshot.activeTransportMode else stringResource(R.string.mesh_value_none))
                    DiagRow(stringResource(R.string.mesh_diag_topology_chain), if (snapshot.topologySummary.isNotBlank()) snapshot.topologySummary else stringResource(R.string.mesh_value_none))
                    DiagRow(stringResource(R.string.mesh_diag_ble_status), if (snapshot.p2pStatus.isNotBlank()) snapshot.p2pStatus else stringResource(R.string.mesh_value_none))
                    if (snapshot.memberCount == 0 && snapshot.droppedBadVersion > 0) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.mesh_selftest_bad_version_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MeshColors.Brick
                        )
                    } else if (snapshot.isolationWarningHint != null) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.mesh_selftest_no_neighbours_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MeshColors.Brick
                        )
                    }
                }
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.mesh_close), color = MeshColors.Cyan, fontWeight = FontWeight.Bold)
            }
        },
        containerColor = MeshColors.SurfaceDark
    )
}

@Composable
fun DiagRow(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(text = label, color = MeshColors.Slate, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        Text(text = value, color = MeshColors.Ink, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
    }
}

@Composable
fun MeshPeerCard(
    peer: UnifiedVoicePeer,
    isSpeaking: Boolean,
    allPeers: List<UnifiedVoicePeer>,
    modifier: Modifier = Modifier
) {
    val borderColor = when {
        isSpeaking -> MeshColors.Emerald
        peer.isOnline -> MeshColors.LobbyBorder
        else -> MeshColors.SlateDark
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = if (isSpeaking) MeshColors.EmeraldDark else MeshColors.SurfaceDark),
        shape = RoundedCornerShape(12.dp),
        modifier = modifier
            .testTag("mesh_peer_card_${peer.id}")
            .fillMaxWidth()
            .border(1.5.dp, borderColor, RoundedCornerShape(12.dp))
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Status Dot
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(if (peer.isOnline) MeshColors.Emerald else MeshColors.Red)
            )

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = peer.name,
                        color = MeshColors.Ink,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("mesh_peer_name_${peer.id}")
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Box(
                        modifier = Modifier
                            .widthIn(min = 72.dp)
                            .alpha(if (isSpeaking) 1f else 0f),
                        contentAlignment = Alignment.CenterEnd
                    ) {
                        Text(
                            text = stringResource(R.string.mesh_speaking),
                            modifier = Modifier.testTag("mesh_peer_speaking_${peer.id}"),
                            color = MeshColors.Emerald,
                            style = RvTypography.microBadge,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))

                // Routing details with relay resolution and route age
                val relayName = if (peer.isRelayed && peer.nextHopId != null) {
                    allPeers.find { it.id == peer.nextHopId }?.name ?: peer.nextHopId.take(8)
                } else null

                val routeInfo = when {
                    peer.isDirect -> stringResource(R.string.mesh_direct_link)
                    peer.isRelayed && relayName != null -> stringResource(R.string.mesh_relayed_via, peer.hopCount, relayName)
                    peer.isRelayed -> stringResource(R.string.mesh_relayed_hops, peer.hopCount)
                    else -> stringResource(R.string.mesh_unreachable)
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = routeInfo,
                        color = if (peer.isDirect) MeshColors.Cyan else MeshColors.AmberYellow,
                        style = MaterialTheme.typography.labelSmall,
                        fontFamily = FontFamily.Monospace
                    )
                    val ageSec = (peer.routeAgeMs / 1000).coerceAtLeast(0)
                    Text(
                        text = stringResource(R.string.mesh_route_age, ageSec),
                        color = MeshColors.SlateMuted,
                        style = RvTypography.microBadge,
                        fontFamily = FontFamily.Monospace
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MeshTopBar(
    sessionCode: String,
    transportState: VoiceTransportState,
    peerCount: Int,
    onInfoClick: () -> Unit,
    modifier: Modifier = Modifier,
    onSosClick: (() -> Unit)? = null
) {
    val stateText = when (transportState) {
        VoiceTransportState.STOPPED -> stringResource(R.string.mesh_state_stopped)
        VoiceTransportState.STARTING -> stringResource(R.string.mesh_state_starting)
        VoiceTransportState.CONNECTED -> stringResource(R.string.mesh_state_connected)
        VoiceTransportState.RECONNECTING -> stringResource(R.string.mesh_state_reconnecting)
        VoiceTransportState.FAILED -> stringResource(R.string.mesh_state_failed)
    }

    Surface(color = MeshColors.BackgroundDark, modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .rvTopSafeArea()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f, fill = false)) {
                Text(
                    text = sessionCode,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = MeshColors.Ink,
                    fontFamily = FontFamily.Monospace
                )
                Text(
                    text = stringResource(R.string.mesh_status_summary, stateText, peerCount),
                    style = MaterialTheme.typography.labelSmall,
                    color = MeshColors.Slate,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.semantics {
                        liveRegion = LiveRegionMode.Polite
                        traversalIndex = 1f
                    }
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (onSosClick != null) {
                    Surface(
                        color = MeshColors.RedCrimson,
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier
                            .padding(end = 8.dp)
                            .semantics { traversalIndex = 5f }
                            .clickable(
                                role = Role.Button,
                                onClickLabel = stringResource(R.string.cd_emergency_sos_button)
                            ) { onSosClick() }
                    ) {
                        Text(
                            text = stringResource(R.string.mesh_sos),
                            color = MeshColors.TextOnBrick,
                            fontWeight = FontWeight.ExtraBold,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
                IconButton(onClick = onInfoClick) {
                    Icon(
                        imageVector = RvIcons.Info,
                        contentDescription = stringResource(R.string.mesh_cd_diagnostics),
                        tint = MeshColors.Cyan
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MeshBottomBar(
    isMicEnabled: Boolean,
    isDeafened: Boolean,
    activeRoute: AudioRoute,
    isVoxEnabled: Boolean,
    isPttActive: Boolean,
    onToggleMic: () -> Unit,
    onToggleDeafen: () -> Unit,
    onCycleAudioRoute: () -> Unit,
    onToggleVox: () -> Unit,
    onPttPressChange: (Boolean) -> Unit,
    onLeave: () -> Unit,
    modifier: Modifier = Modifier,
    onSosClick: (() -> Unit)? = null
) {
    val currentOnPttPressChange by rememberUpdatedState(onPttPressChange)
    val haptic = LocalHapticFeedback.current
    val rvHaptics = rememberRvHapticsController()
    val currentHapticEnabled by rememberUpdatedState(RideErgonomicsSettings.hapticFeedbackEnabled)
    var isHoldingGesture by remember { mutableStateOf(false) }

    var seenInitialVox by remember { mutableStateOf(false) }
    var prevVoxEnabled by remember { mutableStateOf(isVoxEnabled) }
    LaunchedEffect(isVoxEnabled) {
        if (!seenInitialVox) {
            seenInitialVox = true
            prevVoxEnabled = isVoxEnabled
        } else if (isVoxEnabled != prevVoxEnabled) {
            prevVoxEnabled = isVoxEnabled
            if (currentHapticEnabled && !isPttActive) {
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && isHoldingGesture) {
                isHoldingGesture = false
                currentOnPttPressChange(false)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            if (isHoldingGesture) {
                isHoldingGesture = false
            }
            currentOnPttPressChange(false)
        }
    }

    Surface(
        color = MeshColors.SurfaceDark,
        shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .rvBottomSafeArea()
                .systemGestureExclusion()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Secondary row: Audio Route selector + VOX toggle + PTT indicator
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Audio Route Cycle Button
                val (routeIcon, routeLabelRes) = when (activeRoute) {
                    AudioRoute.SPEAKER -> RvIcons.VolumeUp to R.string.mesh_audio_route_speaker
                    AudioRoute.BLUETOOTH -> RvIcons.Bluetooth to R.string.mesh_audio_route_bluetooth
                    AudioRoute.WIRED -> RvIcons.Headset to R.string.mesh_audio_route_wired
                    AudioRoute.EARPIECE -> RvIcons.PhoneInTalk to R.string.mesh_audio_route_earpiece
                }
                Surface(
                    color = MeshColors.SurfaceElevated,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .testTag("mesh_bottom_audio_route")
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .semantics { traversalIndex = 4.5f }
                        .clickable(
                            role = Role.Button,
                            onClickLabel = stringResource(R.string.settings_audio_device)
                        ) { onCycleAudioRoute() }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center
                    ) {
                        Icon(imageVector = routeIcon, contentDescription = null, tint = MeshColors.Cyan, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(routeLabelRes),
                            color = MeshColors.Ink,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // VOX Toggle
                Surface(
                    color = if (isVoxEnabled) MeshColors.EmeraldDark else MeshColors.SurfaceElevated,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .testTag("mesh_bottom_vox")
                        .weight(0.9f)
                        .heightIn(min = 48.dp)
                        .semantics { traversalIndex = 4.3f }
                        .clickable(
                            role = Role.Button,
                            onClickLabel = stringResource(R.string.talk_ptt_vox_active)
                        ) { onToggleVox() }
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 10.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (isVoxEnabled) stringResource(R.string.mesh_vox_on) else stringResource(R.string.mesh_vox_off),
                            color = if (isVoxEnabled) MeshColors.EmeraldLight else MeshColors.Slate,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                // PTT Press-and-Hold Button (>= 56.dp height for gloved riders, fixed weight so text swaps never shift siblings)
                val pttLabel = stringResource(R.string.mesh_ptt_button)
                Surface(
                    color = if (isPttActive) MeshColors.EmeraldActive else MeshColors.SurfaceElevated,
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier
                        .testTag("mesh_bottom_ptt")
                        .systemGestureExclusion()
                        .weight(1.3f)
                        .heightIn(min = 56.dp)
                        .semantics {
                            contentDescription = pttLabel
                            onClick(label = pttLabel) {
                                currentOnPttPressChange(true)
                                currentOnPttPressChange(false)
                                true
                            }
                        }
                        .pointerInput(Unit) {
                            detectTapGestures(
                                onPress = {
                                    isHoldingGesture = true
                                    if (currentHapticEnabled) {
                                        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                    }
                                    try {
                                        currentOnPttPressChange(true)
                                        tryAwaitRelease()
                                    } finally {
                                        if (isHoldingGesture) {
                                            isHoldingGesture = false
                                            if (currentHapticEnabled) {
                                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            }
                                            currentOnPttPressChange(false)
                                        }
                                    }
                                }
                            )
                        }
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = if (isPttActive) stringResource(R.string.mesh_ptt_transmitting) else stringResource(R.string.mesh_ptt_button),
                            color = if (isPttActive) MeshColors.TextOnAccent else MeshColors.SlateLight,
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
            }

            // Primary control row: Mic + Deafen + Leave
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                // Mic Toggle
                IconButton(
                    onClick = {
                        rvHaptics.toggle()
                        onToggleMic()
                    },
                    modifier = Modifier
                        .testTag("mesh_bottom_mic")
                        .size(50.dp)
                        .clip(CircleShape)
                        .background(if (isMicEnabled) MeshColors.Emerald else MeshColors.SurfaceElevated)
                ) {
                    Icon(
                        imageVector = if (isMicEnabled) RvIcons.Mic else RvIcons.MicOff,
                        contentDescription = stringResource(R.string.mesh_cd_toggle_mic),
                        tint = if (isMicEnabled) MeshColors.TextOnAccent else MeshColors.Ink
                    )
                }

                // Deafen Toggle
                IconButton(
                    onClick = {
                        rvHaptics.toggle()
                        onToggleDeafen()
                    },
                    modifier = Modifier
                        .testTag("mesh_bottom_deafen")
                        .size(50.dp)
                        .clip(CircleShape)
                        .background(if (isDeafened) MeshColors.Red else MeshColors.SurfaceElevated)
                ) {
                    Icon(
                        imageVector = if (isDeafened) RvIcons.VolumeOff else RvIcons.VolumeUp,
                        contentDescription = stringResource(R.string.mesh_cd_toggle_deafen),
                        tint = if (isDeafened) MeshColors.TextOnBrick else MeshColors.Ink
                    )
                }

                // Emergency SOS Button (optional — enabled in OfflineRoomScreen)
                if (onSosClick != null) {
                    Surface(
                        color = MeshColors.Red,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier
                            .testTag("mesh_bottom_sos")
                            .widthIn(min = 56.dp)
                            .heightIn(min = 48.dp)
                            .clickable(
                                role = Role.Button,
                                onClickLabel = stringResource(R.string.cd_emergency_sos_button)
                            ) {
                                rvHaptics.toggle()
                                onSosClick()
                            }
                    ) {
                        Box(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(
                                text = stringResource(R.string.mesh_sos),
                                color = MeshColors.TextOnBrick,
                                fontWeight = FontWeight.ExtraBold,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1
                            )
                        }
                    }
                }

                // Leave Session Button (>= 48.dp height for accessible touch target)
                Surface(
                    color = MeshColors.RedCrimson,
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier
                        .testTag("mesh_bottom_leave")
                        .widthIn(min = 64.dp)
                        .heightIn(min = 48.dp)
                        .semantics { traversalIndex = 6f }
                        .clickable(
                            role = Role.Button,
                            onClickLabel = stringResource(R.string.cd_leave_ride)
                        ) { onLeave() }
                ) {
                    Box(
                        modifier = Modifier.padding(horizontal = 20.dp, vertical = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = stringResource(R.string.mesh_leave),
                            color = MeshColors.TextOnBrick,
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.bodyMedium,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun MeshHealthHeader(
    transportState: VoiceTransportState,
    peerCount: Int,
    discoveredCount: Int,
    maxHops: Int,
    modifier: Modifier = Modifier
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MeshColors.SurfaceDark),
        shape = RoundedCornerShape(12.dp),
        modifier = modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (transportState == VoiceTransportState.CONNECTED) MeshColors.Emerald else MeshColors.Amber)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = stringResource(R.string.mesh_title),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = MeshColors.Cyan,
                        fontFamily = FontFamily.Monospace
                    )
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.mesh_active_discovered, peerCount, discoveredCount),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MeshColors.Ink
                )
            }
            Surface(
                color = MeshColors.SurfaceElevated,
                shape = RoundedCornerShape(6.dp)
            ) {
                Text(
                    text = stringResource(R.string.mesh_max_hops, maxHops),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MeshColors.Indigo,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    fontFamily = FontFamily.Monospace
                )
            }
        }
    }
}

@Composable
fun MicPermissionCard(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    Card(
        colors = CardDefaults.cardColors(containerColor = MeshColors.RedDark),
        shape = RoundedCornerShape(8.dp),
        modifier = modifier.fillMaxWidth().padding(bottom = 8.dp)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(
                text = stringResource(R.string.mesh_mic_permission_needed),
                color = MeshColors.RedLight,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(4.dp))
            TextButton(
                onClick = {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", context.packageName, null)
                        flags = Intent.FLAG_ACTIVITY_NEW_TASK
                    }
                    context.startActivity(intent)
                }
            ) {
                Text(stringResource(R.string.mesh_mic_open_settings), color = MeshColors.RedLight, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
fun MicBusyCard(modifier: Modifier = Modifier) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MeshColors.AmberDark),
        shape = RoundedCornerShape(8.dp),
        modifier = modifier.fillMaxWidth().padding(bottom = 8.dp)
    ) {
        Text(
            text = stringResource(R.string.mesh_mic_busy),
            color = MeshColors.AmberLight,
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(12.dp)
        )
    }
}

/**
 * Full-screen, opaque, touch-consuming overlay active during fallback.
 * Renders mesh peer list, health, controls, Leave and SOS buttons.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MeshActiveOverlay(
    autoSwitchState: AutoSwitchState,
    transportState: VoiceTransportState,
    peers: List<UnifiedVoicePeer>,
    activeSpeakers: Set<String>,
    micState: MicState,
    micToggleOn: Boolean,
    isPttActive: Boolean,
    isVoxEnabled: Boolean,
    isDeafened: Boolean,
    activeRoute: AudioRoute,
    onToggleMic: () -> Unit,
    onToggleDeafen: () -> Unit,
    onCycleAudioRoute: () -> Unit,
    onToggleVox: () -> Unit,
    onPttPressChange: (Boolean) -> Unit,
    onViewDiagnostics: () -> Unit,
    onLeave: () -> Unit,
    onSosClick: () -> Unit,
    modifier: Modifier = Modifier,
    backupPairingCode: String? = null
) {
    val title = when {
        transportState == VoiceTransportState.FAILED -> stringResource(R.string.mesh_banner_audio_failed)
        autoSwitchState == AutoSwitchState.STARTING_OFFLINE_MESH -> stringResource(R.string.mesh_banner_starting_offline)
        autoSwitchState == AutoSwitchState.OFFLINE_ACTIVE -> stringResource(R.string.mesh_banner_offline_active)
        autoSwitchState == AutoSwitchState.ONLINE_RECOVERING -> stringResource(R.string.mesh_banner_online_restored)
        autoSwitchState == AutoSwitchState.HANDING_BACK_TO_LIVEKIT -> stringResource(R.string.mesh_banner_handing_back)
        else -> stringResource(R.string.mesh_title)
    }

    val isMicOn = micToggleOn || isPttActive || micState == MicState.ON || micState == MicState.STARTING
    val uniquePeers = remember(peers) { peers.distinctBy { it.id } }
    val maxHops = peers.maxOfOrNull { it.hopCount } ?: 0

    Surface(
        color = MeshColors.BackgroundDark,
        modifier = modifier
            .fillMaxSize()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        event.changes.forEach { it.consume() }
                    }
                }
            }
            .pointerInput(Unit) {
                detectTapGestures { }
            }
    ) {
        Scaffold(
            contentWindowInsets = ZeroWindowInsets,
            topBar = {
                MeshTopBar(
                    sessionCode = title,
                    transportState = transportState,
                    peerCount = peers.count { it.isOnline },
                    onInfoClick = onViewDiagnostics,
                    onSosClick = onSosClick
                )
            },
            bottomBar = {
                MeshBottomBar(
                    isMicEnabled = isMicOn,
                    isDeafened = isDeafened,
                    activeRoute = activeRoute,
                    isVoxEnabled = isVoxEnabled,
                    isPttActive = isPttActive,
                    onToggleMic = onToggleMic,
                    onToggleDeafen = onToggleDeafen,
                    onCycleAudioRoute = onCycleAudioRoute,
                    onToggleVox = onToggleVox,
                    onPttPressChange = onPttPressChange,
                    onLeave = onLeave
                )
            },
            containerColor = MeshColors.BackgroundDark,
            modifier = Modifier.fillMaxSize()
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                if (micState == MicState.PERMISSION_DENIED) {
                    MicPermissionCard()
                } else if (micState == MicState.HARDWARE_BUSY) {
                    MicBusyCard()
                }

                MeshHealthHeader(
                    transportState = transportState,
                    peerCount = peers.count { it.isOnline },
                    discoveredCount = peers.size,
                    maxHops = maxHops
                )

                Spacer(modifier = Modifier.height(12.dp))

                Text(
                    text = stringResource(R.string.mesh_peers_header),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Bold,
                    color = MeshColors.Slate,
                    modifier = Modifier.padding(vertical = 4.dp),
                    fontFamily = FontFamily.Monospace
                )

                if (uniquePeers.isEmpty()) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                        contentAlignment = Alignment.Center
                    ) {
                        val searchingText = if (!backupPairingCode.isNullOrBlank()) {
                            stringResource(R.string.mesh_peers_searching, backupPairingCode)
                        } else {
                            stringResource(R.string.mesh_overlay_searching_peers)
                        }
                        Text(
                            text = searchingText,
                            color = MeshColors.SlateMuted,
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(uniquePeers, key = { it.id }) { peer ->
                            MeshPeerCard(
                                peer = peer,
                                isSpeaking = peer.id in activeSpeakers,
                                allPeers = uniquePeers
                            )
                        }
                    }
                }
            }
        }
    }
}
