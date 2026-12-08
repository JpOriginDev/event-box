package com.ogmediaapps.eventbox

import com.ogmediaapps.eventbox.data.OGEventBoxRepository
import com.ogmediaapps.eventbox.model.OGEventBoxComponent
import com.ogmediaapps.eventbox.model.OGEventBoxShakeSensitivity
import com.ogmediaapps.eventbox.sensor.OGEventBoxShakeAlgorithm
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class OGEventBoxShakeTest {

    @Before
    @After
    fun restoreDefaults() {
        OGEventBoxLog.setShakeEnabled(false)
        OGEventBoxRepository.setActiveForTest(false)
    }

    // ---------------------------------------------------------------------------------------------
    // Detection algorithm (synthetic samples at 50 Hz)
    // ---------------------------------------------------------------------------------------------

    private val stepNs = 20_000_000L // 20 ms, SENSOR_DELAY_GAME

    /** Feeds [count] samples starting at [startNs]; returns how many shakes were reported. */
    private fun OGEventBoxShakeAlgorithm.feed(
        startNs: Long,
        count: Int,
        sample: (Int) -> Float,
    ): Int {
        var shakes = 0
        for (i in 0 until count) {
            // Put the whole magnitude on one axis; the algorithm only looks at the magnitude.
            if (onSample(startNs + i * stepNs, sample(i), 0f, 0f)) shakes++
        }
        return shakes
    }

    /** A vigorous shake: 2 g pushes that change direction every 60 ms. */
    private fun backAndForth(i: Int): Float = if ((i / 3) % 2 == 0) 20f else -20f

    @Test
    fun restingPhoneNeverShakes() {
        val algorithm = OGEventBoxShakeAlgorithm()
        assertEquals(0, algorithm.feed(0L, 500) { 9.81f })
    }

    @Test
    fun walkingLikeBumpsDoNotShake() {
        val algorithm = OGEventBoxShakeAlgorithm()
        // A strong step every 0.5 s (one sample over the threshold out of 25).
        assertEquals(0, algorithm.feed(0L, 500) { i -> if (i % 25 == 0) 20f else 9.81f })
    }

    @Test
    fun singleDropOrTapDoesNotShake() {
        val algorithm = OGEventBoxShakeAlgorithm()
        // About 100 ms of high readings, then rest: too short to fill the 250 ms window.
        assertEquals(0, algorithm.feed(0L, 100) { i -> if (i in 10..14) 25f else 9.81f })
    }

    @Test
    fun sustainedShakeIsReportedOnce() {
        val algorithm = OGEventBoxShakeAlgorithm()
        // 0.4 s of vigorous shaking, alternating direction.
        assertEquals(1, algorithm.feed(0L, 20) { i -> if (i % 2 == 0) 20f else -20f })
    }

    @Test
    fun longShakeCountsOnlyOnce() {
        val algorithm = OGEventBoxShakeAlgorithm()
        // Three seconds of continuous shaking must not show and then hide the box.
        assertEquals(1, algorithm.feed(0L, 150, ::backAndForth))
    }

    @Test
    fun secondShakeAfterCalmPauseIsReported() {
        val algorithm = OGEventBoxShakeAlgorithm()
        var t = 0L
        assertEquals(1, algorithm.feed(t, 20, ::backAndForth))
        t += 20 * stepNs
        assertEquals(0, algorithm.feed(t, 60) { 9.81f }) // 1.2 s calm, longer than the cooldown
        t += 60 * stepNs
        assertEquals(1, algorithm.feed(t, 30, ::backAndForth))
    }

    @Test
    fun secondShakeInsideCooldownIsIgnored() {
        val algorithm = OGEventBoxShakeAlgorithm()
        var t = 0L
        assertEquals(1, algorithm.feed(t, 20, ::backAndForth))
        t += 20 * stepNs
        assertEquals(0, algorithm.feed(t, 15) { 9.81f }) // only 0.3 s calm
        t += 15 * stepNs
        assertEquals(0, algorithm.feed(t, 20, ::backAndForth))
    }

    @Test
    fun resetForgetsTheCooldown() {
        val algorithm = OGEventBoxShakeAlgorithm()
        assertEquals(1, algorithm.feed(0L, 20, ::backAndForth))
        algorithm.reset()
        assertEquals(1, algorithm.feed(20 * stepNs, 20, ::backAndForth))
    }

    @Test
    fun manySamplesNeverOverflowTheWindow() {
        val algorithm = OGEventBoxShakeAlgorithm()
        // 0.5 ms apart: 500 samples arrive before the 250 ms window fills, more than the buffer holds.
        var shakes = 0
        for (i in 0 until 4000) {
            val push = if ((i / 120) % 2 == 0) 20f else -20f // direction changes every 60 ms
            if (algorithm.onSample(i * 500_000L, push, 0f, 0f)) shakes++
        }
        assertEquals(1, shakes)
    }

    @Test
    fun strongPushInOneDirectionIsNotAShake() {
        val algorithm = OGEventBoxShakeAlgorithm()
        // A car turning or a phone swung one way: strong, but never back and forth.
        assertEquals(0, algorithm.feed(0L, 150) { 20f })
    }

    @Test
    fun chopThereAndBackIsNotAShake() {
        val algorithm = OGEventBoxShakeAlgorithm()
        // One push and its stop: a single change of direction.
        assertEquals(0, algorithm.feed(0L, 100) { i -> if (i < 10) 20f else if (i < 20) -20f else 9.81f })
    }

    @Test
    fun sensitivityChangesTheThreshold() {
        // 1.3 g pushes: enough for LIGHT and MEDIUM (11 and 13 m/s²), not for HARD (15).
        val gentle = { i: Int -> if ((i / 3) % 2 == 0) 14f else -14f }
        for (sensitivity in OGEventBoxShakeSensitivity.values()) {
            val algorithm = OGEventBoxShakeAlgorithm(thresholdMs2 = sensitivity.thresholdMs2)
            val expected = if (sensitivity == OGEventBoxShakeSensitivity.HARD) 0 else 1
            assertEquals(sensitivity.name, expected, algorithm.feed(0L, 20, gentle))
        }
    }

    @Test
    fun thresholdCanChangeWhileListening() {
        val algorithm = OGEventBoxShakeAlgorithm()
        val gentle = { i: Int -> if ((i / 3) % 2 == 0) 12f else -12f }
        assertEquals(0, algorithm.feed(0L, 20, gentle))
        algorithm.thresholdMs2 = OGEventBoxShakeSensitivity.LIGHT.thresholdMs2
        assertEquals(1, algorithm.feed(20 * stepNs, 20, gentle))
    }

    // ---------------------------------------------------------------------------------------------
    // Options
    // ---------------------------------------------------------------------------------------------

    @Test
    fun shakeIsOffByDefault() {
        assertFalse(OGEventBoxLog.isShakeEnabled())
        assertFalse(OGEventBoxLog.isCanShakeDisabled())
        assertEquals(OGEventBoxShakeSensitivity.MEDIUM, OGEventBoxLog.getShakeSensitivity())
    }

    @Test
    fun setShakeEnabledWithSensitivity() {
        OGEventBoxLog.setShakeEnabled(
            enabled = true,
            canShakeDisabled = true,
            sensitivity = OGEventBoxShakeSensitivity.HARD,
        )
        assertEquals(OGEventBoxShakeSensitivity.HARD, OGEventBoxLog.getShakeSensitivity())
        // Leaving it out goes back to the default.
        OGEventBoxLog.setShakeEnabled(true)
        assertEquals(OGEventBoxShakeSensitivity.MEDIUM, OGEventBoxLog.getShakeSensitivity())
    }

    @Test
    fun setShakeEnabledWithOneParameterShowsOnly() {
        OGEventBoxLog.setShakeEnabled(true)
        assertTrue(OGEventBoxLog.isShakeEnabled())
        assertFalse(OGEventBoxLog.isCanShakeDisabled())
    }

    @Test
    fun setShakeEnabledWithBothParameters() {
        OGEventBoxLog.setShakeEnabled(enabled = true, canShakeDisabled = true)
        assertTrue(OGEventBoxLog.isShakeEnabled())
        assertTrue(OGEventBoxLog.isCanShakeDisabled())
    }

    @Test
    fun canShakeDisabledIsIgnoredWhileShakeIsOff() {
        OGEventBoxLog.setShakeEnabled(enabled = false, canShakeDisabled = true, canShakeEndSession = true)
        assertFalse(OGEventBoxLog.isShakeEnabled())
        assertFalse(OGEventBoxLog.isCanShakeDisabled())
        assertFalse(OGEventBoxLog.isCanShakeEndSession())
    }

    @Test
    fun canShakeEndSessionIsOffByDefaultAndCanBeSet() {
        OGEventBoxLog.setShakeEnabled(enabled = true, canShakeDisabled = true)
        assertFalse(OGEventBoxLog.isCanShakeEndSession())
        OGEventBoxLog.setShakeEnabled(enabled = true, canShakeEndSession = true)
        assertTrue(OGEventBoxLog.isCanShakeEndSession())
        assertFalse(OGEventBoxLog.isCanShakeDisabled())
    }

    // ---------------------------------------------------------------------------------------------
    // Header switch
    // ---------------------------------------------------------------------------------------------

    @Test
    fun shakeButtonIsAComponentShownByDefault() {
        assertTrue(OGEventBoxLog.isComponentVisible(OGEventBoxComponent.SHAKE_BUTTON))
        OGEventBoxLog.setComponentVisible(OGEventBoxComponent.SHAKE_BUTTON, false)
        assertFalse(OGEventBoxLog.isComponentVisible(OGEventBoxComponent.SHAKE_BUTTON))
        OGEventBoxLog.setComponentVisible(OGEventBoxComponent.SHAKE_BUTTON, true)
    }

    @Test
    fun testerShakeOffLastsOneSession() {
        OGEventBoxRepository.setActiveForTest(true)
        OGEventBoxRepository.shakeOffByTester = true
        OGEventBoxRepository.setActiveForTest(false)
        // A tester who turned shake off can never lock themselves out of the next session.
        assertFalse(OGEventBoxRepository.shakeOffByTester)
    }

    @Test
    fun testerShakeOffDoesNotChangeTheHostSetting() {
        OGEventBoxLog.setShakeEnabled(true)
        OGEventBoxRepository.shakeOffByTester = true
        assertTrue(OGEventBoxLog.isShakeEnabled())
        OGEventBoxRepository.shakeOffByTester = false
    }

    // ---------------------------------------------------------------------------------------------
    // Hidden state
    // ---------------------------------------------------------------------------------------------

    @Test
    fun hideDoesNothingWithoutASession() {
        OGEventBoxLog.hide()
        assertFalse(OGEventBoxLog.isHidden)
    }

    @Test
    fun hideKeepsTheSessionAndKeepsRecording() {
        OGEventBoxRepository.setActiveForTest(true)
        OGEventBoxLog.clear()
        OGEventBoxLog.hide()

        assertTrue(OGEventBoxLog.isHidden)
        assertTrue(OGEventBoxLog.isHiddenFlow.value)
        assertTrue(OGEventBoxLog.isActive)

        OGEventBoxLog.log("logged_while_hidden")
        assertEquals("logged_while_hidden", OGEventBoxLog.events.value.last().name)
        OGEventBoxLog.clear()
    }

    @Test
    fun showBringsBackAHiddenBox() {
        OGEventBoxRepository.setActiveForTest(true)
        OGEventBoxLog.hide()
        assertTrue(OGEventBoxRepository.setHidden(false))
        assertFalse(OGEventBoxLog.isHidden)
        // Already visible: nothing changes.
        assertFalse(OGEventBoxRepository.setHidden(false))
    }

    @Test
    fun endingTheSessionClearsHidden() {
        OGEventBoxRepository.setActiveForTest(true)
        OGEventBoxLog.hide()
        OGEventBoxRepository.setActiveForTest(false)
        assertFalse(OGEventBoxLog.isHidden)
    }
}
