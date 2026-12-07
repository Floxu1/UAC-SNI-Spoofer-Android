// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Dns
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Speed
import androidx.compose.material.icons.outlined.SyncAlt
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uacspoofer.mobile.engine.direct.OpenRungDirectory
import com.uacspoofer.mobile.ui.theme.UacColors
import java.text.DateFormat
import java.text.NumberFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.launch

private data class NetworkMetric(val icon: ImageVector, val label: String, val value: String, val unit: String? = null)

@Composable
internal fun OpenRungNetworkCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val stats by OpenRungDirectory.stats.collectAsStateWithLifecycle()
    val loading by OpenRungDirectory.loading.collectAsStateWithLifecycle()
    val failed by OpenRungDirectory.failed.collectAsStateWithLifecycle()
    val locale = if (LocalHomePersian.current) Locale("fa") else Locale.ENGLISH
    val numbers = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    PowCard {
        Column(Modifier.padding(PowPad), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(PowGap)) {
                PowIconTile(Icons.Outlined.Lan, DirectAccent)
                Column(Modifier.weight(1f)) {
                    Text(homeText("Network status", "وضعیت شبکه"),
                        modifier = Modifier.semantics { heading() }, color = UacColors.TextPrimary,
                        fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    stats?.fetchedAt?.takeIf { it > 0 }?.let { time ->
                        val formatted = remember(time, locale) { DateFormat.getTimeInstance(DateFormat.SHORT, locale).format(Date(time)) }
                        Text(homeText("Updated $formatted", "به‌روزرسانی: $formatted"),
                            color = UacColors.TextSecondary, fontSize = 10.sp)
                    }
                }
                val refreshLabel = homeText("Refresh network status", "نوسازی آمار شبکه")
                IconButton(enabled = !loading, onClick = {
                    scope.launch { OpenRungDirectory.refresh(context, force = true) }
                }, modifier = Modifier.size(48.dp).semantics { contentDescription = refreshLabel }) {
                    if (loading) CircularProgressIndicator(Modifier.size(18.dp), color = DirectAccent, strokeWidth = 2.dp)
                    else Icon(Icons.Outlined.Refresh, null,
                        tint = DirectAccent, modifier = Modifier.size(20.dp))
                }
            }
            val snapshot = stats
            if (snapshot != null) {
                val metrics = buildList {
                    add(NetworkMetric(Icons.Outlined.Dns, homeText("Available relays", "رله‌های در دسترس"), numbers.format(snapshot.relayCount)))
                    snapshot.countryCount?.let { add(NetworkMetric(Icons.Outlined.Public, homeText("Available countries", "کشورهای در دسترس"), numbers.format(it))) }
                    snapshot.maxSessions?.let { add(NetworkMetric(Icons.Outlined.Hub, homeText("Advertised session capacity", "ظرفیت اعلامی نشست‌ها"), numbers.format(it))) }
                    snapshot.activeSessions?.let { add(NetworkMetric(Icons.Outlined.SyncAlt, homeText("Active sessions", "نشست‌های فعال"), numbers.format(it))) }
                    snapshot.maxMbps?.let { add(NetworkMetric(Icons.Outlined.Speed, homeText("Advertised bandwidth", "پهنای باند اعلامی"), numbers.format(it), "Mbps")) }
                }
                for (pair in metrics.chunked(2)) {
                    Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        for (metric in pair) {
                            NetworkStatTile(metric, Modifier.weight(1f).fillMaxHeight())
                        }
                    }
                }
                Text(homeText("From the broker’s public relay list. Session capacity is not an online user count.",
                    "براساس فهرست عمومی سرویس؛ ظرفیت نشست‌ها، تعداد کاربران آنلاین نیست."),
                    color = UacColors.TextSecondary, fontSize = 10.sp, lineHeight = 17.sp)
            } else if (!loading && !failed) {
                Text(homeText("Refresh to get network statistics.", "برای دریافت آمار شبکه، دکمهٔ نوسازی را بزنید."),
                    color = UacColors.TextSecondary, fontSize = 12.sp, lineHeight = 19.sp)
            }
            if (failed) Text(
                if (snapshot != null) homeText("Refresh failed. Showing the saved statistics.", "نوسازی انجام نشد؛ آخرین آمار ذخیره‌شده نمایش داده می‌شود.")
                else homeText("Could not get network statistics. Try refreshing again.", "دریافت آمار شبکه انجام نشد. دوباره نوسازی کنید."),
                color = UacColors.TextSecondary, fontSize = 11.sp, lineHeight = 18.sp)
        }
    }
}

@Composable
private fun NetworkStatTile(metric: NetworkMetric, modifier: Modifier) {
    val shape = RoundedCornerShape(14.dp)
    Column(modifier.background(DirectAccent.copy(alpha = 0.045f), shape)
        .border(1.dp, DirectAccent.copy(alpha = 0.14f), shape)
        .padding(12.dp).semantics(mergeDescendants = true) {},
        verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Icon(metric.icon, null, tint = DirectAccent.copy(alpha = 0.8f), modifier = Modifier.size(17.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(homeLtr(metric.value), modifier = Modifier.alignByBaseline(), color = DirectAccent,
                fontSize = 25.sp, fontWeight = FontWeight.SemiBold)
            metric.unit?.let { Text(it, modifier = Modifier.alignByBaseline(), color = DirectAccent,
                fontSize = 10.sp) }
        }
        Text(metric.label, color = UacColors.TextSecondary, fontSize = 11.sp, lineHeight = 17.sp)
    }
}
