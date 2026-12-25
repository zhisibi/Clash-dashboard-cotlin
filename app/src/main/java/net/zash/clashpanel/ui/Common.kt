package net.zash.clashpanel.ui

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.decode.SvgDecoder
import coil.request.ImageRequest
import net.zash.clashpanel.ConnState
import net.zash.clashpanel.MainViewModel
import androidx.compose.foundation.border
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isSecondaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import net.zash.clashpanel.CrashLog
import net.zash.clashpanel.i18n.t
import java.util.Locale

// ---------------- formatting ----------------
fun fmtBytes(b: Long): String {
    if (b < 1024) return "${b.coerceAtLeast(0)} B"
    val units = arrayOf("KB", "MB", "GB", "TB", "PB")
    var v = b / 1024.0; var i = 0
    while (v >= 1024 && i < units.size - 1) { v /= 1024; i++ }
    return String.format(Locale.US, if (v >= 100) "%.0f %s" else if (v >= 10) "%.1f %s" else "%.2f %s", v, units[i])
}
fun fmtSpeed(b: Long) = fmtBytes(b) + "/s"

/** 1.5.7: honk latency display is always a whole number of ms. */
fun fmtMsInt(ms: Double): String = if (ms > 0) ms.toInt().toString() else "-"

fun fmtDuration(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    return when {
        s < 60 -> t("dur_s", s)
        s < 3600 -> t("dur_ms", s / 60, s % 60)
        s < 86400 -> t("dur_hm", s / 3600, (s % 3600) / 60)
        else -> t("dur_dh", s / 86400, (s % 86400) / 3600)
    }
}

fun fmtAgo(ms: Long): String {
    if (ms <= 0) return "-"
    val d = System.currentTimeMillis() - ms
    return when {
        d < 60_000 -> t("ago_now")
        d < 3_600_000 -> t("ago_min", d / 60_000)
        d < 86_400_000 -> t("ago_hour", d / 3_600_000)
        else -> t("ago_day", d / 86_400_000)
    }
}

fun fmtClock(ms: Long): String = java.text.SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(java.util.Date(ms))

fun modeName(m: String) = when (m) { "rule" -> t("mode_rule"); "global" -> t("mode_global"); "direct" -> t("mode_direct"); else -> m }

// ---------------- widgets ----------------
/** Card: frosted glass surface (or plain card color when glass is off). */
@Composable
fun Card0(
    modifier: Modifier = Modifier, onClick: (() -> Unit)? = null, onLongClick: (() -> Unit)? = null,
    kind: GlassKind = GlassKind.Card, radius: Int = 18, content: @Composable ColumnScope.() -> Unit,
) {
    val shape = RoundedCornerShape(radius.dp)
    var m = modifier.glass(kind, shape).clip(shape)
    if (onClick != null || onLongClick != null) {
        @OptIn(ExperimentalFoundationApi::class)
        m = m.combinedClickable(onClick = { onClick?.invoke() }, onLongClick = onLongClick)
    }
    Column(m, content = content)
}

/** 1.5.27: honk "new rule from this row" ⊕ — 44 dp round button, soft accent fill (same as HarmonyOS). */
@Composable
fun AddRuleButton(onClick: () -> Unit) {
    val ex = LocalPal.current
    Box(
        Modifier.size(44.dp).clip(CircleShape).background(ex.accentSoft).clickableNoRipple(onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Outlined.Add, t("rule_new"), Modifier.size(22.dp), tint = ex.accentUi)
    }
}

@Composable
fun LatencyBadge(delay: Int, low: Int, medium: Int, testing: Boolean = false, onClick: (() -> Unit)? = null) {
    val ex = LocalPal.current
    val color = when {
        delay <= 0 -> ex.subtle
        delay <= low -> ex.good
        delay <= medium -> ex.warn
        else -> ex.bad
    }
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val sc by animateFloatAsState(if (pressed) 0.9f else 1f, tween(120), label = "press")
    val m = Modifier.defaultMinSize(minWidth = 40.dp).height(24.dp).graphicsLayer { scaleX = sc; scaleY = sc }
        .clip(RoundedCornerShape(50)).background(ex.chip)
        .let { if (onClick != null) it.clickable(interactionSource = src, indication = LocalIndication.current, onClick = onClick) else it }
        .padding(horizontal = 10.dp)
    Box(m, contentAlignment = Alignment.Center) {
        if (testing) {
            val tr = rememberInfiniteTransition(label = "spin")
            val a by tr.animateFloat(0f, 360f, infiniteRepeatable(tween(900, easing = LinearEasing)), label = "a")
            Icon(Icons.Outlined.Bolt, null, Modifier.size(14.dp).rotate(a), tint = ex.subtle)
        } else {
            Text(if (delay > 0) "$delay" else if (delay == 0) "-" else t("timeout"), color = color, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }
}

@Composable
fun SearchBox(
    value: String, onChange: (String) -> Unit, placeholder: String, modifier: Modifier = Modifier,
    leading: ImageVector = Icons.Outlined.Search, dense: Boolean = false,
    /** Ctrl+F support (1.5.11): when [focusTick] changes while [focusActive], take focus. */
    focusTick: Int = 0, focusActive: Boolean = false,
) {
    val focusRequester = remember { FocusRequester() }
    LaunchedEffect(focusTick) {
        if (focusTick > 0 && focusActive) runCatching { focusRequester.requestFocus() }
    }
    val ex = LocalPal.current
    val r = if (dense) 12.dp else 14.dp
    val shape = RoundedCornerShape(r)
    Row(
        modifier.height(if (dense) 34.dp else 44.dp).glass(GlassKind.Plain, shape, tint = ex.card).clip(shape)
            .border(1.dp, ex.outlineVariant, shape).padding(horizontal = if (dense) 10.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(leading, null, Modifier.size(if (dense) 16.dp else 18.dp), tint = ex.subtle)
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f)) {
            val fs = if (dense) 14.sp else 15.sp
            if (value.isEmpty()) Text(placeholder, color = ex.subtle, fontSize = fs, maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicTextField(
                value, onChange, singleLine = true,
                textStyle = TextStyle(color = ex.text, fontSize = fs),
                cursorBrush = SolidColor(ex.accent), modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
            )
        }
        if (value.isNotEmpty()) {
            Icon(Icons.Outlined.Close, null, Modifier.size(16.dp).clip(CircleShape).clickable { onChange("") }, tint = ex.subtle)
        }
    }
}

@Composable
fun RoundIconButton(icon: ImageVector, active: Boolean = false, tint: Color? = null, dense: Boolean = false, busy: Boolean = false, onClick: () -> Unit) {
    val ex = LocalPal.current
    // 1.2.6: press shrinks the button; while busy (latency test running) the icon gives way to a spinner
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val sc by animateFloatAsState(if (pressed) 0.88f else 1f, tween(120), label = "press")
    Box(
        Modifier.size(if (dense) 34.dp else 44.dp).graphicsLayer { scaleX = sc; scaleY = sc }.clip(CircleShape)
            .background(if (active) ex.primary else ex.chip)
            .clickable(interactionSource = src, indication = LocalIndication.current, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(if (dense) 18.dp else 20.dp), color = if (active) ex.onPrimary else ex.text, strokeWidth = 2.dp)
        else Icon(icon, null, Modifier.size(if (dense) 18.dp else 20.dp), tint = tint ?: if (active) ex.onPrimary else ex.text)
    }
}

@Composable
fun SegTabs(items: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier, dense: Boolean = false) {
    val ex = LocalPal.current
    Row(modifier.clip(RoundedCornerShape(if (dense) 12.dp else 14.dp)).background(ex.chip).padding(if (dense) 3.dp else 4.dp)) {
        items.forEachIndexed { i, s ->
            val sel = i == selected
            Box(
                Modifier.clip(RoundedCornerShape(if (dense) 9.dp else 11.dp))
                    .background(if (sel) ex.primary else Color.Transparent)
                    .clickable { onSelect(i) }
                    .padding(horizontal = if (dense) 11.dp else 14.dp, vertical = if (dense) 5.dp else 7.dp),
            ) {
                Text(s, color = if (sel) ex.onPrimary else ex.subtle, fontSize = if (dense) 13.sp else 15.sp, maxLines = 1)
            }
        }
    }
}

@Composable
fun <T> DropdownChip(label: String, options: List<Pair<T, String>>, onSelect: (T) -> Unit, modifier: Modifier = Modifier, dense: Boolean = false) {
    var open by remember { mutableStateOf(false) }
    val ex = LocalPal.current
    val shape = RoundedCornerShape(if (dense) 12.dp else 14.dp)
    Box(modifier) {
        Row(
            Modifier.height(if (dense) 34.dp else 44.dp).glass(GlassKind.Plain, shape, tint = ex.card).clip(shape)
                .border(1.dp, ex.outlineVariant, shape)
                .clickable { open = true }.padding(start = if (dense) 10.dp else 14.dp, end = if (dense) 6.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, fontSize = if (dense) 14.sp else 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = ex.text, modifier = Modifier.weight(1f, fill = false))
            Spacer(Modifier.width(4.dp))
            Icon(Icons.Filled.KeyboardArrowDown, null, Modifier.size(if (dense) 16.dp else 20.dp), tint = ex.subtle)
        }
        DropdownMenu(open, { open = false }) {
            options.forEach { (v, l) -> DropdownMenuItem(text = { Text(l) }, onClick = { open = false; onSelect(v) }) }
        }
    }
}

@Composable
fun ProxyIcon(url: String?, size: Int, modifier: Modifier = Modifier) {
    if (url.isNullOrBlank()) return
    val ctx = LocalContext.current
    val req = remember(url) {
        val b = ImageRequest.Builder(ctx).crossfade(true)
        runCatching {
            if (url.startsWith("data:")) {
                val comma = url.indexOf(',')
                val isB64 = url.substring(0, comma.coerceAtLeast(0)).contains("base64")
                val payload = url.substring(comma + 1)
                val bytes = if (isB64) android.util.Base64.decode(payload, android.util.Base64.DEFAULT) else java.net.URLDecoder.decode(payload, "UTF-8").toByteArray()
                b.data(java.nio.ByteBuffer.wrap(bytes))
            } else b.data(url)
        }
        if (url.contains(".svg", true) || url.startsWith("data:image/svg")) b.decoderFactory(SvgDecoder.Factory())
        b.build()
    }
    AsyncImage(req, null, modifier.size(size.dp))
}

@Composable
fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, modifier.padding(start = 6.dp, top = 18.dp, bottom = 8.dp), fontSize = 14.sp, color = LocalPal.current.subtle, fontWeight = FontWeight.Medium)
}

@Composable
fun EmptyCard(text: String = t("no_data")) {
    // 1.3.0: empty states fade/rise in with the global motion setting
    val motionOn = LocalMotion.current
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { shown = true }
    androidx.compose.animation.AnimatedVisibility(shown, enter = Motion.revealEnter(motionOn)) {
        Card0(Modifier.fillMaxWidth()) { Text(text, Modifier.padding(18.dp), fontSize = 16.sp, color = LocalPal.current.text) }
    }
}

@Composable
fun Tag(text: String, color: Color? = null, modifier: Modifier = Modifier) {
    val ex = LocalPal.current
    Text(
        text, modifier.clip(RoundedCornerShape(6.dp)).background(ex.chip).padding(horizontal = 6.dp, vertical = 1.dp),
        fontSize = 11.sp, color = color ?: ex.subtle, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
    )
}

/** Page title row: title | status dot + backend address [+ tag] */
@Composable
fun HeaderStatus(title: String, connState: ConnState, address: String, tag: String = "", modifier: Modifier = Modifier) {
    val ex = LocalPal.current
    Row(modifier.fillMaxWidth().height(30.dp), verticalAlignment = Alignment.CenterVertically) {
        // 1.2.10: with no title (overview with a server label), the status dot + label alone fill the row
        if (title.isNotEmpty()) {
            Text(title, fontSize = 18.sp, fontWeight = FontWeight.Medium, color = ex.text, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = 200.dp))
            Spacer(Modifier.width(10.dp))
            Box(Modifier.width(1.dp).height(16.dp).background(ex.outline))
            Spacer(Modifier.width(10.dp))
        }
        val dot = when (connState) { ConnState.Connected -> ex.good; ConnState.Connecting -> ex.warn; ConnState.Failed -> ex.bad; else -> ex.subtle }
        Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
        Spacer(Modifier.width(8.dp))
        if (title.isNotEmpty()) Text(address, Modifier.weight(1f), fontSize = 13.sp, color = ex.subtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        else Text(address, Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.Medium, color = ex.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (tag.isNotBlank()) Tag(tag)
    }
}

/** Shows a short toast. */
fun toast(ctx: android.content.Context, s: String) = Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show()

/**
 * "Save as" through the system document picker (Storage Access Framework, no storage permission), like the
 * HarmonyOS DocumentViewPicker. Returns a function (fileName, text) that opens the picker and writes the text.
 */
@Composable
fun rememberTextSaver(): (String, String) -> Unit {
    val ctx = LocalContext.current
    var pending by remember { mutableStateOf<String?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri ->
        val text = pending; pending = null
        if (uri != null && text != null) {
            val r = runCatching { CrashLog.writeUri(ctx, uri, text) }
            toast(ctx, r.fold({ t("saved_file", uri.lastPathSegment?.substringAfterLast('/') ?: "") }, { t("export_failed", it.message ?: "") }))
        }
    }
    return { name, text ->
        pending = text
        runCatching { launcher.launch(name) }.onFailure { pending = null; toast(ctx, t("save_failed")) }
    }
}

/**
 * 1.5.13: shared not-connected card (overview + empty states of other pages).
 * Plain-language reason, auto-retry countdown, retry / switch-backend actions,
 * raw error only inside the expandable detail. Renders nothing while connected.
 */
@Composable
fun ConnStateCard(vm: MainViewModel, modifier: Modifier = Modifier) {
    val ex = LocalPal.current
    var showDetail by remember { mutableStateOf(false) }
    when (vm.connState) {
        ConnState.Connecting -> {
            Row(
                modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
                    .background(ex.warn.copy(alpha = 0.10f))
                    .border(1.dp, ex.warn.copy(alpha = 0.45f), RoundedCornerShape(18.dp))
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CircularProgressIndicator(Modifier.size(18.dp), color = ex.warn, strokeWidth = 2.dp)
                Spacer(Modifier.width(10.dp))
                Text(t("conn_connecting"), fontSize = 15.sp, color = ex.text)
            }
        }
        ConnState.Failed -> {
            Column(
                modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
                    .background(ex.bad.copy(alpha = 0.08f))
                    .border(1.dp, ex.bad.copy(alpha = 0.40f), RoundedCornerShape(18.dp))
                    .padding(16.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.ErrorOutline, null, Modifier.size(18.dp), tint = ex.bad)
                    Spacer(Modifier.width(8.dp))
                    Text(t("conn_failed_title"), fontSize = 16.sp, fontWeight = FontWeight.Medium, color = ex.text)
                }
                Text(
                    t(vm.connReasonKey(vm.connErrorKind)),
                    Modifier.padding(top = 6.dp), fontSize = 14.sp, lineHeight = 20.sp, color = ex.subtle,
                )
                if (vm.connRetryInSec > 0) {
                    Text(t("conn_auto_retry_in", vm.connRetryInSec), Modifier.padding(top = 6.dp), fontSize = 13.sp, color = ex.warn)
                }
                Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Button({ vm.retry() }, colors = primaryButtonColors()) { Text(t("conn_retry_now"), maxLines = 1) }
                    Spacer(Modifier.width(10.dp))
                    Button(
                        { vm.openBackendSettings() },
                        colors = ButtonDefaults.buttonColors(containerColor = ex.chip, contentColor = ex.text),
                    ) { Text(t("conn_switch_backend"), maxLines = 1) }
                    if (vm.connErrorDetail.isNotEmpty()) {
                        TextButton({ showDetail = !showDetail }) {
                            Text(if (showDetail) t("conn_detail_hide") else t("conn_detail_show"), color = ex.accent, maxLines = 1)
                        }
                    }
                }
                if (showDetail && vm.connErrorDetail.isNotEmpty()) {
                    SelectionContainerBox {
                        Text(
                            vm.connErrorDetail,
                            Modifier.padding(top = 10.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp))
                                .background(ex.chip).padding(10.dp),
                            fontSize = 12.sp, lineHeight = 17.sp, color = ex.subtle,
                        )
                    }
                }
            }
        }
        ConnState.Connected -> Unit
        else -> {
            Column(
                modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp))
                    .background(ex.warn.copy(alpha = 0.10f))
                    .border(1.dp, ex.warn.copy(alpha = 0.45f), RoundedCornerShape(18.dp))
                    .padding(16.dp),
            ) {
                Text(t("not_connected_yet"), fontSize = 16.sp, fontWeight = FontWeight.Medium, color = ex.text)
                Text(t("conn_no_backend_hint"), Modifier.padding(top = 6.dp), fontSize = 14.sp, lineHeight = 20.sp, color = ex.subtle)
                Button({ vm.openAddBackend() }, Modifier.padding(top = 12.dp), colors = primaryButtonColors()) {
                    Text(t("add_backend"), maxLines = 1)
                }
            }
        }
    }
}

@Composable
private fun SelectionContainerBox(content: @Composable () -> Unit) {
    androidx.compose.foundation.text.selection.SelectionContainer { content() }
}

/**
 * 1.5.11: mouse right-click (secondary button) handler for cards; the primary
 * click keeps working through the card's own clickable. Pair with a
 * DropdownMenu anchored in the same Box.
 */
fun Modifier.secondaryClick(onClick: () -> Unit): Modifier = pointerInput(Unit) {
    awaitPointerEventScope {
        while (true) {
            val e = awaitPointerEvent()
            if (e.type == PointerEventType.Press && e.buttons.isSecondaryPressed) onClick()
        }
    }
}
