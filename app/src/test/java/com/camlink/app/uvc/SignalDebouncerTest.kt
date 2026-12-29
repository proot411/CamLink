package com.camlink.app.uvc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Mirrors the watcher tests in ms2109-d7-hdmi-led/test_hdmi_keys.py:
 * initial-state suppression, present/absent mapping, noise rejection and
 * silent re-baselining after a USB reconnect.
 */
class SignalDebouncerTest {

    private val delay = 1.0

    @Test
    fun `first stable reading is a silent baseline even when absent`() {
        val d = SignalDebouncer(delay)
        var now = 0.0
        // Absent from the first poll: still baseline, never an event.
        assertNull(d.update(present = false, nowSeconds = now))
        now += 1.2
        val update = d.update(present = false, nowSeconds = now)
        assertNotNull(update)
        assertTrue(update!!.baseline)
        assertFalse(update.changed)
        assertFalse(update.stable)
    }

    @Test
    fun `baseline present establishes the reference state`() {
        val d = SignalDebouncer(delay)
        var now = 0.0
        assertNull(d.update(present = true, nowSeconds = now))
        now += 1.2
        val update = d.update(present = true, nowSeconds = now)
        assertNotNull(update)
        assertTrue(update!!.baseline)
        assertFalse(update.changed)
        assertTrue(update.stable)
    }

    @Test
    fun `debounced transition fires exactly once`() {
        val d = SignalDebouncer(delay)
        var now = 0.0
        // Baseline: present.
        d.update(present = true, nowSeconds = now)
        now += 1.2
        d.update(present = true, nowSeconds = now) // baseline commits here

        // Signal drops and holds.
        now += 0.2
        assertNull(d.update(present = false, nowSeconds = now)) // candidate only
        now += 0.5
        assertNull(d.update(present = false, nowSeconds = now)) // still < delay
        now += 0.6
        val fired = d.update(present = false, nowSeconds = now) // 1.1s stable
        assertNotNull(fired)
        assertTrue(fired!!.changed)
        assertFalse(fired.baseline)
        assertFalse(fired.stable)

        // The same state never re-fires.
        now += 0.2
        assertNull(d.update(present = false, nowSeconds = now))
        now += 1.0
        assertNull(d.update(present = false, nowSeconds = now))
    }

    @Test
    fun `noise shorter than the delay is rejected`() {
        val d = SignalDebouncer(delay)
        var now = 0.0
        d.update(present = true, nowSeconds = now)
        now += 1.2
        d.update(present = true, nowSeconds = now) // baseline present

        now += 0.2
        assertNull(d.update(present = false, nowSeconds = now)) // blip starts
        now += 0.4
        assertNull(d.update(present = true, nowSeconds = now)) // blip ends <1s later

        // The candidate reset means even after another full second of
        // absent, the debounce clock started over at the last flip.
        now += 0.3
        assertNull(d.update(present = false, nowSeconds = now)) // 0.3s since flip
        now += 1.0
        val fired = d.update(present = false, nowSeconds = now) // 1.3s stable
        assertNotNull(fired)
        assertTrue(fired!!.changed)
    }

    @Test
    fun `reconnect re-baselines silently`() {
        val d = SignalDebouncer(delay)
        var now = 0.0
        d.update(present = true, nowSeconds = now)
        now += 1.2
        d.update(present = true, nowSeconds = now)

        d.reset() // USB dropped and came back

        assertNull(d.update(present = false, nowSeconds = now))
        now += 1.2
        val update = d.update(present = false, nowSeconds = now)
        assertNotNull(update)
        assertTrue(update!!.baseline) // silent — not a transition
        assertFalse(update.changed)
        assertFalse(update.stable)
        assertEquals(false, d.stable)
    }

    @Test
    fun `absent baseline then present fires a transition`() {
        val d = SignalDebouncer(delay)
        var now = 0.0
        d.update(present = false, nowSeconds = now)
        now += 1.2
        d.update(present = false, nowSeconds = now) // baseline absent

        now += 0.2
        assertNull(d.update(present = true, nowSeconds = now))
        now += 1.1
        val fired = d.update(present = true, nowSeconds = now)
        assertNotNull(fired)
        assertTrue(fired!!.changed)
        assertTrue(fired.stable)
    }
}
