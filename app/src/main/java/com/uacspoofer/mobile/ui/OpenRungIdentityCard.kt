// UAC Direct Core
// Copyright (c) 2026 Floxu1 (behroozuac) - UAC-authored contributions only.
// SPDX-License-Identifier: AGPL-3.0-only
// Additional terms: core/direct/NOTICE.md (repository root; AGPL-3.0 sections 7(b), 7(c)).
// Third-party rights and attributions are preserved.

package com.uacspoofer.mobile.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Key
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uacspoofer.mobile.core.ConnectionState
import com.uacspoofer.mobile.core.ConnectionStateStore
import com.uacspoofer.mobile.core.VpnController
import com.uacspoofer.mobile.engine.EngineModeStore
import com.uacspoofer.mobile.engine.direct.DirectEngineStore
import com.uacspoofer.mobile.engine.direct.DirectStatusStore
import com.uacspoofer.mobile.engine.direct.OpenRungBroker
import com.uacspoofer.mobile.engine.direct.OpenRungIdentity
import com.uacspoofer.mobile.engine.direct.OpenRungIdentityStatus
import com.uacspoofer.mobile.engine.direct.OpenRungNetwork
import com.uacspoofer.mobile.engine.pow.PowRegions
import com.uacspoofer.mobile.settings.NetworkGuardStore
import com.uacspoofer.mobile.ui.theme.UacColors
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

@Composable
internal fun OpenRungIdentityCard() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val revision by OpenRungIdentity.revision.collectAsStateWithLifecycle()
    var identity by remember { mutableStateOf(OpenRungIdentityStatus()) }
    var expanded by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }
    val locale = if (LocalHomePersian.current) Locale("fa") else Locale.ENGLISH
    val updated = homeText("Identity and relay authorization updated.", "هویت و مجوز رله به‌ روز شد.")
    val removed = homeText("Local identity cleared. The next connection requests a new one.", "هویت از گوشی پاک شد. اتصال بعدی هویت جدید می‌گیرد.")
    val failed = homeText("Request failed", "درخواست ناموفق بود")
    fun date(time: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm z", Locale.US).format(Date(time))

    LaunchedEffect(context, revision) {
        try {
            identity = withContext(Dispatchers.IO) { OpenRungIdentity.read(context) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            note = "$failed · ${e.javaClass.simpleName}"
        }
    }
    val authenticated = identity.tokenUntil > System.currentTimeMillis() && identity.userId.isNotEmpty()
    PowCard {
        PowExpandRow(
            icon = Icons.Outlined.Key, tint = DirectAccent,
            title = homeText("OpenDirect identity", "هویت OpenDirect"),
            subtitle = homeLatinDigits(homeLtr("Azure · ECDSA P-256")),
            badge = when {
                authenticated -> homeText("Authenticated", "احراز هویت شده")
                identity.present -> homeText("Local key", "کلید محلی")
                else -> homeText("Not requested yet", "هنوز دریافت نشده")
            },
            badgeColor = if (authenticated) UacColors.ConnectedGreen else UacColors.TextSecondary,
            expanded = expanded, onToggle = { expanded = !expanded },
        )
        PowExpandBody(expanded) {
            Column(Modifier.padding(PowPad), verticalArrangement = Arrangement.spacedBy(PowGap)) {
                if (identity.present) {
                    if (identity.createdAt > 0) PowMemoryLine(homeText("Key created", "ساخت کلید"), date(identity.createdAt))
                    if (identity.userId.isNotEmpty()) {
                        PowHint(homeText("Installation ID", "شناسهٔ این نصب"))
                        SelectionContainer {
                            Text(homeLatinDigits(homeLtr(identity.userId)), fontSize = 12.sp, color = UacColors.TextPrimary)
                        }
                    }
                    PowHint(homeText("Public key fingerprint · SHA-256", "اثر انگشت کلید عمومی · SHA-256"))
                    SelectionContainer {
                        Text(homeLatinDigits(homeLtr(identity.fingerprint)), fontSize = 12.sp, color = UacColors.TextPrimary)
                    }
                    if (identity.authenticatedAt > 0) PowMemoryLine(homeText("Last authentication", "آخرین احراز هویت"), date(identity.authenticatedAt))
                    if (identity.tokenUntil > 0) PowMemoryLine(homeText("Access token expiry", "انقضای توکن دسترسی"), date(identity.tokenUntil))
                    if (identity.leaseUntil > 0) {
                        PowMemoryLine(homeText("Relay authorization expiry", "انقضای مجوز رله"), date(identity.leaseUntil))
                        PowMemoryLine(homeText("Authorized relays", "رله‌های مجاز"), identity.relayCount.toString())
                        PowMemoryLine(homeText("Countries", "کشورها"), identity.countries.joinToString(" · ") { PowRegions.name(it, locale) })
                        PowMemoryLine(homeText("Verified Ed25519 signer", "امضاکنندهٔ تأییدشده Ed25519"), identity.signer)
                    }
                    if (identity.endpoint.isNotEmpty()) PowMemoryLine(homeText("Last verified relay", "آخرین رلهٔ تأییدشده"), identity.endpoint)
                    if (identity.serverName.isNotEmpty()) PowMemoryLine("REALITY SNI", identity.serverName)
                } else {
                    PowHint(homeText("The first connection creates this installation’s key and requests relay authorization.",
                        "در اولین اتصال، کلید مخصوص این نصب ساخته و مجوز رله دریافت می‌شود."))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PowButton(
                        text = if (working) homeText("Please wait…", "کمی صبر کنید…") else homeText("Get / renew", "دریافت / نوسازی"),
                        enabled = !working, accent = DirectAccent, filled = true, modifier = Modifier.weight(1f),
                    ) {
                        working = true
                        note = ""
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    val link = OpenRungNetwork.select(context)
                                    OpenRungBroker(link.network, context).access(country = DirectEngineStore.get(context).snapshot().openRungCountry)
                                }
                                note = updated
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                note = "$failed · ${e.message.orEmpty().take(160)}"
                            } finally {
                                working = false
                            }
                        }
                    }
                    PowButton(
                        text = homeText("Clear identity", "پاک‌ کردن هویت"),
                        enabled = !working && identity.present, accent = UacColors.ErrorRed, filled = false, modifier = Modifier.weight(1f),
                    ) {
                        working = true
                        note = ""
                        scope.launch {
                            try {
                                val state = ConnectionStateStore.state.value
                                val openRungSession = DirectStatusStore.status.value.openRung ||
                                    (state != ConnectionState.CONNECTED && DirectEngineStore.get(context).snapshot().openRung)
                                if (EngineModeStore.get(context).snapshot().isDirect && openRungSession &&
                                    (state != ConnectionState.DISCONNECTED || NetworkGuardStore.blocking.value)) {
                                    VpnController.stop(context)
                                    val stopped = withTimeoutOrNull(10_000) {
                                        ConnectionStateStore.state.first { it == ConnectionState.DISCONNECTED || it == ConnectionState.ERROR }
                                        true
                                    }
                                    check(stopped == true) { "OpenDirect disconnect timed out" }
                                }
                                withContext(Dispatchers.IO) { OpenRungIdentity.clear(context) }
                                note = removed
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                note = "$failed · ${e.javaClass.simpleName}"
                            } finally {
                                working = false
                            }
                        }
                    }
                }
                PowHint(homeText("Renewal uses the current identity. Clearing disconnects Direct and creates a new identity on the next connection, subject to broker enrollment limits.",
                    "نوسازی این قسمت در اتصال بعدی اتفاق میوفته - پاک کردنش اتصال فعلی را قطع و در اتصال بعدی هویت جدید میسازه !"))
                if (note.isNotEmpty()) Text(note, color = UacColors.TextSecondary, fontSize = 12.sp, modifier = Modifier.fillMaxWidth())
            }
        }
    }
}
