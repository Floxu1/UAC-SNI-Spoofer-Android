package com.uacspoofer.mobile.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.uacspoofer.mobile.engine.sni.ScanStatus
import com.uacspoofer.mobile.engine.sni.SniRow
import com.uacspoofer.mobile.engine.sni.SniScanState
import com.uacspoofer.mobile.settings.SniCatalog
import com.uacspoofer.mobile.ui.theme.UacColors
import java.util.Locale

internal val scannerAccent: Color
    @Composable get() = lerp(UacColors.DisconnectedBlue, UacColors.ConnectingCyan, 0.44f)

internal val scannerMuted: Color
    @Composable get() = lerp(UacColors.TextSecondary, UacColors.TextPrimary, 0.23f)

@Composable
internal fun ScannerAction(
    label: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    color: Color = scannerAccent,
    enabled: Boolean = true,
) {
    val ink = if (color.luminance() > 0.23f) Color(0xFF021527) else Color.White
    Button(
        onClick = onClick, modifier = modifier.heightIn(min = 48.dp), enabled = enabled,
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = color, contentColor = ink,
            disabledContainerColor = UacColors.TextPrimary.copy(alpha = .08f),
            disabledContentColor = UacColors.TextSecondary,
        ),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 9.dp),
    ) {
        Icon(icon, null, Modifier.size(20.dp))
        Spacer(Modifier.width(6.dp))
        Text(label, fontFamily = homeLocalizedFont(), fontWeight = FontWeight.Bold, fontSize = 14.sp,
            lineHeight = 20.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun ScannerTopBar(
    engineLabel: String,
    scan: SniScanState,
    scrolled: Boolean,
    onMenuClick: () -> Unit,
    onAdd: () -> Unit,
    onTop: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp).heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconButton(onClick = onMenuClick, modifier = Modifier.openDrawerOnDpadLeft(onMenuClick)) {
            Icon(Icons.Outlined.Menu, homeText("Open menu", "باز کردن منو"), tint = UacColors.TextPrimary)
        }
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
            Text(
                homeText("SNI scanner", "اسکنر SNI"),
                modifier = Modifier.weight(1f, fill = false), color = UacColors.TextPrimary,
                fontSize = 21.sp, lineHeight = 29.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.width(9.dp))
            Text(engineLabel, color = scannerAccent, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                fontFamily = FontFamily.Default, lineHeight = 16.sp,
                modifier = Modifier.background(scannerAccent.copy(alpha = .12f), RoundedCornerShape(7.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp))
        }
        if (scrolled) {
            IconButton(onClick = onTop) {
                Icon(Icons.Outlined.ArrowUpward, homeText("Back to top", "بازگشت به بالا"), tint = scannerMuted)
            }
        }
        TextButton(onClick = onAdd, enabled = !scan.running, colors = ButtonDefaults.textButtonColors(
            contentColor = scannerAccent, disabledContentColor = UacColors.TextSecondary)) {
            Icon(Icons.Outlined.Add, null, Modifier.size(21.dp))
            Spacer(Modifier.width(3.dp))
            Text(homeText("Add", "افزودن"), fontFamily = homeLocalizedFont(), fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
internal fun ScanSummary(scan: SniScanState) {
    val finished = scan.status == ScanStatus.COMPLETE
    val issue = when (scan.status) {
        ScanStatus.IDLE, ScanStatus.RUNNING -> return
        ScanStatus.COMPLETE -> {
            val size = scan.targets.size
            val time = String.format(Locale.ROOT, "%.1f", scan.elapsedMs / 1000.0)
            homeText("$size checked in $time s", "$size دامنه در ${homeLtr(time)} ثانیه بررسی شد")
        }
        ScanStatus.STOPPED -> homeText("Scan stopped after ${scan.completed} domains",
            "اسکن پس از بررسی ${scan.completed} دامنه متوقف شد")
        ScanStatus.NO_PATH -> homeText("No web replies", "پاسخ وب دریافت نشد")
        ScanStatus.NO_IDENTITY -> homeText("Get a WARP key and certificate first.", "ابتدا کلید و گواهی WARP را دریافت کنید.")
        ScanStatus.INVALID_IDENTITY -> homeText("Refresh your WARP credentials.", "کلید و گواهی WARP را تازه کنید.")
        ScanStatus.CHANGED -> homeText("Network or key changed. Scan again.", "شبکه یا کلید تغییر کرد. دوباره اسکن کنید.")
        ScanStatus.NO_NETWORK -> homeText("No network available", "شبکه در دسترس نیست")
        ScanStatus.UNAVAILABLE -> homeText("Scanner unavailable on this device.", "اسکنر روی این دستگاه در دسترس نیست.")
        ScanStatus.FAILED -> homeText("Scan incomplete. Try again.", "اسکن کامل نشد. دوباره تلاش کنید.")
    }
    val color = if (finished || scan.status == ScanStatus.STOPPED) scannerMuted else UacColors.DisconnectingAmber
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(if (finished) Icons.Outlined.Schedule else Icons.Outlined.Info, null, Modifier.size(16.dp), tint = color)
        Spacer(Modifier.width(6.dp))
        Text(issue, Modifier.weight(1f), color = color, fontSize = 12.sp, lineHeight = 19.sp)
        if (finished && scan.verified > 0) {
            Spacer(Modifier.width(6.dp))
            Text(homeText("${scan.verified} healthy", "${scan.verified} سالم"),
                color = UacColors.ConnectedGreen, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
internal fun SniSearch(
    query: String, onQuery: (String) -> Unit, onFocus: () -> Unit,
    extended: Boolean, manualCount: Int, canChangeList: Boolean, onList: ((Boolean) -> Unit)?,
) {
    var focused by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val shape = RoundedCornerShape(14.dp)
    Row(Modifier.fillMaxWidth().padding(top = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        BasicTextField(
            value = query, onValueChange = onQuery, singleLine = true,
            modifier = Modifier.weight(1f).clip(shape).background(UacColors.Surface)
                .border(1.dp, if (focused) scannerAccent else UacColors.Divider, shape)
                .onFocusChanged {
                    if (it.isFocused && !focused) onFocus()
                    focused = it.isFocused
                },
            cursorBrush = SolidColor(scannerAccent),
            textStyle = LocalTextStyle.current.copy(
                color = UacColors.TextPrimary, fontFamily = FontFamily.Default, fontSize = 14.sp,
                lineHeight = 20.sp, textDirection = TextDirection.Ltr,
            ),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
            decorationBox = { input ->
                Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    Spacer(Modifier.width(12.dp))
                    Icon(Icons.Outlined.Search, homeText("Search", "جست‌وجو"), Modifier.size(20.dp), tint = scannerMuted)
                    Spacer(Modifier.width(8.dp))
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) {
                            Text(homeText("Search domains", "جست‌وجوی دامنه"), color = scannerMuted,
                                fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        input()
                    }
                    if (query.isNotEmpty()) {
                        IconButton(onClick = { onQuery("") }) {
                            Icon(Icons.Outlined.Close, homeText("Clear", "پاک کردن جست‌وجو"), Modifier.size(19.dp), tint = scannerMuted)
                        }
                    } else Spacer(Modifier.width(8.dp))
                }
            },
        )
        if (onList != null) {
            Spacer(Modifier.width(9.dp))
            var expanded by remember { mutableStateOf(false) }
            val short = homeText("Standard", "فهرست اصلی")
            val full = homeText("Full list", "فهرست کامل")
            Box {
                Row(Modifier.clip(shape).background(UacColors.Surface)
                    .border(1.dp, UacColors.Divider, shape)
                    .clickable(enabled = canChangeList, role = Role.Button) { focus.clearFocus(); expanded = true }
                    .heightIn(min = 48.dp).padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (extended) full else short, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                        color = if (canChangeList) UacColors.TextPrimary else scannerMuted)
                    Spacer(Modifier.width(5.dp))
                    Icon(Icons.Outlined.ExpandMore, null, Modifier.size(18.dp), tint = scannerMuted)
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false },
                    containerColor = UacColors.SettingsSurface, shape = RoundedCornerShape(14.dp)) {
                    listOf(short, full).forEachIndexed { index, text ->
                        val fullList = index == 1
                        val count = manualCount + if (fullList) SniCatalog.all.size else SniCatalog.initial.size
                        DropdownMenuItem(
                            text = {
                                Column {
                                    Text(text, fontFamily = homeLocalizedFont(), color = UacColors.TextPrimary, fontSize = 14.sp)
                                    Text(homeText("$count domains", "$count دامنه"), color = scannerMuted,
                                        fontFamily = homeLocalizedFont(), fontSize = 12.sp)
                                }
                            },
                            trailingIcon = {
                                if (fullList == extended) Icon(Icons.Outlined.Check, null, tint = scannerAccent)
                            },
                            onClick = {
                                expanded = false
                                if (canChangeList && fullList != extended) onList(fullList)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun SniFilters(
    names: List<String>, rows: Map<String, SniRow>, filter: SniFilter,
    canScan: Boolean, onFilter: (SniFilter) -> Unit,
) {
    if (!canScan || (rows.isEmpty() && filter == SniFilter.ALL)) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 13.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(homeText("Domains", "دامنه‌ها"), color = UacColors.TextPrimary,
                fontSize = 15.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(7.dp))
            Text(homeText("${names.size}", "${names.size}"), color = scannerMuted, fontSize = 13.sp)
            if (canScan) {
                Spacer(Modifier.weight(1f))
                Text(homeText("Select a domain", "انتخاب دامنه"), color = scannerMuted, fontSize = 12.sp)
            }
        }
    } else {
        Row(Modifier.fillMaxWidth().selectableGroup().padding(top = 4.dp), verticalAlignment = Alignment.Bottom) {
            SniFilter.entries.forEach { tab ->
                val label = when (tab) {
                    SniFilter.ALL -> homeText("All", "همه")
                    SniFilter.HEALTHY -> homeText("Healthy", "سالم")
                    SniFilter.RESPONDED -> homeText("Web reply", "پاسخ وب")
                }
                val count = when (tab) {
                    SniFilter.ALL -> names.size
                    SniFilter.HEALTHY -> names.count { rows[it]?.verified == true }
                    SniFilter.RESPONDED -> names.count { (rows[it]?.replies ?: 0) > 0 }
                }
                val selected = filter == tab
                val color = if (selected) scannerAccent else scannerMuted
                Box(Modifier.weight(if (tab == SniFilter.RESPONDED) 1.3f else 1f)
                    .selectable(selected, role = Role.Tab) { onFilter(tab) }.heightIn(min = 48.dp),
                    contentAlignment = Alignment.Center) {
                    Text(label + "  " + homeText("$count", "$count"),
                        fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold, color = color)
                    if (selected) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth(.8f)
                        .height(3.dp).background(color, RoundedCornerShape(3.dp)))
                }
            }
        }
    }
    HorizontalDivider(color = UacColors.Divider)
}

@Composable
internal fun SniEmptyResults(query: String, filter: SniFilter, reset: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Icon(Icons.Outlined.SearchOff, null, Modifier.size(32.dp), tint = scannerMuted)
        Spacer(Modifier.height(10.dp))
        val label = when {
            query.isNotBlank() -> homeText("No matching domains", "دامنه‌ای با این نام پیدا نشد")
            filter == SniFilter.RESPONDED -> homeText("No web replies yet", "هنوز پاسخی از وب دریافت نشده")
            else -> homeText("No healthy domains yet", "هنوز دامنه‌ای تأیید نشده")
        }
        Text(label, color = UacColors.TextPrimary, fontSize = 14.sp)
        TextButton(onClick = reset) {
            Text(homeText("Show all", "نمایش همه"), fontFamily = homeLocalizedFont(), color = scannerAccent)
        }
    }
}
