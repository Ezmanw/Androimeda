package dev.androimeda.engine.scrcpy

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * The guest-side half of the display pipe: scrcpy's server (Apache-2.0), which
 * runs inside the guest, captures its screen with the hardware encoder and
 * injects input. Downloaded on first use; the version must match the protocol
 * this client speaks.
 */
class ScrcpyServer(context: Context) {
    val jar = File(context.filesDir, "scrcpy-server-$VERSION.jar")

    suspend fun ensureDownloaded() = withContext(Dispatchers.IO) {
        if (jar.exists() && jar.length() > 0) return@withContext
        var url = "https://github.com/Genymobile/scrcpy/releases/download/v$VERSION/scrcpy-server-v$VERSION"
        repeat(5) {
            val c = URL(url).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            when (c.responseCode) {
                in 300..399 -> url = c.getHeaderField("Location")
                200 -> {
                    val tmp = File(jar.path + ".part")
                    c.inputStream.use { i -> tmp.outputStream().use { i.copyTo(it) } }
                    tmp.renameTo(jar)
                    return@withContext
                }
                else -> error("Could not download the display server (HTTP ${c.responseCode})")
            }
        }
    }

    companion object { const val VERSION = "3.3.1" }
}
