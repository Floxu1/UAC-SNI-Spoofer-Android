package com.uacspoofer.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import com.github.takahirom.roborazzi.captureRoboImage
import com.uacspoofer.mobile.ui.theme.UacColors
import com.uacspoofer.mobile.ui.theme.UacSniSpooferTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w411dp-h891dp-xhdpi")
class FoxyScreenshotTest {
    @get:Rule
    val rule: ComposeContentTestRule = createComposeRule()

    private fun render(name: String, persian: Boolean, content: @androidx.compose.runtime.Composable () -> Unit) {
        rule.setContent {
            CompositionLocalProvider(LocalHomePersian provides persian) {
                UacSniSpooferTheme {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(UacColors.BackgroundTop),
                    ) { content() }
                }
            }
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("build/screenshots/$name.png")
    }

    @Test
    fun foxySettingsEnglish() {
        render("foxy_settings_en", persian = false) { FoxySettingsScreen(onBack = {}) }
    }

    @Test
    fun foxySettingsPersian() {
        render("foxy_settings_fa", persian = true) { FoxySettingsScreen(onBack = {}) }
    }

    @Test
    fun foxyLivePathEnglish() {
        com.uacspoofer.mobile.engine.foxy.FoxyStatusStore.update(
            com.uacspoofer.mobile.engine.foxy.FoxyPhase.STARTING,
            10,
            "Preparing tunnel...",
        )
        com.uacspoofer.mobile.engine.foxy.FoxyStatusStore.update(
            com.uacspoofer.mobile.engine.foxy.FoxyPhase.AUTH,
            30,
            "Trading the Firefox session token for a proxy pass",
        )
        com.uacspoofer.mobile.engine.foxy.FoxyStatusStore.update(
            com.uacspoofer.mobile.engine.foxy.FoxyPhase.EDGE,
            62,
            "Connecting to Fastly edge (muc139.m1.fastly-masque.net:2499)...",
            edgeHost = "muc139.m1.fastly-masque.net",
        )
        render("foxy_live_path_en", persian = false) {
            Box(Modifier.fillMaxSize().padding(16.dp)) { FoxyLiveFlowContent() }
        }
    }

    @Test
    fun foxyCountriesEnglish() {
        rule.setContent {
            CompositionLocalProvider(LocalHomePersian provides false) {
                UacSniSpooferTheme {
                    Box(Modifier.fillMaxSize().background(UacColors.BackgroundTop)) {
                        HomeFoxyCountryDialog(visible = true, connected = false, onDismissRequest = {})
                    }
                }
            }
        }
        runCatching {
            rule.waitUntil(timeoutMillis = 15_000) {
                rule.onAllNodesWithText("Germany", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
        }
        rule.waitForIdle()
        com.github.takahirom.roborazzi.captureScreenRoboImage("build/screenshots/foxy_countries_en.png")
    }

    @Test
    fun foxyCountriesPersian() {
        rule.setContent {
            CompositionLocalProvider(LocalHomePersian provides true) {
                UacSniSpooferTheme {
                    Box(Modifier.fillMaxSize().background(UacColors.BackgroundTop)) {
                        HomeFoxyCountryDialog(visible = true, connected = false, onDismissRequest = {})
                    }
                }
            }
        }
        runCatching {
            rule.waitUntil(timeoutMillis = 15_000) {
                rule.onAllNodesWithText("آلمان", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
        }
        rule.waitForIdle()
        com.github.takahirom.roborazzi.captureScreenRoboImage("build/screenshots/foxy_countries_fa.png")
    }

    @Test
    fun foxyCountryScreenEnglish() {
        rule.setContent {
            CompositionLocalProvider(LocalHomePersian provides false) {
                UacSniSpooferTheme { FoxyCountryScreen(onMenuClick = {}) }
            }
        }
        runCatching {
            rule.waitUntil(timeoutMillis = 20_000) {
                rule.onAllNodesWithText("Germany", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
        }
        rule.waitForIdle()
        com.github.takahirom.roborazzi.captureScreenRoboImage("build/screenshots/foxy_location_en.png")
    }

    @Test
    fun foxyCountryScreenPersian() {
        rule.setContent {
            CompositionLocalProvider(LocalHomePersian provides true) {
                UacSniSpooferTheme { FoxyCountryScreen(onMenuClick = {}) }
            }
        }
        runCatching {
            rule.waitUntil(timeoutMillis = 20_000) {
                rule.onAllNodesWithText("آلمان", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
        }
        rule.waitForIdle()
        com.github.takahirom.roborazzi.captureScreenRoboImage("build/screenshots/foxy_location_fa.png")
    }

    @Test
    fun foxyLivePathPersian() {
        render("foxy_live_path_fa", persian = true) {
            Box(Modifier.fillMaxSize().padding(16.dp)) { FoxyLiveFlowContent() }
        }
    }

    @Test
    fun foxyConnectSheetStagesPersian() {
        val context = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>()
        com.uacspoofer.mobile.engine.EngineModeStore.get(context).setMode(com.uacspoofer.mobile.engine.EngineMode.UAC_FOXY)
        ConnectPanelStore.get(context).setSteps(ConnectPanelMode.OPEN)
        com.uacspoofer.mobile.core.ConnectionStateStore.markConnecting()
        com.uacspoofer.mobile.engine.foxy.FoxyStatusStore.reset()
        com.uacspoofer.mobile.engine.foxy.FoxyStatusStore.enter(com.uacspoofer.mobile.engine.foxy.FoxyStage.PREPARE)
        com.uacspoofer.mobile.engine.foxy.FoxyStatusStore.enter(com.uacspoofer.mobile.engine.foxy.FoxyStage.ACCOUNT)
        com.uacspoofer.mobile.engine.foxy.FoxyStatusStore.enter(com.uacspoofer.mobile.engine.foxy.FoxyStage.SIGN_IN)
        com.uacspoofer.mobile.engine.foxy.FoxyStatusStore.enter(com.uacspoofer.mobile.engine.foxy.FoxyStage.PASS)
        com.uacspoofer.mobile.engine.foxy.FoxyStatusStore.enter(com.uacspoofer.mobile.engine.foxy.FoxyStage.SERVERS)
        com.uacspoofer.mobile.engine.foxy.FoxyStatusStore.enter(com.uacspoofer.mobile.engine.foxy.FoxyStage.SELECT)
        com.uacspoofer.mobile.engine.foxy.FoxyStatusStore.enter(com.uacspoofer.mobile.engine.foxy.FoxyStage.TLS, "de.lime121.mozillavpn.net:2499")
        com.uacspoofer.mobile.engine.foxy.FoxyStatusStore.enter(com.uacspoofer.mobile.engine.foxy.FoxyStage.H2)
        com.uacspoofer.mobile.engine.foxy.FoxyStatusStore.enter(com.uacspoofer.mobile.engine.foxy.FoxyStage.TUNNEL)
        com.uacspoofer.mobile.engine.foxy.FoxyStatusStore.enter(com.uacspoofer.mobile.engine.foxy.FoxyStage.TUN, "Building the VPN interface...")
        rule.setContent {
            CompositionLocalProvider(LocalHomePersian provides true) {
                UacSniSpooferTheme {
                    Box(Modifier.fillMaxSize().background(UacColors.BackgroundTop).padding(18.dp)) {
                        FoxyConnectSheet(Modifier.fillMaxSize())
                    }
                }
            }
        }
        rule.waitForIdle()
        com.github.takahirom.roborazzi.captureScreenRoboImage("build/screenshots/foxy_connect_steps_fa.png")
        com.uacspoofer.mobile.engine.foxy.FoxyStatusStore.reset()
        com.uacspoofer.mobile.core.ConnectionStateStore.markDisconnected()
    }
}
