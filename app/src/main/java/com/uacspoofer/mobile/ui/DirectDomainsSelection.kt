package com.uacspoofer.mobile.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.uacspoofer.mobile.ui.theme.UacColors

@Composable
internal fun DirectDomainsToolbar(
    totalCount: Int,
    selectionCount: Int,
    canSelectAll: Boolean,
    allVisibleSelected: Boolean,
    isFiltering: Boolean,
    accent: Color,
    onBack: () -> Unit,
    onCancelSelection: () -> Unit,
    onSelectAll: () -> Unit,
    onExport: () -> Unit,
    onDelete: () -> Unit,
) {
    AnimatedContent(
        targetState = selectionCount > 0,
        transitionSpec = {
            val direction = if (targetState) 1 else -1
            (slideInVertically(tween(190)) { direction * it / 3 } + fadeIn(tween(190)))
                .togetherWith(slideOutVertically(tween(170)) { -direction * it / 3 } + fadeOut(tween(135)))
        },
        label = "domain-selection-toolbar",
    ) { selecting ->
        Row(
            Modifier.fillMaxWidth().heightIn(min = 52.dp)
                .background(
                    if (selecting) accent.copy(alpha = 0.09f) else Color.Transparent,
                    RoundedCornerShape(16.dp),
                ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selecting) {
                DomainToolbarButton(Icons.Outlined.Close, homeText("Cancel selection", "لغو انتخاب"), onCancelSelection)
                Column(Modifier.weight(1f).semantics(mergeDescendants = true) { heading() }) {
                    Text(
                        selectionCount.toString(),
                        color = UacColors.TextPrimary,
                        fontSize = 20.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                    Text(homeText("Selected", "انتخاب‌شده"), color = UacColors.TextSecondary, fontSize = 11.sp)
                }
                val selectAllLabel = when {
                    allVisibleSelected && isFiltering -> homeText("Deselect search results", "لغو انتخاب نتایج")
                    isFiltering -> homeText("Select all search results", "انتخاب همهٔ نتایج")
                    allVisibleSelected -> homeText("Deselect all", "لغو انتخاب همه")
                    else -> homeText("Select all", "انتخاب همه")
                }
                DomainToolbarButton(
                    Icons.Outlined.SelectAll, selectAllLabel, onSelectAll,
                    enabled = canSelectAll, tint = if (allVisibleSelected) accent else UacColors.TextPrimary,
                )
                DomainToolbarButton(Icons.Outlined.SaveAlt, homeText("Export domains", "خروجی گرفتن"), onExport, tint = accent)
                DomainToolbarButton(
                    Icons.Outlined.DeleteOutline,
                    homeText("Delete selected domains", "حذف دامنه‌های انتخاب‌شده"),
                    onDelete,
                    tint = MaterialTheme.colorScheme.error,
                )
            } else {
                DomainToolbarButton(Icons.AutoMirrored.Outlined.ArrowBack, homeText("Back", "بازگشت"), onBack)
                Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                    Text(
                        homeText("My direct domains", "دامنه‌های مستقیم من"),
                        modifier = Modifier.semantics { heading() },
                        color = UacColors.TextPrimary,
                        fontSize = 21.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(directDomainsCount(totalCount), color = UacColors.TextSecondary, fontSize = 11.sp)
                }
                DomainToolbarButton(
                    Icons.Outlined.SaveAlt, homeText("Export domains", "خروجی گرفتن"), onExport,
                    enabled = totalCount > 0, tint = accent, background = accent.copy(alpha = 0.12f),
                )
            }
        }
    }
}

@Composable
private fun DomainToolbarButton(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    enabled: Boolean = true,
    tint: Color = UacColors.TextPrimary,
    background: Color = Color.Transparent,
) {
    IconButton(onClick = onClick, enabled = enabled, modifier = Modifier.size(48.dp)) {
        Box(
            Modifier.size(40.dp).background(background, RoundedCornerShape(13.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, label, tint = if (enabled) tint else UacColors.TextSecondary.copy(alpha = 0.45f))
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun DirectDomainRow(
    host: String,
    selecting: Boolean,
    selected: Boolean,
    accent: Color,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onSelect: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    val color by animateColorAsState(
        if (selected) accent.copy(alpha = 0.13f) else UacColors.SettingsSurface,
        animationSpec = tween(150), label = "domain-row-selection",
    )
    val interaction = if (selecting) {
        Modifier.toggleable(value = selected, role = Role.Checkbox, onValueChange = { onSelect() })
    } else {
        Modifier.combinedClickable(
            onClick = onEdit, onLongClick = onSelect, role = Role.Button,
            onLongClickLabel = homeText("Select domain", "انتخاب دامنه"),
        )
    }
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(shape).background(color)
            .then(interaction).padding(start = if (selecting) 11.dp else 14.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (selecting) {
            Checkbox(
                checked = selected, onCheckedChange = null,
                modifier = Modifier.padding(end = 12.dp),
                colors = CheckboxDefaults.colors(checkedColor = accent, uncheckedColor = UacColors.TextSecondary),
            )
        }
        Text(
            host,
            modifier = Modifier.weight(1f).padding(end = 6.dp),
            style = LocalTextStyle.current.copy(textDirection = TextDirection.Ltr),
            color = UacColors.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            fontSize = 14.sp,
        )
        if (!selecting) {
            IconButton(onClick = onEdit) {
                Icon(Icons.Outlined.Edit, homeText("Edit $host", "ویرایش ${homeLtr(host)}"), tint = UacColors.TextSecondary)
            }
            IconButton(onClick = onDelete) {
                Icon(
                    Icons.Outlined.DeleteOutline,
                    homeText("Remove $host", "حذف ${homeLtr(host)}"),
                    tint = UacColors.TextSecondary,
                )
            }
        }
    }
}

@Composable
internal fun DirectDomainsDeleteDialog(
    hosts: Set<String>,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val count = hosts.size
    val danger = Color(0xFFB32C47)
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = RoundedCornerShape(24.dp), color = UacColors.SettingsSurface) {
            Column(
                Modifier.fillMaxWidth().padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    Modifier.size(44.dp).background(
                        MaterialTheme.colorScheme.error.copy(alpha = 0.11f), RoundedCornerShape(14.dp),
                    ),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Outlined.DeleteOutline, null, tint = MaterialTheme.colorScheme.error)
                }
                Text(
                    homeText(if (count == 1) "Remove 1 domain?" else "Remove $count domains?", "حذف $count دامنه؟"),
                    modifier = Modifier.semantics { heading() },
                    color = UacColors.TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.SemiBold,
                )
                Text(
                    if (count == 1) hosts.first() else homeText(
                        "These domains will be removed from your direct list.",
                        "این دامنه‌ها از فهرست اتصال مستقیم حذف می‌شوند.",
                    ),
                    style = if (count == 1) LocalTextStyle.current.copy(textDirection = TextDirection.Ltr) else LocalTextStyle.current,
                    color = UacColors.TextSecondary,
                    fontSize = 13.sp,
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = onDismiss) {
                        Text(homeText("Cancel", "لغو"), color = UacColors.TextSecondary)
                    }
                    Button(
                        onClick = onConfirm,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = danger, contentColor = Color.White),
                    ) {
                        Text(homeText("Remove", "حذف"))
                    }
                }
            }
        }
    }
}
