package com.uacspoofer.mobile.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.uacspoofer.mobile.engine.EngineMode
import com.uacspoofer.mobile.engine.direct.DirectEngineStore
import com.uacspoofer.mobile.engine.pow.PowEngineSettings
import com.uacspoofer.mobile.engine.pow.PowEngineStore
import com.uacspoofer.mobile.engine.sni.SniScanModel
import com.uacspoofer.mobile.engine.sni.SniScanState
import com.uacspoofer.mobile.settings.SniCatalog
import com.uacspoofer.mobile.settings.SniCatalogStore
import com.uacspoofer.mobile.ui.theme.UacColors
import kotlinx.coroutines.launch

@Composable
internal fun SniScannerScreen(engine: EngineMode, onMenuClick: () -> Unit) {
    val context = LocalContext.current
    when (engine) {
        EngineMode.UAC_POW -> {
            val store = remember(context) { PowEngineStore.get(context) }
            val settings by store.settings.collectAsStateWithLifecycle()
            SniCatalogPage(engine, "PoW", settings.masqueH2Sni, onMenuClick) { name ->
                store.save(store.snapshot().copy(masqueH2Sni = name))
            }
        }
        EngineMode.UAC_DIRECT -> {
            val store = remember(context) { DirectEngineStore.get(context) }
            val settings by store.settings.collectAsStateWithLifecycle()
            SniCatalogPage(engine, "Direct", settings.masqueH2Sni, onMenuClick) { name ->
                store.save(store.snapshot().copy(masqueH2Sni = name))
            }
        }
        EngineMode.TOR_WEBTUNNEL -> SniCatalogPage(engine, "Tor", null, onMenuClick)
        EngineMode.XRAY_CF -> Unit
    }
}

@Composable
private fun SniCatalogPage(
    engine: EngineMode,
    engineLabel: String,
    applied: String?,
    onMenuClick: () -> Unit,
    onApply: ((String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val catalog = remember(context) { SniCatalogStore.get(context) }
    val manual by catalog.manual.collectAsStateWithLifecycle()
    val activity = LocalActivity.current as ComponentActivity
    val scanner = remember(activity) { ViewModelProvider(activity)[SniScanModel::class.java] }
    val selection = remember(activity, engine) {
        ViewModelProvider(activity)["sni-selection-${engine.id}", SniSelectionModel::class.java].also {
            it.reopen(applied)
        }
    }
    val scan by scanner.state.collectAsStateWithLifecycle()
    DisposableEffect(engine, activity) {
        scanner.select(engine)
        onDispose { if (!activity.isChangingConfigurations) scanner.stop() }
    }
    SniScannerContent(
        engine, engineLabel, applied, manual, selection, scan.takeIf { it.engine == engine } ?: SniScanState(engine),
        onMenuClick, { scanner.start(engine, it) }, scanner::stop, catalog::add, catalog::remove, onApply,
    )
}

internal enum class SniFilter { ALL, HEALTHY, RESPONDED }

@Composable
internal fun SniScannerContent(
    engine: EngineMode,
    engineLabel: String,
    applied: String?,
    manual: Set<String>,
    selection: SniSelectionModel,
    scan: SniScanState,
    onMenuClick: () -> Unit,
    onScan: (List<String>) -> Unit,
    onStop: () -> Unit,
    onAdd: (String) -> Int,
    onRemove: (String) -> Unit,
    onApply: ((String) -> Unit)?,
) {
    val direction = if (LocalHomePersian.current) LayoutDirection.Rtl else LayoutDirection.Ltr
    val focus = LocalFocusManager.current
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    val scrolled by remember { derivedStateOf { list.firstVisibleItemIndex > 0 } }
    val density = LocalDensity.current
    val ime = WindowInsets.ime
    val keyboard by remember(density, ime) { derivedStateOf { ime.getBottom(density) > 0 } }
    var query by rememberSaveable(engine) { mutableStateOf("") }
    val extended by selection.extended.collectAsStateWithLifecycle()
    var filter by rememberSaveable(engine) { mutableStateOf(SniFilter.ALL) }
    var adding by rememberSaveable(engine) { mutableStateOf(false) }
    var details by rememberSaveable(engine) { mutableStateOf<String?>(null) }
    var removing by rememberSaveable(engine) { mutableStateOf<String?>(null) }
    var choosing by rememberSaveable(engine) { mutableStateOf(false) }
    val single = selectedSniDomain(applied)
    var pinned by remember(engine) { mutableStateOf(single) }
    val names = remember(extended, manual, engine) {
        ((if (extended || onApply == null) SniCatalog.all else SniCatalog.initial) + manual).distinct()
    }
    val matching = remember(names, query) {
        val term = query.trim()
        if (term.isEmpty()) names else names.filter { it.contains(term, ignoreCase = true) }
    }
    val visible = remember(matching, filter, scan.rows, scan.running, pinned) {
        val results = if (filter == SniFilter.ALL && (scan.running || scan.rows.isEmpty())) matching
        else scan.visible(matching, "", filter == SniFilter.HEALTHY, filter == SniFilter.RESPONDED)
        prioritizeSni(results, pinned)
    }

    fun goToTop() {
        focus.clearFocus()
        scope.launch { list.scrollToItem(0) }
    }

    fun start(target: String?) {
        if (scan.running) return
        focus.clearFocus()
        filter = SniFilter.ALL
        if (target == null) {
            query = ""
            goToTop()
        } else if (!target.contains(query.trim(), ignoreCase = true)) {
            query = ""
        }
        onScan(if (target == null) names else listOf(target))
    }

    fun revealSelection(name: String?) {
        pinned = name
        if (name == null || name == PowEngineSettings.MASQUE_SNI_AUTO) return
        if (name !in names && name in SniCatalog.all) selection.showFullList(true)
        if (name !in visible) {
            filter = SniFilter.ALL
            query = ""
        }
        goToTop()
    }

    fun select(name: String) {
        focus.clearFocus()
        if (name == applied || onApply == null) return
        onApply(name)
        pinned = null
    }

    CompositionLocalProvider(
        LocalLayoutDirection provides direction,
        LocalTextStyle provides homeLocalizedTextStyle().copy(textAlign = TextAlign.Start),
    ) {
        ToolPageBackground(UacColors.DisconnectedBlue) {
            Box(
                Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing),
                contentAlignment = Alignment.TopCenter,
            ) {
                Column(Modifier.widthIn(max = 640.dp).fillMaxSize()) {
                    ScannerTopBar(
                        engineLabel, scan, scrolled, onMenuClick,
                        onAdd = { focus.clearFocus(); adding = true },
                        onTop = ::goToTop,
                    )
                    LazyColumn(
                        state = list,
                        modifier = Modifier.fillMaxWidth().weight(1f).selectableGroup(),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    ) {
                        item("search", contentType = "search") {
                            SniSearch(
                                query = query,
                                onQuery = { query = it },
                                onFocus = { scope.launch { list.scrollToItem(0) } },
                                extended = extended,
                                manualCount = manual.size,
                                canChangeList = !scan.running,
                                onList = if (onApply == null) null else { value ->
                                    selection.showFullList(value)
                                    filter = SniFilter.ALL
                                    goToTop()
                                },
                            )
                            if (onApply != null && query.isEmpty()) ScanSummary(scan)
                            SniFilters(
                                matching, scan.rows, filter, onApply != null,
                                onFilter = { filter = it; focus.clearFocus() },
                            )
                        }
                        if (visible.isEmpty()) {
                            item("empty") {
                                SniEmptyResults(query, filter) {
                                    query = ""
                                    filter = SniFilter.ALL
                                    focus.clearFocus()
                                }
                            }
                        }
                        items(visible, key = { "sni/$it" }, contentType = { "domain" }) { name ->
                            val canDelete = name in manual && name != applied && !scan.running
                            SniDomainRow(
                                name, scan.rows[name], single == name,
                                onSelect = if (onApply == null) null else { { select(name) } },
                                onDetails = { focus.clearFocus(); details = name },
                                onRemove = if (canDelete) { { removing = name } } else null,
                            )
                        }
                    }
                    if (!keyboard) {
                        HorizontalDivider(color = UacColors.Divider)
                        if (onApply == null) {
                            TorDomainNote()
                        } else {
                            SniSelectionBar(
                                selected = single, scan = scan, count = names.size,
                                engineLabel = engineLabel, onManual = { choosing = true },
                                automatic = engine.isPow || engine == EngineMode.UAC_DIRECT,
                                onReveal = { revealSelection(single) },
                                onSingle = { single?.let { start(it) } },
                                onScanAll = { start(null) }, onStop = onStop,
                                onAutomatic = { select(PowEngineSettings.MASQUE_SNI_AUTO) },
                            )
                        }
                    }
                }
            }
        }
        if (choosing && onApply != null) {
            SniManualPicker(
                names = prioritizeSni((visible + names + listOfNotNull(single)).distinct(), single),
                selected = single,
                onDismiss = { choosing = false },
                onSelect = { name ->
                    choosing = false
                    select(name)
                    revealSelection(name)
                },
            )
        }
        if (adding) {
            SniAddSheet(onDismiss = { adding = false }) { raw ->
                onAdd(raw).also { count ->
                    if (count > 0) {
                        filter = SniFilter.ALL
                        val newNames = SniCatalog.parseManual(raw) - manual
                        query = newNames.singleOrNull().orEmpty()
                        goToTop()
                    }
                }
            }
        }
        details?.let { name ->
            scan.rows[name]?.let { result ->
                SniResultSheet(name, result, onDismiss = { details = null }, onSelect = {
                    select(name)
                    details = null
                }, selected = name == single)
            }
        }
        removing?.let { name ->
            SniRemoveDialog(name, onDismiss = { removing = null }) {
                if (name != applied && !scan.running) {
                    onRemove(name)
                }
                removing = null
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SniManualPicker(
    names: List<String>,
    selected: String?,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit,
) {
    var search by rememberSaveable { mutableStateOf("") }
    val matches = remember(names, search) { names.filter { it.contains(search.trim(), ignoreCase = true) } }
    val direction = LocalLayoutDirection.current
    val style = LocalTextStyle.current
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        containerColor = UacColors.SettingsSurface,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        CompositionLocalProvider(LocalLayoutDirection provides direction, LocalTextStyle provides style) {
            Column(Modifier.fillMaxWidth().fillMaxHeight(.72f).padding(horizontal = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(homeText("Manual selection", "انتخاب دستی"), Modifier.weight(1f),
                        color = UacColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    TextButton(onClick = onDismiss) {
                        Text(homeText("Cancel", "لغو"), color = scannerAccent, fontFamily = homeLocalizedFont())
                    }
                }
                Text(homeText("Tap a domain to save it for your next connection.",
                    "با لمس دامنه، انتخاب شما برای اتصال بعدی ذخیره می‌شود."),
                    fontSize = 13.sp, color = scannerMuted)
                OutlinedTextField(
                    value = search, onValueChange = { search = it }, singleLine = true,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 10.dp),
                    placeholder = { Text(homeText("Search domains", "جست‌وجوی دامنه"), color = scannerMuted) },
                    textStyle = style.copy(color = UacColors.TextPrimary, textDirection = androidx.compose.ui.text.style.TextDirection.Ltr),
                )
                if (matches.isEmpty()) {
                    Text(homeText("No matching domains", "دامنه‌ای پیدا نشد"), color = scannerMuted)
                }
                LazyColumn(Modifier.weight(1f).selectableGroup()) {
                    items(matches, key = { it }) { name ->
                        SniDomainRow(name, null, selected == name, { onSelect(name) }, {}, null)
                    }
                }
            }
        }
    }
}
