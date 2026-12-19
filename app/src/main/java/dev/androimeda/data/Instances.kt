package dev.androimeda.data

import android.content.Context
import dev.androimeda.engine.ImagePuller
import dev.androimeda.engine.RootShell
import dev.androimeda.engine.SystemStatus
import dev.androimeda.engine.scrcpy.ScrcpyServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

@Serializable
data class Instance(
    val id: String,
    val name: String,
    val version: AndroidVersion,
    val netIndex: Int,
    val rootfs: String? = null,
    val init: List<String> = emptyList(),
)

@Serializable
enum class AndroidVersion(val label: String, val tag: String, val codename: String) {
    A16("16", "16.0.0_64only-latest", "Baklava"),
    A15("15", "15.0.0_64only-latest", "Vanilla Ice Cream"),
    A14("14", "14.0.0_64only-latest", "Upside Down Cake"),
    A13("13", "13.0.0_64only-latest", "Tiramisu"),
}

/** Screen the guest is booted for: the host window's safe area, so nothing lands under the camera. */
data class GuestDisplay(val width: Int, val height: Int, val dpi: Int, val fps: Int)

sealed interface InstanceState {
    data class Preparing(val progress: Float, val label: String) : InstanceState
    data object Stopped : InstanceState
    data object Starting : InstanceState
    data class Running(val ip: String) : InstanceState
    data class Failed(val message: String) : InstanceState
}

class InstanceRepository(context: Context) {
    private val app = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val store = File(app.filesDir, "instances.json")
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    val shell = RootShell(app)
    private val puller = ImagePuller(app.cacheDir, shell)
    val scrcpy = ScrcpyServer(app)

    private val _instances = MutableStateFlow(load())
    val instances: StateFlow<List<Instance>> = _instances.asStateFlow()

    private val _states = MutableStateFlow<Map<String, InstanceState>>(emptyMap())
    val states: StateFlow<Map<String, InstanceState>> = _states.asStateFlow()

    private val _system = MutableStateFlow<SystemStatus?>(null)
    val system: StateFlow<SystemStatus?> = _system.asStateFlow()

    private val jobs = mutableMapOf<String, Job>()

    init {
        refreshSystem()
        scope.launch { _instances.value.forEach { refreshState(it) } }
    }

    fun refreshSystem() = scope.launch { _system.value = SystemStatus.probe(shell) }

    private fun setState(id: String, s: InstanceState) = _states.update { it + (id to s) }

    private suspend fun refreshState(i: Instance) {
        if (i.rootfs == null) { setState(i.id, InstanceState.Failed("Image not downloaded")); return }
        val r = shell.run("status", i.id)
        setState(i.id, if (r["running"] == "1") InstanceState.Running(r["ip"]!!) else InstanceState.Stopped)
    }

    fun create(name: String, version: AndroidVersion) {
        val used = _instances.value.map { it.netIndex }.toSet()
        val inst = Instance(
            id = UUID.randomUUID().toString().take(8),
            name = name.ifBlank { "Android ${version.label}" },
            version = version,
            netIndex = (1..250).first { it !in used },
        )
        save(_instances.value + inst)
        prepare(inst)
    }

    fun prepare(inst: Instance) {
        jobs[inst.id]?.cancel()
        jobs[inst.id] = scope.launch {
            try {
                setState(inst.id, InstanceState.Preparing(0f, "Starting"))
                // Instances of the same version share one read-only system image.
                val shared = _instances.value.firstOrNull { it.version == inst.version && it.rootfs != null }
                val pulled = shared?.let { ImagePuller.Pulled(it.rootfs!!, it.init) }
                    ?: puller.pull("redroid/redroid", inst.version.tag) { p, label ->
                        setState(inst.id, InstanceState.Preparing(p, label))
                    }
                scrcpy.ensureDownloaded()
                update(inst.id) { it.copy(rootfs = pulled.rootfs, init = pulled.init) }
                setState(inst.id, InstanceState.Stopped)
            } catch (e: Exception) {
                setState(inst.id, InstanceState.Failed(e.message ?: e.javaClass.simpleName))
            }
        }
    }

    fun start(id: String, display: GuestDisplay) {
        val inst = _instances.value.firstOrNull { it.id == id } ?: return
        val rootfs = inst.rootfs ?: return prepare(inst)
        if (_states.value[id] is InstanceState.Running) return
        jobs[id] = scope.launch {
            setState(id, InstanceState.Starting)
            val boot = inst.init + listOf(
                "androidboot.redroid_width=${display.width}",
                "androidboot.redroid_height=${display.height}",
                "androidboot.redroid_dpi=${display.dpi}",
                "androidboot.redroid_fps=${display.fps}",
                "androidboot.redroid_gpu_mode=auto",
                "androidboot.use_memfd=1",
            )
            val r = shell.run(
                "start", id, rootfs, "/data/adb/androimeda/instances/$id/data", inst.netIndex.toString(), *boot.toTypedArray()
            )
            setState(id, if (r.ok) InstanceState.Running(r["ip"]!!) else InstanceState.Failed(r.error ?: "Failed to start"))
        }
    }

    fun stop(id: String) {
        val inst = _instances.value.firstOrNull { it.id == id } ?: return
        scope.launch {
            shell.run("stop", id, inst.netIndex.toString())
            refreshState(inst)
        }
    }

    fun delete(id: String) {
        val inst = _instances.value.firstOrNull { it.id == id } ?: return
        jobs.remove(id)?.cancel()
        save(_instances.value - inst)
        _states.update { it - id }
        scope.launch {
            shell.run("stop", id, inst.netIndex.toString())
            ProcessBuilder("su", "-c", "rm -rf /data/adb/androimeda/instances/$id /data/adb/androimeda/run/$id").start().waitFor()
        }
    }

    private fun update(id: String, f: (Instance) -> Instance) = save(_instances.value.map { if (it.id == id) f(it) else it })

    @Synchronized
    private fun save(list: List<Instance>) {
        _instances.value = list
        store.writeText(json.encodeToString(list))
    }

    private fun load(): List<Instance> =
        runCatching { json.decodeFromString<List<Instance>>(store.readText()) }.getOrDefault(emptyList())
}
