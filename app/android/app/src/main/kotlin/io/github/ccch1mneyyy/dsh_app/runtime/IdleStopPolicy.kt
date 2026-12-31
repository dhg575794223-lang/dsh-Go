package io.github.ccch1mneyyy.dsh_app.runtime

/**
 * Decides when the detached root engine should stop on its own after the last task finished.
 *
 * The user's rule: "swipe the app away and if a task is still running, keep going; once the
 * task is done, shut the engine down automatically; reopening the app starts it again."
 *
 * The app process (and its foreground service) survives a swipe, so the controller can keep
 * observing. It must stop the engine only when ALL of these hold — never while work is live:
 *  - the engine is RUNNING,
 *  - no local turn / local work is running ([turnRunning] = false),
 *  - no phone-control task is active ([phoneTaskActive] = false),
 *  - the user is not looking at the app ([appVisible] = false),
 *  - and that idle state has lasted past a grace period (so a quick glance away, or the
 *    brief gap between two turns, never tears the engine down).
 *
 * Pure and time-injected so it is unit-testable on the JVM without Android.
 */
object IdleStopPolicy {
    /** How long the app must stay idle in the background before the engine is stopped. */
    const val GRACE_MS = 60_000L

    /**
     * @param idleSince the elapsedRealtime when the idle condition first became true, or null
     *   when work is running / the app is visible (caller resets the timer to null then).
     * Returns true once the continuous idle span reaches [graceMs].
     */
    fun shouldStop(idleSince: Long?, now: Long, graceMs: Long = GRACE_MS): Boolean =
        idleSince != null && now - idleSince >= graceMs

    /** The current idle state, given the live signals. */
    fun idle(phaseRunning: Boolean, turnRunning: Boolean, phoneTaskActive: Boolean, appVisible: Boolean): Boolean =
        phaseRunning && !turnRunning && !phoneTaskActive && !appVisible
}
