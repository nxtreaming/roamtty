package io.itermux.app.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.itermux.app.R
import io.itermux.app.session.CodingAgent
import io.itermux.app.session.TerminalConnection
import io.itermux.app.tr
import io.itermux.app.trf
import io.itermux.app.voice.VoiceConnection
import io.itermux.desktop.VoiceUiState
import io.itermux.ssh.Phase
import io.itermux.ssh.SessionMode
import kotlinx.coroutines.flow.MutableStateFlow

/** Positions the session popover immediately to the left of the dock trigger, clamped inside the window. */
private class SessionPopoverPositionProvider(
    private val gapPx: Int,
    private val marginPx: Int,
    private val topLiftPx: Int,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val preferredX = anchorBounds.left - gapPx - popupContentSize.width
        val maxX = (windowSize.width - popupContentSize.width - marginPx).coerceAtLeast(marginPx)
        val x = preferredX.coerceIn(marginPx, maxX)
        val preferredY = anchorBounds.top - topLiftPx
        val maxY = (windowSize.height - popupContentSize.height - marginPx).coerceAtLeast(marginPx)
        val y = preferredY.coerceIn(marginPx, maxY)
        return IntOffset(x, y)
    }
}

/** The dock's sessions button and its minimalist floating popover: current session + host link, active sessions, and footer actions. */
@Composable
internal fun SessionSwitcher(
    session: TerminalConnection,
    title: String,
    phase: Phase,
    sessions: List<TerminalConnection>,
    expanded: Boolean,
    modifier: Modifier,
    onExpand: () -> Unit,
    onDismiss: () -> Unit,
    onHostDetail: () -> Unit,
    onClose: () -> Unit,
    onRestart: () -> Unit,
    onSelect: (String) -> Unit,
    voiceForSession: (String) -> VoiceConnection? = { null },
) {
    val name by session.name.collectAsStateWithLifecycle()
    val displayTitle = session.titleForDisplay(title, name)
    Box(modifier) {
        TextButton(
            onClick = { if (expanded) onDismiss() else onExpand() },
            modifier = Modifier
                .fillMaxWidth()
                .semantics { contentDescription = trf("切换会话：%s", displayTitle) }
                .testTag("session-switcher"),
            contentPadding = PaddingValues(horizontal = 8.dp),
        ) {
            // The dot on the sessions icon doubles as the connection indicator.
            Box {
                Icon(painterResource(R.drawable.ic_sessions), contentDescription = null, modifier = Modifier.size(22.dp))
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .offset(x = 3.dp, y = (-3).dp)
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (phase == Phase.CONNECTED) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error),
                )
            }
        }
        if (expanded) {
            SessionSwitcherPopover(
                session = session,
                displayTitle = displayTitle,
                phase = phase,
                sessions = sessions,
                onDismiss = onDismiss,
                onHostDetail = onHostDetail,
                onClose = onClose,
                onRestart = onRestart,
                onSelect = onSelect,
                voiceForSession = voiceForSession,
            )
        }
    }
}

@Composable
private fun SessionSwitcherPopover(
    session: TerminalConnection,
    displayTitle: String,
    phase: Phase,
    sessions: List<TerminalConnection>,
    onDismiss: () -> Unit,
    onHostDetail: () -> Unit,
    onClose: () -> Unit,
    onRestart: () -> Unit,
    onSelect: (String) -> Unit,
    voiceForSession: (String) -> VoiceConnection?,
) {
    val density = LocalDensity.current
    val containerWidthDp = with(density) { LocalWindowInfo.current.containerSize.width.toDp() }
    val popoverWidth = (containerWidthDp - 84.dp).coerceIn(220.dp, 268.dp)
    val positionProvider = remember(density) {
        with(density) {
            SessionPopoverPositionProvider(
                gapPx = 12.dp.roundToPx(),
                marginPx = 12.dp.roundToPx(),
                topLiftPx = 6.dp.roundToPx(),
            )
        }
    }
    val appear = remember { Animatable(0f) }
    LaunchedEffect(Unit) {
        appear.animateTo(1f, tween(durationMillis = 170, easing = FastOutSlowInEasing))
    }
    val colors = MaterialTheme.colorScheme
    val hairline = colors.onSurface.copy(alpha = 0.085f)
    val rim = colors.onSurface.copy(alpha = 0.11f)
    val slideOffsetPx = with(density) { 6.dp.toPx() }

    Popup(
        popupPositionProvider = positionProvider,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        Surface(
            modifier = Modifier
                .width(popoverWidth)
                .graphicsLayer {
                    val v = appear.value
                    alpha = v
                    val s = 0.95f + 0.05f * v
                    scaleX = s
                    scaleY = s
                    translationX = (1f - v) * slideOffsetPx
                    transformOrigin = TransformOrigin(1f, 0f)
                }
                .testTag("session-switcher-popover"),
            shape = RoundedCornerShape(20.dp),
            color = colors.groupedContainer.copy(alpha = 0.97f),
            border = BorderStroke(1.dp, rim),
            shadowElevation = 12.dp,
        ) {
            Column(Modifier.fillMaxWidth()) {
                SessionPopoverHeader(
                    displayTitle = displayTitle,
                    hostName = session.host.name,
                    mode = session.mode,
                    phase = phase,
                    onHostDetail = onHostDetail,
                )
                HorizontalDivider(color = hairline)
                SessionPopoverList(
                    currentId = session.id,
                    sessions = sessions,
                    onSelect = onSelect,
                    voiceForSession = voiceForSession,
                )
                HorizontalDivider(color = hairline)
                SessionPopoverFooter(
                    external = session.external,
                    restartEnabled = session.mode == SessionMode.SHELL || phase == Phase.CONNECTED,
                    hairline = hairline,
                    onRestart = onRestart,
                    onClose = onClose,
                )
            }
        }
    }
}

@Composable
private fun SessionPopoverHeader(
    displayTitle: String,
    hostName: String,
    mode: SessionMode,
    phase: Phase,
    onHostDetail: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val modeLabel = if (mode == SessionMode.TMUX) "tmux" else "SSH"
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 14.dp, end = 12.dp, top = 12.dp, bottom = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(StatusColors.of(phase)))
                Text(
                    displayTitle,
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                "$hostName · $modeLabel · ${phaseLabel(phase)}",
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 14.dp),
            )
        }
        Surface(
            shape = CircleShape,
            color = colors.onSurface.copy(alpha = 0.07f),
            modifier = Modifier
                .clip(CircleShape)
                .clickable(role = Role.Button, onClick = onHostDetail)
                .semantics { contentDescription = tr("返回主机详情") }
                .testTag("session-host-detail"),
        ) {
            Row(
                Modifier.padding(start = 10.dp, end = 7.dp, top = 5.dp, bottom = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    tr("主机"),
                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Medium),
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                )
                Icon(
                    painterResource(R.drawable.ic_chevron_right),
                    contentDescription = null,
                    modifier = Modifier.size(13.dp),
                    tint = colors.onSurfaceVariant.copy(alpha = 0.78f),
                )
            }
        }
    }
}

@Composable
private fun SessionPopoverList(
    currentId: String,
    sessions: List<TerminalConnection>,
    onSelect: (String) -> Unit,
    voiceForSession: (String) -> VoiceConnection?,
) {
    val colors = MaterialTheme.colorScheme
    val idleVoice = remember { MutableStateFlow(VoiceUiState()) }
    Column(
        Modifier
            .fillMaxWidth()
            .heightIn(max = 248.dp)
            .verticalScroll(rememberScrollState())
            .padding(6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                tr("活动会话"),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant.copy(alpha = 0.78f),
            )
            Text(
                sessions.size.toString(),
                style = MaterialTheme.typography.labelSmall,
                color = colors.onSurfaceVariant.copy(alpha = 0.78f),
            )
        }
        sessions.forEach { other ->
            val otherState by other.state.collectAsStateWithLifecycle()
            val otherTitle by other.title.collectAsStateWithLifecycle()
            val otherName by other.name.collectAsStateWithLifecycle()
            val otherAgent by other.agentStatus.collectAsStateWithLifecycle()
            val otherLastAgent by other.lastAgentStatus.collectAsStateWithLifecycle()
            val otherLaunched by other.launchedAgent.collectAsStateWithLifecycle()
            val otherVoiceUi by (voiceForSession(other.id)?.ui ?: idleVoice).collectAsStateWithLifecycle()
            val isCurrent = other.id == currentId
            val agent = CodingAgent.fromCommand((otherAgent ?: otherLastAgent)?.agent) ?: otherLaunched
            val glyphTint = if (isCurrent) colors.primary else colors.onSurfaceVariant.copy(alpha = 0.78f)
            Box(
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (isCurrent) colors.onSurface.copy(alpha = 0.09f) else Color.Transparent)
                    .clickable(role = Role.Button) { onSelect(other.id) }
                    .testTag("session-switcher-item-${other.id}"),
            ) {
                if (isCurrent) {
                    Box(
                        Modifier
                            .align(Alignment.CenterStart)
                            .padding(start = 3.dp)
                            .width(2.5.dp)
                            .height(22.dp)
                            .clip(CircleShape)
                            .background(colors.primary),
                    )
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(Modifier.widthIn(min = 18.dp).heightIn(min = 18.dp), contentAlignment = Alignment.Center) {
                        if (agent != null) {
                            Icon(
                                painterResource(agent.iconRes),
                                contentDescription = null,
                                modifier = Modifier.size(15.dp),
                                tint = glyphTint,
                            )
                        } else {
                            Text(
                                "\$_",
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 11.5.sp,
                                    lineHeight = 14.sp,
                                ),
                                color = glyphTint,
                                maxLines = 1,
                                softWrap = false,
                            )
                        }
                    }
                    Column(Modifier.weight(1f)) {
                        Text(
                            other.titleForDisplay(otherTitle, otherName),
                            style = MaterialTheme.typography.bodyMedium.copy(
                                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                            ),
                            color = colors.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            "${other.host.name} · ${phaseLabel(otherState.phase)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        if (otherVoiceUi.inCall) {
                            SessionVoiceMiniIcon(otherVoiceUi, "session-switcher-voice-${other.id}")
                        }
                        Box(
                            Modifier
                                .size(6.5.dp)
                                .clip(CircleShape)
                                .background(StatusColors.of(otherState.phase)),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SessionPopoverFooter(
    external: Boolean,
    restartEnabled: Boolean,
    hairline: Color,
    onRestart: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val closeText = tr(if (external) "断开" else "关闭")
    val closeDesc = tr(if (external) "断开当前会话" else "关闭当前会话")
    Row(
        Modifier
            .fillMaxWidth()
            .height(44.dp)
            .background(colors.surfaceContainerHigh.copy(alpha = 0.45f)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .clickable(enabled = restartEnabled, role = Role.Button, onClick = onRestart)
                .alpha(if (restartEnabled) 1f else 0.38f)
                .semantics { contentDescription = tr("重启当前会话") }
                .testTag("restart-session"),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painterResource(R.drawable.ic_refresh),
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = colors.onSurfaceVariant,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                tr("重启"),
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                color = colors.onSurfaceVariant,
                maxLines = 1,
            )
        }
        Box(Modifier.width(1.dp).fillMaxHeight().background(hairline))
        Row(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .clickable(role = Role.Button, onClick = onClose)
                .semantics { contentDescription = closeDesc }
                .testTag("close-session"),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                painterResource(R.drawable.ic_close),
                contentDescription = null,
                modifier = Modifier.size(15.dp),
                tint = colors.error,
            )
            Spacer(Modifier.width(6.dp))
            Text(
                closeText,
                style = MaterialTheme.typography.labelLarge.copy(fontWeight = FontWeight.Medium),
                color = colors.error,
                maxLines = 1,
            )
        }
    }
}
