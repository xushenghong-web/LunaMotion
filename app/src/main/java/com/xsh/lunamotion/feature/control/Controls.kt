// Kotlin guideline compliant (android-kotlin-standard)
package com.xsh.lunamotion.feature.control

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xsh.lunamotion.R
import com.xsh.lunamotion.core.log.L
import com.xsh.lunamotion.core.ui.TestTags
import com.xsh.lunamotion.core.ui.theme.Accent
import com.xsh.lunamotion.core.ui.theme.Divider
import com.xsh.lunamotion.core.ui.theme.DotPending
import com.xsh.lunamotion.core.ui.theme.OnPrimary
import com.xsh.lunamotion.core.ui.theme.OverlayButton
import com.xsh.lunamotion.core.ui.theme.PhotoInk
import com.xsh.lunamotion.core.ui.theme.Primary
import com.xsh.lunamotion.core.ui.theme.RecDark
import com.xsh.lunamotion.core.ui.theme.RecText
import com.xsh.lunamotion.core.ui.theme.RecordButton
import com.xsh.lunamotion.core.ui.theme.Surface
import com.xsh.lunamotion.core.ui.theme.TextPrimary
import com.xsh.lunamotion.core.ui.theme.TrackingActive
import com.xsh.lunamotion.core.ui.theme.TrackingBorder
import com.xsh.lunamotion.core.ui.theme.TrackingInactive
import com.xsh.lunamotion.core.ui.theme.TrackingMuted
import java.util.Locale

internal data class Controls(
    val recenter: () -> Unit,
    val tracking: () -> Unit,
    val zoom: (Double) -> Unit,
    val photo: () -> Unit,
    val record: () -> Unit,
    val monitor: () -> Unit,
    val album: () -> Unit = {},
    val flip: () -> Unit = {},
)

@Composable
internal fun ControlPanel(
    state: ControlUiState,
    actions: Controls,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val gap = if (compact) 8.dp else 12.dp
    Column(modifier) {
        UtilityRow(state, compact, actions.monitor)
        Angles(state, compact)
        Spacer(Modifier.height(if (compact) 12.dp else 20.dp))
        val keys = keys(state.control.recording, actions, state.control.tracking)
        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
            Row(horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically) {
                ControlKey(keys[0], state.connected, compact, false, Modifier.weight(1f))
                FlipKey(state.connected, compact, false, actions.flip)
                ControlKey(keys[1], state.connected, compact, false, Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                ControlKey(keys[2], state.connected, compact, false, Modifier.weight(1f))
                ControlKey(keys[3], state.connected, compact, false, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun UtilityRow(state: ControlUiState, compact: Boolean, onToggle: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(if (compact) 48.dp else 64.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val source = state.control.sourceLabel
        val headset = source == stringResource(R.string.source_headphones)
        val icon = if (headset) R.drawable.ic_headphones else R.drawable.ic_phone
        Icon(painterResource(icon), null, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(source, Modifier.weight(1f).testTag(TestTags.SOURCE_LABEL), fontSize = 14.sp)
        Row(
            Modifier.testTag(TestTags.BTN_MONITOR).height(48.dp)
                .semantics { toggleableState = ToggleableState(state.monitor) }
                .clickable(enabled = state.connected, role = Role.Switch) {
                    L.breadcrumb("btn_monitor click")
                    onToggle()
                }.padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(stringResource(R.string.monitor), fontSize = 14.sp)
            Spacer(Modifier.width(10.dp))
            Box(
                Modifier.size(38.dp, 22.dp).background(if (state.monitor) Primary else DotPending, CircleShape)
                    .padding(3.dp),
                contentAlignment = if (state.monitor) Alignment.CenterEnd else Alignment.CenterStart,
            ) {
                Box(Modifier.size(16.dp).background(if (state.monitor) OnPrimary else Color.White, CircleShape))
            }
        }
    }
}

@Composable
internal fun MonitorIcon(icon: Int, label: Int, tag: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.size(48.dp).testTag(tag)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(painterResource(icon), null, Modifier.offset(y = 1.dp), tint = Color.Black.copy(alpha = 0.7f))
        Icon(painterResource(icon), stringResource(label), tint = Color.White.copy(alpha = if (enabled) 1f else 0.3f))
    }
}

@Composable
private fun Angles(state: ControlUiState, compact: Boolean) {
    val size = if (compact) 18.sp else 22.sp
    val gap = if (compact) 5.dp else 8.dp
    Row(
        Modifier.fillMaxWidth().height(if (compact) 52.dp else 68.dp)
            .background(Surface, RoundedCornerShape(16.dp)).testTag(TestTags.ANGLE_CARD),
        horizontalArrangement = Arrangement.spacedBy(gap, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.label_yaw), Modifier.testTag(TestTags.LABEL_YAW), fontSize = 12.sp)
        Text(
            String.format(Locale.US, "%.1f°", state.target.yawDeg), Modifier.testTag(TestTags.ANGLE_YAW),
            color = Primary, fontSize = size, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace,
        )
        Box(Modifier.padding(horizontal = gap).size(1.dp, 24.dp).background(Divider))
        Text(stringResource(R.string.label_pitch), Modifier.testTag(TestTags.LABEL_PITCH), fontSize = 12.sp)
        Text(
            String.format(Locale.US, "%.1f°", state.target.pitchDeg), Modifier.testTag(TestTags.ANGLE_PITCH),
            color = Accent, fontSize = size, fontWeight = FontWeight.SemiBold, fontFamily = FontFamily.Monospace,
        )
    }
}

@Composable
internal fun OverlayKeys(state: ControlUiState, actions: Controls, modifier: Modifier = Modifier) {
    val items = keys(state.control.recording, actions, state.control.tracking)
    Row(
        modifier.widthIn(max = 392.dp).fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ControlKey(items[0], state.connected, false, true, Modifier.weight(1f))
        FlipKey(state.connected, false, true, actions.flip)
        ControlKey(items[1], state.connected, false, true, Modifier.weight(1f))
        ControlKey(items[2], state.connected, false, true, Modifier.weight(1f))
        ControlKey(items[3], state.connected, false, true, Modifier.weight(1f))
    }
}

@Composable
private fun FlipKey(enabled: Boolean, compact: Boolean, full: Boolean, onClick: () -> Unit) {
    val size = if (compact || full) 48.dp else 56.dp
    val background = if (full) OverlayButton else Surface
    Box(
        Modifier.size(size).clip(CircleShape).background(background)
            .border(1.dp, Divider, CircleShape).testTag(TestTags.BTN_FLIP)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            painterResource(R.drawable.ic_flip),
            stringResource(R.string.btn_flip),
            Modifier.size(if (compact || full) 22.dp else 24.dp),
            tint = Primary.copy(alpha = if (enabled) 1f else 0.4f),
        )
    }
}

private data class Key(
    val label: Int,
    val icon: Int,
    val tag: String,
    val click: () -> Unit,
    val checked: Boolean? = null,
)

private fun keys(recording: Boolean, actions: Controls, tracking: Boolean) = listOf(
    Key(R.string.btn_recenter, R.drawable.ic_recenter, TestTags.BTN_RECENTER, actions.recenter),
    Key(R.string.btn_tracking, R.drawable.ic_tracking, TestTags.BTN_TRACKING, actions.tracking, tracking),
    Key(R.string.btn_photo, R.drawable.ic_photo, TestTags.BTN_PHOTO, actions.photo),
    Key(
        if (recording) R.string.btn_record_stop else R.string.btn_record_start,
        if (recording) R.drawable.ic_stop else R.drawable.ic_record, TestTags.BTN_RECORD, actions.record,
    ),
)

private fun keyColors(key: Key, full: Boolean): Pair<Color, Color> =
    when (key.icon) {
        R.drawable.ic_tracking -> if (key.checked == true) {
            TrackingActive to Primary
        } else {
            TrackingInactive to TrackingMuted
        }
        R.drawable.ic_photo -> Accent to PhotoInk
        R.drawable.ic_record -> RecordButton to Color.White
        R.drawable.ic_stop -> RecDark to RecText
        else -> (if (full) OverlayButton else Surface) to TextPrimary
    }

@Composable
private fun ControlKey(key: Key, enabled: Boolean, compact: Boolean, full: Boolean, modifier: Modifier = Modifier) {
    val shape = RoundedCornerShape(if (compact) 12.dp else 16.dp)
    val (background, foreground) = keyColors(key, full)
    val border = when (key.checked) {
        true -> Modifier.border(1.5.dp, Primary, shape)
        false -> Modifier.border(1.dp, TrackingBorder, shape)
        null -> if (background == Surface) Modifier.border(1.dp, Divider, shape) else Modifier
    }
    val role = if (key.checked == null) Role.Button else Role.Switch
    val frame = modifier.height(if (compact || full) 68.dp else 92.dp).clip(shape).background(background)
        .then(border).testTag(key.tag)
        .semantics { key.checked?.let { toggleableState = ToggleableState(it) } }
        .clickable(enabled = enabled, role = role, onClick = key.click)
    val content: @Composable () -> Unit = {
        Icon(painterResource(key.icon), null, tint = if (foreground == TextPrimary) Primary else foreground)
        Text(
            stringResource(key.label), color = foreground,
            fontSize = if (full) 13.sp else if (compact) 14.sp else 16.sp,
            fontWeight = FontWeight.SemiBold,
        )
    }
    Box(frame, contentAlignment = Alignment.Center) {
        if (compact) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                content()
            }
        } else {
            val space = Arrangement.spacedBy(if (full) 4.dp else 9.dp, Alignment.CenterVertically)
            Column(verticalArrangement = space, horizontalAlignment = Alignment.CenterHorizontally) { content() }
        }
    }
}
