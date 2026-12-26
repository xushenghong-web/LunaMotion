// Kotlin guideline compliant (android-kotlin-standard)
@file:Suppress("MagicNumber")
@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package com.xsh.lunamotion.feature.album

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.xsh.lunamotion.R
import com.xsh.lunamotion.core.media.AlbumDevice
import com.xsh.lunamotion.core.media.Movie
import com.xsh.lunamotion.core.media.Shot
import com.xsh.lunamotion.core.media.mediaTime
import com.xsh.lunamotion.core.ui.TestTags
import com.xsh.lunamotion.core.ui.theme.Primary
import com.xsh.lunamotion.core.ui.theme.TextPrimary
import com.xsh.lunamotion.core.ui.theme.TextSecondary
import kotlinx.coroutines.delay

@Composable
internal fun BoxScope.VideoViewer(
    link: AlbumDevice,
    file: Shot,
    actions: AlbumActions,
    clean: Boolean,
    suspendPlayback: Boolean,
) {
    key(file.path, link) {
        var busy by remember { mutableStateOf(true) }
        val movie by produceState<Movie?>(null) {
            value = actions.movie(link, file)
            busy = false
        }
        val source = movie
        when {
            source != null -> Playback(source, clean, suspendPlayback)
            busy -> CircularProgressIndicator(color = Primary)
            else -> Text(stringResource(R.string.album_media_error), color = TextSecondary)
        }
    }
}

@Composable
private fun BoxScope.Playback(movie: Movie, clean: Boolean, suspendPlayback: Boolean) {
    val context = LocalContext.current
    val player = remember { ExoPlayer.Builder(context).build() }
    var failed by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    DisposableEffect(player) {
        var attempt = 0
        fun prepare() {
            val source = movie.source(context, attempt++)
            if (source == null) {
                failed = true
            } else {
                player.setMediaSource(source)
                player.prepare()
            }
        }
        val listener = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) = prepare()
            override fun onPlaybackStateChanged(playbackState: Int) {
                loading = playbackState == Player.STATE_BUFFERING
            }
        }
        player.addListener(listener)
        prepare()
        onDispose {
            player.removeListener(listener)
            player.release()
        }
    }
    LaunchedEffect(suspendPlayback) { if (suspendPlayback) player.pause() }
    if (failed) {
        Text(stringResource(R.string.album_media_error), color = TextSecondary)
    } else {
        AndroidView(
            factory = { PlayerView(it).also { view -> view.useController = false; view.player = player } },
            modifier = Modifier.fillMaxSize(),
        )
        if (loading) CircularProgressIndicator(color = Primary)
        if (!clean) Transport(player, Modifier.align(Alignment.BottomCenter).zIndex(1f))
    }
}

@Composable
private fun Transport(player: ExoPlayer, modifier: Modifier = Modifier) {
    var playing by remember { mutableStateOf(false) }
    var duration by remember { mutableLongStateOf(0L) }
    var fraction by remember { mutableFloatStateOf(0f) }
    var seeking by remember { mutableStateOf(false) }
    LaunchedEffect(player) {
        while (true) {
            playing = player.playWhenReady && player.playbackState != Player.STATE_ENDED
            duration = player.duration.coerceAtLeast(0L)
            if (!seeking && duration > 0L) fraction = player.currentPosition.toFloat() / duration
            delay(150)
        }
    }
    Row(
        modifier.fillMaxWidth().background(Color.Black.copy(0.65f)).padding(end = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        MediaIcon(
            if (playing) R.drawable.ic_media_pause else R.drawable.ic_media_play,
            if (playing) R.string.album_pause else R.string.album_play, TestTags.PLAY_PAUSE,
            {
                if (player.playbackState == Player.STATE_ENDED) player.seekTo(0L)
                if (playing) player.pause() else player.play()
            },
        )
        Text(mediaTime((duration * fraction).toLong() / 1000), color = TextPrimary, fontSize = 12.sp)
        SeekSlider(
            fraction = fraction,
            enabled = duration > 0L,
            onValueChange = { seeking = true; fraction = it },
            onValueChangeFinished = {
                player.seekTo((duration * fraction).toLong())
                seeking = false
            },
            modifier = Modifier.weight(1f).testTag(TestTags.VIDEO_SEEK),
        )
        Text(mediaTime(duration / 1000), color = TextPrimary, fontSize = 12.sp)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SeekSlider(
    fraction: Float,
    enabled: Boolean,
    onValueChange: (Float) -> Unit,
    onValueChangeFinished: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sliderColors = SliderDefaults.colors(
        thumbColor = Primary,
        activeTrackColor = Primary,
        inactiveTrackColor = Color.White.copy(alpha = 0.30f),
        disabledThumbColor = Primary.copy(alpha = 0.38f),
        disabledActiveTrackColor = Primary.copy(alpha = 0.38f),
        disabledInactiveTrackColor = Color.White.copy(alpha = 0.16f),
    )
    Slider(
        value = fraction,
        modifier = modifier,
        onValueChange = onValueChange,
        enabled = enabled,
        onValueChangeFinished = onValueChangeFinished,
        colors = sliderColors,
        thumb = {
            val tint = if (enabled) Primary else Primary.copy(alpha = 0.38f)
            Box(Modifier.size(16.dp).shadow(2.dp, CircleShape).background(tint, CircleShape))
        },
        track = { sliderState ->
            SliderDefaults.Track(
                sliderState = sliderState,
                modifier = Modifier.height(4.dp),
                enabled = enabled,
                colors = sliderColors,
                drawStopIndicator = null,
                thumbTrackGapSize = 0.dp,
            )
        },
    )
}
