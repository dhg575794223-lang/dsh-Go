package io.github.ccch1mneyyy.dsh_app.runtime

import android.content.Context
import android.os.Process as AndroidProcess
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import io.github.ccch1mneyyy.dsh_app.phone.PhoneGuest
import io.github.ccch1mneyyy.dsh_app.phone.background.RootProcess
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Runs `dsh web` **as a detached uid-0 process** — the root-based runtime of DSH Go.
 *
 * On a rooted device there is no PRoot and no middle layer. The engine is launched through
 * `su -c` as a real root process that `setsid`-detaches into its own session and a private
 * mount namespace (`unshare -m`), `chroot`s into the bundled Ubuntu rootfs and runs natively.
 * See [RootEngineScript] for the launch, [RootEngineDaemon] for the probe/spawn/stop client.
 *
 * Because the engine is reparented to init and is not a child of the app, it survives the app
 * being swiped from recents: in-flight tasks keep running. Reopening the app [probe]s the
 * engine and re-attaches to the same pid/port/token instead of cold-booting. When the last
 * task finishes the controller stops it (see RuntimeController idle-stop). The consequence for
 * this class: it never owns a `Process`; it tails the engine's log file for the token and
 * watches the pid for liveness.
 *
 * The [Listener] and the externally-referenced members ([killStrays], [reapStrays],
 * [launchDiagnostics], [direct], [tawc], [awaitExit]) are kept so RuntimeController and the
 * upgrade path compile unchanged; the proot/tawc/direct branches are gone.
 */
class DshProcess(
    private val context: Context,
    private val manifest: RuntimeManifest,
    private val rootfs: File,
    private val listener: Listener,
) {
    interface Listener {
        /** Raw display line and a separate copy with streamed private-key bodies removed. */
        fun onLog(line: String, stream: String, storageLine: String = line)
        fun onReady(source: DshProcess, baseUrl: String, token: String)
        fun onExit(source: DshProcess, code: Int, expected: Boolean)
        /** Called under the process monitor: enqueue owner updates without waiting for its lock. */
        fun onStartupFailure(source: DshProcess)
        /** The start is busy turning PRoot's fake hard links into real files (true), or done (false). */
        fun onTidying(active: Boolean) {}
    }

    @Volatile private var stopping = false
    @Volatile private var expectedExit = false
    @Volatile private var readyReported = false
    private val startupSignal = CountDownLatch(1)
    @Volatile private var waiter: Thread? = null
    @Volatile private var stopper: Thread? = null

    /** The detached engine's pid once a start or probe has resolved it; null until then. */
    @Volatile private var enginePid: Int? = null

    // Share captured identities across launcher replacement within this app process.
    private val cleanupState by lazy {
        RuntimeProcessOwnership.cleanupState(rootfs.canonicalPath, AndroidProcess.myUid())
    }
    private val cleanupKnown get() = cleanupState.known
    var port: Int = DEFAULT_PORT
        private set

    @Volatile var startupError: String? = null
        private set

    @Volatile var startupTokenTimedOut: Boolean = false
        private set

    /** The launch command got the phone-control overlay (see [PhoneGuest.launchArg]). */
    var phoneMounted: Boolean = false
        private set

    /** Fixed before spawn. The root runtime is the only method, so this always describes root. */
    var direct: Boolean = false
        private set

    /** Always false: the root runtime does not use tawcroot. */
    var tawc: Boolean = false
        private set

    @Volatile var tawcLaunchAttempted: Boolean = false
        private set

    val launchDiagnostics = LaunchDiagnostics()
    val executionMode: String? get() = launchDiagnostics.currentMode(engineAlive())

    /** Always null on the root runtime; kept for RuntimeController's status map. */
    var directFallbackReason: String? = null
        private set

    internal val stateFiles by lazy { RootEngineScript.StateFiles(File(context.filesDir, "root-engine")) }
    private val daemon by lazy {
        RootEngineDaemon(
            state = stateFiles,
            probeFn = { p -> canConnect(p) },
            readToken = { readTokenFile() },
        )
    }

    /** One guarded exit report, whether the watcher or the stopper gets there first. */
    private val exitReported = java.util.concurrent.atomic.AtomicBoolean(false)
    private fun reportExit(code: Int) {
        if (exitReported.compareAndSet(false, true)) listener.onExit(this, code, expectedExit)
    }

    /**
     * [binds] are `host:guest` mounts (phone storage, etc.) layered into the rootfs chroot as
     * real `mount --bind`; [safe] boots the rescue profile. proot/direct/tawc parameters are
     * accepted for source compatibility with RuntimeController's call site but ignored: the
     * root runtime is the only method.
     */
    fun start(guestEnv: Map<String, String>, binds: List<String> = emptyList(), safe: Boolean = false, phone: Boolean = false, directEngine: Boolean = false, directFailed: Boolean = false, searchOverlay: Boolean = false, authOverlay: Boolean = false, speechOverlay: Boolean = false, tawcEngine: Boolean = false, tawcFailed: Boolean = false, onLaunchMethod: ((Boolean) -> Unit)? = null) {
        check(enginePid == null && waiter == null) { "already started" }
        // Reap anything a previous run left of ours (uid-0 children keep our identities).
        reapStrays(allowObservationGap = true).let { cleanup ->
            check(!cleanup.ownedRemaining) { "runtime cleanup incomplete; stop the engine and retry" }
        }
        // The app-uid scan above is blind to the uid-0 root engine and its children. Before a cold
        // start, reap every engine rooted at this same rootfs (root sweep by st_dev:st_ino), so a
        // leftover instance from a previous app process can never survive to hold session.lock —
        // that orphaned instance is exactly what produced the "这个对话正在别处使用" lock conflict.
        sweepRootStrays()
        port = pickPort()
        direct = false
        tawc = false
        launchDiagnostics.selected("root", null)

        val overlayEnv = LinkedHashMap<String, String>(guestEnv)
        overlayEnv["DSH_GO_RUNTIME_ROOT"] = rootfs.canonicalPath
        // Overlays prepared by RuntimeController (phone / search / auth / speech) ride in the guest command.
        val launch = RootEngineScript.plan(
            rootfs = rootfs,
            launchArgv = stageOverlays(safe, phone, searchOverlay, authOverlay, speechOverlay),
            callerEnv = overlayEnv,
            port = port,
            dns = deviceDns(),
        ).let { base ->
            // Storage and any extra `host:guest` binds from the caller become real mounts.
            base.copy(binds = RootEngineScript.bindsFrom(binds))
        }

        val su = daemon.spawnArgv(launch, port)
        listener.onLog("[dsh-app] launch method: root (uid 0, detached)${if (safe) " (safe recovery)" else ""}", "system")
        listener.onLog("[dsh-app] launching root engine: su -c ${redactScript(su[2])}", "system")
        if (stopping) {
            listener.onExit(this, 0, true)
            return
        }
        onLaunchMethod?.invoke(false)
        // The new engine writes its own token into root-engine.log. Clear the previous run's
        // log and token *before* starting su: the watcher below reads that log from offset 0,
        // and if it runs before the shell's `: > root-engine.log`, it would latch onto the old
        // engine's token and report it for this fresh engine (front end 401 / “没能连上引擎”).
        // The state directory is app-owned, so unlinking these root-written files is allowed.
        runCatching { stateFiles.log.delete() }
        runCatching { stateFiles.token.delete() }
        val spawned = try {
            RootProcess.startSu(su)
        } catch (e: Exception) {
            failStart("root engine launch failed: ${e.message ?: e.javaClass.simpleName}")
            return
        }
        launchDiagnostics.spawned()
        // The engine pid is written by the launcher (`echo $! > pid`) after the detached job starts.
        // `su` returning does not guarantee that write has landed, so poll briefly for the pid
        // instead of reading once and possibly capturing null (which would leave enginePid unset and
        // muddy the token-timeout failure path). Best-effort: the port still proves liveness.
        thread(name = "dsh-root-pid", isDaemon = true) {
            // su runs the script and returns when the detached `&` job is started.
            runCatching { spawned.waitFor() }
            val deadline = System.currentTimeMillis() + 3_000L
            var pid = readPidFile()
            while (pid == null && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
                pid = readPidFile()
            }
            if (pid != null) enginePid = pid
        }
        // Watch our launcher log for the token, then the port.
        waiter = thread(name = "dsh-root-monitor", isDaemon = true) {
            watchEngine()
        }
    }

    /**
     * The device's resolver addresses, read here (no root needed) so the launcher can write the
     * guest's `etc/resolv.conf` as uid 0 before the chroot — see [RootEngineScript.Launch.dns].
     * Up to two network servers (IPv4 first) then the public fallbacks; empty only if the whole
     * read fails, in which case the guest keeps whatever resolver its rootfs already had.
     */
    private fun deviceDns(): List<String> = try {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? android.net.ConnectivityManager
        val servers = cm?.getLinkProperties(cm.activeNetwork)?.dnsServers.orEmpty()
        GuestSetup.pickDns(servers)
    } catch (_: Exception) {
        emptyList()
    }

    /** Re-attach to an engine that is already running from an earlier app process. */
    fun attach(existing: RootEngineDaemon.Attached) {
        check(enginePid == null && waiter == null) { "already attached" }
        // Store the pid only when it is a real, killable process id. probe() yields -1 when the pid
        // file is missing but the port answers; keeping that as enginePid would later feed `kill -1`
        // to the stop path. With a null pid the engine is still treated as alive (engineAlive falls
        // back to the port/waiter) but stop() will never signal -1; the port-death watcher handles it.
        enginePid = existing.pid.takeIf { it > 1 }
        // The port in `root-engine.port` is the app's pre-launch *guess*; the engine may have bound a
        // different one (the previous listener was still releasing the guessed port when it started).
        // Probe the port the engine itself printed into its log, which is authoritative; fall back to
        // the recorded one only when the log has no URL yet.
        val livePort = printedPort() ?: existing.port
        port = livePort
        direct = false
        tawc = false
        launchDiagnostics.selected("root", null)
        launchDiagnostics.spawned()
        startupSignal.countDown()
        listener.onLog("[dsh-app] re-attached to running root engine (pid ${existing.pid}, port $livePort)", "system")
        waiter = thread(name = "dsh-root-monitor", isDaemon = true) {
            // probe() already confirmed the port is listening, so this is a genuine re-attach.
            // The token is only needed for the UI's authenticated URL, never for liveness.
            //
            // The on-disk token can be STALE: after the engine restarts, the fresh engine mints a new
            // token and prints it into its log, but a `root-engine.token` value from the prior run
            // lingers and no longer authenticates. Attaching with it makes the WebView 401 → the user
            // sees "can't connect to the engine". So do not trust the file first: probe the *live*
            // engine and use whichever candidate it actually accepts (log token first — it is written
            // by this very engine — then the on-disk file as a last resort). If neither authenticates
            // (a re-attached engine may still be flushing), wait briefly, then fall back to the log
            // token so the log's fresh value wins over the stale file.
            val logToken = recoverTokenFromLog()           // re-caches the log's token to disk when found
            val fileToken = readTokenFile()
            val token = listOfNotNull(
                logToken?.takeIf { tokenAccepted(port, it) },
                fileToken?.takeIf { tokenAccepted(port, it) },
                awaitAcceptedToken(),
                logToken,                                   // last resort: the engine's own printed token
            ).firstOrNull() ?: fileToken ?: ""
            readyReported = true
            startupSignal.countDown()
            listener.onReady(this, "http://127.0.0.1:$port", token)
            drainAndWatchForDeath()
        }
    }

    /**
     * Stages the overlay patches the RuntimeController wrote and returns the manifest guest
     * command with the `{PORT}` placeholder left for [RootEngineScript.plan] to expand. Safe
     * mode substitutes the profile; overlays never apply in safe mode (same rules as before).
     */
    private fun stageOverlays(safe: Boolean, phone: Boolean, search: Boolean, auth: Boolean, speech: Boolean): List<String> {
        check(manifest.launchArgv.isNotEmpty()) { "runtime manifest has no launch.argv" }
        val envAt = manifest.launchArgv.indexOf("/usr/bin/env")
        // Root-shaped manifests start with `env -i` at index 0 (no proot prefix); accept >= 0.
        check(envAt >= 0 && manifest.launchArgv.getOrNull(envAt + 1) == "-i") { "runtime manifest has no guest environment" }
        // Guest argv is everything after the env block; rewrite the single `dsh web` arg.
        var i = envAt + 2
        while (i < manifest.launchArgv.size && manifest.launchArgv[i].contains('=')) i++
        if (manifest.launchArgv.getOrNull(i) == "{GUEST_ENV}") i++
        val head = manifest.launchArgv.take(i)
        val guest = manifest.launchArgv.drop(i).toMutableList()
        val last = guest.lastIndex
        var cmd = guest[last]
        SafeMode.profileArg(cmd, safe)?.let { cmd = it }
        guest[last] = cmd
        // Overlays: only those whose file is already in place (prepared by RuntimeController).
        if (phone && !safe) PhoneGuest.launchArg(cmd)?.let { guest[last] = it; phoneMounted = true }
        if (search && !safe && SessionSearchGuest.file(rootfs).isFile) SessionSearchGuest.launchArg(guest[last])?.let { guest[last] = it }
        if (auth && !safe && AppAuthGuest.file(rootfs).isFile) AppAuthGuest.launchArg(guest[last])?.let { guest[last] = it }
        if (speech && !safe && SpeechGuest.file(rootfs).isFile) SpeechGuest.launchArg(guest[last])?.let { guest[last] = it }
        return head + guest
    }

    /** Tails the engine log for the token, confirms the port, then watches for the engine dying. */
    private fun watchEngine() { watchForToken() }

    private fun watchForToken() {
        val log = stateFiles.log
        // Token deadline: a stuck node emits nothing.
        val deadline = System.currentTimeMillis() + TOKEN_TIMEOUT_MS
        var offset = 0L
        var token: String? = null
        while (System.currentTimeMillis() < deadline && !stopping && !readyReported) {
            offset = pumpNewLogLines(log, offset)
            token = TOKEN_URL.findAll(runCatching { if (log.isFile) log.readText() else "" }.getOrDefault(""))
                .lastOrNull()?.let { match -> TOKEN_PARAM.find(match.value)?.groupValues?.get(1) }
            if (token != null) {
                readyReported = true
                startupSignal.countDown()
                writeTokenFile(token)
                break
            }
            Thread.sleep(200)
        }
        if (token == null) {
            // Token never arrived within TOKEN_TIMEOUT_MS (3 min): the engine did not come up. Report
            // the failure so the UI shows an error instead of spinning on "loading" forever. Do not
            // gate this on enginePid: the pid file is written by a separate shell after `su` returns,
            // so it can still be null on a race even though startup genuinely failed. Judge by "not
            // stopping" and, where possible, the port.
            if (!stopping) {
                startupTokenTimedOut = true
                failStart("no startup token received within ${TOKEN_TIMEOUT_MS / 1000}s")
            }
            return
        }
        confirmReadyAndWatch(token, offset)
    }

    /**
     * Confirms the port accepts connections, reports ready once, then drains the log and watches
     * for the engine dying. Returns true if the engine went ready and the watch ran.
     */
    private fun confirmReadyAndWatch(token: String, initialOffset: Long): Boolean {
        // The engine prints the URL it actually bound (`dsh web: http://127.0.0.1:<port>/?token=…`).
        // That port can differ from the one pickPort picked: if our probe raced the previous engine's
        // not-yet-released listener, we chose 3080 but the fresh engine, finding it taken a moment
        // later, bound 3081. Probing our guessed `port` then found nothing and declared a healthy
        // engine dead ("exited before accepting connections") — the cold-start/restart failure storm.
        // So trust the engine's own printed URL for liveness; keep `port` only as the fallback until
        // that line appears.
        var livePort = port
        var base = "http://127.0.0.1:$livePort"
        val readyDeadline = System.currentTimeMillis() + 90_000
        var delayMs = 20L
        var offset = initialOffset
        // A single dead reading must not end a start: on restart the pid file / enginePid can still
        // be the previous (now-dead) engine for a few ms, and canConnect can blip right as the fresh
        // engine reaches `listen`. Count *consecutive* fully-dead observations and only fail once the
        // engine has been provably gone (every signal dead) for a sustained ~1s — a genuinely dead
        // engine stays dead; a transient race does not.
        var deadStreak = 0
        while (System.currentTimeMillis() < readyDeadline && !stopping) {
            offset = pumpNewLogLines(stateFiles.log, offset)
            printedPort()?.let { if (it != livePort) { livePort = it; base = "http://127.0.0.1:$livePort" } }
            if (canConnect(livePort)) {
                readyReported = true
                listener.onReady(this, base, token)
                break
            }
            // Alive if ANY signal says so: the tracked pid, the pid file (may be fresher than enginePid
            // during the pid-poll window), or the port. A stale enginePid from the prior retry must not
            // by itself declare the fresh engine dead.
            val engineUp = engineAlive() ||
                (readPidFile()?.takeIf { it > 1 }?.let { engineProcessAlive(it) } == true) ||
                canConnect(livePort)
            if (engineUp) {
                deadStreak = 0
            } else {
                deadStreak++
                if (deadStreak == 1) {
                    listener.onLog("[dsh-app] engine not yet reachable on port $livePort (pid ${enginePid ?: readPidFile()}); waiting", "system")
                }
                if (deadStreak >= DEAD_STREAK_LIMIT) {
                    failStart("root engine exited before accepting connections on port $livePort")
                    return false
                }
            }
            Thread.sleep(delayMs)
            delayMs = when { delayMs < 50L -> 50L; delayMs < 100L -> 100L; else -> 250L }
        }
        if (!readyReported) {
            if (!stopping) failStart("token seen but port $livePort never accepted connections")
            return false
        }
        // Steady state: drain the log and watch for engine death. Death is the port no longer
        // accepting connections (liveness by /proc is unreliable under hidepid).
        var misses = 0
        while (!stopping) {
            offset = pumpNewLogLines(stateFiles.log, offset)
            if (canConnect(livePort)) {
                misses = 0
            } else if (++misses >= 6) { // ~3s of consecutive refusals
                reportExit(readExitCode() ?: 0)
                return true
            }
            Thread.sleep(500)
        }
        return true
    }

    /**
     * The port the engine printed into its log (`dsh web: http://127.0.0.1:<port>/?token=…`), or null
     * before that line. This is the engine's own bound port, which is authoritative; [port] is only
     * our pre-launch guess.
     */
    private fun printedPort(): Int? = try {
        if (!stateFiles.log.isFile) null
        else PortInUrl.findAll(stateFiles.log.readText()).lastOrNull()
            ?.groupValues?.get(1)?.toIntOrNull()
    } catch (_: Exception) {
        null
    }

    /**
     * Recovers the token from the token URL the engine already printed into its log. Re-caches it
     * to disk so later re-attaches read it directly. Returns null when the log has no token line
     * (e.g. it was truncated); never calls [failStart].
     */
    private fun recoverTokenFromLog(): String? {
        val token = TOKEN_URL.findAll(runCatching { if (stateFiles.log.isFile) stateFiles.log.readText() else "" }
            .getOrDefault(""))
            .lastOrNull()?.let { match -> TOKEN_PARAM.find(match.value)?.groupValues?.get(1) }
            ?: return null
        writeTokenFile(token)
        return token
    }

    /**
     * Polls briefly for a token the live engine actually accepts. A re-attached engine may still be
     * flushing its token file or finishing startup, so a first probe can miss; retry until one of the
     * on-disk / in-log candidates authenticates or [TOKEN_BACKING_READ_MS] elapses. Returns the
     * accepted token, or null. Never calls [failStart] — the port is what proves a re-attach.
     */
    private fun awaitAcceptedToken(): String? {
        val deadline = System.currentTimeMillis() + TOKEN_BACKING_READ_MS
        while (System.currentTimeMillis() < deadline && !stopping) {
            recoverTokenFromLog()?.let { if (tokenAccepted(port, it)) return it }
            readTokenFile()?.let { if (tokenAccepted(port, it)) return it }
            Thread.sleep(100)
        }
        return null
    }

    /**
     * Steady state for a re-attached engine: drain the log for display and report exit the moment
     * the port stops accepting connections (the engine died). Liveness by /proc is unreliable under
     * hidepid, so the loopback port is the authority — same rule as [confirmReadyAndWatch].
     */
    private fun drainAndWatchForDeath() {
        var offset = 0L
        var misses = 0
        while (!stopping) {
            offset = pumpNewLogLines(stateFiles.log, offset)
            if (canConnect(port)) {
                misses = 0
            } else if (++misses >= 6) { // ~3s of consecutive refusals
                reportExit(readExitCode() ?: 0)
                return
            }
            Thread.sleep(500)
        }
    }

    /** Streams new bytes of the engine log as display lines; returns the new byte offset. */
    private fun pumpNewLogLines(log: File, from: Long): Long {
        if (!log.isFile) return from
        val redactor = LogRedactor()
        return try {
            val length = log.length()
            if (length <= from) return if (length < from) 0L else from
            java.io.RandomAccessFile(log, "r").use { raf ->
                raf.seek(from)
                val buf = ByteArray((length - from).toInt().coerceAtMost(1 shl 20))
                val read = raf.read(buf)
                if (read <= 0) return from
                tempLineBuffer.append(String(buf, 0, read, Charsets.UTF_8))
                var nl = tempLineBuffer.indexOf('\n')
                while (nl >= 0) {
                    val line = tempLineBuffer.substring(0, nl)
                    tempLineBuffer.delete(0, nl + 1)
                    if (line.isNotEmpty()) listener.onLog(line, "stdout", redactor.line(line))
                    nl = tempLineBuffer.indexOf('\n')
                }
                from + read
            }
        } catch (_: Exception) {
            from
        }
    }

    private val tempLineBuffer = StringBuilder()

    private fun readPidFile(): Int? = try {
        stateFiles.pid.takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull()
    } catch (_: Exception) {
        null
    }

    private fun readTokenFile(): String? = try {
        stateFiles.token.takeIf { it.isFile }?.readText()?.trim()?.ifEmpty { null }
    } catch (_: Exception) {
        null
    }

    private fun writeTokenFile(token: String) {
        runCatching {
            stateFiles.token.writeText(token)
            stateFiles.token.setReadable(true, false)
        }
    }

    private fun readExitCode(): Int? = try {
        File(stateFiles.dir, "root-engine.exit").takeIf { it.isFile }?.readText()?.trim()?.toIntOrNull()
    } catch (_: Exception) {
        null
    }

    private fun engineAlive(): Boolean = enginePid?.let { engineProcessAlive(it) } ?: (waiter?.isAlive == true)

    /**
     * Whether a root engine pid is still alive.
     *
     * The engine runs as uid 0 while this app is a normal app uid. On ROMs that mount /proc
     * with `hidepid=invisible` (this device: `gid=3009,hidepid=invisible`), the app cannot see
     * another uid's `/proc/<pid>` at all, so the old `File("/proc/$pid").exists()` probe reported
     * a perfectly healthy engine as dead 77 ms after launch — `start failed: root engine exited
     * before accepting connections`. It then SIGTERMed the live engine and looped forever.
     *
     * `kill(pid, 0)` asks the kernel directly whether the pid exists and is unaffected by hidepid
     * (which only gates /proc visibility, not signal-existence checks). The results:
     *   - ESRCH (No such process)      -> genuinely gone
     *   - EPERM (Operation not permitted) -> alive, but owned by another uid we may not signal
     *   - success                      -> alive and ours
     * So: alive = "not ESRCH". This is the same cross-uid/hidepid-safe probe the platform uses.
     */
    private fun engineProcessAlive(pid: Int): Boolean {
        // pid <= 0 is not a real process id. attach() can carry -1 (the probe records -1 when the
        // port is live but the pid file is missing). Never let kill(-1, 0) run: it would probe
        // every process. Treat an unknown id as alive (the safe direction — the port, not this
        // probe, decides whether the engine is really there).
        if (pid <= 0) return true
        return try {
            Os.kill(pid, 0)
            true
        } catch (e: ErrnoException) {
            aliveFromKillErrno(e.errno)
        } catch (_: Exception) {
            // Unknown failure: do not declare the engine dead on a probe error (that is what caused
            // the kill-the-healthy-engine loop); let the port liveness decide instead.
            true
        }
    }

    /** Detects a live engine from a prior app process. Starts nothing. */
    fun probe(): RootEngineDaemon.Attached? = daemon.probe() ?: run {
        // `root-engine.port` holds the app's pre-launch guess; a fresh engine that found that guess
        // taken bound a different port and printed it. If the file's port no longer answers, probe
        // the printed one before concluding "no engine" (which would trigger a cold start + sweep
        // that kills the still-healthy engine).
        val p = printedPort() ?: return null
        if (!canConnect(p)) return null
        val pid = readPidFile() ?: -1
        RootEngineDaemon.Attached(pid, p, readTokenFile())
    }

    /** Waits for the monitor to finish; zero waits until completion. */
    fun awaitExit(millis: Long = 0): Boolean {
        val ending = waiter ?: stopper
        ending?.join(millis)
        return ending?.isAlive != true
    }

    /** Preserve a startup failure through cleanup and the service's later STOP. */
    @Synchronized fun failStart(message: String) {
        if (stopping) {
            stop(expected = false)
            return
        }
        startupError = message
        listener.onLog("[dsh-app] start failed: $message", "system")
        listener.onStartupFailure(this)
        stop(expected = false)
    }

    /** Stop the detached root engine: `su -c kill <pid>` with a deferred KILL, then clear state. */
    @Synchronized fun stop(expected: Boolean = true) {
        stopping = true
        startupSignal.countDown()
        if (expected) expectedExit = true
        if (stopper != null) return
        // A pid <= 1 is never a real engine we may kill: -1/0 are broadcast/group signals and 1 is
        // init. probe() can surface -1 when the pid file is missing; refuse to act on it so a stale
        // state file can never become a device-wide `kill -1` (that would SIGKILL the whole phone).
        val rawPid = enginePid ?: readPidFile()
        val pid = rawPid?.takeIf { it > 1 }
        stopper = thread(name = "dsh-root-stop", isDaemon = true) {
            try {
                if (pid != null && engineProcessAlive(pid)) {
                    runCatching { RootProcess.startSu(daemon.stopArgv(pid)).waitFor() }
                    // Wait for the engine to actually exit before clearing state.
                    val deadline = System.nanoTime() + 5_000_000_000L
                    while (engineProcessAlive(pid) && System.nanoTime() < deadline) Thread.sleep(100)
                }
                // ALWAYS run the root-side inode sweep, whether or not a usable pid was known. The
                // app-uid killStrays() below is blind to the uid-0 engine, so this sweep is the ONLY
                // thing that reaps a root engine whose pid we lost. Skipping it when `pid == null` but
                // a monitor `waiter` still reported "alive" was the restart pileup: the old engine
                // survived holding 3080/3081/…, the next start crash-looped on EADDRINUSE
                // ("重启引擎后连不上"), and successive restarts piled engines at climbing ports. The
                // sweep matches by rootfs st_dev:st_ino (never a broadcast) and breaks instantly when
                // nothing is listening, so it is cheap when there is nothing to reap.
                runCatching { sweepRootStrays() }
            } finally {
                killStrays()
                daemon.clearState()
                runCatching { stateFiles.token.delete() }
                // Make sure exactly one onExit fires even if the watcher had already ended.
                reportExit(0)
            }
        }
    }

    /** Reads only this app's uid. Environment values are used for ownership, never logged. */
    private val processReader = object : RuntimeProcessReader {
        override fun pids(): List<Int> = (File("/proc").listFiles() ?: throw IOException("cannot enumerate /proc"))
            .mapNotNull { it.name.toIntOrNull() }
        override fun uid(pid: Int): Int? = try {
            Os.stat("/proc/$pid").st_uid
        } catch (error: ErrnoException) {
            if (error.errno == OsConstants.ENOENT || error.errno == OsConstants.ESRCH) null else throw error
        } catch (_: NoSuchFileException) { null }
        private fun text(pid: Int, name: String): String = Files.readAllBytes(File("/proc/$pid/$name").toPath()).toString(Charsets.UTF_8)
        override fun stat(pid: Int): String = text(pid, "stat")
        override fun command(pid: Int): String = text(pid, "cmdline")
        override fun environment(pid: Int): String = text(pid, "environ")
        override fun cwd(pid: Int): String = Os.readlink("/proc/$pid/cwd")
    }

    private fun processSnapshot(known: Set<Int> = emptySet()): RuntimeProcessSnapshot =
        RuntimeProcessOwnership.scan(processReader, AndroidProcess.myUid(), AndroidProcess.myPid(), known)

    private fun remember(snapshot: RuntimeProcessSnapshot) {
        snapshot.retired.forEach { cleanupKnown.remove(it) }
        for (record in snapshot.records) {
            if (cleanupKnown[record.pid]?.let { it != record.started } == true) cleanupKnown.remove(record.pid)
        }
    }

    /** Reap a captured process tree before releasing ownership to another launch. */
    @Synchronized fun killStrays(): Boolean = reapStrays().complete

    /**
     * Root-side single-instance guard: `su -c` sweep every process rooted at this rootfs except
     * none (keep = null), so the port is freed and the next cold start binds the canonical
     * 3080 again instead of drifting to 3081/3082…. This is the only way to reap the uid-0
     * engine the app-uid [reapStrays] cannot see. Best-effort: a sweep failure is logged, never
     * thrown — the caller still proceeds to a normal (possibly port-drifted) start.
     */
    private fun sweepRootStrays() {
        val started = System.currentTimeMillis()
        try {
            val proc = RootProcess.startSu(daemon.sweepArgv(rootfs, keep = null))
            // The sweep shell TERMs, then backgrounds a deferred `kill -9` that fires
            // RootEngineScript.SWEEP_KILL_DELAY_S seconds in; wait for the shell to exit. The poll
            // window below MUST outlast that deferred KILL, else a job that ignores SIGTERM keeps
            // its listener up while we pickPort and we drift off 3080 (the initial five-orphan burst
            // is exactly this case). Window = KILL delay + a 2s margin for the kernel to tear the
            // listening sockets down.
            runCatching { proc.waitFor() }
            // Give TERM + the deferred KILL time to release the listening sockets before pickPort.
            val deadline = started + (RootEngineScript.SWEEP_KILL_DELAY_S + 2) * 1_000L
            while (System.currentTimeMillis() < deadline) {
                if (!anyEngineListening()) break
                Thread.sleep(50)
            }
            runCatching { proc.errorStream?.close() }
            runCatching { proc.inputStream?.close() }
        } catch (e: Exception) {
            listener.onLog("[dsh-app] root engine sweep failed: ${e.message ?: e.javaClass.simpleName}", "system")
        } finally {
            daemon.clearState()
        }
    }

    /**
     * Whether any engine is still serving on the canonical port range. Cheap loopback probes only;
     * used right after a sweep to make sure pickPort will get the low port back.
     */
    private fun anyEngineListening(): Boolean {
        for (candidate in DEFAULT_PORT..DEFAULT_PORT + 20) {
            if (canConnect(candidate)) return true
        }
        return false
    }

    internal data class CleanupResult(val complete: Boolean, val ownedRemaining: Boolean, val canPruneTemp: Boolean = false)

    @Synchronized internal fun reapStrays(allowObservationGap: Boolean = false): CleanupResult = synchronized(cleanupState) {
        reapStraysLocked(allowObservationGap)
    }

    private fun reapStraysLocked(allowObservationGap: Boolean): CleanupResult {
        val myPid = AndroidProcess.myPid()
        val roots = setOf(rootfs.absolutePath, rootfs.canonicalPath)
        val deadline = System.nanoTime() + 2_000_000_000L
        var first = true
        while (true) {
            val snapshot = processSnapshot(cleanupKnown.keys)
            remember(snapshot)
            val owned = RuntimeProcessOwnership.owned(snapshot.records, roots, myPid, cleanupKnown)
            owned.forEach { cleanupKnown[it.pid] = it.started }
            val ownedRemaining = owned.isNotEmpty() || cleanupKnown.isNotEmpty()
            if (!ownedRemaining && snapshot.observed) {
                return CleanupResult(true, false, canPruneTemp = false)
            }
            owned.forEach { signalOwned(it, if (first) OsConstants.SIGTERM else OsConstants.SIGKILL) }
            first = false
            if ((!ownedRemaining && allowObservationGap) || System.nanoTime() >= deadline) {
                listener.onLog("[dsh-app] cleanup incomplete: ${owned.size} owned process(es) remain; " +
                    "${snapshot.uncertain.size} process observation(s) unavailable" +
                    if (snapshot.enumerationFailed) "; /proc enumeration unavailable" else "", "system")
                return CleanupResult(false, ownedRemaining)
            }
            Thread.sleep(25)
        }
    }

    private fun signalOwned(record: RuntimeProcessRecord, value: Int) = runCatching {
        val current = RuntimeProcessOwnership.stat(File("/proc/${record.pid}/stat").readText())
        if (current?.second == record.started && Os.stat("/proc/${record.pid}").st_uid == AndroidProcess.myUid()) {
            Os.kill(record.pid, value)
        }
    }

    private fun redact(arg: String): String {
        val eq = arg.indexOf('=')
        if (eq <= 0) return arg
        val key = arg.substring(0, eq)
        return if (SECRET_KEY.containsMatchIn(key)) "$key=***" else arg
    }

    /** A short, secret-free description of the root launch script for the runtime log. */
    private fun redactScript(script: String): String {
        val firstLines = script.lineSequence().take(3).joinToString(" ; ")
        return if (firstLines.length > 240) firstLines.take(240) + "..." else firstLines
    }

    companion object {
        const val DEFAULT_PORT = 3080
        const val GUEST_ENV = "{GUEST_ENV}"
        // Bootstrap budget (not a device measurement); token-to-port retains its own 90 seconds.
        private const val TOKEN_TIMEOUT_MS = 180_000L
        // How long a re-attach waits for the token file to be flushed before reporting ready without it.
        private const val TOKEN_BACKING_READ_MS = 5_000L
        // Consecutive fully-dead ready-loop iterations (~1–1.5s at the growing backoff) before a start
        // is declared failed. One blip must not kill a healthy engine during the restart race.
        private const val DEAD_STREAK_LIMIT = 8
        private val TOKEN_URL = Regex("""https?://[^\s'"]*[?&#]token=[A-Za-z0-9._~%-]+""")
        private val TOKEN_PARAM = Regex("""[?&#]token=([A-Za-z0-9._~%-]+)""")
        /**
         * `dsh web: http://127.0.0.1:<port>/?token=…` — the engine's own bound port (authoritative).
         * Anchored on the `dsh web:` prefix: a bare `127.0.0.1:<port>` also appears in phone-bridge
         * TCP lines, which print *after* the web URL, so an unanchored last-match would grab the
         * bridge port instead of the web port.
         */
        private val PortInUrl = Regex("""dsh web: https?://127\.0\.0\.1:(\d{2,5})""")
        private val SECRET_KEY = Regex("(?i)(key|token|secret|password)")

        fun canConnect(port: Int): Boolean = RootEngineProbe.canConnect(port)

        /** Whether the live engine accepts [token] (fix for stale-token re-attach). */
        fun tokenAccepted(port: Int, token: String): Boolean = RootEngineProbe.tokenAccepted(port, token)

        /**
         * Decide whether `kill(pid, 0)` failing with [errno] means the process is still alive.
         *
         * The engine runs as uid 0; this app is a normal app uid. `kill(pid, 0)` probes process
         * existence regardless of /proc `hidepid` (which hides another uid's /proc/<pid> from us).
         *   - ESRCH (No such process)          -> gone
         *   - EPERM (Operation not permitted)  -> alive, owned by another uid we may not signal
         *   - anything else (EINVAL, …)        -> do not claim dead on an ambiguous probe
         * Pure and testable; [engineProcessAlive] applies it to the real syscall result.
         */
        fun aliveFromKillErrno(errno: Int): Boolean = errno != OsConstants.ESRCH

        fun pickPort(): Int {
            for (candidate in DEFAULT_PORT..DEFAULT_PORT + 20) {
                try {
                    ServerSocket(candidate, 1, InetAddress.getByName("127.0.0.1")).close()
                    return candidate
                } catch (_: Exception) {
                }
            }
            return ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { it.localPort }
        }
    }
}

/** One sync(2): finished copies and renames are on disk before anything depends on them. */
internal fun syncFilesystems() {
    val sync = ProcessBuilder("/system/bin/sync").redirectErrorStream(true).start()
    sync.inputStream.use { it.readBytes() }
    val code = sync.waitFor()
    if (code != 0) throw IOException("sync exited with $code")
}
