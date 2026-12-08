package com.ogmediaapps.eventbox.model

/**
 * How hard the phone must be shaken before Event Box reacts (see `OGEventBoxLog.setShakeEnabled`).
 * The values are the accelerometer magnitude, gravity included, that counts as shaking; holding
 * the phone still reads about 9.8 m/s².
 */
enum class OGEventBoxShakeSensitivity(internal val thresholdMs2: Float) {
    /** A light shake is enough (11 m/s²). Good for emulators or testers who cannot shake hard. */
    LIGHT(11f),

    /** A normal, deliberate shake (13 m/s²). This is the default. */
    MEDIUM(13f),

    /** Only a hard shake (15 m/s²). Use it if walking or riding in a car sets the box off. */
    HARD(15f),
}
