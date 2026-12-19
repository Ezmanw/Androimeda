package dev.androimeda.engine

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/**
 * Pulls an arm64 Android system image (an OCI image from Docker Hub) and unpacks
 * it into a root filesystem with the root runtime. Layers are cached and verified.
 */
class ImagePuller(private val cacheDir: File, private val shell: RootShell) {

    data class Pulled(val rootfs: String, val init: List<String>)

    private val json = Json { ignoreUnknownKeys = true }
    private val registry = "https://registry-1.docker.io"

    suspend fun pull(repo: String, tag: String, onProgress: (Float, String) -> Unit): Pulled = withContext(Dispatchers.IO) {
        onProgress(0f, "Contacting registry")
        val token = json.parseToJsonElement(
            get("https://auth.docker.io/token?service=registry.docker.io&scope=repository:$repo:pull")
        ).jsonObject["token"]!!.jsonPrimitive.content

        val accept = listOf(
            "application/vnd.oci.image.index.v1+json",
            "application/vnd.docker.distribution.manifest.list.v2+json",
            "application/vnd.oci.image.manifest.v1+json",
            "application/vnd.docker.distribution.manifest.v2+json",
        ).joinToString()
        var manifest = json.parseToJsonElement(get("$registry/v2/$repo/manifests/$tag", token, accept)).jsonObject
        manifest["manifests"]?.let { list ->
            val arm = list.jsonArray.map { it.jsonObject }.firstOrNull {
                val p = it["platform"]?.jsonObject
                p?.get("architecture")?.jsonPrimitive?.content == "arm64" && p["os"]?.jsonPrimitive?.content == "linux"
            } ?: error("$repo:$tag has no arm64 build")
            val digest = arm["digest"]!!.jsonPrimitive.content
            manifest = json.parseToJsonElement(get("$registry/v2/$repo/manifests/$digest", token, accept)).jsonObject
        }

        val configDigest = manifest["config"]!!.jsonObject["digest"]!!.jsonPrimitive.content
        val config = json.parseToJsonElement(get("$registry/v2/$repo/blobs/$configDigest", token)).jsonObject
        val init = entrypoint(config)

        val layers = manifest["layers"]!!.jsonArray.map { it.jsonObject }
        val total = layers.sumOf { it["size"]?.jsonPrimitive?.longOrNull ?: 0L }.coerceAtLeast(1)
        var done = 0L
        val blobDir = File(cacheDir, "layers").apply { mkdirs() }
        val files = layers.mapIndexed { i, layer ->
            val digest = layer["digest"]!!.jsonPrimitive.content
            val size = layer["size"]?.jsonPrimitive?.longOrNull ?: 0L
            val file = File(blobDir, digest.substringAfter(':'))
            if (!file.exists() || file.length() != size) {
                download("$registry/v2/$repo/blobs/$digest", token, file, digest) { n ->
                    onProgress(0.85f * (done + n) / total, "Downloading layer ${i + 1} of ${layers.size}")
                }
            }
            done += size
            file
        }

        val rootfs = "/data/adb/androimeda/images/${repo.replace('/', '_')}_$tag/rootfs"
        files.forEachIndexed { i, f ->
            coroutineContext.ensureActive()
            onProgress(0.85f + 0.15f * i / files.size, "Unpacking layer ${i + 1} of ${files.size}")
            val r = shell.run("extract", f.absolutePath, rootfs)
            if (!r.ok) error(r.error ?: "Unpacking failed")
        }
        files.forEach { it.delete() }
        onProgress(1f, "Ready")
        Pulled(rootfs, init)
    }

    private fun entrypoint(config: JsonObject): List<String> {
        val c = config["config"]?.jsonObject
        fun list(key: String) = runCatching { c?.get(key)?.jsonArray?.map { it.jsonPrimitive.content } }.getOrNull().orEmpty()
        return (list("Entrypoint") + list("Cmd")).ifEmpty { listOf("/init", "androidboot.hardware=redroid") }
    }

    private fun open(url: String, token: String?, accept: String?): HttpURLConnection {
        var target = url
        repeat(5) {
            val c = URL(target).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15_000
            c.readTimeout = 60_000
            // Only the registry gets the token, never the CDN it redirects to.
            if (token != null && target.startsWith(registry)) c.setRequestProperty("Authorization", "Bearer $token")
            if (accept != null) c.setRequestProperty("Accept", accept)
            when (c.responseCode) {
                in 300..399 -> { target = c.getHeaderField("Location"); c.disconnect() }
                in 200..299 -> return c
                else -> error("HTTP ${c.responseCode} from ${URL(target).host}")
            }
        }
        error("Too many redirects")
    }

    private fun get(url: String, token: String? = null, accept: String? = null) =
        open(url, token, accept).run { inputStream.bufferedReader().use { it.readText() } }

    private suspend fun download(url: String, token: String, dest: File, digest: String, progress: (Long) -> Unit) {
        val tmp = File(dest.path + ".part")
        val sha = MessageDigest.getInstance("SHA-256")
        val c = open(url, token, null)
        c.inputStream.use { input ->
            tmp.outputStream().use { out ->
                val buf = ByteArray(256 * 1024)
                var n = 0L
                var last = 0L
                while (true) {
                    coroutineContext.ensureActive()
                    val r = input.read(buf)
                    if (r < 0) break
                    out.write(buf, 0, r); sha.update(buf, 0, r); n += r
                    if (n - last > 1 shl 20) { progress(n); last = n }
                }
            }
        }
        val hex = sha.digest().joinToString("") { "%02x".format(it) }
        if ("sha256:$hex" != digest) { tmp.delete(); error("Layer checksum mismatch") }
        tmp.setReadable(true, false)
        tmp.renameTo(dest)
    }
}
