package com.signal.receiver.util

/**
 * Compile-time marker for the "kid" (sold-device) build flavor.
 *
 * Devices that were sold / handed over run this variant. Behavior:
 *  - Onboarding (permission grants) is the ONLY interactive UI.
 *  - No Sender / History / Settings screens exist.
 *  - Alarms ring through the alarm stream and, since v1.22.26, bring up a
 *    full-screen STOP activity while ringing (the kid can silence the
 *    siren on-device; no snooze) — plus the notification with a STOP
 *    action on Android <= 12 where notifications need no permission.
 *    The siren also self-stops after 5 minutes (ALARM_AUTO_STOP_MS).
 *  - Message-only signals and permission warnings stay completely silent.
 *  - Silent commands (snapshot / screenshot / audio / location) must not
 *    disturb the holder's use of the phone in any way.
 */
object AppMode {
    const val KID = true
    const val APP_TYPE = "kid"
}
