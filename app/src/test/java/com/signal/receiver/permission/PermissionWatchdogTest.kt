package com.signal.receiver.permission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.23.93 — the PURE halves of the PERMISSION WATCHDOG (owner request:
 * "kono permission off hole jeno Notification day owner ke je ei phone er
 * ei permission off hoye gelo"): the flip diff, the recovery verdict, and
 * the prefs codec. The Android halves (fullMap, beginPass/commitLast) read
 * PackageManager/Settings and stay covered by the compile + the field.
 */
class PermissionWatchdogTest {

    // ----------------------------------------------------------- flips

    @Test
    fun `a grant flipping true to false is a flip`() {
        val old = mapOf("camera" to true, "microphone" to true)
        val new = mapOf("camera" to false, "microphone" to true)
        assertEquals(setOf("camera"), PermissionWatchdog.computeFlips(old, new))
    }

    @Test
    fun `multiple simultaneous flips are all reported`() {
        val old = mapOf("camera" to true, "microphone" to true, "location" to true)
        val new = mapOf("camera" to false, "microphone" to false, "location" to true)
        assertEquals(setOf("camera", "microphone"), PermissionWatchdog.computeFlips(old, new))
    }

    @Test
    fun `false staying false is NOT a flip`() {
        // The steady state of a long-missing grant must not re-alert every
        // heartbeat — only the TRANSITION alerts.
        val old = mapOf("camera" to false)
        val new = mapOf("camera" to false)
        assertTrue(PermissionWatchdog.computeFlips(old, new).isEmpty())
    }

    @Test
    fun `a grant turning back ON is not a flip`() {
        val old = mapOf("camera" to false)
        val new = mapOf("camera" to true)
        assertTrue(PermissionWatchdog.computeFlips(old, new).isEmpty())
    }

    @Test
    fun `a key absent from the old map is not a flip even when false`() {
        // An app update that starts reporting a NEW grant key (or a prefs
        // wipe) must not cry wolf — same present-false discipline as the
        // owner-side label (absent = not reported).
        val old = mapOf("camera" to true)
        val new = mapOf("camera" to true, "writeSettings" to false)
        assertTrue(PermissionWatchdog.computeFlips(old, new).isEmpty())
    }

    @Test
    fun `first run with no stored map reports no flips`() {
        val new = mapOf("camera" to false, "microphone" to false)
        assertTrue(PermissionWatchdog.computeFlips(null, new).isEmpty())
    }

    // --------------------------------------------------------- verdicts

    @Test
    fun `a flip produces an alerting verdict with the flipped keys`() {
        val old = mapOf("camera" to true, "microphone" to true)
        val new = mapOf("camera" to false, "microphone" to true)
        val v = PermissionWatchdog.verdictOf(old, new, "")
        assertTrue(v.changed)
        assertTrue(v.alertKeys.contains("camera"))
        assertFalse(v.recovered)
    }

    @Test
    fun `steady state produces an empty verdict`() {
        val same = mapOf("camera" to true, "microphone" to false)
        val v = PermissionWatchdog.verdictOf(same, same, "microphone")
        assertFalse(v.changed)
        assertTrue(v.alertKeys.isEmpty())
        // microphone is still off — not recovered
        assertFalse(v.recovered)
    }

    @Test
    fun `full recovery after an alert produces the recovered verdict`() {
        val old = mapOf("camera" to false, "microphone" to false)
        val new = mapOf("camera" to true, "microphone" to true)
        val v = PermissionWatchdog.verdictOf(old, new, "camera,microphone")
        assertTrue(v.changed)
        assertTrue(v.recovered)
        assertTrue(v.alertKeys.isEmpty())
    }

    @Test
    fun `partial recovery is NOT the recovered verdict`() {
        // Only camera came back; microphone is still off — the alert is
        // not over, and the steady-state perm map tells the owner which
        // one is still missing.
        val old = mapOf("camera" to false, "microphone" to false)
        val new = mapOf("camera" to true, "microphone" to false)
        val v = PermissionWatchdog.verdictOf(old, new, "camera,microphone")
        assertFalse(v.recovered)
    }

    @Test
    fun `recovery without a previous alert is nothing`() {
        val old = mapOf("camera" to true)
        val new = mapOf("camera" to true)
        val v = PermissionWatchdog.verdictOf(old, new, "")
        assertFalse(v.changed)
    }

    @Test
    fun `a NEW flip while an old alert is still open wins over recovery`() {
        // camera recovered but microphone just flipped OFF in the same
        // pass — the NEW off event must alert (recovery can wait).
        val old = mapOf("camera" to false, "microphone" to true)
        val new = mapOf("camera" to true, "microphone" to false)
        val v = PermissionWatchdog.verdictOf(old, new, "camera")
        assertTrue(v.changed)
        assertEquals(listOf("microphone"), v.alertKeys)
        assertFalse(v.recovered)
    }

    @Test
    fun `alert keys are sorted and capped at 12`() {
        val old = (1..20).associate { "perm$it" to true }
        val new = (1..20).associate { "perm$it" to false }
        val v = PermissionWatchdog.verdictOf(old, new, "")
        assertEquals(12, v.alertKeys.size)
        assertEquals(v.alertKeys.sorted(), v.alertKeys)
    }

    // ------------------------------------------------------------ codec

    @Test
    fun `map codec round trips`() {
        val m = mapOf("camera" to true, "microphone" to false, "location" to true)
        assertEquals(m, PermissionWatchdog.parseMap(PermissionWatchdog.encodeMap(m)))
    }

    @Test
    fun `parseMap tolerates garbage`() {
        assertNull(PermissionWatchdog.parseMap(null))
        assertNull(PermissionWatchdog.parseMap(""))
        assertTrue(
            PermissionWatchdog.parseMap("garbage-without-equals").let { it == null || it.isEmpty() }
        )
    }

    @Test
    fun `parseMap handles spacing noise`() {
        val m = PermissionWatchdog.parseMap(" camera = true , microphone = false ")
        assertEquals(mapOf("camera" to true, "microphone" to false), m)
    }

    @Test
    fun `encodeMap is sorted for stable diffs`() {
        val out = PermissionWatchdog.encodeMap(
            linkedMapOf("zeta" to true, "alpha" to false)
        )
        assertEquals("alpha=false,zeta=true", out)
    }

    // ------------------------------------------------------- vocabulary

    @Test
    fun `every wire key has a human name`() {
        listOf(
            PermissionWatchdog.KEY_CAMERA,
            PermissionWatchdog.KEY_MICROPHONE,
            PermissionWatchdog.KEY_LOCATION,
            PermissionWatchdog.KEY_STORAGE,
            PermissionWatchdog.KEY_PHONE_STATE,
            PermissionWatchdog.KEY_NOTIFICATIONS,
            PermissionWatchdog.KEY_OVERLAY,
            PermissionWatchdog.KEY_BATTERY,
            PermissionWatchdog.KEY_USAGE,
            PermissionWatchdog.KEY_ACCESSIBILITY,
            PermissionWatchdog.KEY_EXACT_ALARMS,
            PermissionWatchdog.KEY_DATA_SAVER,
            PermissionWatchdog.KEY_DEVICE_ADMIN,
            PermissionWatchdog.KEY_NOTIF_LISTENER,
            PermissionWatchdog.KEY_CALLS_SMS,
            PermissionWatchdog.KEY_DND,
            PermissionWatchdog.KEY_WRITE_SETTINGS,
            PermissionWatchdog.KEY_LOCAL_NETWORK,
            PermissionWatchdog.KEY_FULLSCREEN,
        ).forEach { key ->
            assertTrue(
                "$key must have a human name",
                PermissionWatchdog.HUMAN_NAMES.containsKey(key),
            )
        }
    }

    @Test
    fun `an unknown key falls back to its raw name`() {
        assertEquals("someFutureKey", PermissionWatchdog.humanName("someFutureKey"))
    }
}
