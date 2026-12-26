// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")

package com.xsh.lunamotion.feature.control

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.xsh.lunamotion.R
import com.xsh.lunamotion.core.log.L
import com.xsh.lunamotion.core.ui.TestTags
import com.xsh.lunamotion.core.ui.theme.Primary
import kotlin.math.abs

private val Side = 24.dp
private val RailHeight = 8.dp
private val ThumbRadius = 15.dp

/** Custom scale: standard linear sliders cannot place the six presets logarithmically. */
@Composable
internal fun ZoomOverlay(value: Double?, full: Boolean, onZoom: (Double) -> Unit, modifier: Modifier = Modifier) {
    val readout = value?.let { stringResource(R.string.zoom_value, it) } ?: stringResource(R.string.zoom_unknown)
    val shade = Brush.verticalGradient(
        listOf(Color.Transparent, Color(0x99060E18), Color(0xC4050C15)),
    )
    Column(
        modifier.fillMaxWidth().background(shade).padding(top = 7.dp, bottom = if (full) 101.dp else 5.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.height(25.dp).widthIn(min = 60.dp).background(Color(0xE607121D), CircleShape)
                .border(1.dp, Color(0x32FFFFFF), CircleShape).padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                readout, Modifier.testTag(TestTags.ZOOM_VALUE), color = Primary,
                fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold,
            )
        }
        ZoomRuler(value, readout, onZoom)
    }
}

@Composable
private fun ZoomRuler(value: Double?, readout: String, onZoom: (Double) -> Unit) {
    val label = stringResource(R.string.zoom)
    val text = rememberTextMeasurer()
    val send by rememberUpdatedState(onZoom)
    Canvas(
        Modifier.widthIn(max = 540.dp).fillMaxWidth().height(71.dp).testTag(TestTags.ZOOM_SLIDER)
            .semantics {
                contentDescription = label
                stateDescription = readout
                progressBarRangeInfo = value?.let { ProgressBarRangeInfo(it.toFloat(), 1f..15f) }
                    ?: ProgressBarRangeInfo.Indeterminate
                setProgress {
                    send(ZoomScale.drag(ZoomScale.fraction(it.toDouble())))
                    true
                }
            }.zoomInput { send(it) },
    ) {
        val left = Side.toPx()
        val span = size.width - 2 * left
        val center = 20.dp.toPx()
        val start = Offset(left, center)
        drawLine(Color(0x63FFFFFF), start, Offset(left + span, center), RailHeight.toPx(), StrokeCap.Round)
        if (value != null) drawThumb(start, span, value)
        for (tick in ZoomScale.ticks) {
            val x = left + span * ZoomScale.fraction(tick).toFloat()
            val major = tick in ZoomScale.major
            val color = if (tick == value && major) Primary else Color.White
            val height = if (major) 10.dp else 5.dp
            val width = if (major) 2.dp else 1.dp
            val y = 38.dp.toPx()
            drawLine(
                if (major) color else Color(0x98FFFFFF),
                Offset(x, y), Offset(x, y + height.toPx()), width.toPx(),
            )
            if (major) {
                val result = text.measure(
                    tick.toInt().toString(),
                    androidx.compose.ui.text.TextStyle(fontSize = 13.sp, fontWeight = FontWeight.SemiBold),
                )
                drawText(result, color, topLeft = Offset(x - result.size.width / 2f, 49.dp.toPx()))
            }
        }
    }
}

private fun DrawScope.drawThumb(start: Offset, span: Float, value: Double) {
    val center = Offset(start.x + span * ZoomScale.fraction(value).toFloat(), start.y)
    drawLine(Primary, start, center, RailHeight.toPx(), StrokeCap.Round)
    drawCircle(Color.White, ThumbRadius.toPx(), center)
    drawCircle(Primary, (ThumbRadius - 2.dp).toPx(), center)
}

private fun Modifier.zoomInput(send: (Double) -> Unit) = pointerInput(Unit) {
    val left = Side.toPx()
    val threshold = 2.dp.toPx()
    awaitEachGesture {
        val down = awaitFirstDown()
        down.consume()
        var dragging = false
        var last: Double? = null
        val span = (size.width - 2 * left).coerceAtLeast(1f)
        while (true) {
            val event = awaitPointerEvent()
            val pointer = event.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
            if (pointer.isConsumed) return@awaitEachGesture
            val x = pointer.position.x
            dragging = dragging || abs(x - down.position.x) >= threshold
            val fraction = ((x - left) / span).toDouble()
            val next = when {
                dragging -> ZoomScale.drag(fraction)
                !pointer.pressed -> ZoomScale.tap(fraction)
                else -> null
            }
            if (next != null && next != last) {
                send(next)
                last = next
            }
            pointer.consume()
            if (!pointer.pressed) {
                if (last != null) L.breadcrumb("zoom_slider change $last")
                break
            }
        }
    }
}
