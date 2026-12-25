package net.zash.clashpanel.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import net.zash.clashpanel.MainViewModel
import net.zash.clashpanel.data.RoutingInsert
import net.zash.clashpanel.data.manualRuleCondition
import net.zash.clashpanel.i18n.t

/**
 * 1.5.25: web-panel "new rule" dialog shared by connections + rules pages
 * (honk only). Basis / outbound (searchable, built-in vs groups) / insert
 * position / preview; Cancel / Apply (staging removed in 1.5.30).
 * 1.5.30 (HarmonyOS 1.5.28): every surface inside is forced opaque — the
 * glass palette's translucent sheet/chip let page text bleed through.
 */
@Composable
fun HonkRuleDialog(vm: MainViewModel) {
    val bases = vm.ruleDialogBases ?: return
    val ex = LocalExtra.current
    val opaqueChip = ex.chip.copy(alpha = 1f)
    var basisIdx by remember(bases) { mutableStateOf(0) }
    var outbound by remember(bases) { mutableStateOf("") }
    var outbounds by remember(bases) { mutableStateOf(listOf("direct", "block")) }
    var posIdx by remember(bases) { mutableStateOf(0) }
    var pickerOpen by remember(bases) { mutableStateOf(false) }
    var filter by remember(bases) { mutableStateOf("") }
    var busy by remember(bases) { mutableStateOf(false) }
    var firstRule by remember(bases) { mutableStateOf("") }
    var fallbackLine by remember(bases) { mutableStateOf("") }
    var manualInput by remember(bases) { mutableStateOf("") }
    val manual = vm.ruleDialogManual
    // no hit rule (menu entry): "before matched" does not apply, default bottom
    val positions = if (vm.ruleDialogMatched.isBlank()) listOf("bottom", "top")
        else listOf("beforeMatched", "bottom", "top")

    LaunchedEffect(bases) {
        val api = vm.honkApi() ?: return@LaunchedEffect
        runCatching { outbounds = api.nOutboundNames() }
        runCatching {
            val sum = api.nRoutingSummary()
            firstRule = sum.firstRule
            fallbackLine = sum.fallback
        }
    }

    fun close() { vm.ruleDialogBases = null }
    val basisKind = bases.getOrNull(basisIdx)?.kind ?: ""
    fun condition() = if (manual) manualRuleCondition(basisKind, manualInput) ?: ""
        else bases.getOrNull(basisIdx)?.condition ?: ""
    val conditionValid = condition().isNotBlank()
    fun makeInsert() = RoutingInsert(condition(), outbound, positions[posIdx], vm.ruleDialogMatched)
    val posLabels = positions.map {
        when (it) {
            "beforeMatched" -> t("rule_pos_before")
            "bottom" -> t("rule_pos_bottom")
            else -> t("rule_pos_top")
        }
    }
    val posHint = when (positions[posIdx]) {
        "beforeMatched" -> t("rule_pos_before_hint") + if (vm.ruleDialogMatched.isNotBlank()) " " + vm.ruleDialogMatched else ""
        "bottom" -> t("rule_pos_bottom_hint") + if (fallbackLine.isNotBlank()) " $fallbackLine" else ""
        else -> t("rule_pos_top_hint") + if (firstRule.isNotBlank()) " $firstRule" else ""
    }
    val filtered = outbounds.filter { filter.isBlank() || it.contains(filter.trim(), true) }

    Dialog(onDismissRequest = { close() }) {
        Surface(shape = RoundedCornerShape(24.dp), color = sheetColor().copy(alpha = 1f)) {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(t("rule_new"), fontSize = 20.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold)
                Text(t("rule_new_hint"), fontSize = 13.sp, color = ex.subtle)

                Text(t("rule_basis"), fontSize = 13.sp, color = ex.subtle)
                DropdownChip(
                    bases.getOrNull(basisIdx)?.let { t("rule_basis_" + it.kind) } ?: "-",
                    bases.mapIndexed { i, b -> i to t("rule_basis_" + b.kind) },
                    { basisIdx = it }, Modifier.fillMaxWidth(),
                )
                if (manual) {
                    OutlinedTextField(
                        manualInput, { manualInput = it }, Modifier.fillMaxWidth(),
                        placeholder = {
                            Text(t(if (basisKind == "dip" || basisKind == "sip") "rule_input_ip" else "rule_input_domain"))
                        },
                        singleLine = true,
                        isError = manualInput.isNotBlank() && !conditionValid,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = opaqueChip, unfocusedContainerColor = opaqueChip,
                        ),
                    )
                    if (manualInput.isNotBlank() && !conditionValid) {
                        Text(t("rule_input_invalid"), fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(t("rule_outbound"), fontSize = 13.sp, color = ex.subtle)
                        Row(
                            Modifier.fillMaxWidth().height(44.dp).clip(RoundedCornerShape(14.dp))
                                .background(opaqueChip).clickable { pickerOpen = !pickerOpen }
                                .padding(horizontal = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                outbound.ifBlank { t("rule_pick_outbound") }, Modifier.weight(1f),
                                fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            Icon(Icons.Outlined.KeyboardArrowDown, null, tint = ex.subtle)
                        }
                        if (vm.ruleDialogCurrent.isNotBlank()) {
                            Text(t("rule_current", vm.ruleDialogCurrent), fontSize = 12.sp, color = ex.subtle)
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(t("rule_insert_pos"), fontSize = 13.sp, color = ex.subtle)
                        DropdownChip(
                            posLabels[posIdx],
                            posLabels.mapIndexed { i, l -> i to l },
                            { posIdx = it }, Modifier.fillMaxWidth(),
                        )
                    }
                }

                if (pickerOpen) {
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(opaqueChip).padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedTextField(
                            filter, { filter = it }, Modifier.fillMaxWidth(),
                            placeholder = { Text(t("rule_search_outbound")) }, singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = opaqueChip, unfocusedContainerColor = opaqueChip,
                            ),
                        )
                        LazyColumn(Modifier.heightIn(max = 260.dp)) {
                            items(filtered, key = { it }) { name ->
                                Column {
                                    if (name == "direct") {
                                        Text(t("rule_group_builtin"), fontSize = 12.sp, color = ex.subtle,
                                            modifier = Modifier.padding(top = 6.dp, bottom = 2.dp))
                                    }
                                    if (name != "direct" && name != "block" &&
                                        filtered.indexOf(name) == filtered.indexOfFirst { it != "direct" && it != "block" }
                                    ) {
                                        Text(t("rule_group_groups"), fontSize = 12.sp, color = ex.subtle,
                                            modifier = Modifier.padding(top = 6.dp, bottom = 2.dp))
                                    }
                                    Row(
                                        Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
                                            .background(if (outbound == name) opaqueChip else androidx.compose.ui.graphics.Color.Transparent)
                                            .clickable { outbound = name; pickerOpen = false }
                                            .padding(horizontal = 10.dp, vertical = 9.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(name, Modifier.weight(1f), fontSize = 15.sp, maxLines = 1,
                                            overflow = TextOverflow.Ellipsis)
                                        if (outbound == name) {
                                            Icon(Icons.Outlined.Check, null, tint = MaterialTheme.colorScheme.primary)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Text(posHint, fontSize = 13.sp, color = ex.subtle)
                Text(
                    condition().ifBlank { "—" } + if (outbound.isBlank()) "" else " -> $outbound",
                    fontSize = 14.sp, fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary,
                )

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton({ close() }) { Text(t("cancel")) }
                    Button(
                        {
                            busy = true
                            vm.applyRuleNow(makeInsert()) { ok ->
                                busy = false
                                if (ok) close()
                            }
                        },
                        enabled = outbound.isNotBlank() && conditionValid && !busy,
                        colors = primaryButtonColors(),
                    ) { Text(t("rule_apply")) }
                }
            }
        }
    }
}
