package dev.androimeda

import android.content.pm.ActivityInfo
import android.os.Bundle
import android.view.WindowInsets
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionLayout
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.androimeda.data.GuestDisplay
import dev.androimeda.ui.DisplayScreen
import dev.androimeda.ui.HomeScreen
import dev.androimeda.ui.theme.AndroimedaTheme
import kotlin.math.roundToInt

class MainActivity : ComponentActivity() {

    @OptIn(ExperimentalSharedTransitionApi::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val repo = (application as App).repo

        setContent {
            AndroimedaTheme {
                val instances by repo.instances.collectAsStateWithLifecycle()
                val states by repo.states.collectAsStateWithLifecycle()
                val system by repo.system.collectAsStateWithLifecycle()
                var open by rememberSaveable { mutableStateOf<String?>(null) }

                SharedTransitionLayout {
                    AnimatedContent(
                        targetState = open,
                        transitionSpec = { fadeIn() togetherWith fadeOut() },
                        label = "screen",
                    ) { target ->
                        val inst = instances.firstOrNull { it.id == target }
                        if (inst == null) {
                            lockOrientation(false)
                            HomeScreen(
                                instances = instances,
                                states = states,
                                system = system,
                                onCreate = repo::create,
                                onStart = { id -> repo.start(id, guestDisplay()); open = id },
                                onOpen = { open = it },
                                onStop = repo::stop,
                                onRetry = { repo.prepare(it) },
                                onDelete = repo::delete,
                                onRecheck = { repo.refreshSystem() },
                                sharedScope = this@SharedTransitionLayout,
                                animatedScope = this,
                            )
                        } else {
                            lockOrientation(true)
                            DisplayScreen(
                                instance = inst,
                                state = states[inst.id],
                                repo = repo,
                                fps = guestDisplay().fps,
                                onLeave = { open = null },
                                onPowerOff = { repo.stop(inst.id); open = null },
                                sharedScope = this@SharedTransitionLayout,
                                animatedScope = this,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun lockOrientation(lock: Boolean) {
        requestedOrientation = if (lock) ActivityInfo.SCREEN_ORIENTATION_LOCKED else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    }

    /**
     * The guest gets exactly the host's safe area: status bar, navigation bar and
     * camera cutout are all excluded, so guest apps are never cropped and never
     * slide under the camera. Refresh rate and density follow the host panel.
     */
    fun guestDisplay(): GuestDisplay {
        val m = windowManager.currentWindowMetrics
        val i = m.windowInsets.getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        val w = (m.bounds.width() - i.left - i.right) / 8 * 8
        val h = (m.bounds.height() - i.top - i.bottom) / 8 * 8
        val fps = display.supportedModes.maxOf { it.refreshRate }.roundToInt()
        return GuestDisplay(w, h, resources.configuration.densityDpi, fps)
    }
}
