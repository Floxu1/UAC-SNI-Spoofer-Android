// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.ui

import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Cloud
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uacspoofer.mobile.core.ConnectionState
import com.uacspoofer.mobile.core.ConnectionStateStore
import com.uacspoofer.mobile.core.VpnController
import com.uacspoofer.mobile.engine.direct.DirectExitProvider
import com.uacspoofer.mobile.engine.direct.RiseupDirectory
import com.uacspoofer.mobile.engine.direct.GateDirectory
import com.uacspoofer.mobile.engine.direct.DirectEngineSettings
import com.uacspoofer.mobile.engine.direct.DirectEngineStore
import com.uacspoofer.mobile.engine.direct.DirectPhase
import com.uacspoofer.mobile.engine.direct.DirectScanMode
import com.uacspoofer.mobile.engine.direct.DirectStatusStore
import com.uacspoofer.mobile.engine.direct.OpenRungDirectory
import com.uacspoofer.mobile.engine.pow.PowRegions
import com.uacspoofer.mobile.ui.theme.UacColors
import java.util.Locale

@Composable
internal fun DirectSettingsScreen(onBack: () -> Unit, unlocked: Boolean, onUnlock: () -> Unit) {
    val accent = DirectAccent
    val context = LocalContext.current
    val store = remember(context) { DirectEngineStore.get(context) }
    val battery = remember(context) { com.uacspoofer.mobile.settings.BatterySettingsStore.get(context) }
    val power by battery.settings.collectAsStateWithLifecycle()
    val s by store.settings.collectAsStateWithLifecycle()
    val status by DirectStatusStore.status.collectAsStateWithLifecycle()
    val connectionState by ConnectionStateStore.state.collectAsStateWithLifecycle()
    val automaticDnsAddress = status.selectedDnsUrl.takeIf {
        s.autoSelectDns && connectionState == ConnectionState.CONNECTED && status.phase == DirectPhase.CONNECTED
    }
    var advancedOpen by rememberSaveable { mutableStateOf(false) }
    val unlockTaps = remember { FiveTapSequence() }
    fun save(value: DirectEngineSettings) = store.save(value)

    PowDirectional {
        ToolPageScaffold(
            accent = accent,
            textStyle = homeLocalizedTextStyle().copy(textAlign = TextAlign.Start),
            header = {
                PowCompactHeader(
                    accent = accent,
                    onBack = onBack,
                    title = homeText("Direct settings", "تنظیمات دایرکت"),
                    subtitle = homeText("Engine 4", "موتور ۴"),
                    icon = Icons.Outlined.Bolt,
                )
            },
        ) {
            item {
                DirectConnectionCard(
                    unlocked = unlocked,
                    settings = s,
                    routePending = connectionState == ConnectionState.CONNECTED && status.phase == DirectPhase.CONNECTED &&
                        (status.openRung != s.openRung || (!s.openRung && status.usingWireGuard != s.wireGuardOverDirect)),
                    onRouteChange = { save(s.copy(wireGuardOverDirect = it,
                        exitProvider = if (it) s.exitProvider else DirectExitProvider.AUTOMATIC)) },
                    onOpenRung = { save(s.copy(openRung = it)) },
                    onProvider = { VpnController.selectDirectProvider(context, it) },
                    onCacheHours = { save(s.copy(gateCacheHours = it)) },
                    pingMs = status.ipScan?.selectedPingMs.takeIf { connectionState == ConnectionState.CONNECTED },
                    onScanModeChange = { save(s.copy(scanMode = it)) },
                    dnsSummary = status.selectedDnsLabel?.takeIf { automaticDnsAddress != null }
                        ?.let { label ->
                            status.selectedDnsLatencyMs?.let { ms ->
                                homeText("$label · $ms ms", "$label · $ms میلی‌ثانیه")
                            }
                        },
                    onAutoDnsChange = { save(s.copy(autoSelectDns = it)) },
                    onCountryChange = { VpnController.selectDirectExit(context, it) },
                )
            }
            if (s.openRung) {
                item { OpenRungNetworkCard() }
                item { OpenRungIdentityCard() }
            }
            if (!s.openRung) item {
                PowCard {
                    val actionLabel = if (advancedOpen) homeText("Collapse", "جمع کردن") else homeText("Expand", "باز کردن")
                    val arrowRotation by animateFloatAsState(
                        targetValue = if (advancedOpen) 180f else 0f,
                        animationSpec = tween(270),
                        label = "directAdvancedArrow",
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .heightIn(min = 54.dp)
                            .clickable(role = Role.Button, onClickLabel = actionLabel) { advancedOpen = !advancedOpen }
                            .padding(horizontal = PowPad, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(PowGap),
                    ) {
                        PowIconTile(Icons.Outlined.Tune, UacColors.TextSecondary)
                        Text(
                            homeText("Advanced settings", "تنظیمات پیشرفته"),
                            modifier = Modifier.weight(1f),
                            color = UacColors.TextPrimary,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Icon(
                            Icons.Outlined.ExpandMore,
                            null,
                            tint = if (advancedOpen) accent else UacColors.TextSecondary,
                            modifier = Modifier.size(20.dp).rotate(arrowRotation),
                        )
                    }
                }
            }
            item {
                AnimatedVisibility(
                    visible = advancedOpen && !s.openRung,
                    enter = expandVertically(expandFrom = Alignment.Top, animationSpec = tween(320)) +
                        fadeIn(animationSpec = tween(220, delayMillis = 45)),
                    exit = shrinkVertically(shrinkTowards = Alignment.Top, animationSpec = tween(240)) +
                        fadeOut(animationSpec = tween(140)),
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        PowCard {
                            PowSwitchRow(Icons.Outlined.NetworkCheck, homeText("Balanced background checks", "پایش متعادل در پس‌زمینه"),
                                homeText("Space out checks during screen-off idle.", "در بیکاری با صفحهٔ خاموش، فاصلهٔ آزمون‌ها بیشتر می‌شود."),
                                power.lightDirectChecks, DirectAccent) { battery.save(power.copy(lightDirectChecks = it)) }
                            PowRowDivider()
                            PowSwitchRow(Icons.Outlined.Speed, homeText("Learn routes on this network", "یادگیری مسیر روی این شبکه"),
                                homeText("Reuse a recently verified route at the next connection.", "در اتصال بعدی، مسیر موفق اخیر زودتر امتحان می‌شود."),
                                s.learnRoutes, DirectAccent) { save(s.copy(learnRoutes = it)) }
                            if (!s.autoSelectDns) {
                                PowRowDivider()
                                PowSwitchRow(Icons.Outlined.Public, homeText("Disable foreign DNS fallbacks", "غیرفعال کردن DNS جایگزین خارجی"),
                                    homeText("Disable automatic foreign DNS fallbacks.", "جایگزین‌های خودکار DNS خارجی غیرفعال می‌شوند."),
                                    s.strictDns, DirectAccent) { save(s.copy(strictDns = it)) }
                            }
                            var cleared by remember { mutableStateOf(false) }
                            PowButton(text = if (cleared) homeText("Network history cleared", "سابقهٔ شبکه پاک شد")
                                else homeText("Forget this network’s routes", "پاک‌کردن سابقهٔ مسیرهای این شبکه"),
                                enabled = !cleared, accent = accent, filled = false, modifier = Modifier.fillMaxWidth()) {
                                val memory = com.uacspoofer.mobile.engine.direct.DirectPathMemory(context)
                                memory.network()?.let { key ->
                                    memory.forget(key)
                                    com.uacspoofer.mobile.engine.direct.DirectH2Profiles.forgetDirect(context, key)
                                    cleared = true
                                }
                            }
                        }
                        DirectNetworkSettings(s, ::save)
                        PowCard {
                            Column(Modifier.padding(PowPad), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                DirectField(
                                    label = homeText("DNS for international sites", "DNS سایت‌های خارجی"),
                                    value = automaticDnsAddress ?: s.unfilteredDns,
                                    modifier = Modifier.fillMaxWidth(),
                                    readOnly = automaticDnsAddress != null,
                                ) { save(s.copy(unfilteredDns = it)) }
                                DirectField(homeText("DNS for domestic sites", "DNS سایت‌های داخلی"), s.domesticDns, Modifier.fillMaxWidth()) { save(s.copy(domesticDns = it)) }
                                PowHint(homeText("Advanced changes apply on the next connection.", "تنظیمات پیشرفته از اتصال بعدی اعمال می‌شوند."))
                            }
                        }
                        PowButton(
                            text = homeText("Reset settings", "بازنشانی تنظیمات"),
                            enabled = true,
                            accent = accent,
                            filled = false,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            store.resetToDefaults()
                        }
                    }
                }
            }
            item {
                Spacer(
                    Modifier.fillMaxWidth().height(64.dp).pointerInput(unlockTaps) {
                        detectTapGestures {
                            if (unlockTaps.tap(SystemClock.elapsedRealtime())) {
                                onUnlock()
                            }
                        }
                    },
                )
            }
        }
    }
}

internal val DirectAccent = Color(0xFFFFC46B)

@Composable
private fun DirectConnectionCard(
    unlocked: Boolean,
    settings: DirectEngineSettings,
    routePending: Boolean,
    pingMs: Long?,
    onRouteChange: (Boolean) -> Unit,
    onOpenRung: (Boolean) -> Unit,
    onProvider: (DirectExitProvider) -> Unit,
    onCacheHours: (Int) -> Unit,
    onScanModeChange: (DirectScanMode) -> Unit,
    dnsSummary: String?,
    onAutoDnsChange: (Boolean) -> Unit,
    onCountryChange: (String) -> Unit,
) {
    PowCard {
        if ((com.uacspoofer.mobile.BuildConfig.OPENRUNG_TEST || com.uacspoofer.mobile.BuildConfig.DEBUG)) {
            val method = homeText("Connection method", "روش اتصال")
            PowPickerRow(icon = Icons.Outlined.NetworkCheck, label = method, sheetTitle = method,
                choices = listOf(
                    PowMenuChoice("openrung", "OpenDirect", homeText("Experimental", "آزمایشی")),
                    PowMenuChoice("existing", if (settings.wireGuardOverDirect) "Direct" else homeText("Direct to sites", "اتصال به سایت")),
                ),
                selectedId = if (settings.openRung) "openrung" else "existing",
                subtitle = when {
                    routePending -> homeText("Reconnect to apply.", "با اتصال دوباره اعمال می‌شود.")
                    settings.openRung -> homeText("Experimental", "آزمایشی")
                    else -> null
                },
                accent = DirectAccent, onSelect = { onOpenRung(it == "openrung") })
            PowRowDivider()
        }
        if (settings.openRung) {
            val locale = if (LocalHomePersian.current) Locale("fa") else Locale.ENGLISH
            val countries = directCountries(settings.exitProvider, openRung = true)
            val loading by OpenRungDirectory.loading.collectAsStateWithLifecycle()
            val failed by OpenRungDirectory.failed.collectAsStateWithLifecycle()
            val countryTitle = homeText("Connection country", "کشور اتصال")
            PowPickerRow(icon = Icons.Outlined.Public, label = countryTitle, sheetTitle = countryTitle,
                choices = listOf(PowMenuChoice("", homeText("Automatic", "خودکار"))) +
                    countries.map { PowMenuChoice(it, PowRegions.name(it, locale)) },
                selectedId = settings.openRungCountry,
                unlistedTitle = settings.openRungCountry.takeIf { it.isNotEmpty() }?.let { PowRegions.name(it, locale) },
                subtitle = when {
                    loading -> homeText("Updating available countries…", "در حال دریافت کشورهای موجود…")
                    failed -> homeText("Could not update countries. Try reopening this page.", "دریافت کشورها ناموفق بود. صفحه را دوباره باز کنید.")
                    else -> null
                },
                accent = DirectAccent, onSelect = onCountryChange)
            PowRowDivider()
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = PowPad, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Icon(Icons.Outlined.Shield, null, tint = UacColors.TextSecondary, modifier = Modifier.size(16.dp))
                Text(
                    homeText("OpenDirect may retain connection metadata for up to seven days.",
                        "OpenDirect ممکن است اطلاعات اتصال را تا هفت روز نگه دارد."),
                    modifier = Modifier.weight(1f),
                    color = UacColors.TextSecondary,
                    fontSize = 11.sp,
                    lineHeight = 18.sp,
                )
            }
            return@PowCard
        }
        if (unlocked) {
            Column(Modifier.padding(PowPad), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    homeText("Connection mode", "روش اتصال"),
                    color = UacColors.TextPrimary,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DirectModeChoice(
                        label = homeText("Direct to sites", "اتصال به سایت"),
                        icon = Icons.Outlined.Bolt,
                        selected = !settings.wireGuardOverDirect,
                        modifier = Modifier.weight(1f),
                        onSelect = { onRouteChange(false) },
                    )
                    DirectModeChoice(
                        label = "Direct",
                        icon = Icons.Outlined.Cloud,
                        selected = settings.wireGuardOverDirect,
                        modifier = Modifier.weight(1f),
                        onSelect = { onRouteChange(true) },
                    )
                }
                if (routePending) {
                    PowHint(homeText("The new mode applies on the next connection.", "روش جدید از اتصال بعدی اعمال می‌شود."))
                }
            }
        }
        val providerTitle = homeText("Exit Provider", "سرویس خروجی")
        PowPickerRow(icon = Icons.Outlined.Public, label = providerTitle, sheetTitle = providerTitle,
            choices = DirectExitProvider.entries.map { PowMenuChoice(it.id, directProviderName(it)) },
            selectedId = settings.exitProvider.id, accent = DirectAccent,
            onSelect = { onProvider(DirectExitProvider.stored(it)) })
        if (settings.exitProvider == DirectExitProvider.VPN_GATE) {
            val refresh = homeText("Refresh server list", "تازه‌سازی فهرست سرورها")
            PowPickerRow(icon = Icons.Outlined.NetworkCheck, label = refresh, sheetTitle = refresh,
                subtitle = homeText("On connection. Volunteer relays log connections.", "هنگام اتصال. سرورهای داوطلب اطلاعات اتصال را ثبت می‌کنند."),
                choices = listOf(1, 6, 24).map { PowMenuChoice(it.toString(), homeText("$it h", "$it ساعت")) },
                selectedId = settings.gateCacheHours.toString(), accent = DirectAccent, onSelect = { onCacheHours(it.toInt()) })
        }
        if (settings.wireGuardOverDirect) {
            PowRowDivider()
            val nameLocale = if (LocalHomePersian.current) Locale("fa") else Locale.ENGLISH
            val countries = directCountries(settings.exitProvider).map { PowMenuChoice(it, PowRegions.name(it, nameLocale)) }
            PowPickerRow(
                icon = Icons.Outlined.Public,
                label = homeText("Exit country", "کشور خروجی"),
                sheetTitle = homeText("Exit country", "کشور خروجی"),
                subtitle = directProviderName(settings.exitProvider),
                choices = listOf(PowMenuChoice("", homeText("Automatic", "خودکار"))) + countries,
                selectedId = settings.requestedCountry,
                unlistedTitle = settings.requestedCountry.takeIf { it.isNotBlank() }?.let { PowRegions.name(it, nameLocale) },
                accent = DirectAccent,
                onSelect = onCountryChange,
            )
            PowRowDivider()
        }
        if (settings.wireGuardOverDirect) {
            val scanLabel = homeText("Search mode", "حالت جست‌وجو")
            PowPickerRow(
                icon = Icons.Outlined.Speed,
                label = scanLabel,
                sheetTitle = scanLabel,
                choices = listOf(
                    PowMenuChoice(
                        DirectScanMode.TURBO.id,
                        homeText("Turbo", "توربو"),
                        homeText("Checks a short list for faster startup.", "برای اتصال سریع، چند مسیر را بررسی می‌کند."),
                    ),
                    PowMenuChoice(
                        DirectScanMode.BALANCED.id,
                        homeText("Balanced", "متعادل"),
                        homeText("Checks a sample of addresses for lower ping.", "نمونه‌ای از آدرس‌ها را برای پینگ کمتر بررسی می‌کند."),
                    ),
                    PowMenuChoice(
                        DirectScanMode.DEEP.id,
                        homeText("Deep", "عمیق"),
                        homeText("Checks the full address range. Takes longer.", "تمام آدرس‌های محدوده را بررسی می‌کند و بیشتر طول می‌کشد."),
                    ),
                ),
                subtitle = pingMs?.let {
                    homeText("Current route ping: $it ms", "پینگ مسیر فعلی: $it میلی‌ثانیه")
                },
                selectedId = settings.scanMode.id,
                accent = DirectAccent,
                onSelect = { onScanModeChange(DirectScanMode.fromStored(it)) },
            )
        }
        if (unlocked || settings.wireGuardOverDirect) PowRowDivider()
        PowSwitchRow(
            icon = Icons.Outlined.Public,
            title = homeText("Choose DNS automatically", "انتخاب خودکار DNS"),
            subtitle = dnsSummary ?: homeText(
                "Prefers a recent resolver and verifies its answers.",
                "پاسخ DNS موفق اخیر را بررسی می‌کند و در صورت نیاز سرویس دیگری را می‌آزماید.",
            ),
            checked = settings.autoSelectDns,
            accent = DirectAccent,
            onCheckedChange = onAutoDnsChange,
        )
    }
}

@Composable
private fun DirectModeChoice(
    label: String,
    icon: ImageVector,
    selected: Boolean,
    modifier: Modifier,
    onSelect: () -> Unit,
) {
    val shape = RoundedCornerShape(14.dp)
    Row(
        modifier = modifier
            .heightIn(min = 54.dp)
            .clip(shape)
            .background(if (selected) DirectAccent.copy(alpha = 0.14f) else UacColors.BackgroundBottom.copy(alpha = 0.38f))
            .border(1.dp, if (selected) DirectAccent.copy(alpha = 0.55f) else UacColors.Divider, shape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(icon, null, tint = if (selected) DirectAccent else UacColors.TextSecondary, modifier = Modifier.size(18.dp))
        Text(label, Modifier.weight(1f), color = UacColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        RadioButton(
            selected = selected,
            onClick = null,
            modifier = Modifier.size(18.dp),
            colors = RadioButtonDefaults.colors(selectedColor = DirectAccent, unselectedColor = UacColors.TextSecondary),
        )
    }
}

@Composable
private fun DirectNetworkSettings(s: DirectEngineSettings, save: (DirectEngineSettings) -> Unit) {
    PowCard {
        PowSwitchRow(Icons.Outlined.Speed, homeText("Split other packets", "تقسیم بسته‌های دیگر"), "", s.tcpFragmentEnabled, DirectAccent) {
            save(s.copy(tcpFragmentEnabled = it))
        }
        if (s.tcpFragmentEnabled) {
            DirectPacketFields(s.tcpLengths, s.tcpDelays, s.tcpMaxSplit,
                { save(s.copy(tcpLengths = it)) }, { save(s.copy(tcpDelays = it)) }, { save(s.copy(tcpMaxSplit = it)) })
        }
        PowRowDivider()
        PowSwitchRow(Icons.Outlined.Bolt, homeText("Send extra packets", "ارسال بسته‌های کمکی"), "", s.udpNoise, DirectAccent) {
            save(s.copy(udpNoise = it))
        }
        PowRowDivider()
        PowSwitchRow(Icons.Outlined.Shield, homeText("Browser compatibility", "سازگاری مرورگرها"), "", s.blockQuic, DirectAccent) {
            save(s.copy(blockQuic = it))
        }
        PowRowDivider()
        PowSwitchRow(Icons.Outlined.Public, homeText("IPv6 support", "پشتیبانی از IPv6"), "", s.ipv6, DirectAccent) {
            save(s.copy(ipv6 = it))
        }
    }
}

@Composable
private fun DirectPacketFields(
    lengths: String,
    delays: String,
    limit: Int,
    onLengthsChange: (String) -> Unit,
    onDelaysChange: (String) -> Unit,
    onLimitChange: (Int) -> Unit,
) {
    Row(Modifier.padding(PowPad), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DirectField(homeText("Size", "اندازه"), lengths, Modifier.weight(1f), onChange = onLengthsChange)
        DirectField(homeText("Delay (ms)", "مکث"), delays, Modifier.weight(1f), onChange = onDelaysChange)
        DirectNumber(homeText("Max parts", "سقف بخش‌ها"), limit, Modifier.weight(1f), onLimitChange)
    }
}

@Composable
private fun DirectField(
    label: String,
    value: String,
    modifier: Modifier,
    readOnly: Boolean = false,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = modifier,
        readOnly = readOnly,
        label = { Text(label, fontSize = 11.sp) },
        singleLine = true,
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = Color.White,
            unfocusedTextColor = Color.White,
            focusedBorderColor = DirectAccent,
        ),
    )
}

@Composable
private fun DirectNumber(label: String, value: Int, modifier: Modifier, onChange: (Int) -> Unit) {
    OutlinedTextField(
        value = value.toString(),
        onValueChange = { raw -> raw.filter(Char::isDigit).take(4).toIntOrNull()?.let(onChange) },
        modifier = modifier,
        label = { Text(label, fontSize = 11.sp) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = Color.White,
            unfocusedTextColor = Color.White,
            focusedBorderColor = DirectAccent,
        ),
    )
}

@Composable
internal fun directProviderName(provider: DirectExitProvider): String = when (provider) {
    DirectExitProvider.AUTOMATIC -> homeText("Automatic", "خودکار")
    DirectExitProvider.PSIPHON -> homeText("Psiphon", "سایفون")
    DirectExitProvider.RISEUP -> homeText("RiseupVPN", "رایزآپ VPN")
    DirectExitProvider.VPN_GATE -> "VPN Gate"
}

@Composable
internal fun directCountries(provider: DirectExitProvider, openRung: Boolean = false, active: Boolean = true): List<String> {
    if (openRung) {
        val ctx = LocalContext.current
        androidx.compose.runtime.LaunchedEffect(ctx, active) {
            if (active) OpenRungDirectory.refresh(ctx)
        }
        val countries by OpenRungDirectory.countries.collectAsStateWithLifecycle()
        return countries
    }
    return when (provider) {
        DirectExitProvider.AUTOMATIC -> emptyList()
        DirectExitProvider.PSIPHON -> remember { PowRegions.options(emptyList()) }
        DirectExitProvider.RISEUP -> {
            val ctx = LocalContext.current
            androidx.compose.runtime.LaunchedEffect(ctx) { RiseupDirectory.loadCountries(ctx) }
            val countries by RiseupDirectory.countries.collectAsStateWithLifecycle()
            countries
        }
        DirectExitProvider.VPN_GATE -> {
            val ctx = LocalContext.current
            androidx.compose.runtime.LaunchedEffect(ctx) { GateDirectory.loadCountries(ctx) }
            val countries by GateDirectory.countries.collectAsStateWithLifecycle()
            countries
        }
    }
}
