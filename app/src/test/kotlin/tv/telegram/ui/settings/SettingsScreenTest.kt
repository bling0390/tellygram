@file:OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)

package tv.telegram.ui.settings

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast
import tv.telegram.td.AuthState
import tv.telegram.td.TdUser
import tv.telegram.ui.Language
import tv.telegram.ui.BrowseMode
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.focus.FocusRequester

private class FakeSettingsState(private val bio: String = "i love tellygram") : SettingsState {
    override val authState: StateFlow<AuthState> = MutableStateFlow(AuthState.Ready)
    override val currentUser: StateFlow<TdUser?> = MutableStateFlow(
        TdUser(
            id = 123456,
            firstName = "Jason",
            lastName = "",
            username = "jason",
            phoneNumber = "+86 12345678910",
            bio = bio,
        ),
    )
    var logOutCalled = false
    override val language: StateFlow<Language> = MutableStateFlow(Language.English)
    var chosen: Language? = null
    override fun setLanguage(lang: Language) {
        chosen = lang
    }

    override val browseMode: StateFlow<BrowseMode> = MutableStateFlow(BrowseMode.Normal)
    var chosenBrowseMode: BrowseMode? = null
    override fun setBrowseMode(mode: BrowseMode) {
        chosenBrowseMode = mode
    }

    override fun logOut() {
        logOutCalled = true
    }
}

/**
 * The rebuilt settings page: the section list drives the pane, and the About pane is
 * the three rows the frames draw.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class SettingsScreenTest {

    @get:Rule
    val rule = createComposeRule()

    private val state = FakeSettingsState()

    private fun show(
        versionName: String = "9.9.9-test",
        checkForUpdate: suspend (String) -> UpdateCheck = { UpdateCheck.UpToDate },
        updateState: UpdateUiState = UpdateUiState.Idle,
        onUpdate: (String) -> Unit = {},
        onInstallUpdate: () -> Unit = {},
    ) {
        rule.setContent {
            SettingsScreen(
                state = state,
                versionName = versionName,
                checkForUpdate = checkForUpdate,
                updateState = updateState,
                onUpdate = onUpdate,
                onInstallUpdate = onInstallUpdate,
            )
        }
        rule.waitForIdle()
    }

    /**
     * Moves the way a remote does. Taking focus is what selects a section now
     * (2026-10-15), so the focus request alone already switches the pane; the OK press
     * stays in to cover the key path.
     */
    private fun select(section: String) {
        rule.onNodeWithTag("settings-section-$section").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-section-$section").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
    }

    @Test
    fun `choosing About renders the three rows the frames draw`() {
        show()
        select("About")

        rule.onNodeWithText("Version").assertExists()
        rule.onNodeWithText("9.9.9-test").assertExists()
        rule.onNodeWithText("License").assertExists()
        rule.onNodeWithText("GPL-3.0").assertExists()
        rule.onNodeWithText("Check for updates").assertExists()
    }

    @Test
    fun `the version row reports the build's own versionName`() {
        show(versionName = "1.2.3-probe")
        select("About")
        rule.onNodeWithText("1.2.3-probe").assertExists()
    }

    @Test
    fun `checking for updates reports the latest version`() {
        show()
        select("About")
        ShadowToast.reset()

        rule.onNodeWithTag("settings-check-updates").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-check-updates").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()

        assertEquals(
            "You are on the latest version (9.9.9-test).",
            ShadowToast.getTextOfLatestToast(),
        )
        rule.onNodeWithText("You are on the latest version (9.9.9-test).").assertDoesNotExist()
        rule.onNodeWithTag("settings-check-updates").assertIsFocused()
    }

    @Test
    fun `a failed check shows a toast and leaves focus on the row`() {
        show(checkForUpdate = { UpdateCheck.Failed(UpdateFailure.Http) })
        select("About")
        ShadowToast.reset()

        rule.onNodeWithTag("settings-check-updates").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-check-updates").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()

        assertEquals(
            "GitHub answered with an error. Try again later.",
            ShadowToast.getTextOfLatestToast(),
        )
        rule.onNodeWithText("GitHub answered with an error. Try again later.").assertDoesNotExist()
        rule.onNodeWithTag("settings-check-updates").assertIsFocused()
    }

    @Test
    fun `a newer release shows its version and notes and asks to update`() {
        var updateVersion: String? = null
        show(
            checkForUpdate = { UpdateCheck.Available("1.0.129", "• Fix stuff") },
            onUpdate = { version -> updateVersion = version },
        )
        select("About")

        rule.onNodeWithTag("settings-check-updates").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-check-updates").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()

        rule.onNodeWithText("Version 1.0.129 is available").assertExists()
        rule.onNodeWithText("• Fix stuff").assertExists()
        rule.onNodeWithText("Update").assertExists()

        rule.onNodeWithTag("settings-update-confirm").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-update-confirm").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()

        assertEquals("1.0.129", updateVersion)
        rule.onNodeWithText("Version 1.0.129 is available").assertDoesNotExist()
    }

    @Test
    fun `an update in progress shows the background preparing label`() {
        show(updateState = UpdateUiState.Running(UpdateStage.Building))
        select("About")
        rule.onNodeWithText("Preparing update in the background…").assertExists()
    }

    @Test
    fun `a downloaded update row starts the installer`() {
        var installed = false
        show(
            updateState = UpdateUiState.Ready("2.0.0", "/tmp/update.apk", 123L),
            onInstallUpdate = { installed = true },
        )
        select("About")

        rule.onNodeWithText("Update downloaded — press OK to install").assertExists()
        rule.onNodeWithTag("settings-check-updates").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-check-updates")
            .performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()

        assertTrue(installed)
    }

    @Test
    fun `a failed update retries the same target version`() {
        var retried: String? = null
        show(
            updateState = UpdateUiState.Failed("boom", targetVersion = "1.0.129"),
            onUpdate = { version -> retried = version },
        )
        select("About")

        rule.onNodeWithText("Update failed — press OK to retry").assertExists()
        rule.onNodeWithTag("settings-check-updates").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-check-updates")
            .performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()

        assertEquals("1.0.129", retried)
    }

    @Test
    fun `choosing a language reports it`() {
        show()
        select("PreferredLanguage")
        rule.onNodeWithText("English").assertExists()
    }

    @Test
    fun `the account pane lists id, username, phone and bio`() {
        show()
        select("Accounts")
        rule.onNodeWithText("ID").assertExists()
        rule.onNodeWithText("123456").assertExists()
        rule.onNodeWithText("Username").assertExists()
        rule.onNodeWithText("jason").assertExists()
        rule.onNodeWithText("Phone").assertExists()
        // Shown in full, per the design.
        rule.onNodeWithText("+86 12345678910").assertExists()
        rule.onNodeWithText("BIO").assertExists()
        rule.onNodeWithText("i love tellygram").assertExists()
    }

    @Test
    fun `the log out row opens the dialog with cancel focused`() {
        show()
        select("Accounts")
        rule.onNodeWithTag("settings-log-out").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-log-out").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()

        rule.onNodeWithTag("settings-logout-dialog").assertExists()
        rule.onNodeWithTag("settings-logout-cancel").assertIsFocused()
    }

    @Test
    fun `cancel closes the dialog and confirm reports the sign-out`() {
        show()
        select("Accounts")
        rule.onNodeWithTag("settings-log-out").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-log-out").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        rule.onNodeWithTag("settings-logout-cancel").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        rule.onNodeWithTag("settings-logout-dialog").assertDoesNotExist()
        assertFalse(state.logOutCalled)

        // Re-open and confirm.
        rule.onNodeWithTag("settings-log-out").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-log-out").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        // Walk to the action button the way a D-pad does — Right from Cancel. Requesting
        // focus programmatically here would lose to the dialog's opening focus dance.
        rule.onNodeWithTag("settings-logout-cancel").performKeyInput { pressKey(Key.DirectionRight) }
        rule.waitForIdle()
        rule.onNodeWithTag("settings-logout-confirm").assertIsFocused()
        rule.onNodeWithTag("settings-logout-confirm").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        assertTrue(state.logOutCalled)
    }

@Test
    fun `a long value stays one line`() {
        // Option A: the value ellipsizes inside the width the row hands it, so it must
        // render exactly as tall as a short one. Comparing two values measured in the
        // same composition avoids depending on density or on a hard-coded pixel size.
        val long = "x".repeat(400)
        rule.setContent {
            SettingsScreen(state = FakeSettingsState(bio = long), versionName = "9.9.9-test")
        }
        rule.waitForIdle()

        val shortValue = rule.onNodeWithText("jason").getUnclippedBoundsInRoot()
        val longValue = rule.onNodeWithText(long).getUnclippedBoundsInRoot()
        val shortH = (shortValue.bottom - shortValue.top).value
        val longH = (longValue.bottom - longValue.top).value
        assertTrue(
            "long value is $longH tall but short is $shortH: it wrapped",
            longH <= shortH + 1f,
        )
    }

    @Test
    fun `the language pane marks the chosen language and switches on confirm`() {
        show()
        select("PreferredLanguage")

        // The frame's title is "Language", and all three of our languages are listed.
        rule.onNodeWithText("Language").assertExists()
        rule.onNodeWithText("English").assertExists()
        rule.onNodeWithText("简体中文").assertExists()
        rule.onNodeWithText("繁體中文").assertExists()

        // The chosen language carries the trailing check (English is the default here).
        rule.onNodeWithTag("settings-language-check-English", useUnmergedTree = true).assertExists()

        rule.onNodeWithTag("settings-language-繁體中文").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-language-繁體中文").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        assertEquals(Language.TraditionalChinese, state.chosen)
    }

    @Test
    fun `the browsing mode pane defaults to Normal and chooses Immersive`() {
        show()
        select("PreferredBrowsingMode")

        rule.onNodeWithText("Browsing Mode").assertExists()
        rule.onNodeWithText("Normal").assertExists()
        rule.onNodeWithText("Immersive").assertExists()
        rule.onNodeWithTag("settings-browse-mode-check-Normal", useUnmergedTree = true).assertExists()

        rule.onNodeWithTag("settings-browse-mode-Immersive").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-browse-mode-Immersive")
            .performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        assertEquals(BrowseMode.Immersive, state.chosenBrowseMode)
    }

    @Test
    fun `the help pane shows the contact row and it is display-only`() {
        show()
        select("HelpAndSupport")

        // Once in the left list, once as the pane title.
        assertEquals(2, rule.onAllNodesWithText("Help and Support").fetchSemanticsNodes().size)
        rule.onNodeWithText("Contact us on").assertExists()
        rule.onNodeWithText("feedback@tellygram.app").assertExists()
        // Not focusable and nothing to confirm, per the product decision.
        rule.onNodeWithTag("settings-help-contact", useUnmergedTree = true).assertHasNoClickAction()
    }

    @Test
    fun `the entry focus requester the shell hands over is attached`() {
        // The crash this guards: the shell pointed the top bar's Down at a requester that
        // this page never attached, so the focus search threw IllegalStateException.
        val entry = FocusRequester()
        rule.setContent {
            SettingsScreen(state = FakeSettingsState(), versionName = "9.9.9-test", contentEntryFocus = entry)
        }
        rule.waitForIdle()
        val attached = rule.runOnIdle { runCatching { entry.requestFocus() }.isSuccess }
        assertTrue("the entry requester must be attached to the first section row", attached)
    }

    @Test
    fun `the page leaves focus alone on arrival`() {
        // Reversed on 2026-10-15: switching to the Setting tab must leave focus on the bar,
        // so the page never requests focus itself — it only offers the bar a Down target.
        val entry = FocusRequester()
        rule.setContent {
            SettingsScreen(state = FakeSettingsState(), versionName = "9.9.9-test", contentEntryFocus = entry)
        }
        rule.waitForIdle()
        rule.onNodeWithTag("settings-section-Accounts").assertIsNotFocused()
    }

    @Test
    fun `taking focus switches the pane with no OK press`() {
        show()
        // Accounts is the default pane.
        rule.onNodeWithText("ID").assertExists()

        rule.onNodeWithTag("settings-section-About").requestFocus()
        rule.waitForIdle()

        rule.onNodeWithText("Version").assertExists()
        rule.onNodeWithText("ID").assertDoesNotExist()
    }

    @Test
    fun `only the focused section is filled`() {
        show()
        rule.onNodeWithTag("settings-section-About").requestFocus()
        rule.waitForIdle()

        // The design's List item Focused variant is the same white pill...
        rule.onNodeWithTag("settings-section-About-highlighted", useUnmergedTree = true).assertExists()
        // ...and focus IS the selection, so the section focus left is no longer filled.
        rule.onNodeWithTag("settings-section-Accounts-plain", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("settings-section-Accounts-highlighted", useUnmergedTree = true)
            .assertDoesNotExist()
    }

    // ── 侧边栏的 OK：进面板首个可聚焦行（2026-10-15）────────────────────────────

    @Test
    fun `OK on a section row enters the pane's first focusable row`() {
        show()

        // Accounts: its one focusable row is the Log out panel.
        select("Accounts")
        rule.onNodeWithTag("settings-log-out").assertIsFocused()

        // About: same shape — the "Check for updates" row.
        rule.onNodeWithTag("settings-section-About").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-section-About").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        rule.onNodeWithTag("settings-check-updates").assertIsFocused()

        // Language: the FIRST language, not the remembered one.
        rule.onNodeWithTag("settings-section-PreferredLanguage").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-section-PreferredLanguage").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        rule.onNodeWithTag("settings-language-English").assertIsFocused()
    }

    @Test
    fun `OK on the help section stays on the row`() {
        // Its pane is display-only, so there is no focusable row to hand focus to.
        show()
        rule.onNodeWithTag("settings-section-HelpAndSupport").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-section-HelpAndSupport")
            .performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()
        rule.onNodeWithTag("settings-section-HelpAndSupport").assertIsFocused()
    }

    @Test
    fun `taking focus alone does not enter the pane`() {
        show()
        rule.onNodeWithTag("settings-section-About").requestFocus()
        rule.waitForIdle()

        rule.onNodeWithTag("settings-section-About").assertIsFocused()
        rule.onNodeWithTag("settings-check-updates").assertIsNotFocused()
    }

    @Test
    fun `the highlighted section spans the whole list row`() {
        // The design's list column stretches, so the white pill must be the full 268dp —
        // before the width modifier it hugged the icon and label instead.
        show()
        val row = rule.onNodeWithTag("settings-section-Accounts").getUnclippedBoundsInRoot()
        val width = (row.right - row.left).value
        assertTrue("row is ${width}dp wide, expected the 268dp column", width >= 260f)
    }

@Test
    fun `a pane value stops inside the pane, not past its right edge`() {
        // The padding used to sit outside the fixed width, so each row measured 484dp on a
        // 452dp pane and right-aligned values landed past the pane's right edge (and the
        // Log out panel stuck out 32dp). Measured on the symptom: a value's right edge.
        show()
        val paneRight = 398f + 452f          // the frame's pane: x=398, width=452
        val value = rule.onNodeWithText("123456").getUnclippedBoundsInRoot()
        val right = value.right.value
        assertTrue("value ends at ${right}dp, pane ends at $paneRight", right <= paneRight - 8f)
    }

    @Test
    fun `the chosen language's check is the design's 24dp`() {
        // The frame draws check_24px at 24x24; the row used to draw it at 20.
        show()
        select("PreferredLanguage")
        val check = rule.onNodeWithTag("settings-language-check-English", useUnmergedTree = true)
            .getUnclippedBoundsInRoot()
        // .size(24.dp) makes it square, and measure reports the height faithfully here
        // (the width comes back 0 in this harness, as with the Log out row).
        val h = (check.bottom - check.top).value
        assertTrue("check is ${h}dp tall, expected the design's 24", h in 22f..26f)
    }

@Test
    fun `every language row is the frame's 48dp, chosen or not`() {
        // The selected row carries a 24dp check; with a hug height it grew to 48 while the
        // others stayed at 44 (12 + a 20dp line + 12). The frame fixes every row at 48.
        show()
        select("PreferredLanguage")
        for (label in listOf("English", "简体中文", "繁體中文")) {
            val row = rule.onNodeWithTag("settings-language-$label").getUnclippedBoundsInRoot()
            val h = (row.bottom - row.top).value
            assertTrue("$label row is ${h}dp tall, expected 48", h in 46f..50f)
        }
    }

    @Test
    fun `left from a language row returns to the chosen section`() {
        // Product rule: the pane's rows come back to the section that is showing, instead of
        // the item the geometric search happens to find.
        show()
        select("PreferredLanguage")
        rule.onNodeWithTag("settings-language-简体中文").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-language-简体中文")
            .performKeyInput { pressKey(Key.DirectionLeft) }
        rule.waitForIdle()
        rule.onNodeWithTag("settings-section-PreferredLanguage").assertIsFocused()
    }

    @Test
    fun `right from the section returns to the last language row, else the first`() {
        show()
        select("PreferredLanguage")

        // Nothing remembered yet: Right reaches the first language row.
        rule.onNodeWithTag("settings-section-PreferredLanguage").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-section-PreferredLanguage")
            .performKeyInput { pressKey(Key.DirectionRight) }
        rule.waitForIdle()
        rule.onNodeWithTag("settings-language-English").assertIsFocused()

        // Visit 简体中文, leave, return: it is remembered.
        rule.onNodeWithTag("settings-language-简体中文").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-language-简体中文")
            .performKeyInput { pressKey(Key.DirectionLeft) }
        rule.waitForIdle()
        rule.onNodeWithTag("settings-section-PreferredLanguage")
            .performKeyInput { pressKey(Key.DirectionRight) }
        rule.waitForIdle()
        rule.onNodeWithTag("settings-language-简体中文").assertIsFocused()
    }

    @Test
    fun `up down and right never leave the language list`() {
        show()
        select("PreferredLanguage")

        // Up from the first row used to escape to the section list above it.
        rule.onNodeWithTag("settings-language-English").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-language-English").performKeyInput { pressKey(Key.DirectionUp) }
        rule.waitForIdle()
        rule.onNodeWithTag("settings-language-English").assertIsFocused()

        // Right stays inside the list too.
        rule.onNodeWithTag("settings-language-English").performKeyInput { pressKey(Key.DirectionRight) }
        rule.waitForIdle()
        rule.onNodeWithTag("settings-language-English").assertIsFocused()

        // And Down at the last row stops there.
        rule.onNodeWithTag("settings-language-繁體中文").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-language-繁體中文").performKeyInput { pressKey(Key.DirectionDown) }
        rule.waitForIdle()
        rule.onNodeWithTag("settings-language-繁體中文").assertIsFocused()
    }

    @Test
    fun `an action row never leaves its pane`() {
        // About and Accounts each have a single actionable row: Up, Down and Right stop there.
        show()
        select("About")
        rule.onNodeWithTag("settings-check-updates").requestFocus()
        rule.waitForIdle()
        for (key in listOf(Key.DirectionUp, Key.DirectionDown, Key.DirectionRight)) {
            rule.onNodeWithTag("settings-check-updates").performKeyInput { pressKey(key) }
            rule.waitForIdle()
            rule.onNodeWithTag("settings-check-updates").assertIsFocused()
        }
        // Left still returns to the chosen section.
        rule.onNodeWithTag("settings-check-updates").performKeyInput { pressKey(Key.DirectionLeft) }
        rule.waitForIdle()
        rule.onNodeWithTag("settings-section-About").assertIsFocused()
    }

    @Test
    fun `the last section item does not move down`() {
        show()
        rule.onNodeWithTag("settings-section-HelpAndSupport").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-section-HelpAndSupport")
            .performKeyInput { pressKey(Key.DirectionDown) }
        rule.waitForIdle()
        rule.onNodeWithTag("settings-section-HelpAndSupport").assertIsFocused()
    }

    @Test
    fun `leaving a pane remembers the section it came from`() {
        show()
        // Focus is the selection now, so visiting About also chooses it; Right then enters
        // that pane, and Left has to come back to the same item.
        rule.onNodeWithTag("settings-section-About").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-section-About").performKeyInput { pressKey(Key.DirectionRight) }
        rule.waitForIdle()
        rule.onNodeWithTag("settings-section-About").performKeyInput { pressKey(Key.DirectionLeft) }
        rule.waitForIdle()
        rule.onNodeWithTag("settings-section-About").assertIsFocused()
    }

    @Test
    fun `the dialog's scrim covers more than the panel`() {
        // The bug: the dialog painted only the panel, so the top bar and the shell's side
        // margins stayed undimmed. The scrim must be larger than the panel it holds.
        show()
        select("Accounts")
        rule.onNodeWithTag("settings-log-out").requestFocus()
        rule.waitForIdle()
        rule.onNodeWithTag("settings-log-out").performKeyInput { pressKey(Key.DirectionCenter) }
        rule.waitForIdle()

        val scrim = rule.onNodeWithTag("settings-logout-scrim", useUnmergedTree = true)
            .getUnclippedBoundsInRoot()
        val panel = rule.onNodeWithTag("settings-logout-dialog", useUnmergedTree = true)
            .getUnclippedBoundsInRoot()
        val scrimH = (scrim.bottom - scrim.top).value
        val panelH = (panel.bottom - panel.top).value
        assertTrue("scrim ${scrimH}dp vs panel ${panelH}dp", scrimH > panelH)
    }
}
