package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File

/**
 * Root-based engine launcher — the architectural foundation of DSH Go on a rooted device.
 *
 * There is deliberately no PRoot here. PRoot only ever existed because an app without root
 * cannot present a real Ubuntu `/` to the engine: it was a ptrace translator that faked uid 0,
 * faked bind mounts and faked hard links. With real root every one of those fakes is replaced
 * by a real kernel primitive, so the engine runs natively as uid 0:
 *
 * ```
 *   PRoot                          ->  real root (this file)
 *   -----------------------------      ----------------------------------------
 *   ptrace tracee translation      ->  real process, real signals (setsid)
 *   --rootfs= (fake chroot)        ->  real chroot(2)
 *   -b /dev /proc /sys /system ... ->  real mount --bind inside a private mount ns
 *   fake uid 0 (-0)                ->  real uid 0
 *   --link2symlink (fake hardlinks)->  real ext4/f2fs hard links already in the rootfs tar
 *   --kill-on-exit                 ->  setsid detach; the engine outlives the app
 * ```
 *
 * The engine is started by [commandFor] through `su -c`, into its own session and a private
 * mount namespace, with stdout/stderr to a log file and stdin `/dev/null`. It is reparented to
 * init and keeps running after the app is swiped away; the app re-attaches by reading
 * pid/port/token back from [StateFiles] (see [RootEngineDaemon]).
 *
 * Pure: no Android types, no I/O. Unit-testable and validated with `sh -n` / `bash -n`.
 */
object RootEngineScript {

    /**
     * Seconds the sweep waits before escalating SIGTERM to `kill -9`. Some jobs ignore SIGTERM and
     * keep their listening socket up; this deferred KILL is what actually frees the port. The
     * caller's post-sweep poll window ([DshProcess.sweepRootStrays]) MUST outlast this value, or
     * the app binds a drifted port while an old engine is still dying (the initial multi-orphan
     * burst). Kept here so the shell and the poll window derive from one number.
     */
    const val SWEEP_KILL_DELAY_S = 2

    /** State files the app and the detached root engine share (all under the app files dir). */
    data class StateFiles(val dir: File) {
        val pid: File get() = File(dir, "root-engine.pid")
        val port: File get() = File(dir, "root-engine.port")
        val token: File get() = File(dir, "root-engine.token")
        val log: File get() = File(dir, "root-engine.log")
        val launcher: File get() = File(dir, "root-engine.launch.sh")
    }

    /**
     * A root launch: what runs *inside* the chroot and with which environment.
     * [command] is the guest argv in Ubuntu paths, e.g.
     * `["/bin/sh","-c","exec /usr/local/bin/dsh web --patch ... --host 127.0.0.1 --port N --no-open"]`.
     * [env] becomes the `/usr/bin/env -i` set (HOME=/root, PATH=..., ...).
     * [binds] are real `host:guest` mounts (the `/sdcard` storage, etc.) — the root
     * replacement for PRoot's fake `-b`.
     * [dns] are the device's resolver addresses; written to the guest's
     * `etc/resolv.conf` by the launcher (as uid 0, before the chroot) when non-empty.
     * The app process can't write that file any more: the rootfs belongs to root
     * now, so a PRoot-era app-side write fails `errno=13` and the engine is left
     * with no resolver — the page then hangs on "加载 DSH Web…". The launcher runs
     * as root and owns the private mount namespace, so it writes it here instead.
     */
    data class Launch(
        val rootfs: File,
        val env: Map<String, String>,
        val command: List<String>,
        val binds: List<Pair<String, String>>,
        val dns: List<String> = emptyList(),
    )

    /** System trees bound into the rootfs so the chrooted engine sees real hardware. */
    private val OPTIONAL_SYSTEM_BINDS = listOf("system", "apex")

    /**
     * Extracts the root [Launch] from the runtime manifest's proot-shaped `launch.argv`.
     * Everything up to and including `/usr/bin/env -i`, the K=V block and the `{GUEST_ENV}`
     * marker is dropped; the guest argv after it (starting `/bin/sh -c ...`) is what we
     * chroot-execute. The fixed guest env and the caller env are merged; PRoot-only keys go.
     */
    fun plan(rootfs: File, launchArgv: List<String>, callerEnv: Map<String, String>, port: Int, dns: List<String> = emptyList()): Launch {
        val envAt = launchArgv.indexOf("/usr/bin/env")
        // Root-shaped manifests start with `env -i` at index 0 (no proot prefix); accept >= 0.
        require(envAt >= 0 && launchArgv.getOrNull(envAt + 1) == "-i") { "root engine: manifest is not an env launch" }
        val env = linkedMapOf<String, String>()
        var i = envAt + 2
        while (i < launchArgv.size && launchArgv[i].contains('=')) {
            val kv = launchArgv[i++].split('=', limit = 2)
            require(Regex("[A-Za-z_][A-Za-z0-9_]*").matches(kv[0])) { "root engine: invalid env name ${kv[0]}" }
            env[kv[0]] = expandPort(kv[1], port)
        }
        // The app-placed standalone marker; its values arrive through callerEnv instead.
        if (launchArgv.getOrNull(i) == "{GUEST_ENV}") i++
        val guest = launchArgv.drop(i).map { expandPort(it, port) }
        require(guest.isNotEmpty() && guest.first().endsWith("sh")) { "root engine: no guest command after env" }
        callerEnv.forEach { (k, v) -> env[k] = expandPort(v, port) }
        env.keys.removeAll { it.startsWith("PROOT_") || it == "LD_LIBRARY_PATH" || it == "LD_PRELOAD" }
        env["DSH_GO_RUNTIME_ROOT"] = rootfs.canonicalPath
        // The manifest's own `-b` binds are PRoot-shaped (some carry `{ROOTFS}` placeholders that
        // are only valid pre-expansion). [launcherBody] hard-codes the complete real mount plan
        // (/dev /proc /sys /system /apex /dev/shm /dev/random /selinux), so template binds are
        // ignored; callers add the real host:guest binds they want (phone storage, etc.).
        return Launch(rootfs.canonicalFile, env, guest, emptyList(), dns = dns.mapNotNull { it.trim() }.filter { it.isNotEmpty() })
    }

    /** Real `host:guest` bind mounts from caller bind specs (`host:guest`, or a bare `path`). */
    fun bindsFrom(specs: List<String>): List<Pair<String, String>> {
        val out = linkedMapOf<String, Pair<String, String>>()
        for (spec in specs) {
            val host = spec.substringBefore(':').trim()
            if (host.isEmpty()) continue
            val guest = spec.substringAfter(':', host).trim().ifEmpty { host }
            out[guest] = host to guest
        }
        return out.values.toList()
    }

    private fun expandPort(value: String, port: Int) = value.replace("{PORT}", port.toString())

    /**
     * The `su -c` script: write the launcher body to disk, then `setsid unshare -m` it so the
     * engine is detached into a private mount namespace and its own session. `echo $! > pid`
     * captures the session leader, which `exec`-chains through unshare→chroot→env→sh→node, so
     * the pid stays valid for `kill`. stdout/stderr go to the log, stdin to /dev/null.
     */
    fun commandFor(launch: Launch, port: Int, state: StateFiles): String {
        val q = ::shq
        val body = launcherBody(launch, port)
        return buildString {
            appendLine("umask 022")
            appendLine("mkdir -p ${q(state.dir.path)} 2>/dev/null || true")
            appendLine("cat > ${q(state.launcher.path)} <<'DSH_ROOT_LAUNCH'")
            appendLine(body)
            appendLine("DSH_ROOT_LAUNCH")
            appendLine("chmod 0755 ${q(state.launcher.path)}")
            appendLine(": > ${q(state.log.path)}")
            appendLine("echo $port > ${q(state.port.path)}")
            appendLine("chmod 0644 ${q(state.log.path)} ${q(state.port.path)} 2>/dev/null || true")
            append("setsid unshare -m /system/bin/sh ${q(state.launcher.path)} > ${q(state.log.path)} 2>&1 < /dev/null & echo \$! > ${q(state.pid.path)}; chmod 0644 ${q(state.pid.path)} 2>/dev/null || true")
        }
    }

    /**
     * The launcher that runs inside the private mount namespace as root. It first makes
     * propagation private (so nothing leaks back to the parent namespace), binds the real
     * Android system trees into the rootfs so /dev /proc /sys are real rather than emulated,
     * gives a real writable /dev/shm and entropy, hides the SELinux fs, then chroot-executes
     * the engine. Every mount lives only in this namespace and disappears with the process;
     * no system partition is touched.
     */
    fun launcherBody(launch: Launch, port: Int): String {
        val q = ::shq
        val r = q(launch.rootfs.path)
        val envLine = launch.env.entries.sortedBy { it.key }
            .joinToString(" ") { "${it.key}=${q(it.value)}" }
        val cmd = launch.command.joinToString(" ") { q(it) }
        val optional = OPTIONAL_SYSTEM_BINDS.joinToString("\n") { name ->
            "if [ -d \"$r/$name\" ]; then mount --bind /$name \"$r/$name\" 2>/dev/null || true; fi"
        }
        // Real bind mounts replacing PRoot's fake `-b`: phone storage (/sdcard) and friends.
        // The guest dir is created inside the rootfs first so mount has a target.
        val binds = launch.binds.joinToString("\n") { (host, guest) ->
            val target = r + guest
            "mkdir -p \"$target\" 2>/dev/null || true; mount --bind ${q(host)} \"$target\" 2>/dev/null || true"
        }
        return buildString {
            appendLine("#!/system/bin/sh")
            appendLine("set -e")
            appendLine("# Private mount namespace: every mount below dies with this process.")
            appendLine("mount --make-rprivate / 2>/dev/null || true")
            appendLine("mount --bind $r $r 2>/dev/null || true")
            appendLine("for d in dev proc sys; do if [ -d \"$r/\$d\" ]; then mount --bind \"/\$d\" \"$r/\$d\" 2>/dev/null || true; fi; done")
            if (optional.isNotEmpty()) appendLine(optional)
            appendLine("if [ -d \"$r/dev/shm\" ]; then mount -t tmpfs -o mode=1777 tmpfs \"$r/dev/shm\" 2>/dev/null || true; fi")
            appendLine("if [ -e /dev/urandom ] && [ -e \"$r/dev/random\" ]; then mount --bind /dev/urandom \"$r/dev/random\" 2>/dev/null || true; fi")
            appendLine("if [ -d \"$r/sys/fs/selinux\" ]; then mount -t tmpfs tmpfs \"$r/sys/fs/selinux\" 2>/dev/null || true; fi")
            if (binds.isNotEmpty()) appendLine(binds)
            // The guest's resolver, written here as uid 0 before the chroot: the app process
            // can't write this file once the rootfs belongs to root (a PRoot-era app-side write
            // is `errno=13`), and an engine with no resolver hangs the page on "加载 DSH Web…".
            // Inside the private mount ns and to this rootfs only, so it vanishes with the process.
            val dns = launch.dns.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(3)
            if (dns.isNotEmpty()) {
                // printf's format string carries the newline; the addresses are %s arguments
                // (an IP can hold ':' — IPv6 — which shq single-quotes, so no injection here).
                val addrs = dns.joinToString(" ") { q(it) }
                appendLine(
                    "mkdir -p \"$r/etc\" 2>/dev/null || true; " +
                        "printf 'nameserver %s\\n' $addrs > \"$r/etc/resolv.conf\" 2>/dev/null && " +
                        "printf 'options edns0\\n' >> \"$r/etc/resolv.conf\" 2>/dev/null || true",
                )
            }
            appendLine("export DSH_GO_RUNTIME_ROOT=$r")
            append("exec chroot $r /usr/bin/env -i $envLine $cmd")
        }
    }

    /**
     * `su -c` body that stops a known engine pid: TERM, then a deferred KILL, never blocking.
     *
     * HARD SAFETY GATE: `pid` must be a real, specific process (> 1). `kill -1` signals every
     * process the caller may signal and `kill 0`/`kill -<n>` hit a process group — as root that
     * would SIGKILL system_server, zygote, surfaceflinger, systemui… i.e. the whole phone. A
     * missing/parse-failed pid file surfaces here as -1 (see [RootEngineDaemon.probe]'s sentinel);
     * refuse anything <= 1 so a stale/missing pid can never turn into a device-wide kill.
     */
    fun stopCommand(pid: Int): String =
        if (pid <= 1) "true"
        else "kill $pid 2>/dev/null || true; ( sleep 2; kill -9 $pid 2>/dev/null || true ) >/dev/null 2>&1 &"

    /**
     * `su -c` body that stops EVERY engine process rooted at [rootfs] except [keep], enforcing
     * "one engine per rootfs". Runs as uid 0, so it can reap the uid-0 root engines that the
     * app-uid process scan ([RuntimeProcessOwnership.scan] with `myUid`) is blind to — the whole
     * cause of the multi-instance / `session/writer-held` bug.
     *
     * A process belongs to this engine iff `readlink /proc/PID/root` == [rootfs]: chroot'd engine
     * descendants (node, MCP, phone relay) resolve there, while no other app or system process
     * does. Only that exact, canonical path matches, so unrelated processes are never touched.
     * [keep] (a live engine pid the app is about to reuse) and this sweep's own shell are spared.
     * Newest-first is impossible by ctime on all ROMs, so the caller passes any survivor to keep;
     * every other rooted process is TERM'd, then KILL'd after a 2s grace. Best-effort, never fails.
     */
    fun sweepCommand(rootfs: File, keep: Int? = null): String {
        val r = shq(rootfs.canonicalPath)
        val keepArg = keep?.let { shq(it.toString()) } ?: "''"
        // Match by st_dev:st_ino, not by path string: the engine's /proc/PID/root resolves to
        // /data/user/0/... while the app's filesDir is /data/data/... — the same directory under
        // two Android aliases. Comparing `stat -Lc '%d:%i'` on the root link and the rootfs makes
        // the alias irrelevant, so exactly the engine's chroot'd processes match and nothing else.
        // `${d}` etc. use backslash-escaped `$` (literal); `$$` is the sweep shell, skipped.
        return "keep=$keepArg; self=\$\$; " +
            "rid=\$(stat -Lc '%d:%i' $r 2>/dev/null); " +
            "victims=''; " +
            "if [ -n \"\$rid\" ]; then " +
            "for d in /proc/[0-9]*; do p=\${d#/proc/}; " +
            "[ \"\$p\" = \"\$self\" ] && continue; [ \"\$p\" = \"\$keep\" ] && continue; " +
            "rr=\$(stat -Lc '%d:%i' \"\$d/root\" 2>/dev/null) || continue; " +
            "[ \"\$rr\" = \"\$rid\" ] && victims=\"\$victims \$p\"; done; fi; " +
            "if [ -n \"\$victims\" ]; then " +
            "kill \$victims 2>/dev/null || true; " +
            "( sleep $SWEEP_KILL_DELAY_S; kill -9 \$victims 2>/dev/null || true ) >/dev/null 2>&1 & " +
            "fi"
    }

    /** POSIX single-quote escaping: safe for `sh -c`, no injection from any path/env value. */
    fun shq(value: String): String {
        require('\u0000' !in value) { "root engine: NUL in shell argument" }
        if (value.isEmpty()) return "''"
        if (value.matches(Regex("[A-Za-z0-9_@%+=:,./-]+"))) return value
        return "'" + value.replace("'", "'\\''") + "'"
    }
}
