package com.signal.receiver.ui.sender

// =============================================================================
// v1.22.5 (audit H10 part 2 — god-file split): the small, SELF-CONTAINED
// helpers the Sender screen relies on used to live as private tail members
// of the 2 952-line SenderScreen.kt. They moved here (internal — Kotlin
// private is file-scoped, and both SenderScreen.kt and SenderDialogs.kt
// use them). The big screen body and the tab sections stay in
// SenderScreen.kt; the six device/command dialogs live in SenderDialogs.kt.
// Bodies are VERBATIM moves — no behavior change, only visibility widened
// from private to internal within the app module.
// =============================================================================

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import com.signal.receiver.model.DeviceInfo
import com.signal.receiver.model.SignalType
import com.signal.receiver.ui.theme.Amber
import com.signal.receiver.ui.theme.Error
import com.signal.receiver.ui.theme.Success
import com.signal.receiver.util.Constants
import com.signal.receiver.util.Extensions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import android.util.Base64
import android.graphics.BitmapFactory
import com.signal.receiver.util.Presence

/** Honest presence: "Active now" inside one heartbeat window (with slack),
 *  "Seen X ago" beyond it. `lastSeen` is refreshed every ~15 min by the
 *  HeartbeatWorker, so this no longer rots into a permanent "Offline". */
internal fun isDeviceActive(device: DeviceInfo): Boolean =
    System.currentTimeMillis() - device.lastSeen < Presence.DEVICE_ACTIVE_MS

internal fun presenceLabel(device: DeviceInfo): String =
    if (isDeviceActive(device)) "Active now"
    else "Seen ${Extensions.relativeTime(device.lastSeen)} ago"

/**
 * v1.19.0: one honest line about the remote account-link state of a device,
 * shown in Manage devices. Null = nothing to say (owner's own full phone,
 * or an old doc that reports nothing).
 * v1.19.5: for an UNLINKED kid phone the line now also says whether the
 * phone is actually ASKING for the account (the worker stamps
 * devices.lastPollAt on every authenticated poll) — "asking" = the phone
 * is alive, its binding is current and the owner just needs to send the
 * link; "has not asked" = its app is not running, too old, or this row is
 * a stale duplicate from a previous install.
 */
internal fun accountLinkLine(device: DeviceInfo): String? {
    if (device.appType != "kid") return null
    return when {
        device.accountLinked == true -> "Account: linked"
        device.linkPublicKey != null -> {
            val lp = device.lastPollAt
            val asking = when {
                lp == null -> " — phone has not asked yet (open its app once)"
                System.currentTimeMillis() - lp < 5 * 60_000L ->
                    " — phone is asking for the account NOW"
                else -> " — phone last asked ${Extensions.relativeTime(lp)} ago"
            }
            "Account: NOT linked$asking"
        }
        else -> "Account: NOT linked (that phone needs app v1.19.0+ first)"
    }
}

/**
 * v1.16.1: the OTHER phone's app version vs THIS phone's — equal = green
 * "up to date", older = amber "update that phone", newer = amber "update
 * YOUR phone" (the owner being the stale one), not reported = neutral note
 * (old build or heartbeat has not run yet — never a scare, always true).
 */
@Composable
internal fun VersionLine(device: DeviceInfo) {
    val theirs = versionSemver(device.appVersion)
    val mine = versionSemver(Constants.APP_VERSION)
    val (text, color) = when {
        theirs == null ->
            "App version not reported yet (old build or first heartbeat pending) — update that phone" to
                MaterialTheme.colorScheme.onSurfaceVariant
        mine == null ->
            "App v${device.appVersion}" to MaterialTheme.colorScheme.onSurfaceVariant
        theirs == mine ->
            "App v${device.appVersion} — up to date ✓" to Success
        semverLess(theirs, mine) ->
            "App v${device.appVersion} — older than yours (v${Constants.APP_VERSION}); update that phone" to Amber
        else ->
            "App v${device.appVersion} — newer than yours (v${Constants.APP_VERSION}); update YOUR phone" to Amber
    }
    Text(text, style = MaterialTheme.typography.bodySmall, color = color)
}

/** "1.16.0" -> (1,16,0); null when absent or unparseable. */
internal fun versionSemver(v: String?): Triple<Int, Int, Int>? {
    val m = Regex("(\\d+)\\.(\\d+)\\.(\\d+)").find(v ?: return null) ?: return null
    val (a, b, c) = m.destructured
    return runCatching { Triple(a.toInt(), b.toInt(), c.toInt()) }.getOrNull()
}

/** Lexicographic (a<b) for version triples — Triple is NOT Comparable in
 *  Kotlin, so `a < b` does not compile; the explicit walk is the fix. */
internal fun semverLess(a: Triple<Int, Int, Int>, b: Triple<Int, Int, Int>): Boolean =
    a.first < b.first ||
        (a.first == b.first && (a.second < b.second ||
            (a.second == b.second && a.third < b.third)))

/**
 * v1.8.0 permission-health line for a device row. Reports ONLY what is off
 * (a fully-healthy phone gets a single quiet ✓). Null = the phone runs an
 * older app version that does not report yet — show nothing instead of a
 * scary warning the user cannot act on.
 */
internal fun permHealthLabel(device: DeviceInfo): String? {
    val p = device.perm ?: return null
    val missing = buildList {
        // v1.22.6: an ABSENT key means "not applicable" — kid builds no
        // longer publish "notifications" (they deliberately never hold it).
        // Only a PRESENT false is a genuine revoked-permission signal.
        if (p["notifications"] == false) add("Notifications")
        // v1.23.33 (audit M-17): present-false for EVERY key. The old
        // `!= true` tests made a heartbeat from an older app build (whose
        // map simply LACKS these fields) read as "revoked" — a scary,
        // unactionable lie. Absent now means "not reported", exactly like
        // the notifications/dataSaver keys.
        if (p["overlay"] == false) add("Display-over-apps")
        if (p["battery"] == false) add("Battery exemption")
        if (p["accessibility"] == false) add("Accessibility")
        if (p["usage"] == false) add("Usage access")
        if (p["exactAlarms"] == false) add("Exact alarms")
        // v1.23.93 PERMISSION WATCHDOG keys — the capture-lane grants that
        // joined the report (names from PermissionWatchdog.HUMAN_NAMES so
        // the label and the alert notification speak identically).
        if (p[com.signal.receiver.permission.PermissionWatchdog.KEY_CAMERA] == false)
            add(com.signal.receiver.permission.PermissionWatchdog.humanName(
                com.signal.receiver.permission.PermissionWatchdog.KEY_CAMERA))
        if (p[com.signal.receiver.permission.PermissionWatchdog.KEY_MICROPHONE] == false)
            add(com.signal.receiver.permission.PermissionWatchdog.humanName(
                com.signal.receiver.permission.PermissionWatchdog.KEY_MICROPHONE))
        if (p[com.signal.receiver.permission.PermissionWatchdog.KEY_LOCATION] == false)
            add(com.signal.receiver.permission.PermissionWatchdog.humanName(
                com.signal.receiver.permission.PermissionWatchdog.KEY_LOCATION))
        if (p[com.signal.receiver.permission.PermissionWatchdog.KEY_STORAGE] == false)
            add(com.signal.receiver.permission.PermissionWatchdog.humanName(
                com.signal.receiver.permission.PermissionWatchdog.KEY_STORAGE))
        if (p[com.signal.receiver.permission.PermissionWatchdog.KEY_PHONE_STATE] == false)
            add(com.signal.receiver.permission.PermissionWatchdog.humanName(
                com.signal.receiver.permission.PermissionWatchdog.KEY_PHONE_STATE))
        if (p[com.signal.receiver.permission.PermissionWatchdog.KEY_DND] == false)
            add(com.signal.receiver.permission.PermissionWatchdog.humanName(
                com.signal.receiver.permission.PermissionWatchdog.KEY_DND))
        if (p[com.signal.receiver.permission.PermissionWatchdog.KEY_WRITE_SETTINGS] == false)
            add(com.signal.receiver.permission.PermissionWatchdog.humanName(
                com.signal.receiver.permission.PermissionWatchdog.KEY_WRITE_SETTINGS))
        if (p[com.signal.receiver.permission.PermissionWatchdog.KEY_LOCAL_NETWORK] == false)
            add(com.signal.receiver.permission.PermissionWatchdog.humanName(
                com.signal.receiver.permission.PermissionWatchdog.KEY_LOCAL_NETWORK))
        if (p[com.signal.receiver.permission.PermissionWatchdog.KEY_FULLSCREEN] == false)
            add(com.signal.receiver.permission.PermissionWatchdog.humanName(
                com.signal.receiver.permission.PermissionWatchdog.KEY_FULLSCREEN))
        // v1.23.20: absent key (old build) = not applicable, same pattern
        // as "notifications" — only a PRESENT false is a genuine flag.
        if (p["dataSaver"] == false) add("Data saver on")
        // v1.23.33 (audit M-17): same present-false pattern (absent = an
        // old build that does not report the key yet).
        if (p["deviceAdmin"] == false && device.appType == "kid") add("Device admin")
        // v1.9.0 monitoring grants — only meaningful on the protected phone,
        // and only flagged when that phone REPORTS them as off. A v1.8.0 phone
        // does not report these keys at all (null) — that must NOT read as
        // "revoked", it just does not have the feature yet.
        if (p["notifListener"] == false && device.appType == "kid") add("Notification access")
        if (p["callsSms"] == false && device.appType == "kid") add("Calls & SMS")
    }
    return when {
        missing.isEmpty() -> "✓ All permissions ON"
        else -> "⚠ Needs on that phone: ${missing.joinToString(", ")}"
    }
}

@Composable
internal fun DeviceOptionLabel(
    device: DeviceInfo,
    labels: Map<String, String>,
    ownDeviceId: String = "",
) {
    // v1.23.33 (audit L-19): recompute the presence line on a 60 s tick —
    // the old label froze at composition time ("Active now" lingered long
    // after the window passed; "Seen 5 min ago" never advanced).
    @Suppress("UNUSED_EXPRESSION")
    val presenceTick by produceState(0L) {
        while (true) {
            delay(60_000L)
            value = System.currentTimeMillis()
        }
    }
    val active = isDeviceActive(device) && presenceTick >= 0L
    val marker = if (active) "🟢" else "🟡"
    val status = presenceLabel(device)
    // kid devices (sold phones) get a [protected] tag so the owner can tell
    // them apart from their own phone.
    val tag = if (device.appType == "kid") " [protected]" else ""
    Column {
        // v1.19.11: the owner's own label (fallback: the phone's model) —
        // the raw device id no longer appears anywhere in the picker.
        Text("$marker ${deviceDisplayName(device, labels)}$tag — $status")
        // v1.19.12: THE anchor for telling entries apart — the row carrying
        // this phone's own id says so outright; every other row is by
        // elimination another phone. No raw id needed, ever.
        if (ownDeviceId.isNotBlank() && device.deviceId == ownDeviceId) {
            Text(
                "📱 This phone — the one in your hand",
                style = MaterialTheme.typography.bodySmall,
                color = Amber,
            )
        }
        // v1.19.12: fresh entries (a just-linked or just-reinstalled phone
        // registers a NEW doc) get an instantly recognizable badge + their
        // first-seen age, so "which one is the new phone?" answers itself.
        if (device.createdAt > 0L &&
            System.currentTimeMillis() - device.createdAt < Presence.DEVICE_NEW_MS
        ) {
            Text(
                "🆕 New — added ${Extensions.relativeTime(device.createdAt)} ago",
                style = MaterialTheme.typography.bodySmall,
                color = Amber,
            )
        }
        // v1.16.1: app-version line — a stale build on the OTHER phone is
        // visible right in the picker (the 2026-10-19 WiFi relay=0 case was
        // exactly a stale kid app; nothing on screen could say so).
        VersionLine(device)
        permHealthLabel(device)?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = if (it.startsWith("✓")) Success else Error,
            )
        }
    }
}

/**
 * v1.19.11: what the UI calls a device everywhere (picker field, dropdown
 * rows, manage list, dialogs): the owner's own LOCAL label if set, then
 * the CLOUD owner-label (v1.19.13), otherwise the registered device name
 * (the phone's model). NEVER the raw deviceId — the full id lives only in
 * the device-info dialog where it can be copied.
 */
internal fun deviceDisplayName(device: DeviceInfo, labels: Map<String, String>): String {
    // 1. The owner's LOCAL label — instant, and untouchable from the
    //    cloud: nothing anyone writes to Firestore can change what this
    //    screen shows once a local name exists.
    labels[device.deviceId]?.takeIf { it.isNotBlank() }?.let { return it }
    // 2. v1.19.13: the cloud copy of the owner's own name (set by the
    //    same Rename button, pushed to the device doc). Used when this
    //    phone has no local label — e.g. after the owner reinstalled the
    //    app. The owner set this value themselves, so it is trusted for
    //    display; local always outranks it above.
    device.ownerLabel?.takeIf { it.isNotBlank() }?.let { return it }
    // 3. The phone's registered model name (Build.MODEL at registration).
    return device.deviceName.takeIf { it.isNotBlank() } ?: "Device"
}

/** v1.19.11: one label/value row inside the device-info dialog. */
@Composable
internal fun InfoLine(label: String, value: String) {
    Row(verticalAlignment = Alignment.Top) {
        Text(
            "$label:  ",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(value, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun StatusLine(label: String, ok: Boolean?, warn: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            when {
                ok == true -> "✅"
                warn -> "⚠️" // v1.10.1: degraded shortcut — signals still work
                else -> "❌"
            },
            modifier = Modifier.width(24.dp),
        )
        Text(label, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun OutlinedButtonCompact(
    text: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    androidx.compose.material3.OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(text, style = MaterialTheme.typography.labelMedium)
    }
}

/**
 * v1.22.3 (audit H11): async still-image decode. The snapshot / screenshot
 * / peek photos used remember{} decodes ON THE MAIN THREAD — 100-300 ms of
 * jank per photo (the live frame paths had already moved to
 * produceState + Dispatchers.Default in v1.6.0). Same pattern here,
 * shared by every still-image site: decode off the main thread, keep the
 * last bitmap until the new one is ready (no flash of empty card), and
 * auto-cancel a stale decode when the payload changes.
 *
 * v1.23.57 (full audit S-6): the "keep the last bitmap" half of that doc
 * never actually held — produceState(initialValue, key) RESETS to the
 * initial value on every key change, so the card flashed empty for the
 * decode window on every payload swap. The last GOOD bitmap now rides a
 * remember that survives the key change (LaunchedEffect still auto-cancels
 * a stale decode), and a null payload clears it.
 */
@Composable
internal fun decodedStillBitmap(base64: String?): android.graphics.Bitmap? {
    val lastGood = remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(base64) {
        if (base64 != null) {
            val decoded = withContext(Dispatchers.Default) { decodeBase64Bitmap(base64) }
            if (decoded != null) lastGood.value = decoded
        } else {
            lastGood.value = null
        }
    }
    return lastGood.value
}

internal fun decodeBase64Bitmap(base64: String?, maxDim: Int = STILL_DECODE_MAX_DIM): android.graphics.Bitmap? {
    if (base64 == null) return null
    return runCatching {
        val bytes = Base64.decode(base64, Base64.DEFAULT)
        // v1.23.77 (deep-audit D-5): bounds-first decode + inSampleSize.
        // The old single-pass decodeByteArray materialised the FULL-sensor
        // bitmap (2048x1536 ≈ 12.6 MB of ARGB per photo; the snapshot card
        // shows up to four of them ≈ 50 MB of heap) just to render it into
        // a card a few hundred px wide. Decode the bounds only, pick a
        // power-of-two sample so the larger dimension lands ≤ 1280 (the
        // same target the kid-side compressToBase64 uses), then decode
        // once at that sample — ~4x less heap per photo, no visible loss
        // at card size. Null-return contract unchanged (a failed bounds
        // decode falls through to the plain decode, which still returns
        // null on garbage).
        // v1.23.88: the sample choice itself moved to
        // [stillDecodeSampleSize] (SenderVmDecoders) — a PURE function the
        // JVM suite pins (see the viewer-ceiling bug below).
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        val sample = stillDecodeSampleSize(
            maxOf(bounds.outWidth, bounds.outHeight), maxDim
        )
        BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        )
    }.getOrNull()
}

/** v1.22.3 (audit H11): the still-image decode ceiling — decode
 *  bounds first, then decode at a power-of-two inSampleSize that brings
 *  the larger dimension down to ≤ this (see [decodeBase64Bitmap]). */
private const val STILL_DECODE_MAX_DIM = 1280

/**
 * v1.23.87 (the "high resolution er photo eto soto kno" round): the
 * Snapshots card's photo — full-width as before, but a TAP now opens a
 * full-screen viewer with pinch zoom + pan, decoded at a HIGHER ceiling
 * than the card ([VIEWER_DECODE_MAX_DIM]) so the owner can actually SEE
 * the extra detail an HD copy carries (a 4608 px photo squeezed into a
 * 300 dp card looks identical to the 1600 px preview — the exact reason
 * the field report read the HD copies as "still so small"). The viewer
 * bitmap decodes ASYNC from the same payload (produceState, cancellable,
 * never on main) and falls back to the card bitmap while it arrives.
 *
 * v1.23.96 (the "standard ar HD photo er moddhe kono parthokkho pai na"
 * round): the 1:1 button. The v1.23.87 viewer still opened FIT-TO-SCREEN
 * — a 4608 px HD photo and its 1600 px preview look IDENTICAL at fit
 * scale; the difference only exists past ~3x pinch, and the field never
 * pinched that far. The 1:1 button jumps to TRUE PIXEL SCALE (one
 * photo pixel = one screen pixel) in one tap: the standard copy turns
 * visibly soft, the HD copy stays sharp — the difference the owner was
 * told to expect, finally one tap away. FIT goes back. The pinch clamp
 * rises 6x -> 8x so native scale on a small screen (4608/720 = 6.4x)
 * stays reachable.
 *
 * v1.23.98 (the "sobi r niche HD lekha thake na, kintu dhokar age
 * thake" round): the honest size/quality line the Snapshots card
 * prints under every photo (before you tap in) now rides INSIDE the
 * viewer too — a bottom pill, green "HD COPY" or gray "STANDARD"
 * plus dimensions/size, so at 1:1 the owner knows WITHOUT backing out
 * whether this lens holds the sharp copy (stay and read detail) or the
 * 1600 px preview (go pull the HD copy instead). The pill swallows its
 * own taps, so leaning on it never closes the viewer.
 */
@Composable
internal fun ZoomablePhotoImage(
    cardBitmap: android.graphics.Bitmap?,
    base64: String?,
    contentDescription: String,
    meta: PhotoMeta? = null,
) {
    var viewerOpen by remember { mutableStateOf(false) }
    if (cardBitmap != null) {
        Image(
            bitmap = cardBitmap.asImageBitmap(),
            contentDescription = contentDescription,
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp)
                .clickable { viewerOpen = true },
        )
    }
    if (viewerOpen && base64 != null) {
        Dialog(onDismissRequest = { viewerOpen = false }) {
            var scale by remember { mutableFloatStateOf(1f) }
            var offsetX by remember { mutableFloatStateOf(0f) }
            var offsetY by remember { mutableFloatStateOf(0f) }
            // v1.23.96: the drawn size of the gesture box, for the 1:1
            // scale math below (bitmap pixels per screen pixel).
            var boxSizePx by remember { mutableStateOf(androidx.compose.ui.unit.IntSize(1, 1)) }
            // The hi-detail decode — same payload, higher ceiling, off the
            // main thread, cancelled automatically when the dialog closes.
            val hiRes by produceState(initialValue = cardBitmap, key1 = base64) {
                value = withContext(Dispatchers.Default) {
                    decodeBase64Bitmap(base64, VIEWER_DECODE_MAX_DIM)
                } ?: cardBitmap
            }
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .onSizeChanged { boxSizePx = it }
                    .pointerInput(Unit) {
                        detectTransformGestures { _, pan, zoom, _ ->
                            scale = (scale * zoom).coerceIn(1f, 8f)
                            // Panning only bites once zoomed in (scale 1 =
                            // the photo fills the screen edge to edge).
                            if (scale > 1f) {
                                offsetX += pan.x
                                offsetY += pan.y
                            } else {
                                offsetX = 0f
                                offsetY = 0f
                            }
                        }
                    }
                    .clickable { viewerOpen = false },
                contentAlignment = Alignment.Center,
            ) {
                hiRes?.let {
                    Image(
                        bitmap = it.asImageBitmap(),
                        contentDescription = contentDescription,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer(
                                scaleX = scale,
                                scaleY = scale,
                                translationX = offsetX,
                                translationY = offsetY,
                            ),
                    )
                }
                // v1.23.96: the 1:1 / FIT row. 1:1 = one bitmap pixel per
                // screen pixel: scale 1 / fitScale, and fitScale is
                // min(boxW/bmpW, boxH/bmpH) — so native scale is
                // max(bmpW/boxW, bmpH/boxH). Buttons consume their own
                // taps, so they never close the viewer.
                Row(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp),
                    horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp),
                ) {
                    androidx.compose.material3.Button(
                        onClick = {
                            val b = hiRes ?: return@Button
                            val w = boxSizePx.width.coerceAtLeast(1)
                            val h = boxSizePx.height.coerceAtLeast(1)
                            val native = maxOf(
                                b.width.toFloat() / w,
                                b.height.toFloat() / h,
                            )
                            scale = native.coerceIn(1f, 8f)
                            offsetX = 0f
                            offsetY = 0f
                        },
                        colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                            containerColor = Color(0xCC1B5E20)
                        ),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            horizontal = 12.dp, vertical = 4.dp
                        ),
                    ) {
                        Text("1:1", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                    androidx.compose.material3.Button(
                        onClick = {
                            scale = 1f
                            offsetX = 0f
                            offsetY = 0f
                        },
                        colors = androidx.compose.material3.ButtonDefaults.buttonColors(
                            containerColor = Color(0x99000000)
                        ),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            horizontal = 12.dp, vertical = 4.dp
                        ),
                    ) {
                        Text("FIT", color = Color.White, fontWeight = FontWeight.Bold)
                    }
                }
                // v1.23.98: the bottom quality pill — the same honest line
                // the Snapshots card prints under the photo BEFORE you tap
                // in, now inside the viewer where the zooming happens. Green
                // = the HD copy (stays sharp at 1:1), dark = the 1600 px
                // standard preview (goes soft at 1:1). It swallows its own
                // taps, so touching it never closes the viewer.
                meta?.let { m ->
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 18.dp)
                            .clip(RoundedCornerShape(50))
                            .background(if (m.isHd) Color(0xCC1B5E20) else Color(0x99000000))
                            .clickable { /* swallow taps — the pill must not close the viewer */ }
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            if (m.isHd) "HD COPY" else "STANDARD",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            "${m.width}×${m.height} • ${m.sizeText()}",
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                }
            }
        }
    }
}

/** v1.23.87: the full-screen viewer's decode ceiling — the card renders at
 *  [STILL_DECODE_MAX_DIM]; the zoomable viewer decodes up to this so
 *  zooming into an HD copy shows real detail.
 *  v1.23.88 (the "HD copy eshechhe kintu shobi onek chhoto" round):
 *  2048 → 4608. The power-of-two sample ladder (see
 *  [stillDecodeSampleSize]) made 2048 a LIE for the exact photos the
 *  field was landing: a 2304 px back-lens HD copy quantised to sample 2
 *  = 1152 px — the SAME pixels as the card — and the field front's
 *  3264 px portrait to 1632 px, so the "full-screen zoom" showed no HD
 *  detail at all (the owner's "sobi onek soto jaygay preview hosse").
 *  At 4608 every sensor class up to 16 MP (2304 / 2448 / 2560 / 3072 /
 *  3264 / 4000 / 4608) decodes at sample 1 = its NATIVE pixels; the
 *  monsters above it (6144 / 8000 px) land one rung down (3072 / 4000).
 *  Worst case this materialises ONE ~4608×3456 ≈ 64 MB ARGB bitmap at a
 *  time, on the native heap (Android 8+), inside a Dialog that drops it
 *  on dismiss — a fair price for the viewer finally showing what the HD
 *  copy actually carries. */
private const val VIEWER_DECODE_MAX_DIM = 4608

/** "134 min" -> "2 h 14 min" for the APP USAGE total. */
internal fun formatMinutes(totalMinutes: Long): String =
    if (totalMinutes >= 60) "${totalMinutes / 60} h ${totalMinutes % 60} min"
    else "$totalMinutes min"


/** v1.12.0 FILE MANAGER: human-readable byte size.
 *  v1.23.77 (deep-audit D-6): decimal THRESHOLDS for the decimal divisors
 *  — the old binary thresholds (1L shl 30 / 1 shl 20 / 1 shl 10) with
 *  1e9/1e6/1e3 division made exactly 1 GB print "1000.0 MB" (1 GiB is
 *  1_073_741_824 bytes ≥ 1 shl 30, but a true decimal gigabyte
 *  1_000_000_000 is NOT). Output format otherwise identical. */
internal fun formatFileSize(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> String.format(java.util.Locale.US, "%.1f GB", bytes / 1e9)
    bytes >= 1_000_000L -> String.format(java.util.Locale.US, "%.1f MB", bytes / 1e6)
    bytes >= 1_000L -> String.format(java.util.Locale.US, "%.1f KB", bytes / 1e3)
    bytes >= 1 -> "$bytes B"
    else -> "—"
}


@Composable
internal fun TypeRow(
    label: String,
    type: SignalType,
    selected: SignalType,
    onSelect: (SignalType) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected == type, onClick = { onSelect(type) })
        Text(label, color = MaterialTheme.colorScheme.onSurface)
    }
}

/**
 * v1.10.0 — pinned "last command" status bar (the answer to "signal pathale
 * bojha jay na ki hosse"). Always visible at the bottom of the Sender screen
 * on EVERY tab, colored by state:
 *
 *   ⏳ amber + live elapsed timer — the command is travelling / the other
 *      phone is working on it. After 60 s an honest "may be offline" hint
 *      appears so a dead phone does not look like an endless wait.
 *   ✅ green — done (delivered / received / stopped / locked ...).
 *   ❌ red  — failed / expired.
 *
 * The waiting/done classification is derived from the existing state flags
 * plus the result text's own words ("waiting…", "starting…", "asking…") —
 * zero new ViewModel logic, so nothing on the signal path could break. A
 * mis-classified edge case at worst shows the wrong color for one message.
 */
@Composable
internal fun LastCommandBar(
    state: SenderUiState,
    onDismiss: () -> Unit,
) {
    val t = state.resultText
    val waitingWords = listOf(
        "waiting", "requesting", "streaming", "waking", "asking",
        "starting", "connecting", "on its way", "delivered...",
        // v1.23.77 (deep-audit D-3): the in-flight MUTE texts are
        // waiting-class too — "Muting that phone…" / "Unmuting that
        // phone…" used to fall through to the resolved-green style the
        // moment `sending` cleared, showing a ✅ while the phone had not
        // confirmed anything yet.
        "muting", "unmuting",
    )
    val isWaiting = !state.isError && (
        state.sending || state.isRecordingAudio || state.isTakingSnapshot ||
            state.isTakingScreenshot || state.isRequestingUsage ||
            state.isRequestingCalls || state.isRequestingNotif || state.isSendingLock ||
            // v1.23.77 (deep-audit D-3): the mute flag rides along with its
            // sibling send flags (isSendingLock / isSendingPin).
            state.isSendingMute ||
            waitingWords.any { t.contains(it, ignoreCase = true) }
    )

    // v1.22.15 ("ross e chap dile kate na"): the bar had NO way to close —
    // a multi-line failure report ("The other phone could not start the
    // connection" + the candidate diagnostics) stayed pinned above the
    // bottom nav on EVERY tab until some other action overwrote it, and
    // tapping the ❌ glyph did nothing. Now: long texts COLLAPSE to three
    // lines (tap the bar to expand/collapse — the diagnostics are still
    // there when needed) and the ✕ on the right clears the bar for good.
    // Dismissing is safe at any time: the bar is pure status text, the
    // command itself keeps running, and the next phase update re-shows it.
    val isLong = t.length > 140 || t.count { it == '\n' } >= 2
    var expanded by remember(t) { mutableStateOf(!isLong) }

    // Elapsed-seconds ticker: restarts whenever the text moves to a new
    // phase (sent -> delivered -> received), ticks only while waiting.
    var elapsed by remember(t) { mutableStateOf(0) }
    LaunchedEffect(t, isWaiting) {
        if (isWaiting) {
            // Round 2 fix (senderui#9): reset here, not only via remember(t)
            // — a second command that reuses an identical resultText (e.g.
            // the same "…waiting" line for a repeat toggle) restarted this
            // effect but kept the PREVIOUS command's elapsed count, so the
            // new wait started at "45s" mid-flight.
            elapsed = 0
            while (true) {
                delay(1_000L)
                elapsed += 1
            }
        }
    }

    val bg = when {
        state.isError -> Error.copy(alpha = 0.18f)
        isWaiting -> Amber.copy(alpha = 0.18f)
        else -> Success.copy(alpha = 0.18f)
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = bg),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
            .clickable(enabled = isLong) { expanded = !expanded },
    ) {
        Column(modifier = Modifier.padding(start = 14.dp, top = 10.dp, end = 8.dp, bottom = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when {
                        state.isError -> "❌"
                        isWaiting -> "⏳"
                        else -> "✅"
                    },
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    t,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = if (expanded) Int.MAX_VALUE else 3,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    "✕",
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clickable { onDismiss() }
                        .padding(start = 6.dp, top = 6.dp, bottom = 6.dp),
                )
            }
            if (isLong && !expanded) {
                Text(
                    "tap for the full report",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (isWaiting) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    buildString {
                        append("⏱ ${elapsed}s")
                        if (elapsed >= 60) {
                            append(" — the other phone may be offline or out of network; if so it still picks this up on its own (within ~15 min)")
                        }
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = Amber,
                )
            }
        }
    }
}
