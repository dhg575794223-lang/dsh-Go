package io.github.ccch1mneyyy.dsh_app.runtime

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The user's swipe-away contract, pinned at the pure-JVM layer (no Android, no root):
 *
 *  - a task still running keeps the engine up after the app is swiped,
 *  - once nothing runs and the app is hidden past the grace window, the engine stops itself,
 *  - reopening re-attaches to the same detached engine (port probe), never a cold boot,
 *  - the launcher detaches into its own session so it outlives the app.
 */
class RootEngineLifecycleTest {

    // ---- IdleStopPolicy: continue-on-swipe vs idle auto-stop -------------------------------

    @Test fun engineStaysUpWhileATurnRunsEvenInBackground() {
        // turnRunning true: idle() is false no matter how long it lasts -> shouldStop never trips.
        assertFalse(IdleStopPolicy.idle(phaseRunning = true, turnRunning = true, phoneTaskActive = false, appVisible = false))
        assertFalse(IdleStopPolicy.idle(phaseRunning = true, turnRunning = false, phoneTaskActive = true, appVisible = false))
    }

    @Test fun engineStaysUpWhileTheUserIsWatching() {
        assertFalse(IdleStopPolicy.idle(phaseRunning = true, turnRunning = false, phoneTaskActive = false, appVisible = true))
    }

    @Test fun idleOnlyAfterBackgroundAndNoWork() {
        assertTrue(IdleStopPolicy.idle(phaseRunning = true, turnRunning = false, phoneTaskActive = false, appVisible = false))
        // An engine that is not running is never "idle" (nothing to stop).
        assertFalse(IdleStopPolicy.idle(phaseRunning = false, turnRunning = false, phoneTaskActive = false, appVisible = false))
    }

    @Test fun aSwipeGlanceBackResetsTheGraceTimer() {
        val grace = IdleStopPolicy.GRACE_MS
        // Idle began at t=0; at half the grace it has not tripped yet...
        assertFalse(IdleStopPolicy.shouldStop(idleSince = 0L, now = grace / 2))
        // ...reopening the app clears idleSince (null) so a later tick cannot stop it...
        assertFalse(IdleStopPolicy.shouldStop(idleSince = null, now = grace * 10))
        // ...and only a full uninterrupted span stops it.
        assertTrue(IdleStopPolicy.shouldStop(idleSince = 0L, now = grace))
        assertTrue(IdleStopPolicy.shouldStop(idleSince = 0L, now = grace + 1))
    }

    // ---- RootEngineDaemon.probe: re-attach, not cold boot ----------------------------------

    private fun stateDir(): File = Files.createTempDirectory("dsh-engine-test").toFile().also {
        it.deleteOnExit()
    }

    @Test fun probeReattachesWhenThePortStillAnswers() {
        val dir = stateDir()
        val state = RootEngineScript.StateFiles(dir)
        state.port.writeText("41234")
        state.pid.writeText("4321")
        state.token.writeText("tok-123")
        val daemon = RootEngineDaemon(state, probeFn = { port -> port == 41234 }, readToken = { "tok-123" })
        val attached = daemon.probe()
        assertEquals(RootEngineDaemon.Attached(4321, 41234, "tok-123"), attached)
    }

    @Test fun probeReturnsNullWhenNothingListens() {
        val dir = stateDir()
        val state = RootEngineScript.StateFiles(dir)
        state.port.writeText("41234")
        val daemon = RootEngineDaemon(state, probeFn = { false })
        assertNull(daemon.probe())
    }

    @Test fun probeReturnsNullWithoutAPortFile() {
        val dir = stateDir()
        val daemon = RootEngineDaemon(RootEngineScript.StateFiles(dir), probeFn = { true })
        assertNull(daemon.probe())
    }

    @Test fun clearStateForgetsAStoppedEngine() {
        val dir = stateDir()
        val state = RootEngineScript.StateFiles(dir)
        state.port.writeText("41234")
        state.pid.writeText("4321")
        RootEngineDaemon(state, probeFn = { true }).clearState()
        assertFalse(state.port.exists())
        assertFalse(state.pid.exists())
    }

    // ---- RootEngineScript: the launcher detaches and outlives the app ----------------------

    private fun sampleLaunch(rootfs: File) = RootEngineScript.Launch(
        rootfs = rootfs,
        env = mapOf("HOME" to "/root", "DSH_ENGINE_PORT" to "41234"),
        command = listOf("/bin/sh", "-c", "exec /usr/local/bin/dsh web --host 127.0.0.1 --port 41234 --no-open"),
        binds = emptyList(),
    )

    @Test fun startCommandDetachesIntoItsOwnSession() {
        val dir = stateDir()
        val state = RootEngineScript.StateFiles(dir)
        val script = RootEngineScript.commandFor(sampleLaunch(dir), 41234, state)
        // setsid = new session (survives the app being swiped); unshare -m = private mount ns;
        // the pid file captures the session leader for later kill.
        assertTrue(script.contains("setsid unshare -m"))
        assertTrue(script.contains("echo $! > ${state.pid.path}") || script.contains(state.pid.path))
        assertTrue(script.contains("echo 41234 > ${state.port.path}") || script.contains(state.port.path))
    }

    @Test fun launcherChrootsIntoTheRootfsAsUid0() {
        val dir = stateDir()
        val state = RootEngineScript.StateFiles(dir)
        val body = RootEngineScript.launcherBody(sampleLaunch(dir), 41234)
        assertTrue(body.contains("exec chroot "))
        // No PRoot shim anywhere in the launch path.
        assertFalse(body.contains("proot"))
        assertFalse(body.contains("--rootfs="))
    }

    @Test fun stopCommandTermsThenDefersAKill() {
        val cmd = RootEngineScript.stopCommand(4321)
        assertTrue(cmd.contains("kill 4321"))
        assertTrue(cmd.contains("kill -9 4321"))
    }

    // ---- The stop path must NEVER emit a broadcast/group/init kill (device-wide SIGKILL) -------

    @Test fun stopCommandRefusesBroadcastAndInit() {
        // -1 = every process the caller may signal; 0 = the caller's process group; 1 = init.
        // `su -c 'kill -9 -1'` as root SIGKILLs system_server/zygote/surfaceflinger/systemui.
        for (bad in listOf(-1, 0, 1, -4321)) {
            val cmd = RootEngineScript.stopCommand(bad)
            assertFalse("pid $bad must not produce a kill", cmd.contains("kill"))
            assertEquals("pid $bad is a safe no-op", "true", cmd)
        }
    }

    @Test fun stopCommandAcceptsRealPid() {
        // The very first real pid (2) and a typical engine pid both flow through unchanged in shape.
        assertTrue(RootEngineScript.stopCommand(2).contains("kill 2"))
        assertTrue(RootEngineScript.stopCommand(20000).contains("kill -9 20000"))
    }

    // ---- Single-instance guard: root sweep reaps the uid-0 engines the app-uid scan misses ----

    @Test fun sweepMatchesByInodeNotPathAlias() {
        val dir = stateDir()
        val cmd = RootEngineScript.sweepCommand(dir)
        // The engine's /proc/PID/root is /data/user/0/... while filesDir is /data/data/...: the
        // same dir under two aliases, so the sweep must compare st_dev:st_ino, never the path.
        assertTrue("compares device:inode of the rootfs", cmd.contains("stat -Lc '%d:%i'"))
        assertTrue("compares against /proc/PID/root", cmd.contains("/root"))
        // It must match by inode id, not by a plain readlink string equality on the root path.
        assertTrue("uses rid (inode id) compare", cmd.contains("= \"\$rid\""))
    }

    @Test fun sweepEscapesItselfAndTheKeptPid() {
        val dir = stateDir()
        val cmd = RootEngineScript.sweepCommand(dir, keep = 4321)
        // Keeps the live engine it is about to reuse, and never kills its own sweep shell.
        assertTrue("spares the kept pid", cmd.contains("keep=4321"))
        assertTrue("sets a self guard on the sweep shell", cmd.contains("self="))
        assertTrue("skips pids equal to self", cmd.contains("= \"\$self\""))
        assertTrue("TERMs then defers KILL", cmd.contains("kill \$victims"))
        assertTrue("deferred KILL", cmd.contains("kill -9 \$victims"))
    }

    @Test fun sweepKeepsNoOneByDefault() {
        val dir = stateDir()
        val cmd = RootEngineScript.sweepCommand(dir)
        // No keep pid -> empty keep, so every rooted process is a victim (cold-start guard).
        assertTrue("default keep is empty", cmd.contains("keep=''"))
    }

    @Test fun sweepDeferredKillUsesTheSharedDelay() {
        val dir = stateDir()
        val cmd = RootEngineScript.sweepCommand(dir)
        // The escalated KILL must use the shared delay constant, so the caller's poll window
        // (which derives from the same constant) provably outlasts it. If these ever diverge, the
        // initial multi-orphan burst re-drifts the port off 3080.
        assertTrue(
            "deferred KILL waits SWEEP_KILL_DELAY_S",
            cmd.contains("sleep ${RootEngineScript.SWEEP_KILL_DELAY_S}; kill -9"),
        )
        assertTrue("delay is at least 1s", RootEngineScript.SWEEP_KILL_DELAY_S >= 1)
    }

    @Test fun daemonBuildsTheSweepArgv() {
        val dir = stateDir()
        val daemon = RootEngineDaemon(RootEngineScript.StateFiles(dir), probeFn = { false })
        val argv = daemon.sweepArgv(dir, keep = null)
        assertEquals("su", argv[0])
        assertEquals("-c", argv[1])
        assertTrue("carries the sweep body", argv[2].contains("stat -Lc"))
    }

    // ---- The launcher writes the guest resolver as uid 0 (the app can't any more) -----------

    @Test fun launcherWritesResolvConfWhenDnsGiven() {
        val dir = stateDir()
        val launch = sampleLaunch(dir).copy(dns = listOf("192.168.1.1", "8.8.8.8"))
        val body = RootEngineScript.launcherBody(launch, 41234)
        assertTrue("writes the guest etc/resolv.conf", body.contains("etc/resolv.conf"))
        assertTrue("names the first server as a %s arg", body.contains("192.168.1.1"))
        assertTrue("names the second server", body.contains("8.8.8.8"))
        assertTrue("uses printf's format-string newline, not a literal in the arg", body.contains("printf 'nameserver %s\\n'"))
        // It is written before the chroot (so it lands in the guest's file, as root).
        val at = body.indexOf("resolv.conf")
        val chroot = body.indexOf("exec chroot ")
        assertTrue(at in 0 until chroot)
    }

    @Test fun launcherSkipsResolvConfWithoutDns() {
        val dir = stateDir()
        val body = RootEngineScript.launcherBody(sampleLaunch(dir), 41234)
        assertFalse("no resolver written when no DNS is given", body.contains("resolv.conf"))
    }

    @Test fun launcherDistinctsAndCapsDnsAtThree() {
        val dir = stateDir()
        val launch = sampleLaunch(dir).copy(dns = listOf("1.1.1.1", "1.1.1.1", "8.8.8.8", "9.9.9.9", "1.0.0.1"))
        val body = RootEngineScript.launcherBody(launch, 41234)
        // Distinct, then at most three: 1.1.1.1, 8.8.8.8, 9.9.9.9 — and not the dropped ones.
        assertTrue(body.contains("1.1.1.1"))
        assertTrue(body.contains("8.8.8.8"))
        assertTrue(body.contains("9.9.9.9"))
        assertFalse(body.contains("1.0.0.1"))
    }

    @Test fun planCarriesDnsIntoTheLaunch() {
        val dir = stateDir()
        val argv = listOf(
            "/usr/bin/env", "-i", "HOME=/root", "PATH=/usr/local/bin:/usr/bin:/bin", "{GUEST_ENV}",
            "/bin/sh", "-c", "exec /usr/local/bin/dsh web --host 127.0.0.1 --port {PORT} --no-open",
        )
        val launch = RootEngineScript.plan(dir, argv, emptyMap(), 41234, dns = listOf("10.0.0.1"))
        assertEquals(listOf("10.0.0.1"), launch.dns)
    }
}
