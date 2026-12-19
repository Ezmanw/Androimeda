package dev.androimeda.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** Thin wrapper around `su` that runs the bundled runtime script. */
class RootShell(private val context: Context) {

    data class Result(val code: Int, val values: Map<String, List<String>>, val raw: String) {
        val ok get() = code == 0 && "error" !in values
        operator fun get(key: String): String? = values[key]?.firstOrNull()
        val error: String? get() = this["error"] ?: if (code != 0) raw.lines().lastOrNull { it.isNotBlank() } else null
    }

    private val script: File by lazy {
        File(context.codeCacheDir, "androimeda.sh").also { f ->
            context.assets.open("androimeda.sh").use { input -> f.outputStream().use { input.copyTo(it) } }
            f.setReadable(true, false)
        }
    }

    suspend fun run(vararg args: String): Result = withContext(Dispatchers.IO) {
        val cmd = buildString {
            append("sh ").append(quote(script.absolutePath))
            args.forEach { append(' ').append(quote(it)) }
        }
        try {
            val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            val code = p.waitFor()
            val values = out.lineSequence()
                .mapNotNull { line -> line.indexOf('=').takeIf { it > 0 }?.let { line.substring(0, it) to line.substring(it + 1) } }
                .groupBy({ it.first }, { it.second })
            Result(code, values, out)
        } catch (e: Exception) {
            Result(-1, mapOf("error" to listOf("No root access: ${e.message}")), "")
        }
    }

    companion object {
        fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"
    }
}
