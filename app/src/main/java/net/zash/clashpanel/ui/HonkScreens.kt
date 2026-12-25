package net.zash.clashpanel.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put
import net.zash.clashpanel.ConnState
import net.zash.clashpanel.MainViewModel
import net.zash.clashpanel.data.HonkCoreApi
import net.zash.clashpanel.data.arr
import net.zash.clashpanel.data.b
import net.zash.clashpanel.data.honkBestLatency
import net.zash.clashpanel.data.i
import net.zash.clashpanel.data.l
import net.zash.clashpanel.data.obj
import net.zash.clashpanel.data.parseIsoMillis
import net.zash.clashpanel.data.s
import net.zash.clashpanel.i18n.t

/**
 * honk-mode pages (HarmonyOS 1.5.0–1.5.9: HonkOverviewView / HonkPolicyView),
 * drawn with this app's design system. Live traffic / totals / memory ride
 * the view-model streams like the clash pages; the native payloads are
 * polled here (fast lane 3 s, slow lane 12 s) only while the tab is active.
 */

private fun JsonObject.arrOf(key: String): List<JsonObject> =
    arr(key)?.mapNotNull { it as? JsonObject } ?: emptyList()

private data class KV(val k: String, val v: String)
private fun MutableList<KV>.kv(k: String, v: String) { if (v.isNotEmpty()) add(KV(k, v)) }

@Composable
private fun KvCard(title: String, rows: List<KV>) {
    if (rows.isEmpty()) return
    val ex = LocalExtra.current
    Card0(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(title, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = ex.text)
            Spacer(Modifier.height(8.dp))
            rows.forEach { r ->
                Row(Modifier.padding(vertical = 3.dp)) {
                    Text(r.k, Modifier.width(120.dp), fontSize = 13.sp, color = ex.subtle)
                    Text(r.v, Modifier.weight(1f), fontSize = 13.sp, color = ex.text)
                }
            }
        }
    }
}

@Composable
private fun StatCell(title: String, value: String, modifier: Modifier = Modifier) {
    val ex = LocalExtra.current
    Card0(modifier) {
        Column(Modifier.padding(14.dp)) {
            Text(title, fontSize = 12.sp, color = ex.subtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(4.dp))
            Text(value, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = ex.text, maxLines = 1)
        }
    }
}

// ============================== OVERVIEW ==============================

private data class QsGroup(val id: String, val name: String, val leafName: String)
private data class ObRow(val name: String, val kind: String, val active: Long, val up: Long, val down: Long, val pct: Double)
private data class LatRow(val name: String, val ms: Int)

@Composable
fun HonkOverviewBody(vm: MainViewModel, top: Dp, bottom: Dp) {
    val ex = LocalExtra.current
    val scope = rememberCoroutineScope()
    var subTab by remember { mutableIntStateOf(0) }
    var cpuText by remember { mutableStateOf("-") }
    var uptimeSec by remember { mutableLongStateOf(0) }
    var lifeState by remember { mutableStateOf("") }
    var connTcp by remember { mutableLongStateOf(0) }
    var connUdp by remember { mutableLongStateOf(0) }
    var rateUp by remember { mutableLongStateOf(0) }
    var rateDown by remember { mutableLongStateOf(0) }
    var totalUp by remember { mutableLongStateOf(0) }
    var totalDown by remember { mutableLongStateOf(0) }
    var memBytes by remember { mutableLongStateOf(0) }
    var obs by remember { mutableStateOf<List<ObRow>>(emptyList()) }
    var degs by remember { mutableStateOf<List<Triple<String, String, String>>>(emptyList()) }
    var qsGroups by remember { mutableStateOf<List<QsGroup>>(emptyList()) }
    var modeTarget by remember { mutableStateOf("") }
    var modeWritable by remember { mutableStateOf(false) }
    var qsBusy by remember { mutableStateOf(false) }
    var confirmTarget by remember { mutableStateOf<String?>(null) }
    var sysRows by remember { mutableStateOf<List<KV>>(emptyList()) }
    var engineRows by remember { mutableStateOf<List<KV>>(emptyList()) }
    var trafficRows by remember { mutableStateOf<List<KV>>(emptyList()) }
    var memRows by remember { mutableStateOf<List<KV>>(emptyList()) }
    var dpRows by remember { mutableStateOf<List<KV>>(emptyList()) }
    var capOn by remember { mutableStateOf<List<String>>(emptyList()) }
    var capOff by remember { mutableStateOf<List<String>>(emptyList()) }
    var latOk by remember { mutableStateOf<List<LatRow>>(emptyList()) }
    var latDead by remember { mutableStateOf<List<String>>(emptyList()) }
    var latUnknown by remember { mutableStateOf<List<String>>(emptyList()) }
    var showAllLat by remember { mutableStateOf(false) }
    var grpCur by remember { mutableStateOf<List<Triple<String, String, Int>>>(emptyList()) }
    var dnsRows by remember { mutableStateOf<List<String>>(emptyList()) }
    var rankTab by remember { mutableIntStateOf(0) }

    val backendId = vm.active?.id
    LaunchedEffect(backendId) {
        var slowAt = 0L
        var modeAt = 0L
        var staticKey: String? = null
        var prevUp = -1L; var prevDown = -1L; var prevAt = 0L
        while (true) {
            val api = vm.honkApi()
            if (api != null && vm.connState == ConnState.Connected && vm.tab == 0) {
                runCatching {
                    val rt = api.nRuntime("full")
                    val life = rt.obj("lifecycle")
                    lifeState = life?.s("state") ?: ""
                    var up = (life?.l("uptime_seconds") ?: 0).takeIf { it != 0L } ?: rt.l("uptime_seconds")
                    if (up == 0L && life != null) {
                        val started = parseIsoMillis(life.s("started_at"))
                        if (started > 0) up = (System.currentTimeMillis() - started) / 1000
                    }
                    uptimeSec = up
                    val proc = rt.obj("process") ?: rt.obj("system")
                    val cpu = (proc?.get("cpu_percent") as? JsonPrimitive)?.doubleOrNull
                        ?: (proc?.get("cpu_usage_percent") as? JsonPrimitive)?.doubleOrNull
                        ?: (rt["cpu_percent"] as? JsonPrimitive)?.doubleOrNull
                    cpuText = if (cpu == null) "-" else String.format(java.util.Locale.US, "%.1f%%", cpu)
                    val traffic = rt.obj("traffic")
                    val conns = traffic?.obj("connections") ?: rt.obj("connections")
                    connTcp = conns?.l("tcp") ?: 0
                    connUdp = conns?.l("udp") ?: 0
                    if (connTcp == 0L && connUdp == 0L && conns != null) {
                        connTcp = conns.l("total").takeIf { it != 0L } ?: conns.l("active")
                    }
                    var totUp = 0L; var totDown = 0L
                    val bytes = traffic?.obj("bytes")
                    if (bytes != null) {
                        totUp = (bytes["upload"] as? JsonPrimitive)?.doubleOrNull?.toLong()?.takeIf { it != 0L }
                            ?: (bytes["upload_bytes"] as? JsonPrimitive)?.doubleOrNull?.toLong() ?: 0
                        totDown = (bytes["download"] as? JsonPrimitive)?.doubleOrNull?.toLong()?.takeIf { it != 0L }
                            ?: (bytes["download_bytes"] as? JsonPrimitive)?.doubleOrNull?.toLong() ?: 0
                    }
                    // outbounds
                    val obRoot = runCatching { api.nOutbounds() }.getOrNull()
                    var obActive = 0L; var obUp = 0L; var obDown = 0L
                    val obList = obRoot?.arrOf("outbounds")?.map { o ->
                        val a = o.l("active_connections"); val u = o.l("upload_bytes"); val d = o.l("download_bytes")
                        obActive += a; obUp += u; obDown += d
                        ObRow(o.s("name").ifBlank { o.s("id") }, o.s("kind").ifBlank { o.s("type") }, a, u, d, 0.0)
                    } ?: emptyList()
                    obs = obList.map { it.copy(pct = if (obDown > 0) Math.round(it.down * 1000.0 / obDown) / 10.0 else 0.0) }
                        .sortedByDescending { it.down }
                    if (connTcp + connUdp == 0L && obActive > 0) connTcp = obActive
                    if (totUp == 0L && totDown == 0L) { totUp = obUp; totDown = obDown }
                    totalUp = totUp; totalDown = totDown
                    // rates: server history first, totals delta as fallback
                    var histOk = false
                    runCatching {
                        val hist = api.nTrafficHistory(30, 30)
                        for (h in hist.asReversed()) {
                            val u = (h["upload_bytes_per_second"] as? JsonPrimitive)?.doubleOrNull
                            val d = (h["download_bytes_per_second"] as? JsonPrimitive)?.doubleOrNull
                            if (u != null && d != null) {
                                rateUp = maxOf(0, u.toLong()); rateDown = maxOf(0, d.toLong()); histOk = true; break
                            }
                        }
                    }
                    val nowMs = System.currentTimeMillis()
                    if (!histOk && prevAt > 0 && nowMs > prevAt && prevUp >= 0) {
                        val dt = (nowMs - prevAt) / 1000.0
                        rateUp = maxOf(0, ((totUp - prevUp) / dt).toLong())
                        rateDown = maxOf(0, ((totDown - prevDown) / dt).toLong())
                    }
                    prevUp = totUp; prevDown = totDown; prevAt = nowMs
                    // datapath / degradations / system rows
                    val dp = rt.obj("datapath")
                    dpRows = buildList {
                        if (dp != null) {
                            kv("kind", dp.s("kind")); kv("state", dp.s("state")); kv("visibility", dp.s("visibility"))
                            dp.obj("ebpf")?.forEach { (k, v) ->
                                (v as? JsonPrimitive)?.let { kv(k, it.content) }
                            }
                        }
                    }
                    degs = rt.arrOf("degradations").map {
                        Triple(it.s("component"), it.s("code"), it.s("message"))
                    }
                    val gen = rt.obj("generation")
                    val lr = rt.obj("last_reload")
                    val lastReload = if (lr != null) {
                        val st = lr.s("status").ifBlank { lr.s("state") }.ifBlank { lr.s("result") }
                        var at = lr.s("completed_at").ifBlank { lr.s("finished_at") }.ifBlank { lr.s("at") }
                            .ifBlank { lr.s("started_at") }.ifBlank { lr.s("timestamp") }
                        val ms = parseIsoMillis(at)
                        if (ms > 0) at = fmtClock(ms)
                        (st + " " + at).trim()
                    } else rt.s("last_reload")
                    sysRows = buildList {
                        kv(t("honk_status"), lifeState)
                        kv(t("honk_config_ver"), gen?.s("config_revision") ?: "")
                        kv(t("honk_uptime"), if (uptimeSec > 0) fmtDuration(uptimeSec * 1000) else "-")
                        kv("CPU", cpuText)
                        kv(t("honk_last_reload"), lastReload)
                        val started = life?.s("started_at") ?: ""
                        kv(t("honk_started"), if (started.isNotEmpty()) fmtClock(parseIsoMillis(started)) else "")
                        val act = gen?.s("activated_at") ?: ""
                        kv(t("honk_activated"), if (act.isNotEmpty()) fmtClock(parseIsoMillis(act)) else "")
                    }
                    trafficRows = buildList {
                        kv(t("honk_tcp_conn"), connTcp.toString())
                        kv(t("honk_udp_conn"), connUdp.toString())
                        kv(t("honk_conn_total"), (connTcp + connUdp).toString())
                        kv(t("honk_total_up"), fmtBytes(totUp))
                        kv(t("honk_total_down"), fmtBytes(totDown))
                        val rates = traffic?.obj("rates")
                        val w = (rates?.get("window_seconds") as? JsonPrimitive)?.doubleOrNull
                        if (w != null) kv(t("honk_rate_window"), String.format(java.util.Locale.US, "%.1f s", w))
                        val cs = traffic?.s("counter_since") ?: ""
                        if (cs.isNotEmpty()) {
                            val ms = parseIsoMillis(cs)
                            kv(t("honk_counter_since"), if (ms > 0) fmtClock(ms) else cs)
                        }
                    }
                    // memory
                    runCatching {
                        val m = api.nRuntimeMemory()
                        val rss = m.obj("process")?.l("rss_bytes") ?: 0
                        if (rss > 0) memBytes = rss
                        memRows = buildList {
                            kv(t("honk_rss"), if (rss > 0) fmtBytes(rss) else "-")
                            val cg = m.obj("cgroup")
                            if (cg != null) {
                                kv(t("honk_cgroup_used"), cg.l("current_bytes").let { if (it > 0) fmtBytes(it) else "-" })
                                kv(t("honk_cgroup_limit"), cg.l("limit_bytes").let { if (it > 0) fmtBytes(it) else "-" })
                                kv(t("honk_cgroup_scope"), cg.s("scope"))
                                val ev = cg.obj("events")
                                if (ev != null) {
                                    kv("high", ev.s("high")); kv("oom", ev.s("oom")); kv("oom_kill", ev.s("oom_kill"))
                                }
                            }
                            val eb = m.obj("kernel")?.l("ebpf_bytes") ?: 0
                            if (eb > 0) kv(t("honk_ebpf_mem"), fmtBytes(eb))
                        }
                    }
                    // quick-switch groups with live leaf nodes
                    runCatching {
                        val nodes = api.nNodes()
                        val nameById = mutableMapOf<String, String>()
                        nodes.forEach { nameById[it.s("id")] = it.s("name") }
                        val groups = api.nGroups()
                        groups.forEach { nameById[it.s("id")] = it.s("name") }
                        val details = mutableMapOf<String, JsonObject>()
                        for (g in groups) {
                            runCatching { details[g.s("id")] = api.nGroupDetail(g.s("id")) }
                        }
                        fun leafOf(gid: String): String {
                            var cur = gid
                            repeat(4) {
                                val d = details[cur] ?: return if (cur == gid) "" else cur
                                val tcp = d.obj("runtime")?.obj("selection")?.obj("tcp") ?: return ""
                                val leaf = tcp.s("resolved_leaf_node_id")
                                if (leaf.isNotEmpty()) return leaf
                                val mid = tcp.s("member_id")
                                if (mid.isEmpty()) return ""
                                if (!details.containsKey(mid)) return mid
                                cur = mid
                            }
                            return cur
                        }
                        qsGroups = groups.map { g ->
                            val leaf = leafOf(g.s("id"))
                            QsGroup(g.s("id"), nameById[g.s("id")] ?: g.s("id"), nameById[leaf] ?: leaf)
                        }
                        grpCur = groups.mapNotNull { g ->
                            val cur = g.obj("selection")?.s("tcp_member_id") ?: ""
                            if (cur.isEmpty()) null
                            else Triple(g.s("name"), nameById[cur] ?: cur, -1)
                        }
                    }
                    if (nowMs - modeAt > 12_000) {
                        modeAt = nowMs
                        runCatching {
                            val ms = api.nModeState()
                            modeTarget = ms.target; modeWritable = ms.writable
                        }
                    }
                }
                // slow lane (12 s): node latency, DNS recent, static engine/caps
                val nowMs = System.currentTimeMillis()
                if (nowMs - slowAt > 12_000) {
                    slowAt = nowMs
                    runCatching {
                        val ns = api.nNodes()
                        val ok = mutableListOf<LatRow>()
                        val dead = mutableListOf<String>()
                        val unknown = mutableListOf<String>()
                        val latByName = mutableMapOf<String, Int>()
                        for (n in ns) {
                            val name = n.s("name")
                            if (name.isEmpty() || name == "direct" || name == "block") continue
                            val health = n.arrOf("health")
                            val best = honkBestLatency(health)
                            when {
                                best >= 0 -> { ok += LatRow(name, best); latByName[name] = best }
                                health.isNotEmpty() -> dead += name
                                else -> unknown += name
                            }
                        }
                        latOk = ok.sortedBy { it.ms }; latDead = dead; latUnknown = unknown
                        grpCur = grpCur.map { it.copy(third = latByName[it.second] ?: -1) }
                    }
                    runCatching {
                        val res = api.nDnsLog("", 100)
                        val entries = res.arrOf("entries").ifEmpty { res.arrOf("logs") }.ifEmpty { res.arrOf("records") }
                        dnsRows = entries.mapNotNull { e ->
                            val name = e.s("name").ifBlank { e.s("domain") }.ifBlank { e.s("question") }
                            if (name.isEmpty()) null
                            else {
                                val ans = e.s("answer").ifBlank { e.s("result") }.ifBlank { e.s("status") }
                                name + if (ans.isNotEmpty()) " → $ans" else ""
                            }
                        }.take(6)
                    }
                    if (staticKey != backendId) {
                        staticKey = backendId
                        runCatching {
                            val v = api.nVersionRaw()
                            engineRows = buildList {
                                val eng = v.obj("engine")
                                kv(t("honk_engine"), if (eng != null) eng.s("name") + " " + eng.s("version") else v.s("version"))
                                val ap = v.obj("api")
                                if (ap != null) {
                                    kv("API", ap.s("name") + " v" + ap.i("major") +
                                        if (ap.s("status").isNotEmpty()) " (" + ap.s("status") + ")" else "")
                                }
                                val build = v.obj("build")
                                if (build != null) {
                                    val rev = build.s("revision").take(12)
                                    val tgt = build.s("target")
                                    kv(t("honk_build"), rev + if (tgt.isNotEmpty()) " · $tgt" else "")
                                }
                            }
                        }
                        runCatching {
                            val res = api.nCapabilities().obj("resources")
                            val on = mutableListOf<String>(); val off = mutableListOf<String>()
                            res?.forEach { (k, v) ->
                                val av = (v as? JsonObject)?.get("available") as? JsonPrimitive
                                val label = t("cap_$k").let { if (it == "cap_$k") k else it }
                                if (av?.content == "true") on += label
                                else if (av?.content == "false") off += label
                            }
                            capOn = on; capOff = off
                        }
                    }
                }
            }
            delay(3000)
        }
    }

    // displayed outbound group: forced group, else most-connections group, else first with a leaf
    val dispGroup: QsGroup? = qsGroups.firstOrNull { it.name == modeTarget }
        ?: obs.maxByOrNull { it.active }?.let { o -> qsGroups.firstOrNull { it.name == o.name } }
        ?: qsGroups.firstOrNull { it.leafName.isNotEmpty() }
        ?: qsGroups.firstOrNull()

    fun applyMode(target: String) {
        val api = vm.honkApi() ?: return
        if (!modeWritable) { vm.toast(t("honk_qs_readonly")); return }
        qsBusy = true
        scope.launch {
            try {
                api.nSetModeTarget(target)
                modeTarget = target
                vm.toast(t("act_ok", t("honk_switch")))
                vm.refreshProxies()
            } catch (e: Exception) {
                vm.toast(vm.errMsg(e))
            } finally { qsBusy = false }
        }
    }

    Column(
        Modifier.fillMaxSize().bounceScroll(rememberScrollState(), top = false)
            .padding(start = 14.dp, end = 14.dp, top = top, bottom = bottom + 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (vm.connState != ConnState.Connected) ConnStateCard(vm)

        // outbound card: dropdown = auto + all groups; picking a group forces
        // all traffic through it (config catch-all), auto removes it.
        Card0(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(t("honk_outbound"), fontSize = 16.sp, fontWeight = FontWeight.Medium, color = ex.text, modifier = Modifier.weight(1f))
                    if (qsBusy) CircularProgressIndicator(Modifier.size(18.dp), color = ex.accentUi, strokeWidth = 2.dp)
                    DropdownChip(
                        if (modeTarget.isEmpty()) t("honk_qs_auto") else modeTarget,
                        listOf("" to t("honk_qs_auto")) + qsGroups.map { it.name to it.name },
                        { target ->
                            if (target != modeTarget) {
                                if (target.isEmpty()) applyMode("") else confirmTarget = target
                            }
                        },
                        Modifier.widthIn(min = 130.dp), dense = true,
                    )
                }
                if (dispGroup != null) {
                    Spacer(Modifier.height(8.dp))
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(ex.chip)
                            .clickable {
                                vm.honkPickGroup = dispGroup.name
                                vm.tab = 1
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Outlined.ArrowCircleRight, null, Modifier.size(16.dp), tint = ex.subtle)
                        Spacer(Modifier.width(8.dp))
                        Column(Modifier.weight(1f)) {
                            Text(dispGroup.name, fontSize = 13.sp, color = ex.subtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(dispGroup.leafName.ifBlank { "-" }, fontSize = 15.sp, color = ex.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Icon(Icons.Outlined.ChevronRight, null, tint = ex.subtle)
                    }
                }
            }
        }

        SegTabs(listOf(t("honk_activity"), t("honk_sysstatus")), subTab, { subTab = it }, dense = true)

        if (subTab == 0) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCell(t("upload"), fmtSpeed(if (rateUp > 0) rateUp else vm.traffic.up), Modifier.weight(1f))
                StatCell(t("download"), fmtSpeed(if (rateDown > 0) rateDown else vm.traffic.down), Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCell(t("honk_total_up"), fmtBytes(if (totalUp > 0) totalUp else vm.connTotalUp), Modifier.weight(1f))
                StatCell(t("honk_total_down"), fmtBytes(if (totalDown > 0) totalDown else vm.connTotalDown), Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCell(t("honk_conns"), "${connTcp + connUdp} (TCP $connTcp · UDP $connUdp)", Modifier.weight(1f))
                StatCell(t("honk_memory"), fmtBytes(if (memBytes > 0) memBytes else vm.memory), Modifier.weight(1f))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                StatCell("CPU", cpuText, Modifier.weight(1f))
                StatCell(t("honk_uptime"), if (uptimeSec > 0) fmtDuration(uptimeSec * 1000) else "-", Modifier.weight(1f))
            }
            Card0(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(t("live_speed"), fontSize = 16.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                        Text(t("peak", fmtSpeed(vm.trafficHistory.maxOfOrNull { maxOf(it.up, it.down) } ?: 0)), fontSize = 12.sp, color = ex.subtle)
                    }
                    Spacer(Modifier.height(8.dp))
                    LineChart(
                        listOf(vm.trafficHistory.map { it.down.toFloat() } to ex.down, vm.trafficHistory.map { it.up.toFloat() } to ex.up),
                        Modifier.fillMaxWidth().height(80.dp), mirror = true, bars = true,
                    )
                }
            }
            if (grpCur.isNotEmpty()) {
                Card0(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text(t("honk_group_current"), fontSize = 16.sp, fontWeight = FontWeight.Medium, color = ex.text)
                        Spacer(Modifier.height(8.dp))
                        grpCur.forEach { (g, sel, ms) ->
                            Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(g, Modifier.weight(1f), fontSize = 14.sp, color = ex.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(sel, fontSize = 13.sp, color = ex.subtle, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 160.dp))
                                if (ms >= 0) {
                                    Spacer(Modifier.width(8.dp))
                                    Text(fmtMsInt(ms.toDouble()), fontSize = 13.sp, color = ex.good)
                                }
                            }
                        }
                    }
                }
            }
            // traffic ranking (device / domain)
            val rank = remember(vm.activeConns, rankTab) {
                vm.activeConns.groupBy {
                    if (rankTab == 0) it.meta.sourceIP else it.meta.displayHost
                }.filterKeys { it.isNotBlank() }
                    .map { (k, l) -> k to l.sumOf { it.download + it.upload } }
                    .sortedByDescending { it.second }.take(8)
            }
            Card0(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(t("honk_rank"), fontSize = 16.sp, fontWeight = FontWeight.Medium, color = ex.text, modifier = Modifier.weight(1f))
                        SegTabs(listOf(t("honk_rank_device"), t("honk_rank_domain")), rankTab, { rankTab = it }, dense = true)
                    }
                    Spacer(Modifier.height(8.dp))
                    if (rank.isEmpty()) {
                        Text(t("honk_no_rank"), fontSize = 13.sp, color = ex.subtle)
                    } else {
                        val max = rank.first().second.coerceAtLeast(1)
                        rank.forEach { (name, bytes) ->
                            Column(Modifier.padding(vertical = 4.dp)) {
                                Row {
                                    Text(name, Modifier.weight(1f), fontSize = 13.sp, color = ex.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(fmtBytes(bytes), fontSize = 12.sp, color = ex.subtle)
                                }
                                Spacer(Modifier.height(3.dp))
                                Box(Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)).background(ex.chip)) {
                                    Box(Modifier.fillMaxWidth(bytes.toFloat() / max).fillMaxHeight().clip(RoundedCornerShape(3.dp)).background(ex.down))
                                }
                            }
                        }
                    }
                }
            }
            // node latency
            Card0(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(t("honk_node_latency"), fontSize = 16.sp, fontWeight = FontWeight.Medium, color = ex.text, modifier = Modifier.weight(1f))
                        if (latOk.isNotEmpty()) {
                            Text(
                                "${t("honk_lat_min")} ${fmtMsInt(latOk.first().ms.toDouble())} · ${t("honk_lat_max")} ${fmtMsInt(latOk.last().ms.toDouble())}",
                                fontSize = 12.sp, color = ex.subtle,
                            )
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    val shown = if (showAllLat) latOk else latOk.take(8)
                    shown.forEach { r ->
                        Row(Modifier.padding(vertical = 3.dp)) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(ex.good).align(Alignment.CenterVertically))
                            Spacer(Modifier.width(8.dp))
                            Text(r.name, Modifier.weight(1f), fontSize = 13.sp, color = ex.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(fmtMsInt(r.ms.toDouble()), fontSize = 13.sp, color = ex.good)
                        }
                    }
                    if (latOk.size > 8) {
                        TextButton({ showAllLat = !showAllLat }) {
                            Text(if (showAllLat) t("honk_collapse") else t("honk_show_all", latOk.size), color = ex.accent)
                        }
                    }
                    if (latDead.isNotEmpty()) {
                        Text("${t("honk_unavail")}: ${latDead.joinToString(", ")}", fontSize = 12.sp, color = ex.bad, modifier = Modifier.padding(top = 6.dp))
                    }
                    if (latUnknown.isNotEmpty()) {
                        Text("${t("honk_unknown")}: ${latUnknown.size}", fontSize = 12.sp, color = ex.subtle, modifier = Modifier.padding(top = 4.dp))
                    }
                }
            }
            // outbound traffic share
            if (obs.isNotEmpty()) {
                Card0(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text(t("honk_out_traffic"), fontSize = 16.sp, fontWeight = FontWeight.Medium, color = ex.text)
                        Spacer(Modifier.height(8.dp))
                        obs.take(10).forEach { o ->
                            Column(Modifier.padding(vertical = 4.dp)) {
                                Row {
                                    Text(o.name, Modifier.weight(1f), fontSize = 13.sp, color = ex.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        (if (o.active > 0) "${o.active} conn · " else "") + "↓${fmtBytes(o.down)} ↑${fmtBytes(o.up)}",
                                        fontSize = 12.sp, color = ex.subtle,
                                    )
                                }
                                Spacer(Modifier.height(3.dp))
                                Box(Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)).background(ex.chip)) {
                                    Box(Modifier.fillMaxWidth((o.pct / 100.0).toFloat().coerceIn(0f, 1f)).fillMaxHeight().clip(RoundedCornerShape(3.dp)).background(ex.accentUi))
                                }
                            }
                        }
                    }
                }
            }
            Card0(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp)) {
                    Text(t("honk_dns_recent"), fontSize = 16.sp, fontWeight = FontWeight.Medium, color = ex.text)
                    Spacer(Modifier.height(8.dp))
                    if (dnsRows.isEmpty()) Text(t("honk_no_dns"), fontSize = 13.sp, color = ex.subtle)
                    else dnsRows.forEach { Text(it, fontSize = 13.sp, color = ex.text, modifier = Modifier.padding(vertical = 2.dp), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                }
            }
        } else {
            KvCard(t("honk_status"), sysRows)
            KvCard(t("honk_engine"), engineRows)
            KvCard(t("honk_traffic_count"), trafficRows)
            KvCard(t("honk_memory"), memRows)
            KvCard(t("honk_datapath"), dpRows)
            if (capOn.isNotEmpty() || capOff.isNotEmpty()) {
                Card0(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text(t("honk_caps"), fontSize = 16.sp, fontWeight = FontWeight.Medium, color = ex.text)
                        if (capOn.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            Text(capOn.joinToString(" · "), fontSize = 13.sp, color = ex.good)
                        }
                        if (capOff.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            Text(t("honk_disabled_feats"), fontSize = 13.sp, color = ex.subtle)
                            Text(capOff.joinToString(" · "), fontSize = 13.sp, color = ex.subtle)
                        }
                    }
                }
            }
            if (degs.isNotEmpty()) {
                Card0(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp)) {
                        Text(t("honk_degradations"), fontSize = 16.sp, fontWeight = FontWeight.Medium, color = ex.text)
                        Spacer(Modifier.height(8.dp))
                        degs.forEach { (comp, code, msg) ->
                            Text("$comp $code $msg".trim(), fontSize = 13.sp, color = ex.warn, modifier = Modifier.padding(vertical = 2.dp))
                        }
                    }
                }
            }
        }
    }

    confirmTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmTarget = null },
            title = { Text(t("honk_qs_global_title")) },
            text = { Text(t("honk_qs_global_msg", target)) },
            confirmButton = {
                TextButton({ confirmTarget = null; applyMode(target) }) { Text(t("ok"), color = ex.accent) }
            },
            dismissButton = { TextButton({ confirmTarget = null }) { Text(t("cancel")) } },
        )
    }
}

// ============================== POLICY ==============================

private data class GRow(val id: String, val name: String, val kind: String, val memberCount: Int, val selName: String)
private data class PRow(val id: String, val name: String, val kind: String, val nodeCount: Int, val updated: String, val status: String, val error: String)
private data class MRow(
    val id: String, val name: String, val kind: String,
    val latency: Double, val latTcp: Double, val latUdp: Double,
    val hasTcp: Boolean, val hasUdp: Boolean,
    val state: String, val current: Boolean,
)

private fun flagOf(name: String): String {
    if (name.length < 4) return ""
    val a = Character.codePointAt(name, 0)
    val b = Character.codePointAt(name, Character.charCount(a))
    fun ri(cp: Int) = cp in 0x1F1E6..0x1F1FF
    return if (ri(a) && ri(b)) name.substring(0, Character.charCount(a) + Character.charCount(b)) else ""
}

@Composable
fun HonkPolicyHeader(vm: MainViewModel) {
    val ui = vm.ui
    Column {
        SegTabs(
            listOf(t("honk_groups"), t("honk_providers")),
            ui.proxyTab, { ui.proxyTab = it }, dense = true,
        )
        Spacer(Modifier.height(6.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            SearchBox(
                ui.proxyQuery, { ui.proxyQuery = it }, t("search_groups"), Modifier.weight(1f), dense = true,
                focusTick = vm.searchFocusTick, focusActive = vm.tab == 1,
            )
            Spacer(Modifier.width(6.dp))
            RoundIconButton(Icons.Outlined.Bolt, dense = true) { vm.testAllGroups() }
        }
        HonkTestProgress(vm)
    }
}

/** 1.5.6: the progress bar shows only the percentage. */
@Composable
fun HonkTestProgress(vm: MainViewModel) {
    val ex = LocalExtra.current
    val total = vm.testTotal
    val done = vm.testDone
    if (total > 0 && done < total) {
        Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Text("${done * 100 / total}%", fontSize = 11.sp, color = ex.subtle, modifier = Modifier.align(Alignment.End))
            Spacer(Modifier.height(4.dp))
            Box(Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)).background(ex.chip)) {
                Box(Modifier.fillMaxWidth(done.toFloat() / total).fillMaxHeight().clip(RoundedCornerShape(3.dp)).background(ex.accent))
            }
        }
    }
}

@Composable
fun HonkPolicyBody(vm: MainViewModel, top: Dp, bottom: Dp) {
    val ex = LocalExtra.current
    val ui = vm.ui
    val scope = rememberCoroutineScope()
    var groups by remember { mutableStateOf<List<GRow>>(emptyList()) }
    var providers by remember { mutableStateOf<List<PRow>>(emptyList()) }
    var loadError by remember { mutableStateOf("") }
    var busyKey by remember { mutableStateOf("") }
    var openGroupId by remember { mutableStateOf("") }
    var members by remember { mutableStateOf<List<MRow>>(emptyList()) }
    var detailSelId by remember { mutableStateOf("") }
    var detailCanSelect by remember { mutableStateOf(false) }
    var detailPinned by remember { mutableStateOf(false) }
    var probeDone by remember { mutableIntStateOf(0) }
    var probeTotal by remember { mutableIntStateOf(0) }
    var groupProbeId by remember { mutableStateOf("") }
    var mQuery by remember { mutableStateOf("") }
    var mNet by remember { mutableIntStateOf(0) }
    var mRegion by remember { mutableStateOf("") }
    var mSort by remember { mutableIntStateOf(0) }
    var mOnlyAvail by remember { mutableStateOf(false) }
    var pickReturn by remember { mutableStateOf(false) }
    var nameById by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

    suspend fun loadDetail(g: GRow) {
        val api = vm.honkApi() ?: return
        try {
            val d = api.nGroupDetail(g.id)
            val rt = d.obj("runtime")
            val healthById = mutableMapOf<String, Double>()
            val tcpById = mutableMapOf<String, Double>()
            val udpById = mutableMapOf<String, Double>()
            val tested = mutableSetOf<String>()
            val seenTcp = mutableSetOf<String>()
            val seenUdp = mutableSetOf<String>()
            rt?.arrOf("health")?.forEach { h ->
                val mid = h.s("member_id")
                val net = h.s("network")
                tested += mid
                if (net == "tcp" || net.isEmpty()) seenTcp += mid
                if (net == "udp" || net.isEmpty()) seenUdp += mid
                val v = (h["latency_ms"] as? JsonPrimitive)?.doubleOrNull
                if (h.s("state") == "healthy" && v != null) {
                    healthById[mid] = minOf(healthById[mid] ?: Double.MAX_VALUE, v)
                    if (net == "tcp" || net.isEmpty()) tcpById[mid] = minOf(tcpById[mid] ?: Double.MAX_VALUE, v)
                    if (net == "udp" || net.isEmpty()) udpById[mid] = minOf(udpById[mid] ?: Double.MAX_VALUE, v)
                }
            }
            val tcp = rt?.obj("selection")?.obj("tcp")
            detailSelId = tcp?.s("member_id") ?: ""
            val src = tcp?.s("source") ?: ""
            detailPinned = listOf("manual", "override", "pin", "user").any { src.contains(it) }
            val caps = d.obj("capabilities")
            detailCanSelect = caps != null && (caps.b("can_select") || caps.b("can_override"))
            members = d.arrOf("members").map { m ->
                val id = m.s("id")
                val lat = healthById[id] ?: -1.0
                MRow(
                    id = id, name = m.s("name"), kind = m.s("kind"),
                    latency = lat, latTcp = tcpById[id] ?: -1.0, latUdp = udpById[id] ?: -1.0,
                    hasTcp = id in seenTcp, hasUdp = id in seenUdp,
                    state = if (id !in tested) "unknown" else if (lat >= 0) "ok" else "dead",
                    current = id == detailSelId,
                )
            }
        } catch (e: Exception) {
            vm.toast(vm.errMsg(e))
        }
    }

    suspend fun loadAll() {
        val api = vm.honkApi() ?: return
        if (vm.connState != ConnState.Connected) return
        try {
            val gs = api.nGroups()
            val ns = api.nNodes()
            val ps = api.nProviders()
            val map = mutableMapOf<String, String>()
            ns.forEach { map[it.s("id")] = it.s("name") }
            gs.forEach { map[it.s("id")] = it.s("name") }
            nameById = map
            val grows = gs.map { g ->
                val pol = g.obj("policy")
                val cur = g.obj("selection")?.s("tcp_member_id") ?: ""
                GRow(
                    id = g.s("id"), name = g.s("name"),
                    kind = pol?.let { it.s("kind").ifBlank { it.s("native") } } ?: "",
                    memberCount = g.i("member_count"),
                    selName = if (cur.isNotEmpty()) map[cur] ?: cur else "",
                )
            }.toMutableList()
            // selector cards show the live runtime selection
            for ((i, g) in grows.withIndex()) {
                if (g.kind != "selector") continue
                runCatching {
                    val d = api.nGroupDetail(g.id)
                    val live = d.obj("runtime")?.obj("selection")?.obj("tcp")?.s("member_id") ?: ""
                    if (live.isNotEmpty()) grows[i] = g.copy(selName = map[live] ?: live)
                }
            }
            groups = grows
            providers = ps.map { p ->
                val fetched = p.s("last_fetch_at").ifBlank { p.s("updated_at") }
                PRow(
                    id = p.s("id"), name = p.s("name"), kind = p.s("kind"),
                    nodeCount = p.i("node_count"),
                    updated = if (fetched.isNotEmpty()) fmtClock(parseIsoMillis(fetched)) else "",
                    status = p.s("status"),
                    error = p.obj("error")?.s("message") ?: "",
                )
            }
            loadError = ""
        } catch (e: Exception) {
            loadError = vm.errMsg(e)
        }
    }

    val backendId = vm.active?.id
    LaunchedEffect(backendId) {
        openGroupId = ""; members = emptyList()
        loadAll()
        var ticks = 0
        while (true) {
            delay(2000)
            ticks++
            if (vm.tab == 1 && ticks % 7 == 0 && busyKey.isEmpty()) {
                loadAll()
                groups.firstOrNull { it.id == openGroupId }?.let { loadDetail(it) }
            }
        }
    }
    LaunchedEffect(vm.tab) {
        if (vm.tab == 1) {
            loadAll()
            groups.firstOrNull { it.id == openGroupId }?.let { loadDetail(it) }
        }
    }
    // overview outbound-card jump
    LaunchedEffect(vm.honkPickGroup, groups) {
        val name = vm.honkPickGroup
        if (name.isNotEmpty()) {
            val g = groups.firstOrNull { it.name == name }
            if (g != null) {
                vm.honkPickGroup = ""
                pickReturn = true
                ui.proxyTab = 0
                if (openGroupId != g.id) {
                    openGroupId = g.id
                    members = emptyList()
                    loadDetail(g)
                }
            }
        }
    }

    fun effLatency(m: MRow): Double = when (mNet) { 1 -> m.latTcp; 2 -> m.latUdp; else -> m.latency }
    fun effState(m: MRow): String = when (mNet) {
        1 -> if (m.latTcp >= 0) "ok" else if (m.hasTcp) "dead" else m.state
        2 -> if (m.latUdp >= 0) "ok" else if (m.hasUdp) "dead" else m.state
        else -> m.state
    }
    fun regionKey(name: String): String = flagOf(name).ifBlank { "__other__" }

    fun selectMember(g: GRow, m: MRow) {
        val api = vm.honkApi() ?: return
        if (busyKey.isNotEmpty()) return
        busyKey = "sel_" + m.id
        scope.launch {
            try {
                api.nSelect(g.id, m.id)
                vm.toast(t("act_ok", t("honk_switch")))
                detailSelId = m.id
                members = members.map { it.copy(current = it.id == m.id) }
                vm.refreshProxies()
                loadAll()
                if (pickReturn) { pickReturn = false; vm.tab = 0 }
            } catch (e: Exception) {
                vm.toast(vm.errMsg(e))
            } finally { busyKey = "" }
        }
    }

    fun probeMember(g: GRow, m: MRow) {
        val api = vm.honkApi() ?: return
        if (busyKey.isNotEmpty()) return
        busyKey = "probe_" + m.id
        scope.launch {
            try {
                val target = if (m.kind == "group")
                    buildJsonObject { put("type", "group"); put("group_id", m.id) }
                else buildJsonObject { put("type", "node"); put("node_id", m.id) }
                api.nProbe(target)
                loadDetail(g)
            } catch (e: Exception) {
                vm.toast(vm.errMsg(e))
            } finally { busyKey = "" }
        }
    }

    fun probeGroup(g: GRow) {
        val api = vm.honkApi() ?: return
        if (busyKey.isNotEmpty()) return
        busyKey = "probe_" + g.id
        groupProbeId = g.id
        scope.launch {
            try {
                val d = api.nGroupDetail(g.id)
                val targets = d.arrOf("members").mapNotNull { m ->
                    val mid = m.s("id")
                    if (mid.isEmpty()) null
                    else if (m.s("kind") == "group")
                        buildJsonObject { put("type", "group"); put("group_id", mid) }
                    else buildJsonObject { put("type", "node"); put("node_id", mid) }
                }
                if (targets.isEmpty()) {
                    api.nProbe(buildJsonObject { put("type", "group"); put("group_id", g.id) })
                } else {
                    probeDone = 0; probeTotal = targets.size
                    var i = 0
                    while (i < targets.size) {
                        val batch = targets.subList(i, minOf(i + 6, targets.size))
                        coroutineScope {
                            batch.map { tg -> async { runCatching { api.nProbe(tg) } } }.awaitAll()
                        }
                        i += batch.size
                        probeDone = i
                        if (openGroupId == g.id) loadDetail(g)
                    }
                }
                vm.toast(t("act_ok", t("honk_probe")))
                loadAll()
            } catch (e: Exception) {
                vm.toast(vm.errMsg(e))
            } finally {
                busyKey = ""; groupProbeId = ""; probeTotal = 0; probeDone = 0
            }
        }
    }

    fun clearOverride(g: GRow) {
        val api = vm.honkApi() ?: return
        if (busyKey.isNotEmpty()) return
        busyKey = "clear_" + g.id
        scope.launch {
            try {
                api.nClearSelection(g.id)
                detailPinned = false
                vm.toast(t("act_ok", t("honk_clear_override")))
                vm.refreshProxies()
                delay(700)
                loadDetail(g)
                loadAll()
            } catch (e: Exception) {
                vm.toast(vm.errMsg(e))
            } finally { busyKey = "" }
        }
    }

    Column(
        Modifier.fillMaxSize().bounceScroll(rememberScrollState(), top = false)
            .padding(start = 14.dp, end = 14.dp, top = top, bottom = bottom + 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (vm.connState != ConnState.Connected) ConnStateCard(vm)
        if (loadError.isNotEmpty()) {
            Card0(Modifier.fillMaxWidth()) {
                Text(loadError, Modifier.padding(16.dp), fontSize = 14.sp, color = ex.bad)
            }
        }
        if (ui.proxyTab == 1) {
            // providers
            if (providers.isEmpty()) EmptyCard()
            providers.filter { ui.proxyQuery.isBlank() || it.name.contains(ui.proxyQuery, true) }.forEach { p ->
                Card0(Modifier.fillMaxWidth()) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(p.name, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = ex.text)
                            Text(
                                "${p.kind} · ${t("honk_node_count", p.nodeCount)}" +
                                    if (p.updated.isNotEmpty()) " · ${t("honk_updated_at", p.updated)}" else "",
                                fontSize = 12.sp, color = ex.subtle,
                            )
                            if (p.error.isNotEmpty()) Text(p.error, fontSize = 12.sp, color = ex.bad)
                            else if (p.status.isNotEmpty()) Text(p.status, fontSize = 12.sp, color = ex.subtle)
                        }
                        if (busyKey == "upd_" + p.id) {
                            CircularProgressIndicator(Modifier.size(20.dp), color = ex.accentUi, strokeWidth = 2.dp)
                        } else {
                            Button(
                                {
                                    val api = vm.honkApi()
                                    if (api != null && busyKey.isEmpty()) {
                                        busyKey = "upd_" + p.id
                                        scope.launch {
                                            try {
                                                api.nRefreshProvider(p.id)
                                                vm.toast(t("act_ok", t("honk_update")))
                                                vm.refreshProxies()
                                                loadAll()
                                            } catch (e: Exception) {
                                                vm.toast(vm.errMsg(e))
                                            } finally { busyKey = "" }
                                        }
                                    }
                                },
                                colors = ButtonDefaults.buttonColors(containerColor = ex.chip, contentColor = ex.text),
                            ) { Text(t("honk_update"), maxLines = 1) }
                        }
                    }
                }
            }
        } else {
            val shownGroups = groups.filter {
                ui.proxyQuery.isBlank() || it.name.contains(ui.proxyQuery, true) || it.selName.contains(ui.proxyQuery, true)
            }
            if (shownGroups.isEmpty() && vm.connState == ConnState.Connected) EmptyCard()
            shownGroups.forEach { g ->
                val open = openGroupId == g.id
                var groupMenu by remember(g.id) { mutableStateOf(false) }
                Box {
                    Card0(Modifier.fillMaxWidth().secondaryClick { groupMenu = true }) {
                        Column(Modifier.padding(16.dp)) {
                            Row(
                                Modifier.fillMaxWidth().clickable {
                                    if (open) {
                                        openGroupId = ""; members = emptyList()
                                    } else {
                                        openGroupId = g.id; members = emptyList()
                                        scope.launch { loadDetail(g) }
                                    }
                                },
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(g.name, fontSize = 16.sp, fontWeight = FontWeight.Medium, color = ex.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                                        Spacer(Modifier.width(6.dp))
                                        Tag(g.kind)
                                    }
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        t("honk_member_count", g.memberCount) +
                                            if (g.selName.isNotEmpty()) " · ${t("honk_current")}${g.selName}" else "",
                                        fontSize = 12.sp, color = ex.subtle, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                if (busyKey == "probe_" + g.id) {
                                    CircularProgressIndicator(Modifier.size(20.dp), color = ex.accentUi, strokeWidth = 2.dp)
                                } else {
                                    Button(
                                        { probeGroup(g) },
                                        colors = ButtonDefaults.buttonColors(containerColor = ex.chip, contentColor = ex.text),
                                    ) { Text(t("honk_probe"), maxLines = 1) }
                                }
                                Icon(
                                    Icons.Outlined.KeyboardArrowDown, null,
                                    Modifier.padding(start = 8.dp).size(20.dp).rotate(if (open) 180f else 0f),
                                    tint = ex.subtle,
                                )
                            }
                            if (groupProbeId == g.id && probeTotal > 0) {
                                Spacer(Modifier.height(8.dp))
                                Text("${probeDone * 100 / probeTotal}%", fontSize = 11.sp, color = ex.subtle, modifier = Modifier.align(Alignment.End))
                                Box(Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)).background(ex.chip)) {
                                    Box(Modifier.fillMaxWidth(probeDone.toFloat() / probeTotal).fillMaxHeight().clip(RoundedCornerShape(3.dp)).background(ex.accent))
                                }
                            }
                            if (open) {
                                Spacer(Modifier.height(12.dp))
                                // counts
                                val okN = members.count { effState(it) == "ok" }
                                val deadN = members.count { effState(it) == "dead" }
                                val unkN = members.count { effState(it) == "unknown" }
                                Text(
                                    "${t("honk_avail", okN)} · ${t("honk_dead", deadN)} · ${t("honk_untested", unkN)}",
                                    fontSize = 12.sp, color = ex.subtle,
                                )
                                Spacer(Modifier.height(8.dp))
                                SearchBox(mQuery, { mQuery = it }, t("honk_filter_nodes"), Modifier.fillMaxWidth(), dense = true)
                                Spacer(Modifier.height(8.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    SegTabs(
                                        listOf(t("honk_net_both"), "TCP", "UDP"), mNet, { mNet = it }, dense = true,
                                    )
                                    val regions = members.map { regionKey(it.name) }.distinct()
                                    DropdownChip(
                                        if (mRegion.isEmpty()) t("honk_all_regions")
                                        else if (mRegion == "__other__") t("honk_other_region") else mRegion,
                                        listOf("" to t("honk_all_regions")) + regions.map {
                                            it to if (it == "__other__") t("honk_other_region") else it
                                        },
                                        { mRegion = it }, Modifier.widthIn(min = 96.dp), dense = true,
                                    )
                                    DropdownChip(
                                        listOf(t("honk_sort_default"), t("honk_sort_latency"), t("honk_sort_name"))[mSort],
                                        listOf(0 to t("honk_sort_default"), 1 to t("honk_sort_latency"), 2 to t("honk_sort_name")),
                                        { mSort = it }, Modifier.widthIn(min = 96.dp), dense = true,
                                    )
                                }
                                Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Text(t("honk_only_avail"), fontSize = 13.sp, color = ex.text, modifier = Modifier.weight(1f))
                                    Switch(mOnlyAvail, { mOnlyAvail = it }, colors = accentSwitchColors())
                                }
                                if (detailPinned) {
                                    Spacer(Modifier.height(8.dp))
                                    // 1.5.7: same capsule style as the probe button
                                    Button(
                                        { clearOverride(g) },
                                        colors = ButtonDefaults.buttonColors(containerColor = ex.chip, contentColor = ex.text),
                                    ) { Text(t("honk_clear_override"), maxLines = 1) }
                                }
                                Spacer(Modifier.height(10.dp))
                                var rows = members.filter { m ->
                                    (mQuery.isBlank() || m.name.contains(mQuery, true)) &&
                                        (mRegion.isEmpty() || regionKey(m.name) == mRegion) &&
                                        (!mOnlyAvail || effState(m) != "dead")
                                }
                                rows = when (mSort) {
                                    1 -> rows.sortedWith(compareBy<MRow> {
                                        when (effState(it)) { "ok" -> 0; "unknown" -> 1; else -> 2 }
                                    }.thenBy { effLatency(it).let { v -> if (v >= 0) v else 1e9 } })
                                    2 -> rows.sortedBy { it.name }
                                    else -> rows
                                }
                                // member cards in the configured columns (1.5.5)
                                val cols = vm.proxyCols.coerceIn(1, 3)
                                rows.chunked(cols).forEach { chunk ->
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(bottom = 10.dp)) {
                                        chunk.forEach { m ->
                                            MemberCard(
                                                vm, m, effLatency(m), effState(m),
                                                busy = busyKey == "probe_" + m.id || busyKey == "sel_" + m.id,
                                                pinned = detailPinned && m.current,
                                                modifier = Modifier.weight(1f),
                                                onSelect = { if (detailCanSelect) selectMember(g, m) },
                                                onProbe = { probeMember(g, m) },
                                            )
                                        }
                                        repeat(cols - chunk.size) { Spacer(Modifier.weight(1f)) }
                                    }
                                }
                                if (rows.isEmpty()) Text(t("no_data"), fontSize = 13.sp, color = ex.subtle)
                            }
                        }
                    }
                    DropdownMenu(groupMenu, { groupMenu = false }) {
                        DropdownMenuItem(
                            text = { Text(t("honk_probe")) },
                            leadingIcon = { Icon(Icons.Outlined.Bolt, null) },
                            onClick = { groupMenu = false; probeGroup(g) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MemberCard(
    vm: MainViewModel, m: MRow, latency: Double, state: String,
    busy: Boolean, pinned: Boolean, modifier: Modifier,
    onSelect: () -> Unit, onProbe: () -> Unit,
) {
    val ex = LocalExtra.current
    var menu by remember(m.id) { mutableStateOf(false) }
    Box(modifier) {
        Card0(
            Modifier.fillMaxWidth()
                .border(2.dp, if (m.current) ex.accentUi else Color.Transparent, RoundedCornerShape(18.dp))
                .secondaryClick { menu = true },
            onClick = onSelect,
        ) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (m.current) {
                        Box(
                            Modifier.size(22.dp).clip(CircleShape).background(ex.accentSoft)
                                .border(1.5.dp, ex.accentUi, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Outlined.Check, null, Modifier.size(12.dp), tint = ex.accentUi)
                        }
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(
                        m.name, Modifier.weight(1f), fontSize = 14.sp, maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        fontWeight = if (m.current) FontWeight.SemiBold else FontWeight.Normal,
                        color = ex.text,
                    )
                }
                if (pinned) {
                    Spacer(Modifier.height(4.dp))
                    Tag(t("honk_pinned"), ex.accent)
                }
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Tag(m.kind.ifBlank { "?" }, modifier = Modifier.weight(1f, fill = false).widthIn(min = 24.dp))
                    Spacer(Modifier.weight(1f))
                    // latency pill: tap re-probes just this member; whole ms (1.5.7)
                    val color = when {
                        latency < 0 -> ex.subtle
                        latency <= vm.lowLatency -> ex.good
                        latency <= vm.mediumLatency -> ex.warn
                        else -> ex.bad
                    }
                    Box(
                        Modifier.defaultMinSize(minWidth = 40.dp).height(24.dp)
                            .clip(RoundedCornerShape(50)).background(ex.chip)
                            .clickable { onProbe() }
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (busy) CircularProgressIndicator(Modifier.size(14.dp), color = ex.subtle, strokeWidth = 2.dp)
                        else Text(
                            when {
                                latency >= 0 -> fmtMsInt(latency)
                                state == "dead" -> t("honk_timeout")
                                else -> "-"
                            },
                            color = color, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1,
                        )
                    }
                }
            }
        }
        DropdownMenu(menu, { menu = false }) {
            DropdownMenuItem(
                text = { Text(t("honk_switch")) },
                leadingIcon = { Icon(Icons.Outlined.Check, null) },
                onClick = { menu = false; onSelect() },
            )
            DropdownMenuItem(
                text = { Text(t("honk_probe")) },
                leadingIcon = { Icon(Icons.Outlined.Bolt, null) },
                onClick = { menu = false; onProbe() },
            )
        }
    }
}
