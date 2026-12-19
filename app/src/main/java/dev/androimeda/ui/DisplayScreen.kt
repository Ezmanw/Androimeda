package dev.androimeda.ui

import android.content.ClipboardManager
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.windowInsetsTopHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.HorizontalFloatingToolbar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.androimeda.data.Instance
import dev.androimeda.data.InstanceRepository
import dev.androimeda.data.InstanceState
import dev.androimeda.engine.scrcpy.ScrcpySession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@OptIn(ExperimentalSharedTransitionApi::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun DisplayScreen(
    instance: Instance,
    state: InstanceState?,
    repo: InstanceRepository,
    fps: Int,
    onLeave: () -> Unit,
    onPowerOff: () -> Unit,
    sharedScope: SharedTransitionScope,
    animatedScope: AnimatedVisibilityScope,
) {
    val context = LocalContext.current
    var surface by remember { mutableStateOf<Surface?>(null) }
    var session by remember { mutableStateOf<ScrcpySession?>(null) }
    var toolbar by remember { mutableStateOf(false) }
    val ip = (state as? InstanceState.Running)?.ip

    // One display session per (guest, surface). Torn down when either goes away.
    DisposableEffect(ip, surface) {
        val s = surface
        val created = if (ip != null && s != null) {
            ScrcpySession(ip, repo.scrcpy, context.filesDir, fps, context.getSystemService(ClipboardManager::class.java))
        } else null
        session = created
        onDispose { created?.close(); session = null }
    }
    LaunchedEffect(session) {
        val s = session ?: return@LaunchedEffect
        withContext(Dispatchers.IO) { s.connect(surface!!) }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { session?.pushHostClipboard() }

    // The host's back gesture belongs to the guest, like it would on a real phone.
    BackHandler { session?.back() }

    val phase by (session?.phase ?: remember { kotlinx.coroutines.flow.MutableStateFlow(ScrcpySession.Phase.Connecting) })
        .collectAsStateWithLifecycle()
    val firstFrame by (session?.firstFrame ?: remember { kotlinx.coroutines.flow.MutableStateFlow(false) })
        .collectAsStateWithLifecycle()
    val streaming = phase as? ScrcpySession.Phase.Streaming

    with(sharedScope) {
        Box(
            Modifier
                .sharedBounds(
                    rememberSharedContentState("instance-${instance.id}"),
                    animatedVisibilityScope = animatedScope,
                    resizeMode = SharedTransitionScope.ResizeMode.RemeasureToBounds,
                )
                .fillMaxSize()
                .background(Color.Black),
        ) {
            Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
                val ratio = streaming?.let { it.width.toFloat() / it.height } ?: 9f / 19.5f
                AndroidView(
                    factory = { ctx ->
                        SurfaceView(ctx).apply {
                            isFocusable = true
                            isFocusableInTouchMode = true
                            holder.addCallback(object : SurfaceHolder.Callback {
                                override fun surfaceCreated(h: SurfaceHolder) { surface = h.surface; requestFocus() }
                                override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {}
                                override fun surfaceDestroyed(h: SurfaceHolder) { surface = null }
                            })
                        }
                    },
                    update = { view ->
                        val s = session
                        view.setOnTouchListener { v, e -> s?.touch(e, v.width, v.height); true }
                        view.setOnGenericMotionListener { v, e ->
                            if (e.actionMasked == MotionEvent.ACTION_SCROLL) { s?.scroll(e, v.width, v.height); true } else false
                        }
                        view.setOnKeyListener { _, _, e ->
                            when (e.keyCode) {
                                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_VOLUME_MUTE -> false
                                else -> s?.key(e) ?: false
                            }
                        }
                    },
                    modifier = Modifier.aspectRatio(ratio),
                )

                AnimatedVisibility(!firstFrame, enter = fadeIn(), exit = fadeOut(MaterialTheme.motionScheme.slowEffectsSpec())) {
                    BootOverlay(instance, state, phase)
                }
            }

            // A small handle in the status bar strip, which the guest never uses.
            Box(
                Modifier.fillMaxWidth().windowInsetsTopHeight(WindowInsets.statusBars),
                contentAlignment = Alignment.BottomCenter,
            ) {
                Box(
                    Modifier
                        .padding(bottom = 2.dp)
                        .size(width = 48.dp, height = 6.dp)
                        .background(Color.White.copy(alpha = 0.35f), CircleShape)
                        .clickable { toolbar = !toolbar },
                )
            }
            AnimatedVisibility(
                toolbar,
                enter = slideInVertically { -it } + fadeIn() + scaleIn(initialScale = 0.9f),
                exit = slideOutVertically { -it } + fadeOut() + scaleOut(targetScale = 0.9f),
                modifier = Modifier.align(Alignment.TopCenter).windowInsetsPadding(WindowInsets.safeDrawing).padding(top = 8.dp),
            ) {
                HorizontalFloatingToolbar(expanded = true) {
                    IconButton(onClick = { toolbar = false; onLeave() }) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Back to Androimeda") }
                    Spacer(Modifier.width(4.dp))
                    FilledTonalIconButton(onClick = { toolbar = false; onPowerOff() }) { Icon(Icons.Rounded.PowerSettingsNew, "Power off") }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun BootOverlay(instance: Instance, state: InstanceState?, phase: ScrcpySession.Phase) {
    Column(
        Modifier.fillMaxSize().background(Color.Black),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        val failed = (state as? InstanceState.Failed)?.message ?: (phase as? ScrcpySession.Phase.Lost)?.reason
        if (failed == null) LoadingIndicator(Modifier.size(72.dp), color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(24.dp))
        Text(
            failed ?: when (phase) {
                ScrcpySession.Phase.Connecting -> "Starting Android ${instance.version.label}"
                ScrcpySession.Phase.Booting -> "Booting ${instance.version.codename}"
                else -> "Almost there"
            },
            style = MaterialTheme.typography.titleMedium,
            color = if (failed != null) MaterialTheme.colorScheme.error else Color.White,
            modifier = Modifier.padding(horizontal = 32.dp),
        )
    }
}
