package com.signal.receiver.ui.sender

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.25.06 (round-10, the "manage device eigula govir vabe dekho" round):
 * pins the ROLE-AWARE permission line. The field report (Manage Devices
 * screenshot, 2026-12-04) showed the owner's OWN controller phone
 * plastered with a ~13-key red "Needs on that phone" list of kid-role
 * capture permissions that are off BY DESIGN there.
 */
class PermHealthLineTest {

    /** Every capture-lane key false — the field screenshot's own phone. */
    private val allFalse: Map<String, Boolean> = mapOf(
        "notifications" to false,
        "overlay" to false,
        "battery" to false,
        "accessibility" to false,
        "usage" to false,
        "exactAlarms" to false,
        "camera" to false,
        "microphone" to false,
        "location" to false,
        "storage" to false,
        "phoneState" to false,
        "dnd" to false,
        "writeSettings" to false,
        "localNetwork" to false,
        "fullscreen" to false,
        "dataSaver" to false,
        "deviceAdmin" to false,
        "notifListener" to false,
        "callsSms" to false,
    )

    // ---- the field bug: a "full" (owner) phone must not shout kid-role noise

    @Test
    fun `owner phone with every kid-role grant off flags ONLY owner-role keys`() {
        val missing = PermHealthLine.missingKeys(allFalse, "full")
        // The owner role depends on notifications (flip alerts surface) and
        // exact alarms (the ~15-min presence heartbeat alarm) — nothing else.
        assertEquals(listOf("Notifications", "Exact alarms"), missing)
    }

    @Test
    fun `healthy owner phone flags nothing`() {
        val perm = mapOf(
            "notifications" to true,
            "exactAlarms" to true,
            // kid-role keys still off — by design on a controller phone:
            "camera" to false,
            "accessibility" to false,
            "location" to false,
        )
        assertEquals(emptyList<String>(), PermHealthLine.missingKeys(perm, "full"))
    }

    // ---- the protected phone keeps the FULL capture-lane list

    @Test
    fun `kid phone with everything off flags the full list`() {
        val missing = PermHealthLine.missingKeys(allFalse, "kid")
        // Every capture-lane key, the pre-round behavior exactly.
        assertEquals(
            listOf(
                "Notifications",
                "Display-over-apps",
                "Battery exemption",
                "Accessibility",
                "Usage access",
                "Exact alarms",
                "Camera",
                "Microphone",
                "Location",
                "Storage / All files",
                "Phone state",
                "Do Not Disturb access",
                "Modify system settings",
                "Local network",
                "Full-screen alerts",
                "Data saver on",
                "Device admin",
                "Notification access",
                "Calls & SMS",
            ),
            missing,
        )
    }

    // ---- absent keys are never a "revoked" lie (the v1.23.33 doctrine)

    @Test
    fun `absent keys mean not reported, not revoked`() {
        // An old build's heartbeat that simply LACKS the watchdog keys.
        val perm = mapOf("overlay" to false, "accessibility" to false)
        val missing = PermHealthLine.missingKeys(perm, "kid")
        assertEquals(listOf("Display-over-apps", "Accessibility"), missing)
    }

    @Test
    fun `null perm map is not the owner's problem either`() {
        // Old app version that reports nothing — the label renders nothing.
        assertEquals(emptyList<String>(), PermHealthLine.missingKeys(null, "kid"))
        assertEquals(emptyList<String>(), PermHealthLine.missingKeys(null, "full"))
    }

    // ---- the conservative default: unknown appType keeps the kid rules

    @Test
    fun `blank appType is judged by kid rules`() {
        // The capture-lane keys flag identically under a blank appType (a
        // missing appType must never HIDE a real warning). The three
        // kid-only keys stay gated separately below — the v1.19.0 gate
        // held even before this round.
        val base = allFalse - setOf("deviceAdmin", "notifListener", "callsSms")
        assertEquals(
            PermHealthLine.missingKeys(base, "kid"),
            PermHealthLine.missingKeys(base, null),
        )
        // ...and on a "full" phone the same map reduces to the owner-role
        // keys only (the field screenshot's red list collapses to what the
        // owner role can actually act on).
        assertEquals(
            listOf("Notifications", "Exact alarms"),
            PermHealthLine.missingKeys(base, "full"),
        )
    }

    @Test
    fun `kid-only keys keep their kid gate on blank appType`() {
        // deviceAdmin/notifListener/callsSms flag ONLY on an explicit
        // "kid" row (the v1.19.0 gate, preserved).
        val missing = PermHealthLine.missingKeys(
            mapOf(
                "deviceAdmin" to false,
                "notifListener" to false,
                "callsSms" to false,
            ),
            null,
        )
        assertEquals(emptyList<String>(), missing)
    }
}
