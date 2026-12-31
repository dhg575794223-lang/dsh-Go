package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File

/**
 * App-side client for the detached, root-based engine started by [RootEngineScript].
 *
 * The engine is not a child of the app: it is a `su`-launched, `setsid`+`unshare -m` uid-0
 * process reparented to init. This client only:
 *  - [probe]s a previously started engine (pid alive + port listening + token reachable),
 *  - [spawnArgv] builds the `su -c` command that starts a new one,
 *  - [stopArgv] builds the `su -c` command that stops a known pid.
 *
 * Re-attach after the app is swiped and reopened is the point: [probe] finds the same engine
 * still serving on the same port, so nothing cold-boots and in-flight tasks keep running.
 */
class RootEngineDaemon(
    private val state: RootEngineScript.StateFiles,
    private val probeFn: (port: Int) -> Boolean,
    private val readToken: () -> String? = { null },
) {
    /** What a live engine exposes so the app can attach without restarting it. */
    data class Attached(val pid: Int, val port: Int, val token: String?)

    private fun readInt(file: File): Int? = try {
        if (file.isFile) file.readText().trim().toIntOrNull() else null
    } catch (_: Exception) {
        null
    }

    /**
     * The currently running root engine, or null. Starts nothing.
     *
     * Liveness is decided by the loopback port, not `/proc/<pid>`: only our engine listens on
     * this private 127.0.0.1 port, and many Android ROMs mount /proc with `hidepid`, which
     * hides other-uid (here uid 0) process directories from the app. The recorded pid is
     * returned for logging/kill but is not required to be visible.
     */
    fun probe(): Attached? {
        val port = readInt(state.port) ?: return null
        if (!probeFn(port)) return null
        val pid = readInt(state.pid) ?: -1
        return Attached(pid, port, readToken())
    }

    /** The `["su","-c",script]` argv handed to `RootProcess.startSu`. */
    fun spawnArgv(launch: RootEngineScript.Launch, port: Int): List<String> =
        listOf("su", "-c", RootEngineScript.commandFor(launch, port, state))

    /** The `["su","-c",kill ...]` argv to stop a known pid. */
    fun stopArgv(pid: Int): List<String> =
        listOf("su", "-c", RootEngineScript.stopCommand(pid))

    /** Clears pid/port so a stopped or crashed engine is never mistaken for a live one. */
    fun clearState() {
        runCatching { state.pid.delete() }
        runCatching { state.port.delete() }
    }
}
