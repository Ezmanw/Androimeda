package dev.androimeda.engine

/** What the host can do. Everything here is read from the running kernel. */
data class SystemStatus(
    val root: Boolean,
    val manager: String?,
    val binderfs: Boolean,
    val kernel: String?,
    val selinux: String?,
    val missingTools: List<String>,
    val error: String?,
) {
    val ready get() = root && binderfs && missingTools.isEmpty()

    companion object {
        suspend fun probe(shell: RootShell): SystemStatus {
            val r = shell.run("check")
            val root = r["uid"] == "0"
            return SystemStatus(
                root = root,
                manager = r["manager"],
                binderfs = r["binderfs"] == "1",
                kernel = r["kernel"],
                selinux = r["selinux"],
                missingTools = r.values["missing"].orEmpty(),
                error = if (root) null else (r.error ?: "Root access was denied"),
            )
        }
    }
}
