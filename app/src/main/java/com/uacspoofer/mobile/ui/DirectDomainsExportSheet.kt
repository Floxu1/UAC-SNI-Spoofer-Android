package com.uacspoofer.mobile.ui

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.uacspoofer.mobile.settings.DirectDomainExport
import com.uacspoofer.mobile.settings.DirectDomainExportFiles
import com.uacspoofer.mobile.ui.theme.UacColors
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DirectDomainsExportSheet(
    visible: Boolean,
    domains: List<String>,
    selected: Set<String>,
    accent: Color,
    onDismiss: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingSave by rememberSaveable { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true) { next ->
        next != SheetValue.Hidden || (!working && pendingSave == null)
    }
    val failed = homeText("Export failed. Try again.", "خروجی گرفتن انجام نشد. دوباره امتحان کنید.")
    val saved = homeText("TXT file saved.", "فایل متنی ذخیره شد.")
    val copied = homeText("Domains copied to clipboard.", "دامنه‌ها در کلیپ‌بورد کپی شدند.")
    val clipboardTooLarge = homeText(
        "This list is too large for the clipboard. Save or share the TXT file.",
        "این فهرست برای کلیپ‌بورد بزرگ است. فایل متنی را ذخیره کنید یا به اشتراک بگذارید.",
    )
    val title = homeText("Export domains", "خروجی گرفتن از دامنه‌ها")

    fun export(task: suspend () -> Boolean) {
        if (working || pendingSave != null) return
        error = null
        working = true
        scope.launch {
            val close = try {
                task()
            } catch (failure: Exception) {
                when (failure) {
                    is IOException, is SecurityException, is ActivityNotFoundException -> {
                        if (sheet.isVisible) error = failed else onMessage(failed)
                        false
                    }
                    else -> throw failure
                }
            } finally {
                working = false
            }
            if (close) {
                sheet.hide()
                if (!sheet.isVisible) onDismiss()
            }
        }
    }

    val saveDocument = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(DirectDomainExport.MIME_TYPE),
    ) { uri ->
        val token = pendingSave
        pendingSave = null
        if (token != null) {
            export {
                withContext(Dispatchers.IO) { DirectDomainExportFiles.save(context, token, uri) }
                if (uri != null) onMessage(saved)
                uri != null
            }
        }
    }

    if (!visible) return

    var selectedOnly by rememberSaveable { mutableStateOf(selected.isNotEmpty()) }
    val selectedHosts = remember(domains, selected) { domains.filter(selected::contains) }
    val hosts = if (selectedOnly) selectedHosts else domains
    val available = !working && pendingSave == null
    val canExport = available && hosts.isNotEmpty()
    val shape = RoundedCornerShape(16.dp)

    DirectDomainsSheet(
        title = title,
        state = sheet,
        onDismiss = {
            if (available) {
                error = null
                onDismiss()
            }
        },
    ) {
        Column(
            Modifier.fillMaxWidth().selectableGroup().border(1.dp, accent.copy(alpha = 0.24f), shape)
                .padding(4.dp),
        ) {
            ExportScopeRow(
                title = homeText("All domains", "همهٔ دامنه‌ها"),
                count = domains.size,
                checked = !selectedOnly,
                enabled = available && domains.isNotEmpty(),
                accent = accent,
                onSelect = { selectedOnly = false; error = null },
            )
            ExportScopeRow(
                title = homeText("Selected domains", "دامنه‌های انتخاب‌شده"),
                count = selectedHosts.size,
                checked = selectedOnly,
                enabled = available && selectedHosts.isNotEmpty(),
                accent = accent,
                onSelect = { selectedOnly = true; error = null },
            )
        }
        DirectDomainsActionGroup {
            DirectDomainsAction(
                Icons.Outlined.SaveAlt,
                homeText("Save TXT file", "ذخیرهٔ فایل متنی"),
                accent, canExport,
            ) {
                export {
                    val file = withContext(Dispatchers.IO) { DirectDomainExportFiles.stage(context, hosts) }
                    pendingSave = file.name
                    try {
                        saveDocument.launch(DirectDomainExport.FILE_NAME)
                    } catch (failure: RuntimeException) {
                        pendingSave = null
                        withContext(Dispatchers.IO) { DirectDomainExportFiles.save(context, file.name, null) }
                        throw failure
                    }
                    false
                }
            }
            HorizontalDivider(color = UacColors.TextSecondary.copy(alpha = 0.13f))
            DirectDomainsAction(
                Icons.Outlined.ContentCopy,
                homeText("Copy to clipboard", "کپی در کلیپ‌بورد"),
                accent, canExport,
            ) {
                export {
                    val text = withContext(Dispatchers.Default) { DirectDomainExport.clipboardText(hosts) }
                    if (text == null) {
                        error = clipboardTooLarge
                        false
                    } else {
                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                            ?: throw IOException("Clipboard unavailable")
                        clipboard.setPrimaryClip(ClipData.newPlainText(DirectDomainExport.FILE_NAME, text))
                        onMessage(copied)
                        true
                    }
                }
            }
            HorizontalDivider(color = UacColors.TextSecondary.copy(alpha = 0.13f))
            DirectDomainsAction(
                Icons.Outlined.Share,
                homeText("Share TXT file", "اشتراک‌گذاری فایل متنی"),
                accent, canExport,
            ) {
                export {
                    val send = withContext(Dispatchers.IO) {
                        val file = DirectDomainExportFiles.stage(context, hosts)
                        DirectDomainExportFiles.shareIntent(context, file)
                    }
                    context.startActivity(Intent.createChooser(send, title))
                    true
                }
            }
        }
        if (working) LinearProgressIndicator(Modifier.fillMaxWidth(), color = accent)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
    }
}

@Composable
private fun ExportScopeRow(
    title: String,
    count: Int,
    checked: Boolean,
    enabled: Boolean,
    accent: Color,
    onSelect: () -> Unit,
) {
    val shape = RoundedCornerShape(11.dp)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(if (checked) accent.copy(alpha = 0.09f) else Color.Transparent)
            .selectable(selected = checked, enabled = enabled, role = Role.RadioButton, onClick = onSelect)
            .padding(horizontal = 10.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RadioButton(
            selected = checked, onClick = null, enabled = enabled,
            colors = RadioButtonDefaults.colors(selectedColor = accent, unselectedColor = UacColors.TextSecondary),
        )
        Text(
            title, Modifier.weight(1f),
            color = if (enabled || checked) UacColors.TextPrimary else UacColors.TextSecondary,
            fontSize = 14.sp,
        )
        Text(count.toString(), color = if (checked) accent else UacColors.TextSecondary, fontSize = 13.sp)
    }
}
