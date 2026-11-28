package com.signal.receiver.ui.power

import android.content.ContextWrapper
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import com.signal.receiver.admin.AdminPowers
import com.signal.receiver.model.DeviceInfo
import com.signal.receiver.ui.theme.Amber
import com.signal.receiver.ui.theme.DarkCard
import com.signal.receiver.ui.theme.Error
import com.signal.receiver.ui.theme.Success
import com.signal.receiver.util.Presence

/**
 * v1.23.21 POWER CONSOLE — every power the platform's special permissions
 * offer, EACH ON ITS OWN SCREEN (owner request: "akdom alada screen e
 * alada feature hishebe").
 *
 * Two groups, both reachable from the hub's bottom-bar POWER tab:
 *  - THIS PHONE — the v1.23.20 keep-alive grants, one screen each now
 *    (battery optimization / exact alarms / background data / the OEM
 *    auto-start page).
 *  - OTHER PHONE — the complete device-admin power surface: the four
 *    v1.23.19 powers (lock / new PIN / wipe / camera block) re-homed on
 *    their own screens, plus every remaining DevicePolicyManager option
 *    and the two WRITE_SETTINGS screen powers (see AdminPowers).
 *
 * The hub shows the live state of every power (from the selected phone's
 * powerCfg device doc) so the owner sees the whole arsenal at a glance;
 * each screen owns its feature completely — description, live state,
 * toggle / picker / action, honest refusal texts.
 */

/**
 * v1.23.23 HONEST POWER FEEDBACK — the owner's report: "command
 * pathale shobuj feedback day kintu kaj hoy na". Two UI halves of the
 * fix: (1) the result line now has THREE states (red refusal / AMBER
 * unreachable-but-saved / green confirmed-by-that-phone — before this,
 * every queued toggle showed green instantly); (2) a persistent
 * DEVICE-ADMIN HEALTH banner on the hub and on every admin feature
 * screen, built from the kid-reported perm.deviceAdmin flag and the new
 * kid-reported powerErr field — so "that phone's Device admin is OFF"
 * (the root cause of every power silently doing nothing) is visible
 * BEFORE a command is sent, not discovered through green lies.
 */

// ============================================================================
// Catalog
// ============================================================================

enum class PowerKind { LOCAL_STATUS, TOGGLE, PICKER, ACTION_LOCK, ACTION_PIN, ACTION_WIPE }

data class PowerOption(val value: Long, val label: String)

data class PowerFeature(
    val key: String,
    val title: String,
    val subtitle: String,
    val kind: PowerKind,
    val description: String = "",
    val warning: String = "",
    val options: List<PowerOption> = emptyList(),
    /** The v1.23.19 camera block rides its own camBlockedOn doc field. */
    val cameraBlock: Boolean = false,
    /** True when the kid phone needs the "Modify system settings" grant. */
    val requiresWriteSettings: Boolean = false,
    /** Extra-dangerous — the control asks for a typed confirmation. */
    val danger: Boolean = false,
)

object PowerCatalog {

    val LOCAL = listOf(
        PowerFeature(
            key = "battery",
            title = "Battery Optimization",
            subtitle = "Ignore battery optimizations",
            kind = PowerKind.LOCAL_STATUS,
            description = "Tells this phone's system to never doze this app into " +
                "silence. Commands it must receive while the screen is off arrive " +
                "instantly instead of minutes late.",
        ),
        PowerFeature(
            key = "exact_alarms",
            title = "Exact Alarms",
            subtitle = "Alarms & reminders special access",
            kind = PowerKind.LOCAL_STATUS,
            description = "The 15-minute heartbeat alarm chain fires exactly on " +
                "time even in Doze. Android 12+ only — below Android 12 this " +
                "grant cannot be revoked, so nothing needs repairing.",
        ),
        PowerFeature(
            key = "data_saver",
            title = "Background Data",
            subtitle = "Data Saver must not restrict this app",
            kind = PowerKind.LOCAL_STATUS,
            description = "When the ROM's Data Saver is on and this app is not " +
                "whitelisted, the signal listener and media uploads get blocked " +
                "on mobile data — the other phone looks \"offline\" while it is " +
                "perfectly alive.",
        ),
        PowerFeature(
            key = "oem",
            title = "Auto-Start / Protected Apps",
            subtitle = "Your manufacturer's own background manager",
            kind = PowerKind.LOCAL_STATUS,
            description = "Vivo / Huawei / Oppo / Xiaomi ROMs run their own " +
                "background killers beside Android's. Allow this app there once " +
                "(auto-start + background power / protected apps) and it survives " +
                "every battery sweep. No app can flip these switches for you.",
        ),
    )

    val ADMIN = listOf(
        PowerFeature(
            key = "lock",
            title = "Lock Screen Now",
            subtitle = "Instantly locks the other phone",
            kind = PowerKind.ACTION_LOCK,
            description = "Locks the other phone's screen the moment the command " +
                "arrives, using its device admin (the \"Protection Against " +
                "Removal\" activated on that phone during setup). Nothing is " +
                "shown there — the screen just goes dark.",
        ),
        PowerFeature(
            key = "cam",
            title = "Camera Block",
            subtitle = "Every camera app there shows black",
            kind = PowerKind.TOGGLE,
            cameraBlock = true,
            description = "Blocks the other phone's cameras system-wide via the " +
                "disable-camera admin policy. Camera apps stop working until you " +
                "turn this off. Your OWN commands — photo, live video, realtime " +
                "camera — still work: they quietly lift the block for the " +
                "capture and restore it right after.",
        ),
        PowerFeature(
            key = "pin",
            title = "Set New Unlock PIN",
            subtitle = "Set that phone's unlock PIN",
            kind = PowerKind.ACTION_PIN,
            // v1.23.88: the old text promised "Its old PIN and pattern stop
            // working" — FALSE on Android 7+ whenever a lock is already
            // set (verified against the AOSP
            // android-10.0.0_r41 DevicePolicyManagerService source: a
            // plain device admin's resetPassword throws
            // SecurityException("Cannot change current password") when
            // isLockScreenSecureUnchecked — before any policy check). The
            // description now says exactly when this power works and what
            // happens when it cannot.
            description = "Sets the other phone's screen-unlock PIN remotely " +
                "(4-16 letters/digits) — but ONLY while that phone has NO lock " +
                "set. Android 7+ forbids any app, even an active device admin, " +
                "from REPLACING a PIN/pattern that already exists; on a locked " +
                "phone you get an honest refusal naming exactly that (a different " +
                "PIN cannot help). Lock, wipe and camera block are unaffected.",
        ),
        PowerFeature(
            key = "wipe",
            title = "Factory Reset",
            subtitle = "Erase everything on that phone",
            kind = PowerKind.ACTION_WIPE,
            danger = true,
            description = "Erases EVERYTHING on the other phone — including this " +
                "app. No undo, no further reports. Optionally also erases the SD " +
                "card / shared storage (photos and downloads that live there).",
            warning = "Irreversible. The confirmation asks you to type RESET. " +
                "Only use this when the phone is truly gone.",
        ),
        PowerFeature(
            key = "mf",
            title = "Wrong-PIN Auto-Wipe",
            subtitle = "Factory-reset after N wrong unlock tries",
            kind = PowerKind.PICKER,
            danger = true,
            description = "The platform's own anti-brute-force power: after this " +
                "many wrong unlock attempts the phone factory-resets ITSELF. " +
                "Off by default; the wrong-PIN WATCH (the report you see on " +
                "the Sender) works regardless of this setting.",
            warning = "With this armed, a child typing wrong PINs playfully — or " +
                "a pocket full of accidental tries — can erase the phone. Choose " +
                "a number you actually mean. The confirmation asks you to type " +
                "the number.",
            options = listOf(
                PowerOption(0, "Off (default)"),
                PowerOption(10, "10 wrong tries"),
                PowerOption(20, "20 wrong tries"),
                PowerOption(30, "30 wrong tries"),
            ),
        ),
        PowerFeature(
            key = "ph",
            title = "PIN History",
            subtitle = "The last N PINs cannot be reused",
            kind = PowerKind.PICKER,
            description = "The platform's own anti-cycling power: when that " +
                "phone's unlock next changes, it cannot go BACK to any of its " +
                "last N PINs/passwords (a kid cycling 4 PINs to fool usage " +
                "reports keeps moving forward). Off by default.",
            options = listOf(
                PowerOption(0, "Off (no rule)"),
                PowerOption(3, "Last 3 PINs blocked"),
                PowerOption(5, "Last 5 PINs blocked"),
                PowerOption(10, "Last 10 PINs blocked"),
            ),
        ),
        PowerFeature(
            key = "lt",
            title = "Screen Lock Timeout",
            subtitle = "Maximum time before the screen locks",
            kind = PowerKind.PICKER,
            description = "Caps how long the other phone's screen can stay " +
                "unlocked after sleeping — a tighter cap means the phone locks " +
                "itself quickly (less use, more battery). \"No limit\" returns " +
                "the user's own setting.",
            options = listOf(
                PowerOption(0, "No limit (default)"),
                PowerOption(5_000, "5 seconds"),
                PowerOption(15_000, "15 seconds"),
                PowerOption(30_000, "30 seconds"),
                PowerOption(60_000, "1 minute"),
                PowerOption(300_000, "5 minutes"),
            ),
        ),
        PowerFeature(
            key = "st",
            title = "Screen Timeout",
            subtitle = "How long the screen stays awake",
            kind = PowerKind.PICKER,
            requiresWriteSettings = true,
            description = "Sets how long the other phone's display stays on " +
                "before sleeping — keep it awake longer (or sleep it sooner). " +
                "\"System default\" restores whatever the phone had before you " +
                "touched this.",
            warning = "Needs the one-time \"Modify system settings\" grant on " +
                "that phone (its Setup screen now includes the step). Without " +
                "it the phone answers \"write_settings_missing\".",
            options = listOf(
                PowerOption(0, "System default"),
                PowerOption(15_000, "15 seconds"),
                PowerOption(30_000, "30 seconds"),
                PowerOption(60_000, "1 minute"),
                PowerOption(300_000, "5 minutes"),
                PowerOption(600_000, "10 minutes"),
                PowerOption(1_800_000, "30 minutes"),
                PowerOption(86_400_000, "24 hours (max safe)"),
            ),
        ),
        PowerFeature(
            key = "so",
            title = "Stay Awake While Charging",
            subtitle = "Screen never sleeps while plugged in",
            kind = PowerKind.TOGGLE,
            requiresWriteSettings = true,
            description = "While the other phone is on the charger its screen " +
                "stays awake — snapshots, live view and realtime always find a " +
                "lit, working phone. It sleeps normally on battery.",
            warning = "Needs the one-time \"Modify system settings\" grant on " +
                "that phone (its Setup screen now includes the step). Without " +
                "it the phone answers \"write_settings_missing\".",
        ),
        PowerFeature(
            key = "cb",
            title = "Screen Capture Block",
            subtitle = "No screenshots or screen recording there",
            kind = PowerKind.TOGGLE,
            description = "Marks every screen of the other phone as secure — its " +
                "own apps cannot screenshot or screen-record anything: chats, " +
                "gallery, banking, everything.",
            warning = "While this is ON, YOUR OWN view of that phone's screen " +
                "stops working too — Snapshot, Live Screen and Screen Control " +
                "return black. Turn it OFF first when you need those. Photos, " +
                "live camera, audio and every other power keep working.",
        ),
        PowerFeature(
            key = "fp",
            title = "Fingerprint Unlock Block",
            subtitle = "Fingerprints cannot unlock that phone",
            kind = PowerKind.TOGGLE,
            description = "The keyguard stops accepting fingerprints — only the " +
                "PIN (the one you can set remotely) unlocks the phone. Enrolled " +
                "fingerprints stay enrolled; they simply stop working at the " +
                "lock screen until you turn this off.",
        ),
        PowerFeature(
            key = "fc",
            title = "Face Unlock Block",
            subtitle = "Face / iris cannot unlock that phone",
            kind = PowerKind.TOGGLE,
            description = "The keyguard stops accepting face and iris unlock — " +
                "only the PIN unlocks the phone. (Face and iris arrived on " +
                "phones from Android 8.1; an older phone answers honestly " +
                "that it has nothing to disable.)",
        ),
        PowerFeature(
            key = "sm",
            title = "Smart Lock Block",
            subtitle = "No auto-unlock at home / trusted devices",
            kind = PowerKind.TOGGLE,
            description = "Disables Smart Lock trust agents — the phone no longer " +
                "stays unlocked at trusted places, near trusted devices or by " +
                "voice match. Only the PIN unlocks.",
        ),
        PowerFeature(
            key = "nf",
            title = "Lock-Screen Notifications Block",
            subtitle = "Nothing readable on the lock screen",
            kind = PowerKind.TOGGLE,
            description = "Lock-screen notifications stop showing their content " +
                "(and cannot be replied to from the lock screen) — message " +
                "previews are only readable after unlocking with the PIN.",
        ),
        PowerFeature(
            key = "cm",
            title = "Lock-Screen Camera Block",
            subtitle = "No camera from the lock screen",
            kind = PowerKind.TOGGLE,
            description = "Removes the camera shortcut from the other phone's " +
                "lock screen — swiping to the camera while locked stops " +
                "working. The camera itself keeps working once unlocked (use " +
                "the Camera Block power for a full block).",
        ),
        PowerFeature(
            key = "sc",
            title = "Lock-Screen Shortcuts Block",
            subtitle = "No shortcuts or widgets on the lock screen",
            kind = PowerKind.TOGGLE,
            description = "Removes lock-screen shortcuts and widgets entirely — " +
                "nothing can be launched or used from that phone's lock " +
                "screen until it is unlocked.",
        ),
        PowerFeature(
            key = "at",
            title = "Force Network Time",
            subtitle = "The clock cannot be changed manually",
            kind = PowerKind.TOGGLE,
            description = "Forces the other phone's clock to network time — its " +
                "usage reports, timestamps and schedules cannot be fooled by " +
                "changing the clock. Some ROMs reserve this power for " +
                "system-owned admins; the phone answers honestly if refused.",
        ),
        PowerFeature(
            key = "mp",
            title = "Minimum PIN Length",
            subtitle = "Next PIN must be at least this long",
            kind = PowerKind.PICKER,
            description = "Sets a minimum length for the unlock PIN/password on " +
                "that phone. Applies to the NEXT PIN set (yours via Set New " +
                "Unlock PIN, or anyone's) — a current shorter PIN keeps working " +
                "until it is changed.",
            options = listOf(
                PowerOption(0, "Off (no rule)"),
                PowerOption(4, "4 characters"),
                PowerOption(6, "6 characters"),
                PowerOption(8, "8 characters"),
            ),
        ),
    )

    fun byKey(key: String?): PowerFeature? =
        (LOCAL + ADMIN).firstOrNull { it.key == key }
}

// ============================================================================
// Shared plumbing
// ============================================================================

/**
 * The hub and every feature screen share ONE activity-scoped
 * PowerViewModel — the picker selection set on the hub is what every
 * feature screen acts on (per-destination viewModels would each default
 * to this own phone and silently send commands nowhere).
 */
@Composable
private fun activityPowerViewModel(): PowerViewModel {
    val context = LocalContext.current
    // The app is single-activity (MainActivity : ComponentActivity) — the
    // context chain always lands on it; the cast documents that contract.
    val owner = remember(context) {
        var c: android.content.Context = context
        while (c !is ComponentActivity && c is ContextWrapper) c = c.baseContext
        // v1.23.33 (audit L-34): guarded cast — a non-activity context used
        // to ClassCastException raw; now a clear error names the problem.
        c as? ComponentActivity
            ?: error("PowerConsoleScreen must be hosted in a ComponentActivity")
    }
    return viewModel(viewModelStoreOwner = owner)
}

@Composable
private fun OnResumeEffect(onResume: () -> Unit) {
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) onResume()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
}

/** Display name for a device row (owner label > model; never the raw id). */
private fun deviceName(d: DeviceInfo): String =
    d.ownerLabel?.takeIf { it.isNotBlank() } ?: d.deviceName

// ============================================================================
// Hub
// ============================================================================

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PowerConsoleScreen(navController: NavHostController) {
    val viewModel = activityPowerViewModel()
    val state by viewModel.ui.collectAsState()
    OnResumeEffect { viewModel.refresh() }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        Text("Power Console", style = MaterialTheme.typography.headlineMedium, color = Amber)
        Text(
            "Every power the platform offers — each on its own screen.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))

        // ---- target picker (the Sender's compact shape) ----
        var expanded by remember { mutableStateOf(false) }
        val picked = state.devices.find { it.deviceId == state.targetDeviceId }
        val pickerText = when {
            state.loadingDevices -> "Loading devices..."
            picked != null ->
                deviceName(picked) + (if (picked.deviceId == state.ownDeviceId) " (this phone)" else "")
            else -> "Select a device"
        }
        ExposedDropdownMenuBox(
            expanded = expanded,
            onExpandedChange = {
                expanded = !expanded
                if (expanded) viewModel.refresh()
            },
            modifier = Modifier.fillMaxWidth(),
        ) {
            OutlinedTextField(
                value = pickerText,
                onValueChange = { },
                readOnly = true,
                label = { Text("Target Device (admin powers)") },
                modifier = Modifier.fillMaxWidth().menuAnchor(),
                shape = RoundedCornerShape(12.dp),
                trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
                colors = ExposedDropdownMenuDefaults.outlinedTextFieldColors(),
            )
            ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                // v1.23.33 (audit M-23): EVERY device is offered, offline
                // ones labeled — the dropdown used to show only ACTIVE
                // phones, so a stale phone could never be pre-configured
                // (the amber "applies at next check-in" path exists for
                // exactly that) and the auto-select's stale-list pick could
                // aim at a target the list did not even show.
                state.devices.forEach { device ->
                    val offline =
                        device.deviceId != state.ownDeviceId &&
                            System.currentTimeMillis() - device.lastSeen >=
                            com.signal.receiver.util.Presence.DEVICE_STALE_MS
                    DropdownMenuItem(
                        text = {
                            Text(
                                deviceName(device) +
                                    (if (device.deviceId == state.ownDeviceId) " (this phone)"
                                     else if (offline) " (offline)" else "")
                            )
                        },
                        onClick = {
                            viewModel.select(device.deviceId)
                            expanded = false
                        }
                    )
                }
                if (state.devices.isEmpty() && !state.loadingDevices) {
                    DropdownMenuItem(
                        text = { Text("No installed devices found") },
                        onClick = { },
                        enabled = false,
                    )
                }
            }
        }

        state.resultText.takeIf {
            it.isNotBlank() && (state.resultKey.isEmpty() || state.resultKey == "global")
        }?.let {
            Spacer(Modifier.height(8.dp))
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = resultColor(state),
            )
        }

        // ---- group 1: this phone ----
        Spacer(Modifier.height(16.dp))
        Text("This Phone — Keep-Alive", style = MaterialTheme.typography.titleMedium, color = Amber)
        Text(
            "Grants that keep THIS phone's app alive and reachable.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        PowerCatalog.LOCAL.forEach { feature ->
            PowerRow(
                title = feature.title,
                status = when (feature.key) {
                    "battery" -> if (state.permBattery) "Granted" else "Missing"
                    "exact_alarms" -> if (state.permExactAlarms) "Granted" else "Missing"
                    "data_saver" -> if (state.permDataSaver) "Granted" else "Missing"
                    else -> "Open"
                },
                good = when (feature.key) {
                    "battery" -> state.permBattery
                    "exact_alarms" -> state.permExactAlarms
                    "data_saver" -> state.permDataSaver
                    else -> true
                },
            ) { navController.navigate("power_feature/${feature.key}") }
        }

        // ---- group 2: the other phone ----
        Spacer(Modifier.height(16.dp))
        Text("Other Phone — Device Admin Powers", style = MaterialTheme.typography.titleMedium, color = Amber)
        Text(
            "Every option the device admin (activated on that phone during " +
                "setup) enables — the four v1.23.19 powers re-homed here plus " +
                "every remaining one. Needs a phone picked above.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        // v1.23.23: the admin health of the picked phone — a kid whose
        // Device admin is off does NOTHING with any command below.
        AdminHealthCard(picked, viewModel.powerErrText(picked))
        val targetIsOther = picked != null && picked.deviceId != state.ownDeviceId
        // v1.24.02: the LOCKDOWN preset — every restriction below in one tap.
        Spacer(Modifier.height(8.dp))
        LockdownCard(viewModel, state, enabled = targetIsOther)
        val cfg = AdminPowers.parse(picked?.powerCfg)
        PowerCatalog.ADMIN.forEach { feature ->
            PowerRow(
                title = feature.title,
                status = if (!targetIsOther) "pick a phone" else featureStatus(feature, cfg, picked),
                good = featureIsGood(feature, cfg, picked),
            ) { navController.navigate("power_feature/${feature.key}") }
        }

        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun PowerRow(title: String, status: String, good: Boolean, onClick: () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = DarkCard),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .clickable { onClick() },
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(title, color = Color.White, fontWeight = FontWeight.SemiBold)
                Text(
                    status,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (good) Success else Error,
                )
            }
            Icon(Icons.Filled.ChevronRight, contentDescription = null, tint = Amber)
        }
    }
}

/** The hub badge text for one ADMIN feature. */
private fun featureStatus(feature: PowerFeature, cfg: Map<String, Long>, picked: DeviceInfo?): String =
    when (feature.kind) {
        PowerKind.TOGGLE -> {
            if (feature.cameraBlock) {
                when (picked?.camBlockedOn) {
                    null -> "Working (never blocked)"
                    true -> "BLOCKED"
                    false -> "Working normally"
                }
            } else if ((cfg[feature.key] ?: 0L) != 0L) "ON" else "Off"
        }
        PowerKind.PICKER -> {
            val current = cfg[feature.key] ?: 0L
            feature.options.firstOrNull { it.value == current }?.label ?: "Default"
        }
        else -> "Ready"
    }

/** Green/red badge coloring: red only for actively-set blocking powers. */
private fun featureIsGood(feature: PowerFeature, cfg: Map<String, Long>, picked: DeviceInfo?): Boolean =
    when {
        feature.cameraBlock -> picked?.camBlockedOn != true
        feature.kind == PowerKind.TOGGLE -> (cfg[feature.key] ?: 0L) == 0L
        else -> true
    }

/** v1.23.23: the three-way result color (red refusal / amber deferred /
 *  green confirmed). */
private fun resultColor(state: PowerUiState): Color =
    when {
        state.isError -> Error
        state.isWarning -> Amber
        else -> Success
    }

/**
 * v1.23.23 ADMIN HEALTH CARD — the root-cause banner the owner was
 * missing. The kid phone reports `perm.deviceAdmin` with every heartbeat
 * (v1.8.0 permission health); when it is explicitly FALSE, every admin
 * power sent to that phone is refused with "device_admin_missing" — the
 * old UI still showed green, which is exactly the "shobuj feedback kintu
 * kaj hoy na" report. The card says WHAT is off and the ONE physical fix
 * (activation cannot be remote — Android requires the tap on that phone).
 * Below it, the kid-reported `powerErr` (v1.23.23) surfaces the LAST
 * refusal its own ~15-min re-assert hit, so a ROM-level refusal (e.g.
 * EMUI reserving force-network-time for device owners) is visible without
 * sending anything. Absent perm key (old build) / absent powerErr show
 * nothing — a present-false only, exactly like permHealthLabel.
 *
 *  v1.23.39: [powerErrText] carries the TRANSLATED refusal (the same
 *  [PowerViewModel.powerReasonText] mapping the result line uses) — the
 *  owner saw the raw "keyguard_biometrics_refused" machine string and
 *  had no way to know that ROM never grants that one power at all. The
 *  raw string stays as the fallback for unknown reasons.
 */
@Composable
private fun AdminHealthCard(picked: DeviceInfo?, powerErrText: String? = null) {
    if (picked == null) return
    val adminOff = picked.perm?.get("deviceAdmin") == false
    val powerErr = picked.powerErr?.takeIf { it.isNotBlank() }
    if (!adminOff && powerErr == null) return
    Card(
        colors = CardDefaults.cardColors(containerColor = Color(0x33FF5252)),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(12.dp)) {
            if (adminOff) {
                Row(verticalAlignment = Alignment.Top) {
                    Icon(Icons.Filled.Warning, contentDescription = null, tint = Error)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        "DEVICE ADMIN IS OFF on that phone — every power here shows " +
                            "green but does NOTHING until it is turned back on. Fix (needs " +
                            "that phone in hand, one tap): on that phone open this app → " +
                            "run its setup → Device admin → Activate.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
            if (powerErr != null) {
                if (adminOff) Spacer(Modifier.height(8.dp))
                Text(
                    "Last check-in on that phone refused: ${powerErrText ?: powerErr}. The setting stays " +
                        "saved and keeps retrying every ~15 min.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }
        }
    }
    Spacer(Modifier.height(8.dp))
}

// ============================================================================
// Feature screens — each power completely owns its screen
// ============================================================================

@Composable
fun PowerFeatureScreen(key: String?) {
    val viewModel = activityPowerViewModel()
    val state by viewModel.ui.collectAsState()
    OnResumeEffect { viewModel.refresh() }
    val pm = remember { viewModel.permissionManager }

    val feature = PowerCatalog.byKey(key)
    if (feature == null) {
        Column(Modifier.fillMaxSize().padding(24.dp)) {
            Text("Unknown power.", color = Error)
        }
        return
    }

    val picked = state.devices.find { it.deviceId == state.targetDeviceId }
    val targetIsOther = picked != null && picked.deviceId != state.ownDeviceId
    val cfg = AdminPowers.parse(picked?.powerCfg)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
    ) {
        Text(feature.title, style = MaterialTheme.typography.headlineSmall, color = Amber)
        Text(
            feature.subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))

        // Which phone this screen acts on (admin powers only).
        if (feature.kind != PowerKind.LOCAL_STATUS) {
            val targetName = picked?.let { deviceName(it) }
            Card(
                colors = CardDefaults.cardColors(containerColor = DarkCard),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    if (targetIsOther) "Phone: $targetName"
                    else "Pick the other phone on the POWER tab first.",
                    color = if (targetIsOther) Color.White else Error,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(12.dp),
                )
            }
            Spacer(Modifier.height(12.dp))
            // v1.23.23: the same admin-health banner as the hub — the
            // owner must see "that phone's Device admin is OFF" on the
            // very screen they are about to send a power from.
            AdminHealthCard(picked, viewModel.powerErrText(picked))
        }

        Text(
            feature.description,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )

        if (feature.warning.isNotBlank()) {
            Spacer(Modifier.height(10.dp))
            Card(
                colors = CardDefaults.cardColors(containerColor = Color(0x33FF5252)),
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    verticalAlignment = Alignment.Top,
                    modifier = Modifier.padding(12.dp),
                ) {
                    Icon(Icons.Filled.Warning, contentDescription = null, tint = Error)
                    Spacer(Modifier.width(10.dp))
                    Text(
                        feature.warning,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        when (feature.kind) {
            PowerKind.LOCAL_STATUS -> LocalGrantControls(feature, pm)
            PowerKind.TOGGLE -> ToggleControls(feature, viewModel, state, cfg, picked)
            PowerKind.PICKER -> PickerControls(feature, viewModel, state, cfg)
            PowerKind.ACTION_LOCK -> LockControls(feature, viewModel, state)
            PowerKind.ACTION_PIN -> PinControls(feature, viewModel, state)
            PowerKind.ACTION_WIPE -> WipeControls(feature, viewModel, state)
        }

        // v1.23.33 (audit M-26): this section shows only ITS OWN power's
        // verdict — the old single text surfaced a wipe's verdict under the
        // Screen Timeout screen.
        state.resultText.takeIf { it.isNotBlank() && state.resultKey == feature.key }?.let {
            Spacer(Modifier.height(12.dp))
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = resultColor(state),
            )
        }
        Spacer(Modifier.height(24.dp))
    }
}

// --------------------------------------------------------------- local grants

@Composable
private fun LocalGrantControls(feature: PowerFeature, pm: com.signal.receiver.permission.PermissionManager) {
    val granted = when (feature.key) {
        "battery" -> pm.isBatteryOptimizationExempt()
        "exact_alarms" -> pm.canScheduleExactAlarms()
        "data_saver" -> pm.isDataSaverExempt()
        else -> true
    }
    Text(
        if (granted) "Status: Granted ✓" else "Status: MISSING — tap Open and allow",
        color = if (granted) Success else Error,
        fontWeight = FontWeight.Bold,
    )
    Spacer(Modifier.height(12.dp))
    Button(
        onClick = {
            when (feature.key) {
                "battery" -> pm.requestBatteryOptimizationExemption()
                "exact_alarms" -> pm.openExactAlarmSettings()
                "data_saver" -> pm.openDataSaverSettings()
                else -> pm.openManufacturerBackgroundSettings()
            }
        },
        colors = ButtonDefaults.buttonColors(containerColor = Amber),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().height(52.dp),
    ) {
        Text(
            when (feature.key) {
                "oem" -> pm.oemBackgroundLabel() ?: "Open background settings"
                else -> "Open Settings"
            },
            color = Color.Black, fontWeight = FontWeight.Bold,
        )
    }
    Text(
        "You return from the system page and this screen re-checks itself.",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 8.dp),
    )
}

// -------------------------------------------------------------------- toggle

@Composable
private fun ToggleControls(
    feature: PowerFeature,
    viewModel: PowerViewModel,
    state: PowerUiState,
    cfg: Map<String, Long>,
    picked: DeviceInfo?,
) {
    val on = if (feature.cameraBlock) picked?.camBlockedOn == true
    else (cfg[feature.key] ?: 0L) != 0L

    Card(
        colors = CardDefaults.cardColors(containerColor = DarkCard),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth().padding(16.dp),
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    when {
                        state.busy -> "Sending the command…"
                        feature.cameraBlock -> if (on) "BLOCKED on that phone" else "Working on that phone"
                        else -> if (on) "ON on that phone" else "Off on that phone"
                    },
                    color = if (on) Error else Color.White,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    "Last state synced from that phone's device doc — the phone itself re-asserts it every ~15 min.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Switch(
                checked = on,
                onCheckedChange = { enable ->
                    if (feature.cameraBlock) {
                        viewModel.toggleCameraBlock(enable)
                    } else {
                        viewModel.sendPower(
                            feature.key,
                            if (enable) 1L else 0L,
                            if (enable) "${feature.title} is now ON on that phone."
                            else "${feature.title} turned off on that phone.",
                        )
                    }
                },
                enabled = !state.busy,
                colors = SwitchDefaults.colors(checkedTrackColor = Error),
            )
        }
    }
}

// -------------------------------------------------------------------- picker

@Composable
private fun PickerControls(
    feature: PowerFeature,
    viewModel: PowerViewModel,
    state: PowerUiState,
    cfg: Map<String, Long>,
) {
    // A phone the owner never configured reports "no key" — for every
    // picker that IS the option-0 default (Off / System default), so a
    // missing key and an explicit 0 read the same on both sides.
    val current = cfg[feature.key] ?: 0L
    var chosen by remember(feature.key, current) {
        mutableStateOf(feature.options.firstOrNull { it.value == current }?.value ?: feature.options.first().value)
    }
    var confirmOpen by remember { mutableStateOf(false) }

    Card(
        colors = CardDefaults.cardColors(containerColor = DarkCard),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp)) {
            Text("Current on that phone:", color = Color.White, fontWeight = FontWeight.SemiBold)
            Text(
                feature.options.firstOrNull { it.value == current }?.label ?: "Default",
                color = Amber,
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(8.dp))
            feature.options.forEach { option ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { chosen = option.value },
                ) {
                    RadioButton(selected = chosen == option.value, onClick = { chosen = option.value })
                    Text(option.label, color = MaterialTheme.colorScheme.onSurface)
                }
            }
        }
    }
    Spacer(Modifier.height(12.dp))
    Button(
        onClick = { if (feature.danger && chosen != 0L) confirmOpen = true else applyPick(feature, viewModel, chosen) },
        enabled = !state.busy,
        colors = ButtonDefaults.buttonColors(
            containerColor = if (feature.danger) Error else Amber
        ),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().height(52.dp),
    ) {
        Text(
            if (state.busy) "SENDING…" else "APPLY ON THAT PHONE",
            color = if (feature.danger) Color.White else Color.Black,
            fontWeight = FontWeight.Bold,
        )
    }

    if (confirmOpen) {
        ConfirmDialog(
            title = "Arm ${feature.title}?",
            body = when (feature.key) {
                "mf" -> "After $chosen wrong unlock tries that phone ERASES ITSELF. " +
                    "Type $chosen to arm this."
                else -> "Type GO to apply this on that phone."
            },
            expected = when (feature.key) {
                "mf" -> chosen.toString()
                else -> "GO"
            },
            onConfirm = { applyPick(feature, viewModel, chosen) },
            onDismiss = { confirmOpen = false },
        )
    }
}

private fun applyPick(feature: PowerFeature, viewModel: PowerViewModel, value: Long) {
    val label = feature.options.firstOrNull { it.value == value }?.label ?: "set"
    viewModel.sendPower(
        feature.key, value,
        "${feature.title} set to \"$label\" on that phone" +
            (if (feature.key == "mp" && value > 0) " — applies to the NEXT PIN set." else "") + ".",
    )
}

// ------------------------------------------------------------- action powers

@Composable
private fun LockControls(feature: PowerFeature, viewModel: PowerViewModel, state: PowerUiState) {
    Button(
        onClick = { viewModel.lockNow() },
        enabled = !state.busy,
        colors = ButtonDefaults.buttonColors(containerColor = Error),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().height(56.dp),
    ) {
        Text(
            if (state.busy) "LOCKING…" else "🔒 LOCK SCREEN NOW",
            color = Color.White, fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun PinControls(feature: PowerFeature, viewModel: PowerViewModel, state: PowerUiState) {
    // v1.23.33 (audit L-30): plain remember, NOT rememberSaveable — the old
    // state rode the saved-instance Bundle (process death / rotation kept
    // the plaintext PIN in the system's saved-state store).
    var pin by remember { mutableStateOf("") }
    var repeat by remember { mutableStateOf("") }

    OutlinedTextField(
        value = pin,
        onValueChange = { if (it.length <= 16) pin = it.filter { c -> c.isLetterOrDigit() } },
        label = { Text("New PIN (4-16 letters/digits)") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        singleLine = true,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(8.dp))
    OutlinedTextField(
        value = repeat,
        onValueChange = { if (it.length <= 16) repeat = it.filter { c -> c.isLetterOrDigit() } },
        label = { Text("Repeat the PIN") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        singleLine = true,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(12.dp))
    Button(
        // v1.23.33 (audit L-30): the PIN leaves the screen the moment it is
        // sent — it used to stay in the field after a successful command
        // (shoulder-surfing exposure for as long as the screen stayed open).
        onClick = {
            if (pin == repeat && pin.length >= 4) {
                viewModel.setPin(pin)
                pin = ""
                repeat = ""
            }
        },
        enabled = !state.busy && pin.length >= 4,
        colors = ButtonDefaults.buttonColors(containerColor = Amber),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().height(52.dp),
    ) {
        Text(
            if (state.busy) "SETTING…" else "🔑 SET THE NEW PIN",
            color = Color.Black, fontWeight = FontWeight.Bold,
        )
    }
    if (pin.isNotBlank() && repeat.isNotBlank() && pin != repeat) {
        Text(
            "The two PINs do not match — nothing was sent.",
            color = Error,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

@Composable
private fun WipeControls(feature: PowerFeature, viewModel: PowerViewModel, state: PowerUiState) {
    var word by rememberSaveable { mutableStateOf("") }
    var ext by rememberSaveable { mutableStateOf(false) }
    var confirmOpen by rememberSaveable { mutableStateOf(false) }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Checkbox(checked = ext, onCheckedChange = { ext = it })
        Column {
            Text("Also erase SD card / shared storage", color = MaterialTheme.colorScheme.onSurface)
            Text(
                "Photos and downloads that live on the card go too.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    Spacer(Modifier.height(12.dp))
    OutlinedTextField(
        value = word,
        onValueChange = { word = it.uppercase().take(10) },
        label = { Text("Type RESET to enable the button") },
        singleLine = true,
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(12.dp))
    Button(
        onClick = { confirmOpen = true },
        enabled = !state.busy && word == "RESET",
        colors = ButtonDefaults.buttonColors(containerColor = Error),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth().height(56.dp),
    ) {
        Text(
            if (state.busy) "WIPING…" else "💥 FACTORY RESET (WIPE)",
            color = Color.White, fontWeight = FontWeight.Bold,
        )
    }

    if (confirmOpen) {
        ConfirmDialog(
            title = "Erase that phone?",
            body = "This factory-resets the other phone" +
                (if (ext) " INCLUDING its SD card / shared storage" else "") +
                ". The app is erased with everything else and can never report " +
                "again. Type RESET once more.",
            expected = "RESET",
            onConfirm = { viewModel.wipeNow(ext) },
            onDismiss = { confirmOpen = false },
        )
    }
}

// ------------------------------------------------------------------- dialog

@Composable
private fun LockdownCard(viewModel: PowerViewModel, state: PowerUiState, enabled: Boolean) {
    var confirm by remember { mutableStateOf(false) }
    Card(
        colors = CardDefaults.cardColors(containerColor = DarkCard),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text("Quick Preset", style = MaterialTheme.typography.titleSmall, color = Amber)
            Text(
                "LOCKDOWN flips every restriction below ON at its strictest with one " +
                    "command — all six lock-screen blocks, screen-capture block, a 30 s " +
                    "lock timeout, a 6-character minimum PIN and forced network time. LIFT " +
                    "turns exactly those back off. The wrong-PIN auto-wipe is never touched " +
                    "by a preset.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(10.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Button(
                    onClick = { confirm = true },
                    enabled = enabled && !state.busy,
                    colors = ButtonDefaults.buttonColors(containerColor = Error),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f).height(52.dp),
                ) {
                    Text("🔒 LOCKDOWN", color = Color.White, fontWeight = FontWeight.Bold)
                }
                Button(
                    onClick = { viewModel.liftLockdown() },
                    enabled = enabled && !state.busy,
                    colors = ButtonDefaults.buttonColors(containerColor = Success),
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.weight(1f).height(52.dp),
                ) {
                    Text("LIFT", color = Color.Black, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Apply LOCKDOWN?", color = Error) },
            text = {
                Text(
                    "This blocks every lock-screen feature on the other phone, caps its " +
                        "lock timeout at 30 seconds and sets a 6-character minimum for its " +
                        "NEXT PIN. Reversible any time with LIFT. It does NOT arm the " +
                        "wrong-PIN auto-wipe.",
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = { viewModel.lockdown(); confirm = false }) {
                    Text("LOCKDOWN", color = Error, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun ConfirmDialog(
    title: String,
    body: String,
    expected: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    var typed by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, color = Error) },
        text = {
            Column {
                Text(body, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = typed,
                    onValueChange = { typed = it.take(10) },
                    singleLine = true,
                    label = { Text("Type $expected") },
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(); onDismiss() },
                enabled = typed == expected,
            ) { Text("CONFIRM", color = Error, fontWeight = FontWeight.Bold) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
