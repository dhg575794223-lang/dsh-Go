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
}
