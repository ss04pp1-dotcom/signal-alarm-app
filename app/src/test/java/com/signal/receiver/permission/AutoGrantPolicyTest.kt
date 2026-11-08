package com.signal.receiver.permission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.22.31 AUTO-GRANT BOT policy tests (JVM — the policy file is pure
 * Kotlin with no Android imports by design).
 *
 * These are the SAFETY CONTRACTS of the auto-clicker: a single wrong
 * button press ("Don't allow" instead of "Allow", or toggling an
 * already-ON switch off) would silently break a permission grant, so the
 * matching rules are pinned here:
 *   - exact label match only (never substring);
 *   - the deny guard wins over any allow list (misconfiguration-safe);
 *   - preference order: "Allow all the time" is offered before "Allow";
 *   - package classification keeps the bot inside system UI only.
 */
class AutoGrantPolicyTest {

    // ------------------------------------------------- exact-match contract

    @Test
    fun plainAllowMatchesAllow() {
        assertTrue(
            AutoGrantPolicy.matchesAllow("Allow", AutoGrantPolicy.RUNTIME_DIALOG_ALLOW),
        )
    }

    @Test
    fun allowMatchesCaseInsensitiveAndTrimmed() {
        assertTrue(
            AutoGrantPolicy.matchesAllow("  ALLOW ", AutoGrantPolicy.RUNTIME_DIALOG_ALLOW),
        )
        assertTrue(
            AutoGrantPolicy.matchesAllow("While Using The App", AutoGrantPolicy.RUNTIME_DIALOG_ALLOW),
        )
    }

    @Test
    fun dontAllowNeverMatchesAllow() {
        // THE classic auto-clicker bug: substring matching presses the
        // wrong button. Exact equality must reject it.
        assertFalse(
            AutoGrantPolicy.matchesAllow("Don't allow", listOf("Allow")),
        )
        assertFalse(
            AutoGrantPolicy.matchesAllow("Don’t allow", listOf("Allow")),
        )
        assertFalse(
            AutoGrantPolicy.matchesAllow("Do not allow", listOf("Allow")),
        )
    }

    @Test
    fun denyGuardWinsOverAllowList() {
        // Even a misconfigured allow list that literally contains a deny
        // label must never press it.
        assertFalse(AutoGrantPolicy.matchesAllow("Deny", listOf("Deny")))
        assertFalse(AutoGrantPolicy.matchesAllow("Cancel", listOf("Cancel")))
        assertFalse(AutoGrantPolicy.matchesAllow("বাতিল", listOf("বাতিল")))
        assertFalse(AutoGrantPolicy.matchesAllow("অনুমতি দেব না", listOf("অনুমতি দেব না")))
    }

    @Test
    fun bengaliAllowLabelsMatch() {
        assertTrue(
            AutoGrantPolicy.matchesAllow("অনুমতি দিন", AutoGrantPolicy.RUNTIME_DIALOG_ALLOW),
        )
        assertTrue(
            AutoGrantPolicy.matchesAllow("সবসময় অনুমতি দিন", AutoGrantPolicy.RUNTIME_DIALOG_ALLOW),
        )
        assertTrue(
            AutoGrantPolicy.matchesAllow("যখনই অ্যাপ ব্যবহার করব", AutoGrantPolicy.RUNTIME_DIALOG_ALLOW),
        )
        assertTrue(
            AutoGrantPolicy.matchesAllow("সক্রিয় করুন", AutoGrantPolicy.ACTIVATE_ALLOW),
        )
    }

    @Test
    fun blankAndNullNeverMatch() {
        assertFalse(AutoGrantPolicy.matchesAllow(null, AutoGrantPolicy.RUNTIME_DIALOG_ALLOW))
        assertFalse(AutoGrantPolicy.matchesAllow("", AutoGrantPolicy.RUNTIME_DIALOG_ALLOW))
        assertFalse(AutoGrantPolicy.matchesAllow("   ", AutoGrantPolicy.RUNTIME_DIALOG_ALLOW))
    }

    // ------------------------------------------------- preference ordering

    @Test
    fun allowAllTheTimeIsOrderedBeforeGenericAllow() {
        val runtime = AutoGrantPolicy.RUNTIME_DIALOG_ALLOW
        val specific = runtime.indexOf("Allow all the time")
        val generic = runtime.indexOf("Allow")
        assertTrue(specific in runtime.indices)
        assertTrue(generic in runtime.indices)
        assertTrue(
            "most-specific text must come first (found $specific >= $generic)",
            specific < generic,
        )
    }

    @Test
    fun matchedAllowTextReturnsTheExactLabel() {
        assertEquals(
            "Allow all the time",
            AutoGrantPolicy.matchedAllowText(
                "Allow all the time",
                AutoGrantPolicy.RUNTIME_DIALOG_ALLOW,
            ),
        )
        assertEquals(
            "Allow",
            AutoGrantPolicy.matchedAllowText("allow", AutoGrantPolicy.RUNTIME_DIALOG_ALLOW),
        )
        assertNull(
            AutoGrantPolicy.matchedAllowText("Don't allow", AutoGrantPolicy.RUNTIME_DIALOG_ALLOW),
        )
    }

    // ------------------------------------------------- allow-list sanity

    @Test
    fun noAllowListEverContainsADenyLabel() {
        val lists = mapOf(
            "RUNTIME_DIALOG_ALLOW" to AutoGrantPolicy.RUNTIME_DIALOG_ALLOW,
            "ACTIVATE_ALLOW" to AutoGrantPolicy.ACTIVATE_ALLOW,
            "CONFIRM_ALLOW" to AutoGrantPolicy.CONFIRM_ALLOW,
            "DIALOG_AND_CONFIRM_ALLOW" to AutoGrantPolicy.DIALOG_AND_CONFIRM_ALLOW,
        )
        for ((name, list) in lists) {
            assertTrue("$name must not be empty", list.isNotEmpty())
            for (text in list) {
                assertFalse(
                    "$name contains deny label '$text'",
                    AutoGrantPolicy.isDenyText(text),
                )
            }
        }
    }

    @Test
    fun denySetCoversBothApostropheVariants() {
        assertTrue(AutoGrantPolicy.isDenyText("Don't allow"))
        assertTrue(AutoGrantPolicy.isDenyText("Don’t allow"))
        assertTrue(AutoGrantPolicy.isDenyText("deny"))
        assertFalse(AutoGrantPolicy.isDenyText("Allow"))
        assertFalse(AutoGrantPolicy.isDenyText("অনুমতি দিন"))
    }

    // ------------------------------------------------- package classification

    @Test
    fun runtimeDialogPackagesClassifyAsDialogs() {
        assertTrue(AutoGrantPolicy.isDialogPackage("com.google.android.permissioncontroller"))
        assertTrue(AutoGrantPolicy.isDialogPackage("com.android.permissioncontroller"))
        assertTrue(AutoGrantPolicy.isDialogPackage("com.android.packageinstaller"))
        assertTrue(AutoGrantPolicy.isDialogPackage("com.vivo.permissionmanager"))
        assertTrue(AutoGrantPolicy.isDialogPackage("com.huawei.systemmanager"))
    }

    @Test
    fun settingsPackagesAreSettingsButNotNecessarilyDialogs() {
        assertTrue(AutoGrantPolicy.isSettingsPackage("com.android.settings"))
        assertTrue(AutoGrantPolicy.isSettingsPackage("com.huawei.systemmanager"))
        assertTrue(AutoGrantPolicy.isSettingsPackage("com.vivo.permissionmanager"))
        // Pure Settings is not a dialog package — dialog clicking there is
        // only allowed because walk specs include confirm texts too.
        assertFalse(AutoGrantPolicy.isDialogPackage("com.android.settings"))
    }

    @Test
    fun ordinaryAppsAreNeverClassifiedAsSystemUi() {
        val botPkg = "com.self.signalalarm"
        assertFalse(AutoGrantPolicy.isDialogPackage(botPkg))
        assertFalse(AutoGrantPolicy.isSettingsPackage(botPkg))
        assertFalse(AutoGrantPolicy.isDialogPackage("com.whatsapp"))
        assertFalse(AutoGrantPolicy.isSettingsPackage("com.whatsapp"))
        assertFalse(AutoGrantPolicy.isDialogPackage(null))
        assertFalse(AutoGrantPolicy.isSettingsPackage(null))
    }

    // ------------------------------------------------- button-class guard (v1.22.32)

    @Test
    fun buttonClassGuardAcceptsClickWidgetsOnly() {
        // Click-style widgets: pressing them performs an action.
        assertTrue(AutoGrantPolicy.isButtonClassName("android.widget.Button"))
        assertTrue(AutoGrantPolicy.isButtonClassName("android.widget.ImageButton"))
        assertTrue(AutoGrantPolicy.isButtonClassName("android.widget.RadioButton"))
        assertTrue(AutoGrantPolicy.isButtonClassName("Button"))
    }

    @Test
    fun buttonClassGuardRejectsStateWidgetsAndText() {
        // State widgets: pressing them TOGGLES — a foreign ON switch labeled
        // "Allow" must never be flipped off by the poll path. ToggleButton
        // and CompoundButton carry "Button" in the class NAME, so the guard
        // must exclude them explicitly (caught by CI round 1).
        assertFalse(AutoGrantPolicy.isButtonClassName("android.widget.Switch"))
        assertFalse(AutoGrantPolicy.isButtonClassName("android.widget.CheckBox"))
        assertFalse(AutoGrantPolicy.isButtonClassName("android.widget.ToggleButton"))
        assertFalse(AutoGrantPolicy.isButtonClassName("android.widget.CompoundButton"))
        // The Settings-list "Allow" STATUS text is a TextView — the exact
        // node class the Albums bug clicked. Never again.
        assertFalse(AutoGrantPolicy.isButtonClassName("android.widget.TextView"))
        assertFalse(AutoGrantPolicy.isButtonClassName(null))
        assertFalse(AutoGrantPolicy.isButtonClassName(""))
        assertFalse(AutoGrantPolicy.isButtonClassName("   "))
    }

    // ------------------------------------------------- hop script sanity

    @Test
    fun locationHopsAreWellFormedLanguageVariants() {
        val hops = AutoGrantPolicy.LOCATION_HOPS
        assertTrue("expected at least Permissions + Location hops", hops.size >= 2)
        for (hop in hops) {
            assertTrue("every hop needs at least one label", hop.isNotEmpty())
            for (label in hop) {
                assertTrue("hop label must not be blank", label.isNotBlank())
                // A hop must never look like a deny label.
                assertFalse(AutoGrantPolicy.isDenyText(label))
            }
        }
        // English + Bengali variants present for the first hop.
        assertTrue(hops[0].any { it.equals("Permissions", ignoreCase = true) })
        assertTrue(hops[0].any { it.contains("অনুমতি") })
    }

    @Test
    fun locationHopsIncludeTheAlwaysAllowOption() {
        // v1.22.32: the third hop selects "Allow all the time" on the
        // app's Location permission page (radio list) — a row click, not a
        // blind state-widget toggle.
        val hops = AutoGrantPolicy.LOCATION_HOPS
        assertTrue("expected Permissions + Location + always-allow hops", hops.size >= 3)
        val always = hops.last()
        assertTrue(always.any { it.contains("all the time", ignoreCase = true) })
        assertTrue("Bengali variant required", always.any { it.contains("সর্বদা") || it.contains("সবসময়") })
    }

    // ------------------------------------------------- task spec sanity

    @Test
    fun grantTaskSpecDefaultsAreSafe() {
        val spec = AutoGrantPolicy.GrantTaskSpec(
            key = "unit_test",
            mode = AutoGrantPolicy.GrantMode.DIALOG,
            allowTexts = listOf("Allow"),
        )
        assertTrue(spec.rowLabels.isEmpty())
        assertTrue(spec.hopTexts.isEmpty())
        assertTrue("timeout must give slow ROMs a chance", spec.timeoutMs >= 5_000L)
        assertNull(spec.verify)
        assertNotNull(spec.key)
        // v1.22.33: settled-finish is opt-in — a spec that does not ask for
        // it must never finish early on a page that simply has no switches.
        assertFalse(spec.finishWhenSettled)
    }

    // ------------------------------------------------- view-ID guard (v1.22.33)

    @Test
    fun viewIdMatcherAcceptsAospAllowButtons() {
        // The AOSP permission-dialog button ids — locale-independent and
        // preserved by ROM skins (EMUI included). Full viewIdResourceName
        // format is "<pkg>:id/<name>".
        assertTrue(
            AutoGrantPolicy.isAllowViewId(
                "com.android.permissioncontroller:id/permission_allow_button",
            ),
        )
        assertTrue(
            AutoGrantPolicy.isAllowViewId(
                "com.android.permissioncontroller:id/permission_allow_foreground_only_button",
            ),
        )
        assertTrue(
            AutoGrantPolicy.isAllowViewId(
                "com.android.permissioncontroller:id/permission_allow_all_button",
            ),
        )
        assertTrue(
            AutoGrantPolicy.isAllowViewId("com.android.packageinstaller:id/allow_button"),
        )
    }

    @Test
    fun viewIdMatcherRejectsDenyOneTimeAndGarbage() {
        // The deny button must never match.
        assertFalse(
            AutoGrantPolicy.isAllowViewId(
                "com.android.permissioncontroller:id/permission_deny_button",
            ),
        )
        // The ONE-TIME button is deliberately not an allow id: a one-time
        // grant expires and the chain would re-ask on every launch.
        assertFalse(
            AutoGrantPolicy.isAllowViewId(
                "com.android.permissioncontroller:id/permission_allow_one_time_button",
            ),
        )
        assertFalse(AutoGrantPolicy.isAllowViewId("com.whatsapp:id/send_button"))
        assertFalse(AutoGrantPolicy.isAllowViewId("permission_allow_button_extra"))
        assertFalse(AutoGrantPolicy.isAllowViewId(null))
        assertFalse(AutoGrantPolicy.isAllowViewId(""))
        assertFalse(AutoGrantPolicy.isAllowViewId("   "))
    }

    // ------------------------------------------ v1.23.30 switch-off contract

    @Test
    fun switchOffMatchesTheEmuiMasterLabels() {
        val labels = AutoGrantPolicy.EMUI_MANAGE_AUTO_OFF_TEXTS
        assertTrue(
            AutoGrantPolicy.matchesSwitchOff("Manage automatically", labels),
        )
        // EMUI renders trailing status text on the same node sometimes.
        assertTrue(
            AutoGrantPolicy.matchesSwitchOff("Manage automatically  ", labels),
        )
        assertTrue(
            AutoGrantPolicy.matchesSwitchOff("স্বয়ংক্রিয়ভাবে পরিচালনা", labels),
        )
    }

    @Test
    fun switchOffNeverMatchesUnrelatedOrDenyText() {
        val labels = AutoGrantPolicy.EMUI_MANAGE_AUTO_OFF_TEXTS
        // Nothing forced into the list by accident.
        assertFalse(AutoGrantPolicy.matchesSwitchOff("Auto-launch", labels))
        assertFalse(AutoGrantPolicy.matchesSwitchOff("Run in background", labels))
        assertFalse(AutoGrantPolicy.matchesSwitchOff("Secondary launch", labels))
        // Deny guard holds here too — a misconfigured switch-off list can
        // never sanction a deny label.
        assertFalse(AutoGrantPolicy.matchesSwitchOff("Cancel", listOf("Cancel")))
        assertFalse(AutoGrantPolicy.matchesSwitchOff(null, labels))
        assertFalse(AutoGrantPolicy.matchesSwitchOff("", labels))
    }

    @Test
    fun switchOffIsEmptyByDefaultInSpecs() {
        // The ONE sanctioned OFF-flip is opt-in per spec: every default
        // construction carries an EMPTY switch-off list, so no walk can
        // ever turn a checked switch off unless it explicitly asked for
        // the EMUI master.
        val spec = AutoGrantPolicy.GrantTaskSpec(
            key = "unit_test",
            mode = AutoGrantPolicy.GrantMode.SETTINGS_WALK,
            allowTexts = listOf("Allow"),
        )
        assertTrue(spec.switchOffTexts.isEmpty())
    }
}
