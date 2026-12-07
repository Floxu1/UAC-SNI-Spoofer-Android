package com.uacspoofer.mobile.ui

import android.content.ClipboardManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uacspoofer.mobile.core.VpnController
import com.uacspoofer.mobile.settings.DirectDomainImport
import com.uacspoofer.mobile.settings.DirectDomainWhitelist
import com.uacspoofer.mobile.ui.theme.UacColors
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun directDomainsCount(count: Int): String =
    homeText(if (count == 1) "1 domain" else "$count domains", "$count دامنه")

@Composable
internal fun DirectDomainsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { DirectDomainWhitelist.get(context) }
    val domains by store.domains.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val haptic = LocalHapticFeedback.current
    val focus = LocalFocusManager.current
    val accent = UacColors.ConnectedGreen
    val isPersian = LocalHomePersian.current
    val direction = if (isPersian) LayoutDirection.Rtl else LayoutDirection.Ltr
    var query by rememberSaveable { mutableStateOf("") }
    var addOpen by remember { mutableStateOf(false) }
    var editorTarget by rememberSaveable { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var deleteTargets by remember { mutableStateOf<Set<String>?>(null) }
    var exportOpen by remember { mutableStateOf(false) }
    var importPreview by remember { mutableStateOf<DirectDomainImport.Preview?>(null) }
    var reading by remember { mutableStateOf(false) }
    val matching = remember(domains, query) {
        val term = query.trim()
        if (term.isEmpty()) domains else domains.filter { it.contains(term, ignoreCase = true) }
    }
    val allVisibleSelected = remember(matching, selected) {
        matching.isNotEmpty() && selected.size >= matching.size && selected.containsAll(matching)
    }

    BackHandler(enabled = selected.isNotEmpty() && !exportOpen) { selected = emptySet() }
    LaunchedEffect(domains) {
        if (selected.isNotEmpty()) selected = selected.intersect(domains.toHashSet())
    }

    val emptyClipboard = homeText("Copy a list of domains first.", "ابتدا فهرست دامنه‌ها را کپی کنید.")
    val fileError = homeText("Couldn’t read the UTF-8 text file.", "خواندن فایل متنی UTF-8 ممکن نبود.")
    val clipboardSizeError = homeText(
        "The clipboard list is larger than 256 KB. Import a TXT file instead.",
        "فهرست کلیپ‌بورد بیش از ۲۵۶ کیلوبایت است. آن را از فایل متنی وارد کنید.",
    )
    val fileSizeError = homeText("The file is larger than 4 MB.", "حجم فایل بیشتر از ۴ مگابایت است.")
    val invalidDomain = homeText("Enter a domain such as example.com.", "دامنه‌ای مثل example.com وارد کنید.")
    val alreadyAdded = homeText("This domain is already in your list.", "این دامنه در فهرست وجود دارد.")
    val undoLabel = homeText("Undo", "بازگردانی")
    val restoredMessage = homeText("Domains restored.", "دامنه‌ها بازگردانده شدند.")
    val noNewDomains = homeText("There are no new domains to add.", "دامنهٔ جدیدی برای افزودن وجود ندارد.")
    val addedOne = homeText("1 domain added.", "۱ دامنه اضافه شد.")

    fun showMessage(message: String) {
        scope.launch { snackbar.showSnackbar(message) }
    }

    fun toggleSelection(host: String) {
        if (selected.isEmpty()) focus.clearFocus()
        haptic.performHapticFeedback(
            if (selected.isEmpty()) HapticFeedbackType.LongPress else HapticFeedbackType.TextHandleMove,
        )
        selected = if (host in selected) selected - host else selected + host
    }

    fun deleteDomains(hosts: Set<String>) {
        val removed = store.removeHosts(hosts)
        deleteTargets = null
        selected = emptySet()
        if (removed.isEmpty()) return
        VpnController.applyDirectWhitelist(context)
        val count = removed.size
        val message = if (isPersian) localizePersian("$count دامنه حذف شد.")
            else if (count == 1) "1 domain removed." else "$count domains removed."
        scope.launch {
            val result = snackbar.showSnackbar(
                message, actionLabel = undoLabel, withDismissAction = true, duration = SnackbarDuration.Long,
            )
            if (result == SnackbarResult.ActionPerformed) {
                if (store.addHosts(removed) > 0) VpnController.applyDirectWhitelist(context)
                showMessage(restoredMessage)
            }
        }
    }

    fun saveDomain(original: String, draft: String): String? {
        val host = DirectDomainImport.normalizeEntry(draft) ?: return invalidDomain
        if (host == original) {
            editorTarget = null
            return null
        }
        val added = original.isEmpty()
        val changed = if (added) store.addHosts(listOf(host)) > 0 else store.renameHost(original, host)
        if (!changed) return alreadyAdded
        editorTarget = null
        VpnController.applyDirectWhitelist(context)
        if (added) showMessage(addedOne)
        return null
    }

    fun startImport(tooLargeMessage: String, readText: () -> String?) {
        reading = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    readText()?.let { DirectDomainImport.preview(it, store.snapshot()) }
                }
                if (result == null) showMessage(tooLargeMessage) else importPreview = result
            } catch (_: IOException) {
                showMessage(fileError)
            } catch (_: SecurityException) {
                showMessage(fileError)
            } finally {
                reading = false
            }
        }
    }

    fun pasteDomains() {
        val clipboard = context.getSystemService(ClipboardManager::class.java)
        val text = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text
        when {
            text.isNullOrBlank() -> showMessage(emptyClipboard)
            text.length > DirectDomainImport.MAX_CLIPBOARD_BYTES -> showMessage(clipboardSizeError)
            else -> startImport(clipboardSizeError) {
                val list = text.toString()
                list.takeIf { it.toByteArray().size <= DirectDomainImport.MAX_CLIPBOARD_BYTES }
            }
        }
    }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            startImport(fileSizeError) {
                val stream = context.contentResolver.openInputStream(uri) ?: throw IOException()
                stream.use(DirectDomainImport::read)
            }
        }
    }

    CompositionLocalProvider(LocalLayoutDirection provides direction, LocalTextStyle provides homeLocalizedTextStyle()) {
        Box(Modifier.fillMaxSize()) {
            ToolPageScaffold(
                accent = accent,
                verticalSpacing = 6.dp,
                header = {
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
                        Column(
                            modifier = Modifier.widthIn(max = WideShell.PageContentMax - 36.dp).fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            DirectDomainsToolbar(
                                totalCount = domains.size,
                                selectionCount = selected.size,
                                canSelectAll = matching.isNotEmpty(),
                                allVisibleSelected = allVisibleSelected,
                                isFiltering = query.isNotBlank(),
                                accent = accent,
                                onBack = onBack,
                                onCancelSelection = { selected = emptySet() },
                                onSelectAll = {
                                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    selected = if (allVisibleSelected) selected - matching.toSet() else selected + matching
                                },
                                onExport = {
                                    focus.clearFocus()
                                    exportOpen = true
                                },
                                onDelete = { if (selected.isNotEmpty()) deleteTargets = selected },
                            )
                            DirectDomainsNotice(accent)
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedTextField(
                                    value = query,
                                    onValueChange = { query = it },
                                    modifier = Modifier.weight(1f),
                                    singleLine = true,
                                    shape = RoundedCornerShape(14.dp),
                                    placeholder = { Text(homeText("Find a domain", "جست‌وجوی دامنه")) },
                                    textStyle = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
                                    leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                                    trailingIcon = if (query.isEmpty()) null else {
                                        {
                                            IconButton(onClick = { query = "" }) {
                                                Icon(Icons.Outlined.Close, homeText("Clear search", "پاک کردن جست‌وجو"))
                                            }
                                        }
                                    },
                                    keyboardOptions = KeyboardOptions(
                                        keyboardType = KeyboardType.Uri, imeAction = ImeAction.Search,
                                    ),
                                    colors = directDomainFieldColors(accent),
                                )
                                if (selected.isEmpty()) {
                                    FilledTonalButton(
                                        onClick = {
                                            focus.clearFocus()
                                            addOpen = true
                                        },
                                        enabled = !reading,
                                        shape = RoundedCornerShape(14.dp),
                                        colors = ButtonDefaults.filledTonalButtonColors(
                                            containerColor = accent.copy(alpha = 0.15f),
                                            contentColor = accent,
                                        ),
                                    ) {
                                        Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Text(homeText("Add", "افزودن"), Modifier.padding(start = 4.dp))
                                    }
                                }
                            }
                            if (reading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = accent)
                        }
                    }
                },
            ) {
                if (matching.isEmpty()) {
                    item {
                        DirectDomainsEmptyState(isSearching = query.isNotBlank(), accent = accent)
                    }
                }
                items(matching, key = { it }) { host ->
                    DirectDomainRow(
                        host = host,
                        selecting = selected.isNotEmpty(),
                        selected = host in selected,
                        accent = accent,
                        onEdit = { editorTarget = host },
                        onDelete = { deleteTargets = setOf(host) },
                        onSelect = { toggleSelection(host) },
                    )
                }
            }
            SnackbarHost(
                hostState = snackbar,
                modifier = Modifier.align(Alignment.BottomCenter)
                    .padding(bottom = WindowInsets.safeDrawing.asPaddingValues().calculateBottomPadding())
                    .widthIn(max = WideShell.PageContentMax),
            ) {
                Snackbar(
                    snackbarData = it,
                    containerColor = UacColors.SettingsSurface,
                    contentColor = UacColors.TextPrimary,
                    actionColor = accent,
                    dismissActionContentColor = UacColors.TextSecondary,
                )
            }
        }

        if (addOpen) {
            DirectDomainsAddSheet(
                accent = accent,
                onDismiss = { addOpen = false },
                onManual = { editorTarget = "" },
                onPaste = { pasteDomains() },
                onFile = { filePicker.launch(arrayOf("text/plain")) },
            )
        }

        editorTarget?.let { original ->
            DirectDomainEditor(
                original = original,
                accent = accent,
                onDismiss = { editorTarget = null },
                onSave = { saveDomain(original, it) },
            )
        }

        deleteTargets?.let { hosts ->
            DirectDomainsDeleteDialog(
                hosts = hosts,
                onDismiss = { deleteTargets = null },
                onConfirm = { deleteDomains(hosts) },
            )
        }

        DirectDomainsExportSheet(
            visible = exportOpen,
            domains = domains,
            selected = selected,
            accent = accent,
            onDismiss = { exportOpen = false },
            onMessage = { showMessage(it) },
        )

        importPreview?.let { preview ->
            DirectDomainsImportDialog(
                preview = preview,
                accent = accent,
                onDismiss = { importPreview = null },
                onConfirm = {
                    val count = store.addHosts(preview.newHosts)
                    importPreview = null
                    if (count > 0) {
                        query = ""
                        VpnController.applyDirectWhitelist(context)
                    }
                    showMessage(when (count) {
                        0 -> noNewDomains
                        1 -> addedOne
                        else -> if (isPersian) localizePersian("$count دامنه اضافه شد.") else "$count domains added."
                    })
                },
            )
        }
    }
}

@Composable
internal fun DirectDomainsNotice(accent: Color) {
    val shape = RoundedCornerShape(12.dp)
    Row(
        Modifier.fillMaxWidth().background(accent.copy(alpha = 0.06f), shape)
            .border(1.dp, accent.copy(alpha = 0.16f), shape).padding(10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Info, contentDescription = null, tint = accent, modifier = Modifier.size(17.dp))
        Text(
            homeText("Domains in this list open outside the VPN.", "دامنه‌های این فهرست خارج از VPN باز می‌شوند."),
            color = UacColors.TextSecondary,
            fontSize = 12.sp,
        )
    }
}

@Composable
private fun DirectDomainsEmptyState(isSearching: Boolean, accent: Color) {
    Column(
        Modifier.fillMaxWidth().padding(vertical = 44.dp, horizontal = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            if (isSearching) Icons.Outlined.Search else Icons.Outlined.Link,
            contentDescription = null,
            tint = accent,
            modifier = Modifier.size(32.dp),
        )
        Text(
            if (isSearching) homeText("No matching domains", "دامنه‌ای پیدا نشد")
            else homeText("Your list is empty", "فهرست دامنه‌ها خالی است"),
            color = UacColors.TextPrimary,
            fontWeight = FontWeight.SemiBold,
        )
    }
}

@Composable
internal fun directDomainFieldColors(accent: Color) = OutlinedTextFieldDefaults.colors(
    focusedContainerColor = UacColors.SettingsSurface,
    unfocusedContainerColor = UacColors.SettingsSurface,
    focusedBorderColor = accent.copy(alpha = 0.65f),
    unfocusedBorderColor = UacColors.TextSecondary.copy(alpha = 0.3f),
    cursorColor = accent,
)
