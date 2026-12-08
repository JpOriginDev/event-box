package com.ogmediaapps.eventbox.sensor

/**
 * Decides from raw accelerometer samples whether the phone is being shaken. Pure Kotlin with no
 * Android types, so it can be unit-tested with made-up samples.
 *
 * Two tests must both pass inside a window of [MIN_WINDOW_NS]..[MAX_WINDOW_NS]:
 *
 * 1. **Strength** (as Square's archived seismic library does): a sample counts as "accelerating"
 *    when its magnitude, gravity included, is above [thresholdMs2], and at least 3/4 of the samples
 *    in the window must be accelerating. Holding the phone still reads about 9.8 m/s², so a bump, a
 *    tap or a step does not fill the window.
 * 2. **Back and forth** (as React Native's detector does): the motion must change direction at
 *    least [MIN_REVERSALS] times, i.e. three strong pushes in alternating directions. A drop, a
 *    chop, a car turning or a phone swung in one direction pushes one way (and stops once), so it
 *    is not a shake. Direction comes from the sample minus a slowly following gravity estimate.
 *
 * After a shake, nothing more is reported until the phone has been calm for [cooldownNs]. One long
 * shake therefore counts once and cannot show and then hide the box again.
 *
 * No allocation per sample: the window lives in fixed arrays. Samples closer than
 * [MIN_SAMPLE_INTERVAL_NS] to the previous one are skipped, so a sensor that runs faster than
 * requested cannot overflow the window before it spans 0.25 s.
 */
internal class OGEventBoxShakeAlgorithm(
    thresholdMs2: Float = THRESHOLD_MEDIUM,
    private val cooldownNs: Long = COOLDOWN_NS,
) {
    /** m/s², gravity included. Can change while listening; applies from the next sample. */
    var thresholdMs2: Float = thresholdMs2
        set(value) {
            field = value
            thresholdSquared = value * value
        }

    private var thresholdSquared = thresholdMs2 * thresholdMs2

    private val times = LongArray(CAPACITY)
    private val accelerating = BooleanArray(CAPACITY)
    private val reversal = BooleanArray(CAPACITY)
    private var oldest = 0
    private var size = 0
    private var acceleratingCount = 0
    private var reversalCount = 0

    /** Gravity estimate (low-pass of the raw samples). */
    private var gravityX = 0f
    private var gravityY = 0f
    private var gravityZ = 0f
    private var hasGravity = false

    /** Direction of the last accelerating sample, gravity removed. */
    private var lastPushX = 0f
    private var lastPushY = 0f
    private var lastPushZ = 0f
    private var hasLastPush = false

    /** Time of the last shake, or of the last shake-like window during the cooldown. */
    private var lastShakeNs = NO_SHAKE

    /**
     * Adds one sample, with its monotonic [timestampNs] (the sensor event's timestamp), and returns
     * true when it completes a new shake.
     */
    fun onSample(timestampNs: Long, x: Float, y: Float, z: Float): Boolean {
        if (size > 0 && timestampNs - newestNs < MIN_SAMPLE_INTERVAL_NS) return false

        if (hasGravity) {
            gravityX = GRAVITY_ALPHA * gravityX + (1 - GRAVITY_ALPHA) * x
            gravityY = GRAVITY_ALPHA * gravityY + (1 - GRAVITY_ALPHA) * y
            gravityZ = GRAVITY_ALPHA * gravityZ + (1 - GRAVITY_ALPHA) * z
        } else {
            gravityX = x; gravityY = y; gravityZ = z
            hasGravity = true
        }

        val isAccelerating = x * x + y * y + z * z > thresholdSquared
        var isReversal = false
        if (isAccelerating) {
            val pushX = x - gravityX
            val pushY = y - gravityY
            val pushZ = z - gravityZ
            if (hasLastPush) {
                isReversal = pushX * lastPushX + pushY * lastPushY + pushZ * lastPushZ < 0f
            }
            lastPushX = pushX; lastPushY = pushY; lastPushZ = pushZ
            hasLastPush = true
        }

        add(timestampNs, isAccelerating, isReversal)
        dropOlderThan(timestampNs - MAX_WINDOW_NS)
        if (!isShaking(timestampNs)) return false
        clearWindow()
        val calmLongEnough = lastShakeNs == NO_SHAKE || timestampNs - lastShakeNs >= cooldownNs
        // Still shaking within the cooldown: count it as the same shake and keep the cooldown going.
        lastShakeNs = timestampNs
        return calmLongEnough
    }

    /** Forgets everything, for example when the listener starts again. */
    fun reset() {
        clearWindow()
        hasGravity = false
        lastShakeNs = NO_SHAKE
    }

    private val newestNs: Long get() = times[(oldest + size - 1) % CAPACITY]

    private fun isShaking(nowNs: Long): Boolean =
        size >= MIN_SAMPLES &&
            nowNs - times[oldest] >= MIN_WINDOW_NS &&
            acceleratingCount >= (size shr 1) + (size shr 2) &&
            reversalCount >= MIN_REVERSALS

    private fun add(timestampNs: Long, isAccelerating: Boolean, isReversal: Boolean) {
        if (size == CAPACITY) removeOldest()
        val slot = (oldest + size) % CAPACITY
        times[slot] = timestampNs
        accelerating[slot] = isAccelerating
        reversal[slot] = isReversal
        size++
        if (isAccelerating) acceleratingCount++
        if (isReversal) reversalCount++
    }

    private fun dropOlderThan(cutoffNs: Long) {
        // Keep at least the newest samples needed for a decision, as seismic does.
        while (size >= MIN_SAMPLES && times[oldest] < cutoffNs) removeOldest()
    }

    private fun removeOldest() {
        if (accelerating[oldest]) acceleratingCount--
        if (reversal[oldest]) reversalCount--
        oldest = (oldest + 1) % CAPACITY
        size--
    }

    private fun clearWindow() {
        oldest = 0
        size = 0
        acceleratingCount = 0
        reversalCount = 0
        hasLastPush = false
    }

    companion object {
        /** m/s², gravity included. See `OGEventBoxShakeSensitivity` for the presets. */
        const val THRESHOLD_MEDIUM = 13f
        const val MIN_WINDOW_NS = 250_000_000L
        const val MAX_WINDOW_NS = 500_000_000L
        const val COOLDOWN_NS = 1_000_000_000L
        const val MIN_SAMPLES = 4

        /** Changes of direction needed in the window: three pushes, back and forth. */
        const val MIN_REVERSALS = 2

        /** At most 200 samples per second are used. */
        const val MIN_SAMPLE_INTERVAL_NS = 5_000_000L

        /** How slowly the gravity estimate follows the samples (about 0.2 s at 50 Hz). */
        private const val GRAVITY_ALPHA = 0.9f

        /** More than the 0.5 s window can hold at 200 samples per second. */
        private const val CAPACITY = 128
        private const val NO_SHAKE = Long.MIN_VALUE
    }
}
