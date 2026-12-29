package com.camlink.app.uvc

/**
 * One debounce result. [changed] is true only for a real transition after
 * the baseline exists; [baseline] marks the first stable reading (record
 * the state, but — per the ms2109-d7-hdmi-led watcher — treat it as the
 * reference point rather than an event).
 */
data class SignalDebounceUpdate(
    val changed: Boolean,
    val baseline: Boolean,
    val stable: Boolean,
)

/**
 * Faithful Kotlin port of the `Debouncer` in
 * [ms2109-d7-hdmi-led/hdmi_keys.py](https://github.com/proot411/ms2109-d7-hdmi-led):
 * a new state must hold for [delaySeconds] before it becomes stable, so
 * the flag's noise never fires a spurious transition. The first stable
 * reading after (re)connection establishes the baseline silently.
 *
 * Pure JVM — no android.* imports — so it runs as a plain unit test.
 */
class SignalDebouncer(private val delaySeconds: Double = 1.0) {

    /** Last state held steady for the full delay; `null` until baseline. */
    var stable: Boolean? = null
        private set

    private var candidate: Boolean? = null
    private var candidateSince = 0.0

    /**
     * Offer one reading. [nowSeconds] is a monotonic clock in seconds.
     * Returns non-null only when the baseline was just established or a
     * debounced transition fired.
     */
    fun update(present: Boolean, nowSeconds: Double): SignalDebounceUpdate? {
        if (candidate != present) {
            candidate = present
            candidateSince = nowSeconds
        }
        if (nowSeconds - candidateSince < delaySeconds || present == stable) return null
        val previous = stable
        stable = present
        return if (previous == null) {
            SignalDebounceUpdate(changed = false, baseline = true, stable = present)
        } else {
            SignalDebounceUpdate(changed = true, baseline = false, stable = present)
        }
    }

    /** Forgets the baseline (USB reconnect) — the next stable reading re-baselines. */
    fun reset() {
        candidate = null
        candidateSince = 0.0
        stable = null
    }
}
