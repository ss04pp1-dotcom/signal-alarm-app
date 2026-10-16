package com.signal.receiver.util

/**
 * Compile-time marker for the "kid" (sold-device) build flavor.
 *
 * Devices that were sold / handed over run this variant. Behavior:
 *  - Onboarding (permission grants) is the ONLY interactive UI.
 *  - No Sender / History / Settings screens exist.
 *  - Alarms ring through the alarm stream but are surfaced ONLY as a
 *    notification with a STOP action — never the full-screen overlay.
 *  - Message-only signals and permission warnings stay completely silent.
 *  - Silent commands (snapshot / screenshot / audio / location) must not
 *    disturb the holder's use of the phone in any way.
 */
object AppMode {
    const val KID = true
    const val APP_TYPE = "kid"
}
