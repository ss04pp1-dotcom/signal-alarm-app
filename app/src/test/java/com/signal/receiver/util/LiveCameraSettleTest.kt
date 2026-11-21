package com.signal.receiver.util

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * v1.23.92 (the "network full but photo never arrived" field fix) —
 * pins the manufacturer-aware settle delay before the camera HAL is
 * rebound after a just-stopped live video / realtime camera session.
 *
 * The prior flat 1_200L raced the HAL teardown on Huawei/Xiaomi ROMs and
 * silently dropped the front photo's first bind attempt — exactly the
 * signature of the owner's field report ("network full tarporo screenshot
 * akbar ashleu photo ashse na"). The screenshot lane is unaffected by
 * construction: it never touches the camera HAL (AccessibilityService.
 * takeScreenshot does not go through ProcessCameraProvider).
 *
 * Boundary cases the field cares about — Huawei, Honor, HarmonyOS,
 * Xiaomi, Redmi, POCOPHONE, the case-folded spelling of each, and the
 * 1.2 s default for everyone else (Samsung, Google, Oppo, Vivo, Realme,
 * Asus, Motorola, etc.).
 */
class LiveCameraSettleTest {

    // ---------------------------------------------------------- Huawei family

    @Test fun `Huawei maps to the 3_000 ms settle`() {
        assertEquals(3_000L, PhotoUploadPlanner.liveCameraSettleMs("Huawei", "HUAWEI"))
    }

    @Test fun `Honor maps to the 3_000 ms settle`() {
        assertEquals(3_000L, PhotoUploadPlanner.liveCameraSettleMs("HONOR", "Honor"))
    }

    @Test fun `HarmonyOS brand maps to the 3_000 ms settle`() {
        assertEquals(3_000L, PhotoUploadPlanner.liveCameraSettleMs("Huawei", "harmonyos"))
    }

    @Test fun `lowercase huawei maps to 3_000 ms`() {
        assertEquals(3_000L, PhotoUploadPlanner.liveCameraSettleMs("huawei", "huawei"))
    }

    // ---------------------------------------------------------- Xiaomi family

    @Test fun `Xiaomi maps to the 2_500 ms settle`() {
        assertEquals(2_500L, PhotoUploadPlanner.liveCameraSettleMs("Xiaomi", "Xiaomi"))
    }

    @Test fun `Redmi brand maps to the 2_500 ms settle`() {
        assertEquals(2_500L, PhotoUploadPlanner.liveCameraSettleMs("Xiaomi", "Redmi"))
    }

    @Test fun `POCO brand maps to the 2_500 ms settle`() {
        assertEquals(2_500L, PhotoUploadPlanner.liveCameraSettleMs("Xiaomi", "POCO"))
    }

    @Test fun `lowercase xiaomi maps to 2_500 ms`() {
        assertEquals(2_500L, PhotoUploadPlanner.liveCameraSettleMs("xiaomi", "redmi"))
    }

    // ---------------------------------------------------------- everyone else

    @Test fun `Samsung maps to the 1_200 ms default`() {
        assertEquals(1_200L, PhotoUploadPlanner.liveCameraSettleMs("samsung", "samsung"))
    }

    @Test fun `Google Pixel maps to the 1_200 ms default`() {
        assertEquals(1_200L, PhotoUploadPlanner.liveCameraSettleMs("Google", "google"))
    }

    @Test fun `Oppo maps to the 1_200 ms default`() {
        assertEquals(1_200L, PhotoUploadPlanner.liveCameraSettleMs("OPPO", "Oppo"))
    }

    @Test fun `Vivo maps to the 1_200 ms default`() {
        assertEquals(1_200L, PhotoUploadPlanner.liveCameraSettleMs("vivo", "vivo"))
    }

    @Test fun `Realme maps to the 1_200 ms default`() {
        assertEquals(1_200L, PhotoUploadPlanner.liveCameraSettleMs("Realme", "realme"))
    }

    // ---------------------------------------------------------- null / blank

    @Test fun `null manufacturer maps to the 1_200 ms default`() {
        assertEquals(1_200L, PhotoUploadPlanner.liveCameraSettleMs(null, null))
    }

    @Test fun `blank manufacturer maps to the 1_200 ms default`() {
        assertEquals(1_200L, PhotoUploadPlanner.liveCameraSettleMs("", ""))
    }

    @Test fun `unknown manufacturer maps to the 1_200 ms default`() {
        assertEquals(1_200L, PhotoUploadPlanner.liveCameraSettleMs("UnknownMaker", "unknownbrand"))
    }

    // ---------------------------------------------------------- partial-match robustness

    @Test fun `huawei substring in mixed-case manufacturer maps to 3_000 ms`() {
        assertEquals(3_000L, PhotoUploadPlanner.liveCameraSettleMs("HUAWEI Technologies Co", "HUAWEI"))
    }

    @Test fun `honor substring maps to 3_000 ms even with full corporate name`() {
        assertEquals(3_000L, PhotoUploadPlanner.liveCameraSettleMs("Honor Device Co", "HONOR"))
    }

    @Test fun `xiaomi substring in mixed-case manufacturer maps to 2_500 ms`() {
        assertEquals(2_500L, PhotoUploadPlanner.liveCameraSettleMs("Xiaomi Communications Co", "Xiaomi"))
    }
}
