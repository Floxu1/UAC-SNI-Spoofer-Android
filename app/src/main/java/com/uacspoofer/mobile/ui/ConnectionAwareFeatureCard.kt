// UAC Direct integration additions.
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC Direct contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// The license identifier and additional terms cover UAC Direct contributions only.
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Pre-existing and third-party authorship, rights, and licenses are preserved.

package com.uacspoofer.mobile.ui
import android.content.Intent
import com.uacspoofer.mobile.vpn.UacVpnService
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uacspoofer.mobile.core.ConnectionState
import com.uacspoofer.mobile.engine.pow.PowEngineStore
import com.uacspoofer.mobile.engine.direct.DirectStatusStore
import com.uacspoofer.mobile.engine.pow.PowLiveExit
import com.uacspoofer.mobile.engine.tor.TorEngineStore
import com.uacspoofer.mobile.logging.AppLogRepository
import com.uacspoofer.mobile.logging.LogLevel
import com.uacspoofer.mobile.profiles.CountryMetadata
import com.uacspoofer.mobile.profiles.ProxyProfile
import com.uacspoofer.mobile.ui.theme.AppTheme
import com.uacspoofer.mobile.ui.theme.UacThemeState
import com.uacspoofer.mobile.ui.theme.styleTokens
import com.uacspoofer.mobile.ui.theme.UacColors
import com.uacspoofer.mobile.ui.theme.neonDp
import com.uacspoofer.mobile.ui.theme.neonSp
import com.uacspoofer.mobile.vpn.ConnectionMetricsStore
import com.uacspoofer.mobile.vpn.ExitIpInfoRepository
import com.uacspoofer.mobile.vpn.ExitIpInfoState
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
internal fun ConnectionAwareFeatureCard(
    state: ConnectionState,
    profile: ProxyProfile,
    accent: Color,
    compact: Boolean,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current.applicationContext
    val engineMode = rememberDisplayedEngineMode()
    val torStore = remember(context) { TorEngineStore.get(context) }
    val torSettings by torStore.settings.collectAsStateWithLifecycle()
    val powStore = remember(context) { PowEngineStore.get(context) }
    val powSettings by powStore.settings.collectAsStateWithLifecycle()
    val metrics by ConnectionMetricsStore.metrics.collectAsStateWithLifecycle()
    val entries by AppLogRepository.entries.collectAsStateWithLifecycle()
    val exitInfoRepository = remember(context) { ExitIpInfoRepository.get(context) }
    val rawExitInfoState by exitInfoRepository.state.collectAsStateWithLifecycle()
    val powWarpOnly by PowLiveExit.warpOnlyState.collectAsStateWithLifecycle()
    val directStatus by DirectStatusStore.status.collectAsStateWithLifecycle()
    val lookupId = ExitIpInfoRepository.lookupId(
        profile.id,
        torEngine = engineMode.isTor,
        exitCountryCode = when {
            engineMode.isTor -> torSettings.exitCountryCode
            engineMode.isPow && powWarpOnly -> ""
            engineMode.isPow -> powSettings.exitCountryCode
            else -> ""
        },
        powEngine = engineMode.isPow,
        powWarpOnly = engineMode.isPow && powWarpOnly,
        directModeKey = directStatus.exitLookupKey.takeIf { engineMode.isDirect },
    )
    val exitInfoState = if (rawExitInfoState.profileId == lookupId) {
        rawExitInfoState
    } else {
        ExitIpInfoState(profileId = lookupId, isLoading = state == ConnectionState.CONNECTED)
    }
    val resolvedExitCountry = remember(exitInfoState.info) {
        exitInfoState.info
            ?.let { CountryMetadata.resolve(it.countryCode, it.country) }
            ?.takeIf { it.isKnown }
    }
    val directExit = directStatus.exitCountryCode.takeIf { engineMode.isDirect && it.isNotEmpty() }
    val displayedCountry = directExit?.let { CountryMetadata.resolve(it, null) } ?: resolvedExitCountry
        ?: if (engineMode.isXray) profile.country else CountryMetadata.UNKNOWN
    val errorCount = remember(entries) { entries.count { it.level == LogLevel.ERROR } }
    val scope = rememberCoroutineScope()
    var activeDialog by remember { mutableStateOf<HomeMetricDialog?>(null) }

    LaunchedEffect(state, lookupId) {
        if (state == ConnectionState.CONNECTED) {
            if (engineMode.isTor || engineMode.isPow) delay(8_000)
            exitInfoRepository.refresh(profile.id, force = engineMode.isTor || engineMode.isPow)
        } else {
            activeDialog = null
        }
    }

    AnimatedContent(
        targetState = state == ConnectionState.CONNECTED,
        modifier = modifier,
        transitionSpec = {
            (fadeIn(tween(260, easing = FastOutSlowInEasing)) +
                slideInVertically(tween(300, easing = FastOutSlowInEasing)) { it / 7 })
                .togetherWith(
                    fadeOut(tween(180)) +
                        slideOutVertically(tween(220, easing = FastOutSlowInEasing)) { -it / 9 },
                )
                .using(SizeTransform(clip = false, sizeAnimationSpec = { _, _ -> tween(300) }))
        },
        label = "home-connection-insights",
    ) { connected ->
        if (connected) {
            ConnectedInsightsCard(
                latencyMs = metrics.latencyMs,
                measuringLatency = metrics.isMeasuringLatency,
                country = displayedCountry,
                countryFallback = profile.serverHost,
                logCount = entries.size,
                errorCount = errorCount,
                compact = compact,
                onPingClick = { activeDialog = HomeMetricDialog.PING },
                onCountryClick = {
                    activeDialog = HomeMetricDialog.COUNTRY
                    scope.launch { exitInfoRepository.refresh(profile.id) }
                },
                onLogClick = { activeDialog = HomeMetricDialog.LOGS },
            )
        } else {
            FeatureCard(accent = accent, compact = compact, modifier = Modifier.fillMaxWidth())
        }
    }

    HomePingDialog(
        visible = activeDialog == HomeMetricDialog.PING,
        metrics = metrics,
        throughTor = engineMode.isTor,
        throughPow = engineMode.isPow,
        onRefresh = {
            context.startService(
                Intent(context, UacVpnService::class.java)
                    .setAction(UacVpnService.ACTION_REFRESH_LATENCY),
            )
        },
        onDismissRequest = { activeDialog = null },
    )
    HomeCountryDialog(
        visible = activeDialog == HomeMetricDialog.COUNTRY,
        state = exitInfoState,
        throughTor = engineMode.isTor,
        throughPow = engineMode.isPow,
        onRefresh = { scope.launch { exitInfoRepository.refresh(profile.id, force = true) } },
        onDismissRequest = { activeDialog = null },
    )
    HomeLogsDialog(
        visible = activeDialog == HomeMetricDialog.LOGS,
        entries = entries,
        onDismissRequest = { activeDialog = null },
    )
}

@Composable
private fun ConnectedInsightsCard(
    latencyMs: Long?,
    measuringLatency: Boolean,
    country: CountryMetadata,
    countryFallback: String,
    logCount: Int,
    errorCount: Int,
    compact: Boolean,
    onPingClick: () -> Unit,
    onCountryClick: () -> Unit,
    onLogClick: () -> Unit,
) {
    val isPersian = LocalHomePersian.current
    val tuned = styleTokens()
    val solaris = UacThemeState.theme == AppTheme.SOLARIS
    val shape = RoundedCornerShape(
        if (tuned != null) neonDp(compact, 17f, 15f, tuned.insightCorner) else if (compact) 15.dp else 17.dp,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(if (tuned != null) neonDp(compact, 94f, 86f, tuned.insightHeight) else if (compact) 86.dp else 94.dp)
            .then(if (tuned != null) Modifier.graphicsLayer { alpha = tuned.insightAlpha } else Modifier)
            .background(tuned?.insightFill ?: UacColors.Surface.copy(alpha = 0.82f), shape)
            .border(
                tuned?.insightBorder?.dp ?: 0.75.dp,
                if (tuned != null) {
                    val legacy = if (solaris) UacColors.CardBorder else tuned.insightBorderColor
                    val untouched = tuned.cardBorderStart == tuned.cardBorderColor &&
                        tuned.cardBorderEnd == tuned.cardBorderColor
                    Brush.linearGradient(
                        if (untouched) listOf(legacy, legacy) else listOf(tuned.cardBorderStart, tuned.cardBorderEnd),
                    )
                } else {
                    Brush.linearGradient(listOf(UacColors.CardBorder, UacColors.CardBorder))
                },
                shape,
            )
            .padding(horizontal = 5.dp, vertical = if (compact) 7.dp else 9.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val pingQuality = latencyColor(latencyMs)
        InsightItem(
            title = homeText("PING", "پینگ"),
            value = if (measuringLatency) "…" else latencyMs?.let { "$it ms" } ?: "—",
            valueColor = if (solaris && latencyMs != null) UacColors.ConnectedGreen else pingQuality,
            detail = if (measuringLatency) {
                homeText("Testing route", "در حال تست مسیر")
            } else {
                latencyQuality(latencyMs, isPersian)
            },
            detailColor = if (measuringLatency) UacColors.DisconnectedBlue else pingQuality,
            iconTint = if (solaris) UacColors.NeonCyan else null,
            icon = Icons.Outlined.Speed,
            loading = measuringLatency,
            compact = compact,
            onClick = onPingClick,
            remoteSlot = HomeRemoteSlot.Ping,
            modifier = Modifier.weight(1f),
        )
        InsightDivider()
        InsightItem(
            title = homeText("COUNTRY", "کشور"),
            value = country.countryName.takeIf { country.isKnown } ?: homeText("Unknown", "نامشخص"),
            valueColor = Color.White,
            detail = country.countryCode ?: countryFallback,
            detailColor = UacColors.TextSecondary,
            iconTint = if (solaris) UacColors.ConnectedGreen else null,
            icon = Icons.Outlined.Public,
            leadingValue = if (country.isKnown) ({ CountryFlagIcon(country, size = 14.dp) }) else null,
            compact = compact,
            onClick = onCountryClick,
            remoteSlot = HomeRemoteSlot.Country,
            modifier = Modifier.weight(1f),
        )
        InsightDivider()
        InsightItem(
            title = homeText("LOG", "لاگ"),
            value = logCount.toString(),
            valueColor = Color.White,
            detail = if (errorCount == 0) {
                homeText("No errors", "بدون خطا")
            } else {
                if (isPersian) "$errorCount خطا" else "$errorCount errors"
            },
            detailColor = if (errorCount == 0) {
                UacColors.ConnectedGreen
            } else if (com.uacspoofer.mobile.ui.theme.UacThemeState.isNeon) {
                UacColors.ErrorRed
            } else {
                Color(0xFFFF7483)
            },
            iconTint = if (solaris) UacColors.ConnectedGreen else null,
            icon = Icons.Outlined.Description,
            compact = compact,
            onClick = onLogClick,
            remoteSlot = HomeRemoteSlot.Log,
            modifier = Modifier.weight(1f),
        )
    }
}

@Composable
private fun InsightItem(
    title: String,
    value: String,
    valueColor: Color,
    detail: String,
    detailColor: Color,
    icon: ImageVector,
    iconTint: Color? = null,
    loading: Boolean = false,
    compact: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
    remoteSlot: HomeRemoteSlot? = null,
    leadingValue: (@Composable () -> Unit)? = null,
) {
    val localizedFont = homeLocalizedFont()
    val tuned = styleTokens()
    Column(
        modifier = modifier
            .fillMaxHeight()
            .then(if (remoteSlot != null) Modifier.trackHomeSlot(remoteSlot) else Modifier)
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 3.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(Modifier.size(25.dp), contentAlignment = Alignment.Center) {
            if (loading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(19.dp),
                    color = UacColors.DisconnectedBlue,
                    strokeWidth = 2.dp,
                )
            } else {
                Icon(
                    icon,
                    null,
                    tint = iconTint ?: tuned?.insightIconColor ?: UacColors.DisconnectedBlue,
                    modifier = Modifier.size(tuned?.insightIcon?.dp ?: 21.dp),
                )
            }
        }
        Spacer(Modifier.height(1.dp))
        Text(
            title,
            color = if (UacThemeState.theme == AppTheme.SOLARIS) UacColors.NeonCyan else Color.White,
            fontSize = if (tuned != null) neonSp(compact, 9f, 8.5f, tuned.insightLabelSize) else if (compact) 8.5.sp else 9.sp,
            fontWeight = if (tuned != null) FontWeight(tuned.insightLabelWeight) else FontWeight.SemiBold,
            fontFamily = localizedFont,
        )
        Spacer(Modifier.height(2.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            leadingValue?.invoke()
            if (leadingValue != null) Spacer(Modifier.width(4.dp))
            Text(
                value,
                color = valueColor,
                fontSize = if (tuned != null) neonSp(compact, 13f, 12f, tuned.insightValueSize) else if (compact) 12.sp else 13.sp,
                fontWeight = if (tuned != null) FontWeight(tuned.insightValueWeight) else FontWeight.Bold,
                fontFamily = localizedFont,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
        }
        Spacer(Modifier.height(2.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center,
        ) {
            Box(Modifier.size(5.dp).background(detailColor, CircleShape))
            Spacer(Modifier.width(4.dp))
            Text(
                detail,
                color = detailColor,
                fontSize = if (tuned != null) neonSp(compact, 8.5f, 8f, tuned.insightDetailSize) else if (compact) 8.sp else 8.5.sp,
                fontFamily = localizedFont,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private enum class HomeMetricDialog {
    PING,
    COUNTRY,
    LOGS,
}

@Composable
private fun InsightDivider() {
    Box(Modifier.fillMaxHeight(0.62f).width(1.dp).background(Color.White.copy(alpha = 0.10f)))
}

private fun latencyQuality(latencyMs: Long?, isPersian: Boolean): String = when {
    latencyMs == null -> if (isPersian) "در حال سنجش" else "Measuring"
    latencyMs <= 120L -> if (isPersian) "عالی" else "Excellent"
    latencyMs <= 250L -> if (isPersian) "خوب" else "Good"
    latencyMs <= 500L -> if (isPersian) "متوسط" else "Fair"
    else -> if (isPersian) "کند" else "Slow"
}

private fun latencyColor(latencyMs: Long?): Color = when {
    latencyMs == null -> UacColors.TextSecondary
    latencyMs <= 250L -> if (com.uacspoofer.mobile.ui.theme.UacThemeState.isNeon) styleTokens()!!.insightGood else UacColors.ConnectedGreen
    latencyMs <= 500L -> if (com.uacspoofer.mobile.ui.theme.UacThemeState.isNeon) styleTokens()!!.insightMid else Color(0xFFFFC857)
    else -> if (com.uacspoofer.mobile.ui.theme.UacThemeState.isNeon) styleTokens()!!.insightBad else Color(0xFFFF7483)
}
