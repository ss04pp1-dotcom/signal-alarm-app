package com.signal.receiver.ui.sender

// =============================================================================
// v1.22.5 (audit H10 part 2 — god-file split): the six device/command
// dialogs of the Sender screen used to be inlined in the 2 952-line
// SenderScreen.kt body, each capturing a dozen local states directly.
// They live here now with EXPLICIT parameter threading — the screen keeps
// owning the state (renameText, linkPassword, dialog targets…) and passes
// change-callbacks down. Bodies are verbatim moves; only the captured
// reads/writes became parameters, so recomposition + remember lifetimes
// are unchanged (each dialog still enters/leaves composition on the same
// conditions it did inline).
// =============================================================================

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.signal.receiver.model.DeviceInfo
import com.signal.receiver.ui.theme.Amber
import com.signal.receiver.ui.theme.Error
import com.signal.receiver.ui.theme.Success
import com.signal.receiver.util.Extensions

/** LOCK confirmation — the global one (triggered only from MONITOR). */
@Composable
internal fun LockConfirmDialog(
    visible: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (visible) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text("Lock the other phone now?") },
            text = {
                Text(
                    "The selected phone's screen locks immediately. It can be unlocked " +
                        "normally with its PIN / pattern / fingerprint — this is a lock, " +
                        "not a block."
                )
            },
            confirmButton = {
                TextButton(onClick = onConfirm) { Text("LOCK NOW", color = Error) }
            },
            dismissButton = {
                TextButton(onClick = onDismiss) { Text("Cancel") }
            },
        )
    }
}

/** Manage devices: remove old / uninstalled phones, rename, info, link. */
@Composable
internal fun ManageDevicesDialog(
    state: SenderUiState,
    onDismiss: () -> Unit,
    onRenameRequest: (DeviceInfo) -> Unit,
    onInfoRequest: (DeviceInfo) -> Unit,
    onLinkRequest: (DeviceInfo) -> Unit,
    onRemoveRequest: (DeviceInfo) -> Unit,
    onRemoveStale: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Manage Devices") },
        text = {
            // v1.23.33 (audit L-22): scrollable + bounded — on small screens
            // the lower rows (and the DELETE buttons) were simply cut off.
            // v1.25.07 (round-11, the "scroll kore shob device dekha jay
            // na" round): MODIFIER ORDER FIX. The v1.23.33 fix put the cap
            // INSIDE the scroll (`.verticalScroll().heightIn()`): that
            // re-bounds the Column's CONTENT to 400 dp, the Column then
            // hands every row past that mark ~0 remaining height (those
            // device rows were never laid out at all — not hidden below
            // the fold, ABSENT), and the scroll range collapses to 0 —
            // scrolling moved nothing, exactly the owner's report. With
            // the pre-v1.25.06 giant red perm-warning line doubling each
            // row's height, even the SECOND device fell past the cap. The
            // cap belongs BEFORE the scroll so it sizes the scroll WINDOW
            // while the content inside measures unbounded and scrolls
            // for real — every device (and its buttons) is reachable now.
            Column(
                verticalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .heightIn(max = 400.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(
                    "Phones with the app installed stay listed automatically. " +
                        "Remove an entry only if that phone no longer has the app — " +
                        "removed phones with the app still installed come back by " +
                        "themselves within ~15 minutes.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (state.devices.isEmpty() && !state.loadingDevices) {
                    Text("No devices registered yet.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                state.devices.forEach { device ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            val tag = if (device.appType == "kid") " [protected]" else ""
                            // v1.19.11: the owner's own label first, the
                            // phone's model as fallback — never the raw id.
                            Text(
                                deviceDisplayName(device, state.deviceLabels) + tag,
                                fontWeight = FontWeight.SemiBold,
                            )
                            // v1.19.12: this row is THIS phone itself — the
                            // anchor that identifies every OTHER row too.
                            if (state.ownDeviceId.isNotBlank() &&
                                device.deviceId == state.ownDeviceId
                            ) {
                                Text(
                                    "📱 This phone — the one in your hand",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Amber,
                                )
                            }
                            Text(
                                presenceLabel(device),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isDeviceActive(device)) Success else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            // v1.19.12: when this entry first appeared — a
                            // recently-added row here is the freshly-linked /
                            // reinstalled phone (its predecessor goes stale).
                            if (device.createdAt > 0L) {
                                Text(
                                    "Added ${Extensions.relativeTime(device.createdAt)} ago",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            // v1.19.11: un-acknowledged rebind marker — the
                            // same warning the pinned card shows for the
                            // selected device, visible here for ANY device.
                            if (device.rebindAt != null && device.rebindAt > 0L &&
                                state.rebindAcks[device.deviceId] != device.rebindAt
                            ) {
                                Text(
                                    "⚠ Re-registered from a different install " +
                                        "${Extensions.relativeTime(device.rebindAt)} ago",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Error,
                                )
                            }
                            // v1.19.0: remote account-link state per device.
                            accountLinkLine(device)?.let { line ->
                                Text(
                                    line,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (device.accountLinked == true) Success
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            permHealthLabel(device)?.let {
                                Text(
                                    it,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (it.startsWith("✓")) Success else Error,
                                )
                            }
                        }
                        // v1.19.11: give this device a name of your own
                        // (local, this phone only) — shown in the picker.
                        // v1.19.14 (audit L4): the prefill lives at the call
                        // site (requestRename) — same local → cloud fallback.
                        IconButton(onClick = { onRenameRequest(device) }, modifier = Modifier.size(36.dp)) {
                            Icon(
                                Icons.Default.Edit,
                                contentDescription = "Rename device",
                                tint = Amber,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        // v1.19.11: full details — model, version, status,
                        // and the complete device id (copyable), which no
                        // longer appears anywhere else in the UI.
                        IconButton(onClick = { onInfoRequest(device) }, modifier = Modifier.size(36.dp)) {
                            Icon(
                                Icons.Default.Info,
                                contentDescription = "Device information",
                                tint = Amber,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        // v1.19.0: remotely + invisibly deliver the shared
                        // account to this phone (kid phones have NO
                        // account UI — this is the ONLY way they join).
                        if (device.accountLinked != true && !device.linkPublicKey.isNullOrBlank()) {
                            TextButton(onClick = { onLinkRequest(device) }) {
                                Text("Link", color = MaterialTheme.colorScheme.primary)
                            }
                        }
                        // v1.25.06 (round-10, the "manage device" round): no
                        // Remove on the phone IN YOUR HAND — its heartbeat
                        // re-creates the doc within ~15 min by design (the
                        // dialog's own intro text says so), so the button
                        // could only ever produce a row that quietly comes
                        // back, teaching the owner the list does not listen.
                        // An uninstall (or "Remove" from ANOTHER owner
                        // phone) is the honest removal path.
                        val isOwnPhone = state.ownDeviceId.isNotBlank() &&
                            device.deviceId == state.ownDeviceId
                        if (!isOwnPhone) {
                            TextButton(onClick = { onRemoveRequest(device) }) {
                                Text("Remove", color = Error)
                            }
                        }
                    }
                }
                if (state.staleDevices.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(4.dp))
                    TextButton(onClick = onRemoveStale) {
                        Text("REMOVE ALL NOT SEEN 7+ DAYS", color = Error)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done") }
        },
    )
}

/** Delete-confirmation for one device row. */
@Composable
internal fun DeleteDeviceDialog(
    device: DeviceInfo,
    labels: Map<String, String>,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Remove device?") },
        text = {
            Text(
                "Remove '${deviceDisplayName(device, labels)}' from the list? If the app is still " +
                    "installed on that phone it will reappear automatically " +
                    "within ~15 minutes."
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text("Remove", color = Error) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/** v1.19.11 RENAME dialog: owner-chosen display name, local-only. */
@Composable
internal fun RenameDeviceDialog(
    device: DeviceInfo,
    name: String,
    onNameChange: (String) -> Unit,
    onSave: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Name this device") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "A name of your choice (e.g. \"Tam\", \"My phone\"). " +
                        "It replaces the device id in your picker AND appears " +
                        "on that phone's own app as its device name — that is " +
                        "how you both tell which entry is which phone. Keep the " +
                        "name neutral; whoever holds that phone will see it.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { onNameChange(it.take(40)) },
                    label = { Text("Device name") },
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onSave) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/** v1.19.11 DEVICE INFO dialog: everything about the phone in one place —
 *  the ONLY place the full device id is shown (with COPY). */
@Composable
internal fun DeviceInfoDialog(
    device: DeviceInfo,
    state: SenderUiState,
    onIdentify: (String) -> Unit,
    onRenameRequest: (DeviceInfo) -> Unit,
    onDismiss: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(deviceDisplayName(device, state.deviceLabels)) },
        text = {
            // v1.23.33 (audit L-22): scrollable + bounded (see Manage
            // Devices). v1.25.07 (round-11): cap BEFORE the scroll — same
            // order fix as Manage Devices: the old order made heightIn
            // bound the CONTENT inside the scroll, so the ~15 InfoLines +
            // the copyable id + the buttons past the 400 dp mark were never
            // laid out and the dialog could not scroll to them.
            Column(
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier
                    .heightIn(max = 400.dp)
                    .verticalScroll(rememberScrollState()),
            ) {
                // v1.19.12: the direct answer to "which phone is this
                // entry?" — either the phone in your hand, or another
                // one (which the 🔔 Ring button below will identify
                // physically in seconds).
                InfoLine(
                    "Which phone is this?",
                    if (state.ownDeviceId.isNotBlank() && device.deviceId == state.ownDeviceId)
                        "📱 This phone — the one in your hand"
                    else "Another phone (not this one)",
                )
                InfoLine("Model / registered name", device.deviceName)
                InfoLine(
                    "Type",
                    if (device.appType == "kid") "Protected (kid app)" else "Full app"
                )
                InfoLine("App version", device.appVersion ?: "unknown (old build)")
                InfoLine("Presence", presenceLabel(device))
                InfoLine(
                    "Added",
                    if (device.createdAt > 0L)
                        "${Extensions.relativeTime(device.createdAt)} ago"
                    else "unknown (old entry)",
                )
                accountLinkLine(device)?.let { InfoLine("Account", it) }
                device.batteryPct?.let {
                    InfoLine(
                        "Battery",
                        "$it%" + (if (device.charging == true) " (charging)" else "")
                    )
                }
                device.net?.let { net ->
                    InfoLine(
                        "Network",
                        net + (device.wifiSsid?.let { s -> " — $s" } ?: "")
                    )
                }
                if (device.rebindAt != null && device.rebindAt > 0L) {
                    InfoLine(
                        "Re-registered",
                        "${Extensions.relativeTime(device.rebindAt)} ago" +
                            (if (state.rebindAcks[device.deviceId] == device.rebindAt)
                                " (acknowledged by you)" else "")
                    )
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    "Tap 🔔 RING to make this entry's phone ring loudly for 6 " +
                        "seconds — whichever phone makes noise IS this entry. " +
                        "Works even on old app builds.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    "Device ID (for support — tap to copy):",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    device.deviceId,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            clipboard.setText(AnnotatedString(device.deviceId))
                        }
                        .padding(vertical = 4.dp),
                    color = Amber,
                )
            }
        },
        confirmButton = {
            Row {
                // v1.19.12 IDENTIFY RING: 6 s loud ring + auto-stop on
                // the entry's phone — the physical, cannot-mistake-it
                // way to tell which entry is which phone.
                TextButton(
                    onClick = { onIdentify(device.deviceId) },
                    enabled = state.identifyBusyFor == null,
                ) {
                    Text(
                        if (state.identifyBusyFor == device.deviceId) "Ringing…"
                        else "🔔 Ring",
                        color = Amber,
                    )
                }
                TextButton(onClick = { onDismiss(); onRenameRequest(device) }) {
                    Text("Rename", color = Amber)
                }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        },
    )
}

/** v1.19.0: remote ACCOUNT LINK confirmation. */
@Composable
internal fun AccountLinkDialog(
    device: DeviceInfo,
    password: String,
    passwordVisible: Boolean,
    onPasswordChange: (String) -> Unit,
    state: SenderUiState,
    onSend: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Link '${device.deviceName}'?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Sends this phone's account to that phone, encrypted " +
                        "so ONLY that phone can read it. It signs in by " +
                        "itself — nothing appears on its screen, ever.\n\n" +
                        "Only link phones YOU own.\n\n" +
                        "Re-enter the account password to confirm:"
                )
                // v1.19.5: guard against linking a STALE duplicate row
                // (a reinstall creates a fresh row with the same name —
                // linking the dead old one waits forever). If this entry
                // has not been heard from within the active window, say
                // so BEFORE the owner burns a send on it.
                if (!isDeviceActive(device)) {
                    Text(
                        "Heads-up: this entry was last heard from " +
                            "${Extensions.relativeTime(device.lastSeen)} ago. If that " +
                            "phone was recently reinstalled, Remove this entry — " +
                            "the phone re-adds itself (open its app once) and you " +
                            "can link the fresh entry instead.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Amber,
                    )
                }
                OutlinedTextField(
                    value = password,
                    onValueChange = onPasswordChange,
                    label = { Text("Account password") },
                    singleLine = true,
                    visualTransformation = if (passwordVisible)
                        androidx.compose.ui.text.input.VisualTransformation.None
                    else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                state.linkMessage?.let { msg ->
                    Text(
                        msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state.linkError) Error else Success,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onSend,
                enabled = !state.linkBusy && password.length >= 6,
            ) {
                Text(if (state.linkBusy) "Sending…" else "Send")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}

/** v1.23.19 SECURITY POWERS: set a NEW screen-unlock PIN on the other
 *  phone. Two fields (PIN + repeat), strict validation (4-16 letters /
 *  digits, both must match) — the confirm button only unlocks when the
 *  input is valid. State is hoisted to the caller so the fields survive
 *  recomposition inside the dialog. */
@Composable
internal fun SetPinDialog(
    visible: Boolean,
    pin: String,
    pinRepeat: String,
    busy: Boolean,
    onPinChange: (String) -> Unit,
    onPinRepeatChange: (String) -> Unit,
    onSend: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (!visible) return
    val valid = com.signal.receiver.admin.SecurityAdmin.isValidUnlockPin(pin) && pin == pinRepeat
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Set a new unlock PIN") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    // v1.23.88: honest scope — verified against the AOSP
                    // android-10.0.0_r41 DevicePolicyManagerService source:
                    // since Android 7 a plain device admin's resetPassword
                    // throws "Cannot change current password" whenever a
                    // lock is already set, so the old "its old PIN, pattern
                    // and password stop working immediately" promise was
                    // false on every locked phone. The dialog now says
                    // exactly when this power bites and what happens when
                    // it cannot.
                    "Sets the other phone's screen-unlock PIN to the one you " +
                        "type here — 4-16 letters or digits. This works while " +
                        "that phone has NO lock set (fresh or unlocked). If it " +
                        "already has a PIN/pattern, Android 7+ forbids any app " +
                        "— even this one with its device admin — from replacing " +
                        "it remotely, and you will get an honest refusal naming " +
                        "exactly that (a different PIN will not help).\n\n" +
                        "The new PIN is wiped from the cloud the moment it is " +
                        "applied. Keep it somewhere safe."
                )
                OutlinedTextField(
                    value = pin,
                    onValueChange = { onPinChange(it.filter { c -> c.isLetterOrDigit() }.take(16)) },
                    label = { Text("New PIN (4-16 letters/digits)") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = pinRepeat,
                    onValueChange = {
                        onPinRepeatChange(it.filter { c -> c.isLetterOrDigit() }.take(16))
                    },
                    label = { Text("Repeat the new PIN") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                    isError = pinRepeat.isNotEmpty() && pinRepeat != pin,
                )
                if (pin.isNotEmpty() && !com.signal.receiver.admin.SecurityAdmin
                        .isValidUnlockPin(pin)
                ) {
                    Text(
                        "The PIN must be 4-16 letters or digits.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Error,
                    )
                }
                if (pinRepeat.isNotEmpty() && pinRepeat != pin) {
                    Text(
                        "The two PINs do not match.",
                        style = MaterialTheme.typography.bodySmall,
                        color = Error,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onSend, enabled = !busy && valid) {
                Text(if (busy) "SETTING…" else "SET PIN", color = if (valid || busy) Amber else Error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

/** v1.23.19 SECURITY POWERS: FACTORY RESET (wipe) confirmation. The one
 *  truly irreversible command in the app — the confirm button stays dead
 *  until the owner types the word RESET. Every consequence is spelled out
 *  before it can be fired. */
@Composable
internal fun WipeConfirmDialog(
    visible: Boolean,
    deviceLabel: String,
    wipeWord: String,
    // Round 2 fix (senderui#4): the dialog now also disables its confirm
    // button while the wipe command is in flight (isWiping) — SetPinDialog
    // already had this busy discipline; the wipe relied on the dialog
    // closing alone, and a same-frame double-tap had no second latch.
    busy: Boolean,
    onWipeWordChange: (String) -> Unit,
    onSend: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (!visible) return
    val armed = wipeWord.trim().equals("RESET", ignoreCase = true)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Factory reset \"$deviceLabel\"?", color = Error) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "ERASES EVERYTHING on that phone — photos, messages, apps, " +
                        "accounts, this monitoring app itself. The phone reboots " +
                        "empty a few minutes after the command lands.\n\n" +
                        "\u2022 There is NO undo and NOTHING comes back.\n" +
                        "\u2022 After the reset that phone reports nothing ever " +
                        "again — its entry here goes permanently offline.\n" +
                        "\u2022 Use it only for a phone you own that you can no " +
                        "longer recover any other way.\n\n" +
                        "Type RESET to arm the button:",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = wipeWord,
                    onValueChange = onWipeWordChange,
                    label = { Text("Type RESET") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    isError = wipeWord.isNotEmpty() && !armed,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onSend, enabled = armed && !busy) {
                Text(
                    if (busy) "WIPING…" else "💥 WIPE PHONE NOW",
                    color = Error,
                    fontWeight = FontWeight.Bold,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
