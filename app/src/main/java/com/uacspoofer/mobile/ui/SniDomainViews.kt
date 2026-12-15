package com.uacspoofer.mobile.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.uacspoofer.mobile.engine.sni.RowPhase
import com.uacspoofer.mobile.engine.sni.SniRow
import com.uacspoofer.mobile.engine.sni.SniSample
import com.uacspoofer.mobile.engine.sni.SniScanState
import com.uacspoofer.mobile.ui.theme.UacColors

@Composable
internal fun sniReason(sample: SniSample): String {
    if (sample.stage == "no_gateway") return homeText("No gateway", "درگاه پیدا نشد")
    if (sample.status != null && sample.status !in 200..299) return homeLtr("HTTP ${sample.status}")
    if (sample.stage == "closed") return homeText("Tunnel closed", "تونل بسته شد")
    if (sample.status != null && sample.status in 200..299) {
        return when {
            sample.attempts == 0 -> homeText("Web check did not start", "بررسی وب شروع نشد")
            sample.timedOut -> homeText("Web timeout", "پایان مهلت وب")
            sample.checks != 4 || sample.error -> homeText("Incomplete", "بررسی ناقص")
            sample.passed == 0 -> homeText("No web confirmation", "بدون تأیید وب")
            else -> homeText("Partial reply", "پاسخ ناقص")
        }
    }
    val step = when (sample.stage) {
        "tcp_connect" -> "TCP"
        "tls_setup", "tls_handshake" -> "TLS"
        "http2_handshake" -> "HTTP/2"
        "masque_connect_ip" -> "CONNECT-IP"
        "masque_data_validation", "web" -> homeText("Web", "وب")
        "certificate_precheck" -> homeText("Certificate", "گواهی")
        else -> homeText("Connection", "اتصال")
    }
    return if (sample.timedOut) homeText("$step timeout", "پایان مهلت $step")
    else homeText("$step failed", "خطای $step")
}

@Composable
internal fun sniOutcome(row: SniRow): String = when (row.phase) {
    RowPhase.PROBING -> homeText("Checking…", "در حال بررسی…")
    RowPhase.QUEUED -> homeText("Queued for round 2", "در صف دور دوم")
    RowPhase.RECHECKING -> homeText("Checking round 2…", "در حال بررسی دوم…")
    RowPhase.INCOMPLETE -> homeText("Incomplete", "بررسی ناقص")
    RowPhase.FINAL -> when {
        row.verified && row.singleRound -> homeText("Healthy", "سالم")
        row.verified -> homeText("Stable", "پایدار")
        row.connected -> homeText("Recheck failed", "دور دوم ناموفق")
        row.first != null -> sniReason(row.first)
        else -> homeText("Incomplete", "بررسی ناقص")
    }
}

@Composable
internal fun SniOutcomeLabel(row: SniRow, modifier: Modifier = Modifier) {
    val sample = row.second ?: row.first
    val color = when {
        row.verified -> UacColors.ConnectedGreen
        row.phase == RowPhase.INCOMPLETE -> scannerMuted
        !row.final -> UacColors.ConnectingCyan
        row.replies > 0 || sample?.timedOut == true -> UacColors.DisconnectingAmber
        else -> UacColors.ErrorRed
    }
    val checks = if (row.singleRound || row.second == null) 4 else 8
    val tested = (row.first?.attempts ?: 0) + (row.second?.attempts ?: 0)
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        if (tested > 0) {
            val off = UacColors.TextSecondary.copy(.32f)
            val bar = if (checks == 8) 3.dp else 5.dp
            val replies = row.replies
            Canvas(Modifier.size((bar + 2.dp) * checks - 2.dp, 9.dp)) {
                val stroke = bar.toPx()
                val step = stroke + 2.dp.toPx()
                repeat(checks) { index ->
                    val offset = stroke / 2 + step * index
                    val x = if (layoutDirection == LayoutDirection.Rtl) size.width - offset else offset
                    drawLine(if (index < replies) color else off, Offset(x, stroke / 2),
                        Offset(x, size.height - stroke / 2), stroke, StrokeCap.Round)
                }
            }
            Spacer(Modifier.width(6.dp))
        }
        val score = if (tested > 0) homeLtr("${row.replies}/$checks") + "  " else ""
        Text(score + sniOutcome(row), color = color, fontSize = 12.sp, lineHeight = 18.sp,
            fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun DomainName(name: String, modifier: Modifier = Modifier, color: Color = UacColors.TextPrimary,
                        lines: Int = 1, large: Boolean = false) {
    Text(name, modifier, fontFamily = FontFamily.Default, color = color,
        fontWeight = if (large) FontWeight.SemiBold else FontWeight.Medium,
        fontSize = if (large) 19.sp else 15.sp, lineHeight = if (large) 26.sp else 21.sp,
        maxLines = lines, overflow = TextOverflow.Ellipsis,
        style = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr,
            textAlign = if (LocalHomePersian.current) TextAlign.Right else TextAlign.Left))
}

@Composable
internal fun SniDomainRow(
    name: String, result: SniRow?, selected: Boolean,
    onSelect: (() -> Unit)?, onDetails: () -> Unit, onRemove: (() -> Unit)?,
) {
    val accent = scannerAccent
    val shape = RoundedCornerShape(13.dp)
    val selection = if (onSelect == null) Modifier else Modifier.selectable(selected,
        role = Role.RadioButton, onClick = onSelect)
    val highlight = if (selected) Modifier.background(accent.copy(.105f), shape)
        .border(1.dp, accent.copy(.40f), shape) else Modifier
    val divider = UacColors.TextSecondary.copy(.115f)
    Row(Modifier.fillMaxWidth().drawBehind {
        if (!selected) {
            val inset = 10.dp.toPx()
            drawLine(divider, Offset(inset, size.height), Offset(size.width - inset, size.height), 1.dp.toPx())
        }
    }.then(highlight).then(selection)
        .heightIn(min = if (result == null) 52.dp else 64.dp)
        .padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onSelect != null) {
            Box(Modifier.size(20.dp).then(if (selected) Modifier.background(accent, CircleShape)
                else Modifier.border(1.5.dp, scannerMuted.copy(.65f), CircleShape)),
                contentAlignment = Alignment.Center) {
                if (selected) Icon(Icons.Outlined.Check, null, Modifier.size(15.dp), tint = Color(0xFF021527))
            }
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            DomainName(name, Modifier.fillMaxWidth(), if (selected) accent else UacColors.TextPrimary)
            if (selected) {
                Text(homeText("Saved for next connection", "برای اتصال بعدی ذخیره شده"),
                    color = accent, fontSize = 12.sp, lineHeight = 18.sp)
            }
            if (result != null) {
                Spacer(Modifier.height(3.dp))
                SniOutcomeLabel(result)
            }
        }
        if (onRemove != null) {
            IconButton(onClick = onRemove) {
                Icon(Icons.Outlined.DeleteOutline, homeText("Remove $name", "حذف ${homeLtr(name)}"),
                    Modifier.size(19.dp), tint = scannerMuted)
            }
        }
        if (result != null) {
            Row(Modifier.widthIn(min = 48.dp).heightIn(min = 48.dp).clickable(
                role = Role.Button, onClick = onDetails,
            ).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.End) {
                result.latency?.let { ms ->
                    Text(homeLtr("$ms ms"), fontFamily = FontFamily.Default, fontWeight = FontWeight.Medium,
                        fontSize = 13.sp, color = if (result.verified) UacColors.ConnectedGreen else scannerMuted)
                    Spacer(Modifier.width(2.dp))
                }
                Icon(if (LocalHomePersian.current) Icons.Outlined.ChevronLeft else Icons.Outlined.ChevronRight,
                    homeText("Details for $name", "جزئیات ${homeLtr(name)}"), Modifier.size(19.dp), tint = scannerMuted)
            }
        }
    }
}

@Composable
private fun RowScope.SniModeOption(label: String, active: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.dp)
    val color = if (active) Color(0xFF021527) else UacColors.TextPrimary
    Row(
        Modifier.weight(1f).clip(shape).background(if (active) scannerAccent else Color.Transparent)
            .selectable(active, role = Role.RadioButton, onClick = onClick)
            .heightIn(min = 48.dp).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        if (active) {
            Icon(Icons.Outlined.Check, null, Modifier.size(19.dp), tint = color)
            Spacer(Modifier.width(6.dp))
        }
        Text(label, color = color, fontSize = 14.sp, fontFamily = homeLocalizedFont(),
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
    }
}

@Composable
internal fun SniSelectionBar(
    selected: String?, scan: SniScanState, count: Int, automatic: Boolean,
    engineLabel: String, onManual: () -> Unit,
    onReveal: () -> Unit, onSingle: () -> Unit, onScanAll: () -> Unit, onStop: () -> Unit, onAutomatic: () -> Unit,
) {
    val accent = scannerAccent
    Column(Modifier.fillMaxWidth().background(UacColors.Surface)
        .padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
        Row(Modifier.fillMaxWidth().padding(top = 9.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(homeText("Next connection", "اتصال بعدی") + " · " + homeLtr(engineLabel),
                Modifier.weight(1f), color = UacColors.TextPrimary, fontFamily = homeLocalizedFont(),
                fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            Icon(Icons.Outlined.CheckCircle, null, Modifier.size(16.dp), tint = UacColors.ConnectedGreen)
            Spacer(Modifier.width(4.dp))
            Text(homeText("Saved", "ذخیره شده"), color = UacColors.ConnectedGreen,
                fontFamily = homeLocalizedFont(), fontSize = 12.sp)
        }
        if (automatic) {
            Row(
                Modifier.fillMaxWidth().selectableGroup()
                    .background(UacColors.SettingsSurface, RoundedCornerShape(15.dp))
                    .border(1.dp, UacColors.Divider, RoundedCornerShape(15.dp)).padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                SniModeOption(homeText("Automatic", "خودکار"), selected == null, onAutomatic)
                SniModeOption(homeText("Manual", "دستی"), selected != null, onManual)
            }
        }
        val reveal = if (selected == null) Modifier else Modifier.clickable(
            role = Role.Button, onClickLabel = homeText("Show in list", "نمایش در فهرست"), onClick = onReveal,
        )
        Row(
            Modifier.fillMaxWidth().then(reveal).heightIn(min = if (selected == null) 40.dp else 48.dp)
                .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (selected == null) {
                Text(homeText("$engineLabel will choose a domain when you connect.", "هنگام اتصال، برنامه خودش دامنه را انتخاب می‌کند."),
                    color = scannerMuted, fontSize = 13.sp, lineHeight = 19.sp)
            } else {
                Text(homeText("Selected domain", "دامنهٔ انتخابی"), color = scannerMuted, fontSize = 12.sp)
                DomainName(selected, Modifier.weight(1f), lines = 2)
                Icon(Icons.Outlined.MyLocation, null, Modifier.size(17.dp), tint = scannerMuted)
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (scan.running) {
                ScanProgress(scan, Modifier.weight(1f))
                ScannerAction(homeText("Stop scan", "توقف اسکن"), Icons.Filled.Stop, onStop,
                    color = UacColors.ErrorRed)
            } else {
                ScannerAction(homeText("Scan all", "اسکن همه"), Icons.Filled.PlayArrow,
                    onScanAll, Modifier.weight(1f),
                    color = accent, enabled = count > 0)
                OutlinedButton(
                    onClick = onSingle, enabled = selected != null,
                    modifier = Modifier.weight(1f).heightIn(min = 48.dp), shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, if (selected == null) UacColors.Divider else accent.copy(.55f)),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 9.dp),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = accent,
                        disabledContentColor = UacColors.TextSecondary),
                ) {
                    Icon(Icons.Outlined.Bolt, null, Modifier.size(20.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(homeText("Scan one", "اسکن تکی"), fontWeight = FontWeight.Bold,
                        fontSize = 14.sp, fontFamily = homeLocalizedFont())
                }
            }
        }
    }
}

@Composable
private fun ScanProgress(scan: SniScanState, modifier: Modifier) {
    val total = scan.targets.size
    val completed = scan.completed
    val single = scan.targets.singleOrNull()
    val label = when {
        scan.route == null -> homeText("Preparing…", "در حال آماده‌سازی…")
        scan.rechecking > 0 -> homeText("Round 2", "بررسی دور دوم")
        single != null -> homeText("Checking", "در حال بررسی")
        else -> homeText("$completed of $total domains", "$completed از $total دامنه")
    }
    Column(modifier.padding(end = 4.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(label, fontSize = 13.sp, lineHeight = 18.sp,
            fontWeight = FontWeight.SemiBold, color = UacColors.TextPrimary)
        if (single != null) {
            DomainName(single, Modifier.fillMaxWidth())
        } else {
            Text(homeText("${scan.verified} healthy", "${scan.verified} دامنهٔ سالم"),
                color = scannerMuted, fontSize = 12.sp, lineHeight = 16.sp)
            LinearProgressIndicator(
                progress = { completed.toFloat() / total.coerceAtLeast(1) },
                modifier = Modifier.fillMaxWidth().height(4.dp), color = scannerAccent, trackColor = UacColors.Divider,
            )
        }
    }
}

@Composable
internal fun TorDomainNote() {
    Text(homeText("Browse domains only. Tor uses its own settings.",
        "این فهرست در Tor فقط برای مشاهده است."),
        Modifier.fillMaxWidth().padding(16.dp), color = scannerMuted, fontSize = 13.sp)
}
