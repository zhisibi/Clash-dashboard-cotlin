package net.zash.clashpanel.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import net.zash.clashpanel.i18n.t
import java.util.concurrent.TimeUnit

/**
 * 1.5.0: honk backend adapter (HarmonyOS common/HonkCoreApi.ets).
 *
 * Implements the CoreApi surface the view model / views already use,
 * translating between mihomo-shaped models and the honk native API (/api/v1).
 * Clash backends keep using CoreApi untouched; the view model picks this
 * adapter when Backend.kind == "honk".
 *
 * Mapping notes:
 * - honk groups -> Proxy groups (Selector/URLTest/Fallback/LoadBalance/Smart),
 *   honk nodes -> Proxy nodes; everything is keyed by NAME like clash, the
 *   adapter keeps id<->name maps from the last fetch for write calls.
 * - Selection writes go to PUT /groups/{id}/selection {network:'both'}.
 * - Delay tests use POST /probes + operation polling; results land as ms.
 * - Streams: /traffic and /memory become polls of /runtime*, /connections a
 *   poll translated into clash connection JSON, /logs the honk SSE log
 *   stream translated to {type, payload} lines.
 * - Operations honk does not have (restart core, patch configs, rule disable,
 *   fake-ip flush) throw ApiException(405) so the view model marks them
 *   unsupported and the existing UI disables them.
 */

/** Outbound-mode state read from the main config source. */
class HonkModeState {
    /** '' = auto (authored rules decide); otherwise the group all traffic is forced to ('direct' possible). */
    var target: String = ""
    /** True when the main source can be written (mode switching available). */
    var writable: Boolean = false
}

private fun JsonObject.arrOf(key: String): List<JsonObject> =
    arr(key)?.mapNotNull { it as? JsonObject } ?: emptyList()

private fun JsonElement?.num(): Double = (this as? JsonPrimitive)?.doubleOrNull ?: 0.0

/** Best (smallest) healthy latency in a honk health array; -1 when unmeasured. */
fun honkBestLatency(health: List<JsonObject>): Int {
    var best = -1
    for (h in health) {
        if (h.s("state") == "healthy") {
            val v = h["latency_ms"]
            if (v is JsonPrimitive && v.doubleOrNull != null) {
                val ms = v.doubleOrNull!!.toInt()
                if (best < 0 || ms < best) best = ms
            }
        }
    }
    return best
}

private fun anyHealthy(health: List<JsonObject>): Boolean = health.any { it.s("state") == "healthy" }

class HonkCoreApi(backend: Backend) : CoreApi(backend) {
    private val jsonType = "application/json".toMediaType()
    @Volatile private var token: String = ""
    @Volatile private var tokenExpMs: Long = 0
    private val loginMutex = Mutex()

    private val nodeIdByName = mutableMapOf<String, String>()
    private val nodeNameById = mutableMapOf<String, String>()
    private val groupIdByName = mutableMapOf<String, String>()
    private val groupNameById = mutableMapOf<String, String>()
    private val providerIdByName = mutableMapOf<String, String>()
    private val providerNameById = mutableMapOf<String, String>()
    @Volatile private var lastNodes: List<JsonObject> = emptyList()
    @Volatile private var mapsAt: Long = 0
    // Selection pins: honk reports a fresh override lazily, so after a
    // successful select we pin the member locally and rewrite group payloads
    // until the server catches up (max 90 s).
    private val selPins = mutableMapOf<String, Pair<String, Long>>() // groupId -> (memberId, at)
    private var lastObUp = 0L
    private var lastObDown = 0L
    private var lastObAt = 0L

    private fun base(): String = backend.baseUrl

    // ---------------- transport ----------------

    private class RawResp(val code: Int, val text: String)

    private suspend fun raw(
        method: String, url: String, body: String?, timeoutMs: Long,
        extraHeaders: Map<String, String>? = null,
    ): RawResp = withContext(Dispatchers.IO) {
        val rb = Request.Builder().url(url)
        if (token.isNotEmpty()) rb.header("Authorization", "Bearer $token")
        extraHeaders?.forEach { (k, v) -> rb.header(k, v) }
        val reqBody = body?.toRequestBody(jsonType)
            ?: if (method == "GET" || method == "DELETE") null else "".toRequestBody(jsonType)
        // honk rejects a body on no-body POST routes: callers pass body=null + noBody
        rb.method(method, reqBody)
        val client = sharedClient.newBuilder()
            .callTimeout(if (timeoutMs > 0) timeoutMs else 30_000, TimeUnit.MILLISECONDS)
            .build()
        client.newCall(rb.build()).execute().use { resp ->
            RawResp(resp.code, resp.body?.string() ?: "")
        }
    }

    /** Raw call where a null body really sends no body (honk no-body POST routes). */
    private suspend fun rawNoBody(method: String, url: String, timeoutMs: Long): RawResp =
        withContext(Dispatchers.IO) {
            val rb = Request.Builder().url(url)
            if (token.isNotEmpty()) rb.header("Authorization", "Bearer $token")
            rb.method(method, null)
            val client = sharedClient.newBuilder()
                .callTimeout(if (timeoutMs > 0) timeoutMs else 30_000, TimeUnit.MILLISECONDS)
                .build()
            client.newCall(rb.build()).execute().use { resp ->
                RawResp(resp.code, resp.body?.string() ?: "")
            }
        }

    private fun toError(r: RawResp): ApiException {
        val root = runCatching { json.parseToJsonElement(r.text).jsonObject }.getOrNull()
        var msg = root?.obj("error")?.s("message") ?: ""
        // 1.5.30 (HarmonyOS 1.5.28): config-write refusals carry
        // details.reason and validation diagnostics; surface them instead
        // of a bare HTTP status line.
        val details = root?.obj("error")?.obj("details")
        if (details != null) {
            val reason = details.s("reason")
            if (reason.isNotEmpty()) msg = (if (msg.isNotEmpty()) "$msg " else "") + "($reason)"
            val diag = details.arr("diagnostics")?.firstNotNullOfOrNull {
                (it as? JsonObject)?.s("message")?.ifBlank { null }
            }
            if (diag != null) msg = (if (msg.isNotEmpty()) "$msg: " else "") + diag
        }
        return ApiException(r.code, msg.ifBlank { "HTTP ${r.code}" })
    }

    /** One honk API call with session handling: logs in when needed, re-logins once on 401. */
    private suspend fun hCall(
        method: String, path: String, body: String?, timeoutMs: Long = 30_000,
        extraHeaders: Map<String, String>? = null, noBody: Boolean = false,
    ): RawResp {
        ensureSession()
        suspend fun once(): RawResp =
            if (noBody) rawNoBody(method, base() + "/api/v1" + path, timeoutMs)
            else raw(method, base() + "/api/v1" + path, body, timeoutMs, extraHeaders)
        var r = once()
        if (r.code == 401 && backend.honkAuth == "password") {
            token = ""; tokenExpMs = 0
            ensureSession()
            r = once()
        }
        if (r.code !in 200..299) throw toError(r)
        return r
    }

    private suspend fun hObj(method: String, path: String, body: String? = null, timeoutMs: Long = 30_000): JsonObject {
        val r = hCall(method, path, body, timeoutMs)
        return runCatching { json.parseToJsonElement(r.text.ifBlank { "{}" }).jsonObject }
            .getOrDefault(JsonObject(emptyMap()))
    }

    /** POST that takes NO request body and returns the parsed reply. */
    private suspend fun hPostNoBody(path: String, timeoutMs: Long = 30_000): JsonObject {
        val r = hCall("POST", path, null, timeoutMs, noBody = true)
        return runCatching { json.parseToJsonElement(r.text.ifBlank { "{}" }).jsonObject }
            .getOrDefault(JsonObject(emptyMap()))
    }

    private suspend fun ensureSession() {
        val b = backend
        if (b.honkAuth != "password") {
            token = b.secret
            return
        }
        if (token.isNotEmpty() && tokenExpMs > System.currentTimeMillis() + 30_000) return
        loginMutex.withLock {
            if (token.isNotEmpty() && tokenExpMs > System.currentTimeMillis() + 30_000) return
            val body = buildJsonObject { put("username", b.honkUser); put("password", b.honkPass) }.toString()
            val r = raw("POST", base() + "/api/v1/auth/login", body, 15_000)
            if (r.code !in 200..299) throw toError(r)
            val o = json.parseToJsonElement(r.text).jsonObject
            val tk = o.s("token")
            if (tk.isEmpty()) throw ApiException(401, "login response has no token")
            token = tk
            val exp = parseIsoMillis(o.s("expires_at"))
            tokenExpMs = if (exp > 0) exp else System.currentTimeMillis() + 3_600_000
        }
    }

    // ---------------- core ----------------

    override suspend fun version(): Pair<String, Boolean> {
        // Public discovery lives outside /api/v1 and needs no credential.
        val r = raw("GET", base() + "/api", null, 12_000)
        if (r.code !in 200..299) throw toError(r)
        val disc = runCatching { json.parseToJsonElement(r.text).jsonObject }.getOrNull()
        val auth = disc?.obj("auth")
        if (auth != null && auth.b("setup_required")) {
            throw ApiException(428, "honk backend has no admin yet; finish first-time setup on the honk side first")
        }
        val v = hObj("GET", "/version")
        val ev = v.obj("engine")?.s("version") ?: ""
        return ("honk " + ev.ifBlank { v.s("version") }) to true
    }

    override suspend fun configs(): CoreConfig = CoreConfig(mode = "rule", modes = listOf("rule"), logLevel = "info")

    override suspend fun patchConfigs(body: JsonObject): Unit =
        throw ApiException(405, "not supported by honk backends")

    override suspend fun reloadConfigs() {
        val op = hPostNoBody("/operations/reload")
        waitOp(op.s("operation_id"), 60_000)
        mapsAt = 0
    }

    override suspend fun restart(): Unit =
        throw ApiException(405, "core restart is not supported by honk backends")

    override suspend fun upgradeCore(): Unit =
        throw ApiException(405, "online upgrade is not supported by honk backends")

    override suspend fun upgradeGeo() {
        val op = hPostNoBody("/geodata/update", 60_000)
        waitOp(op.s("operation_id"), 120_000)
    }

    override suspend fun flushFakeIp(): Unit =
        throw ApiException(405, "honk backends have no FakeIP cache")

    override suspend fun flushDns() {
        hPostNoBody("/dns/cache/flush", 15_000)
    }

    private suspend fun waitOp(opId: String, timeoutMs: Long): JsonObject {
        if (opId.isEmpty()) return JsonObject(emptyMap())
        val deadline = System.currentTimeMillis() + timeoutMs
        var last = JsonObject(emptyMap())
        while (System.currentTimeMillis() < deadline) {
            last = hObj("GET", "/operations/" + enc(opId))
            when (last.s("status")) {
                "failed" -> {
                    val msg = last.obj("error")?.s("message") ?: ""
                    throw ApiException(500, msg.ifBlank { "operation failed" })
                }
                "succeeded" -> return last
            }
            delay(700)
        }
        return last
    }

    // ---------------- proxies ----------------

    private suspend fun loadMaps(force: Boolean) {
        if (!force && mapsAt > 0 && System.currentTimeMillis() - mapsAt < 20_000) return
        for (g in hGroups()) {
            groupIdByName[g.s("name")] = g.s("id")
            groupNameById[g.s("id")] = g.s("name")
        }
        val nr = hObj("GET", "/nodes?limit=1000")
        lastNodes = nr.arrOf("nodes")
        for (n in lastNodes) {
            nodeIdByName[n.s("name")] = n.s("id")
            nodeNameById[n.s("id")] = n.s("name")
        }
        runCatching {
            for (p in hObj("GET", "/providers").arrOf("providers")) {
                providerIdByName[p.s("name")] = p.s("id")
                providerNameById[p.s("id")] = p.s("name")
            }
        }
        mapsAt = System.currentTimeMillis()
    }

    private suspend fun hGroups(): List<JsonObject> {
        val r = hCall("GET", "/groups", null, 30_000)
        val v = runCatching { json.parseToJsonElement(r.text) }.getOrNull()
        if (v is JsonArray) return v.mapNotNull { it as? JsonObject }
        return (v as? JsonObject)?.arrOf("groups") ?: emptyList()
    }

    private fun memberName(id: String): String =
        nodeNameById[id]?.takeIf { it.isNotEmpty() }
            ?: groupNameById[id]?.takeIf { it.isNotEmpty() }
            ?: id

    private fun groupType(kind: String): String = when (kind) {
        "urltest" -> "URLTest"
        "fallback" -> "Fallback"
        "loadbalance" -> "LoadBalance"
        "score" -> "Smart"
        else -> "Selector"
    }

    override suspend fun proxies(): Map<String, Proxy> {
        loadMaps(true)
        val out = LinkedHashMap<String, Proxy>()
        for (n in lastNodes) {
            val health = n.arrOf("health")
            val best = honkBestLatency(health)
            val name = n.s("name")
            out[name] = Proxy(
                name = name,
                type = n.s("protocol").ifBlank { n.s("type") },
                history = if (best >= 0) listOf(DelayHistory("", best)) else emptyList(),
                udp = true,
                alive = health.isEmpty() || anyHealthy(health),
                providerName = providerNameById[n.s("provider_id")],
                hasHistory = best >= 0,
            )
        }
        for (g in hGroups()) {
            val name = g.s("name")
            val pol = g.obj("policy")
            val kind = pol?.let { it.s("kind").ifBlank { it.s("native") } } ?: ""
            var now: String? = null
            val sel = g.obj("selection")
            if (sel != null && sel.s("tcp_member_id").isNotEmpty()) {
                now = memberName(sel.s("tcp_member_id"))
            }
            var all: List<String> = emptyList()
            var best = -1
            runCatching {
                val d = hObj("GET", "/groups/" + enc(g.s("id")))
                val names = mutableListOf<String>()
                for (m in d.arrOf("members")) {
                    val mn = m.s("name")
                    if (mn.isNotEmpty()) {
                        names += mn
                        nodeNameById[m.s("id")] = mn
                        if (m.s("kind") == "group") groupNameById[m.s("id")] = mn
                    }
                }
                all = names
                val rt = d.obj("runtime")
                val tcp = rt?.obj("selection")?.obj("tcp")
                if (tcp != null && tcp.s("member_id").isNotEmpty()) {
                    now = memberName(tcp.s("member_id"))
                }
                if (rt != null) best = honkBestLatency(rt.arrOf("health"))
            }
            // selection pin: show the just-chosen member until the server catches up
            val pin = selPins[g.s("id")]
            if (pin != null) {
                if (System.currentTimeMillis() - pin.second > 90_000) selPins.remove(g.s("id"))
                else now = memberName(pin.first)
            }
            out[name] = Proxy(
                name = name, type = groupType(kind), now = now, all = all,
                history = if (best >= 0) listOf(DelayHistory("", best)) else emptyList(),
                hasHistory = best >= 0,
            )
        }
        return out
    }

    override suspend fun selectProxy(group: String, name: String) {
        loadMaps(false)
        val gid = groupIdByName[group] ?: throw ApiException(404, "group or node not found")
        val mid = nodeIdByName[name] ?: groupIdByName[name]
            ?: throw ApiException(404, "group or node not found")
        hObj("PUT", "/groups/" + enc(gid) + "/selection",
            buildJsonObject { put("network", "both"); put("member_id", mid) }.toString())
        selPins[gid] = mid to System.currentTimeMillis()
    }

    override suspend fun unfixProxy(group: String) {
        loadMaps(false)
        val gid = groupIdByName[group] ?: throw ApiException(404, "group not found")
        hCall("DELETE", "/groups/" + enc(gid) + "/selection", null, 15_000)
        selPins.remove(gid)
    }

    private suspend fun probe(target: JsonObject): JsonObject {
        val body = buildJsonObject {
            put("target", target)
            put("kind", "http")
            putJsonArray("transport") { add("tcp") }
            put("ip_version", "ipv4")
            put("warmth", "cold")
        }
        val op0 = hObj("POST", "/probes", body.toString())
        val opId = op0.s("operation_id")
        return if (opId.isEmpty()) op0 else waitOp(opId, 60_000)
    }

    private fun probeResults(op: JsonObject): List<JsonObject> =
        op.obj("result")?.arrOf("results") ?: emptyList()

    override suspend fun proxyDelay(name: String, testUrl: String, timeout: Int): Int {
        loadMaps(false)
        val nid = nodeIdByName[name]
        if (nid != null) {
            val op = probe(buildJsonObject { put("type", "node"); put("node_id", nid) })
            for (r in probeResults(op)) {
                if (r.s("state") == "healthy") {
                    val v = r["latency_ms"]
                    if (v is JsonPrimitive && v.doubleOrNull != null) return v.doubleOrNull!!.toInt()
                }
            }
            return 0
        }
        val delays = groupDelay(name, testUrl, timeout)
        return delays.values.filter { it > 0 }.minOrNull() ?: 0
    }

    override suspend fun groupDelay(name: String, testUrl: String, timeout: Int): Map<String, Int> {
        loadMaps(false)
        val gid = groupIdByName[name] ?: throw ApiException(404, "group not found")
        val op = probe(buildJsonObject { put("type", "group"); put("group_id", gid) })
        val out = mutableMapOf<String, Int>()
        for (r in probeResults(op)) {
            var d = 0
            if (r.s("state") == "healthy") {
                val v = r["latency_ms"]
                if (v is JsonPrimitive && v.doubleOrNull != null) d = v.doubleOrNull!!.toInt()
            }
            out[memberName(r.s("member_id"))] = d
        }
        return out
    }

    override suspend fun proxyProviders(): List<ProxyProvider> {
        loadMaps(false)
        val out = mutableListOf<ProxyProvider>()
        for (p in hObj("GET", "/providers").arrOf("providers")) {
            val type = p.s("kind")
            val pid = p.s("id")
            val nodes = lastNodes.filter { it.s("provider_id") == pid }.map { n ->
                val health = n.arrOf("health")
                val best = honkBestLatency(health)
                Proxy(
                    name = n.s("name"),
                    type = n.s("protocol").ifBlank { n.s("type") },
                    history = if (best >= 0) listOf(DelayHistory("", best)) else emptyList(),
                    alive = health.isEmpty() || anyHealthy(health),
                    providerName = p.s("name"),
                    hasHistory = best >= 0,
                )
            }
            val sub = p.obj("subscription") ?: p.obj("usage")
            var expire = 0L
            if (sub != null) {
                val expStr = sub.s("expires_at").ifBlank { sub.s("expire_at") }
                expire = if (expStr.isNotEmpty()) parseIsoMillis(expStr) / 1000 else sub.l("expire")
            }
            out += ProxyProvider(
                name = p.s("name"), type = type,
                vehicleType = when (type) { "subscription" -> "HTTP"; "file" -> "File"; else -> "Inline" },
                proxies = nodes,
                updatedAt = p.s("last_fetch_at").ifBlank { p.s("updated_at") }.ifBlank { null },
                testUrl = null,
                subUpload = sub?.let { it.l("upload_bytes").takeIf { v -> v != 0L } ?: it.l("upload") } ?: 0,
                subDownload = sub?.let { it.l("download_bytes").takeIf { v -> v != 0L } ?: it.l("download") } ?: 0,
                subTotal = sub?.let { it.l("total_bytes").takeIf { v -> v != 0L } ?: it.l("total") } ?: 0,
                subExpire = expire,
            )
        }
        return out
    }

    override suspend fun updateProxyProvider(name: String) {
        loadMaps(false)
        val pid = providerIdByName[name] ?: throw ApiException(404, "provider not found")
        val op = hPostNoBody("/providers/" + enc(pid) + "/refresh", 60_000)
        waitOp(op.s("operation_id"), 120_000)
        mapsAt = 0
    }

    override suspend fun healthcheckProvider(name: String) {
        loadMaps(false)
        val pid = providerIdByName[name] ?: throw ApiException(404, "provider not found")
        for (n in lastNodes) {
            if (n.s("provider_id") == pid) {
                runCatching {
                    probe(buildJsonObject { put("type", "node"); put("node_id", n.s("id")) })
                }
            }
        }
    }

    // ---------------- rules ----------------

    override suspend fun rules(): List<Rule> {
        val r = hCall("GET", "/rules", null, 30_000)
        val v = runCatching { json.parseToJsonElement(r.text) }.getOrNull()
        val items: List<JsonObject> = when (v) {
            is JsonArray -> v.mapNotNull { it as? JsonObject }
            is JsonObject -> v.arrOf("rules")
            else -> emptyList()
        }
        loadMaps(false)
        return items.mapIndexed { i, o ->
            val match = o.obj("match")
            var payload = o.s("expression").ifBlank { o.s("payload") }.ifBlank { o.s("value") }
                .ifBlank { match?.s("value") ?: "" }
            if (payload.isEmpty()) {
                o["conditions"]?.let { payload = it.toString() }
            }
            var target = o.s("outbound").ifBlank { o.s("target") }.ifBlank { o.s("action") }.ifBlank { o.s("proxy") }
            val tid = o.s("target_id").ifBlank { o.s("outbound_id") }
            if (target.isEmpty() && tid.isNotEmpty()) target = memberName(tid)
            Rule(
                index = i,
                type = o.s("type").ifBlank { o.s("kind") }.ifBlank { match?.s("type") ?: "" },
                payload = payload,
                proxy = target,
                size = (o["size"] as? JsonPrimitive)?.intOrNull ?: -1,
                disabled = o.b("disabled"),
            )
        }
    }

    override suspend fun setRuleDisabled(index: Int, disabled: Boolean): Unit =
        throw ApiException(405, "rule disable is not supported by honk backends")

    override suspend fun ruleProviders(): List<RuleProvider> = emptyList()

    override suspend fun updateRuleProvider(name: String): Unit =
        throw ApiException(405, "rule provider update is not supported by honk backends")

    // ---------------- connections ----------------

    override suspend fun closeConnection(id: String) {
        hCall("DELETE", "/connections/" + enc(id), null, 15_000)
    }

    override suspend fun closeAllConnections() {
        hCall("DELETE", "/connections?all=true", null, 15_000)
    }

    // ---------------- streams (polls / SSE translated to clash shapes) ----------------

    override fun ws(path: String): Flow<String> = callbackFlow {
        when {
            path.startsWith("/traffic") -> {
                while (true) {
                    runCatching { trySend(trafficJson()) }
                    delay(1000)
                }
            }
            path.startsWith("/memory") -> {
                while (true) {
                    runCatching { trySend(memoryJson()) }
                    delay(2000)
                }
            }
            path.startsWith("/connections") -> {
                while (true) {
                    runCatching { trySend(connectionsJson()) }
                    delay(1500)
                }
            }
            path.startsWith("/logs") -> {
                val level = path.substringAfter("level=", "info").substringBefore('&')
                logSse(level) { trySend(it) }
            }
            else -> delay(Long.MAX_VALUE)
        }
        awaitClose { }
    }

    private suspend fun trafficJson(): String {
        val rt = hObj("GET", "/runtime?detail=full")
        val rates = rt.obj("traffic")?.obj("rates")
        var up = rates?.get("upload_bytes_per_second").num().toLong()
        var down = rates?.get("download_bytes_per_second").num().toLong()
        if (up == 0L && down == 0L) {
            runCatching {
                val sums = outboundSums()
                val now = System.currentTimeMillis()
                if (lastObAt > 0 && now > lastObAt) {
                    val dt = (now - lastObAt) / 1000.0
                    up = maxOf(0, ((sums[0] - lastObUp) / dt).toLong())
                    down = maxOf(0, ((sums[1] - lastObDown) / dt).toLong())
                }
                lastObUp = sums[0]; lastObDown = sums[1]; lastObAt = now
            }
        }
        return buildJsonObject { put("up", up); put("down", down) }.toString()
    }

    private suspend fun memoryJson(): String {
        val m = hObj("GET", "/runtime/memory")
        var inuse = m.l("rss_bytes").takeIf { it != 0L } ?: m.l("rss").takeIf { it != 0L } ?: m.l("inuse_bytes")
        if (inuse == 0L) {
            val proc = m.obj("process")
            if (proc != null) inuse = proc.l("rss_bytes").takeIf { it != 0L } ?: proc.l("rss")
        }
        if (inuse == 0L) inuse = m.obj("cgroup")?.l("current_bytes") ?: 0
        return buildJsonObject { put("inuse", inuse) }.toString()
    }

    private suspend fun outboundSums(): LongArray {
        val root = hObj("GET", "/runtime/outbounds")
        var up = 0L; var down = 0L; var active = 0L
        for (o in root.arrOf("outbounds")) {
            up += o.l("upload_bytes")
            down += o.l("download_bytes")
            active += o.l("active_connections")
        }
        return longArrayOf(up, down, active)
    }

    private suspend fun connectionsJson(): String {
        loadMaps(false)
        val root = hObj("GET", "/connections?detail=full")
        val list = mutableListOf<JsonObject>()
        var sumUp = 0L; var sumDown = 0L
        for ((key, proto) in listOf("tcp" to "tcp", "udp" to "udp")) {
            for (c in root.arrOf(key)) {
                list += translateConn(c, proto)
                sumUp += c.l("upload_bytes")
                sumDown += c.l("download_bytes")
            }
        }
        var totalUp = root.l("total_upload_bytes").takeIf { it != 0L } ?: root.l("upload_total")
        var totalDown = root.l("total_download_bytes").takeIf { it != 0L } ?: root.l("download_total")
        if (totalUp == 0L && totalDown == 0L) {
            runCatching {
                val bytes = hObj("GET", "/runtime?detail=full").obj("traffic")?.obj("bytes")
                if (bytes != null) {
                    totalUp = bytes["upload"].num().toLong().takeIf { it != 0L } ?: bytes["upload_bytes"].num().toLong()
                    totalDown = bytes["download"].num().toLong().takeIf { it != 0L } ?: bytes["download_bytes"].num().toLong()
                }
            }
        }
        if (totalUp == 0L && totalDown == 0L) {
            try {
                val sums = outboundSums()
                totalUp = sums[0]; totalDown = sums[1]
            } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                totalUp = sumUp; totalDown = sumDown
            }
        }
        return buildJsonObject {
            putJsonArray("connections") { list.forEach { add(it) } }
            put("uploadTotal", totalUp)
            put("downloadTotal", totalDown)
        }.toString()
    }

    private fun translateConn(c: JsonObject, proto: String): JsonObject {
        fun split(s: String): Pair<String, String> {
            val i = s.lastIndexOf(':')
            return if (i <= 0) s to "" else s.substring(0, i) to s.substring(i + 1)
        }
        val sp = split(c.s("src"))
        val dp = split(c.s("dst"))
        val chains = mutableListOf<String>()
        if (c.s("outbound").isNotEmpty()) chains += c.s("outbound")
        c.arr("chain")?.forEach { e ->
            (e as? JsonPrimitive)?.contentOrNull?.let { id ->
                val nm = memberName(id)
                if (nm !in chains) chains += nm
            }
        }
        return buildJsonObject {
            put("id", c.s("id"))
            putJsonObject("metadata") {
                put("network", c.s("network").ifBlank { proto })
                put("type", c.s("ingress"))
                put("sourceIP", sp.first)
                put("sourcePort", sp.second)
                put("destinationIP", dp.first)
                put("destinationPort", dp.second)
                put("host", c.s("domain"))
                put("process", c.s("pname"))
                put("inboundName", c.s("ingress"))
            }
            put("upload", c.l("upload_bytes"))
            put("download", c.l("download_bytes"))
            put("start", c.s("started_at"))
            putJsonArray("chains") { chains.forEach { add(it) } }
            put("rule", c.s("rule_id"))
            put("rulePayload", c.s("rule_expression"))
        }
    }

    /** honk SSE log stream -> {type, payload} lines; reconnects every 3 s. */
    private suspend fun logSse(level: String, emit: (String) -> Unit) {
        while (true) {
            try {
                ensureSession()
                withContext(Dispatchers.IO) {
                    val rb = Request.Builder()
                        .url(base() + "/api/v1/logs/stream?level=" + enc(level))
                        .header("Accept", "text/event-stream")
                    if (token.isNotEmpty()) rb.header("Authorization", "Bearer $token")
                    val client = sharedClient.newBuilder()
                        .readTimeout(0, TimeUnit.MILLISECONDS).build()
                    client.newCall(rb.build()).execute().use { resp ->
                        val src = resp.body?.source() ?: return@use
                        while (!src.exhausted()) {
                            val line = src.readUtf8Line() ?: break
                            if (line.startsWith("data:")) {
                                val data = line.substring(5).trim()
                                val o = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull()
                                val msg = o?.s("message")?.ifBlank { null }
                                    ?: o?.s("msg")?.ifBlank { null } ?: data
                                val lv = o?.s("level")?.ifBlank { null } ?: level
                                if (!data.startsWith("{") || msg.isNotEmpty()) {
                                    emit(buildJsonObject { put("type", lv); put("payload", msg) }.toString())
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) { throw e } catch (e: Throwable) {
                // reconnect below
            }
            delay(3000)
        }
    }

    // ---------------- native passthroughs (honk pages) ----------------

    suspend fun nRuntime(detail: String): JsonObject = hObj("GET", "/runtime?detail=" + enc(detail))
    suspend fun nRuntimeMemory(): JsonObject = hObj("GET", "/runtime/memory")
    suspend fun nOutbounds(): JsonObject = hObj("GET", "/runtime/outbounds")

    suspend fun nGroups(): List<JsonObject> {
        val gs = hGroups()
        // apply selection pins to the list entries (selection.tcp_member_id)
        return gs.map { g ->
            val pin = selPins[g.s("id")] ?: return@map g
            if (System.currentTimeMillis() - pin.second > 90_000) {
                selPins.remove(g.s("id")); return@map g
            }
            val sel = g.obj("selection") ?: return@map g
            if (sel.s("tcp_member_id") == pin.first) {
                selPins.remove(g.s("id")); return@map g
            }
            buildJsonObject {
                g.forEach { (k, v) -> if (k != "selection") put(k, v) }
                putJsonObject("selection") {
                    sel.forEach { (k, v) -> put(k, v) }
                    put("tcp_member_id", pin.first)
                    put("udp_member_id", pin.first)
                }
            }
        }
    }

    suspend fun nGroupDetail(id: String): JsonObject {
        val d = hObj("GET", "/groups/" + enc(id))
        val pin = selPins[id] ?: return d
        if (System.currentTimeMillis() - pin.second > 90_000) {
            selPins.remove(id); return d
        }
        val rt = d.obj("runtime") ?: return d
        val sel = rt.obj("selection") ?: return d
        val tcp = sel.obj("tcp") ?: return d
        if (tcp.s("member_id") == pin.first) {
            selPins.remove(id); return d
        }
        // rewrite the reported selection so the UI shows the just-chosen member
        fun rewriteNet(o: JsonObject): JsonObject = buildJsonObject {
            o.forEach { (k, v) -> put(k, v) }
            put("member_id", pin.first)
            put("source", "override")
        }
        return buildJsonObject {
            d.forEach { (k, v) -> if (k != "runtime") put(k, v) }
            putJsonObject("runtime") {
                rt.forEach { (k, v) -> if (k != "selection") put(k, v) }
                putJsonObject("selection") {
                    sel.forEach { (k, v) ->
                        when (k) {
                            "tcp" -> put(k, rewriteNet(tcp))
                            "udp" -> (v as? JsonObject)?.let { put(k, if (it.s("member_id").isNotEmpty()) rewriteNet(it) else it) }
                            else -> put(k, v)
                        }
                    }
                }
            }
        }
    }

    suspend fun nNodes(): List<JsonObject> = hObj("GET", "/nodes?limit=1000").arrOf("nodes")
    suspend fun nProviders(): List<JsonObject> = hObj("GET", "/providers").arrOf("providers")

    suspend fun nSelect(groupId: String, memberId: String) {
        hObj("PUT", "/groups/" + enc(groupId) + "/selection",
            buildJsonObject { put("network", "both"); put("member_id", memberId) }.toString())
        selPins[groupId] = memberId to System.currentTimeMillis()
    }

    suspend fun nClearSelection(groupId: String) {
        hCall("DELETE", "/groups/" + enc(groupId) + "/selection", null, 15_000)
        selPins.remove(groupId)
    }

    /** Server-side 1 s traffic samples (rates precomputed by honk). */
    suspend fun nTrafficHistory(windowSec: Int, maxPoints: Int): List<JsonObject> {
        val r = hObj("GET", "/runtime/traffic/history?window_seconds=$windowSec&max_points=$maxPoints")
        return r.arr("samples")?.mapNotNull { it as? JsonObject } ?: emptyList()
    }

    suspend fun nProbe(target: JsonObject): JsonObject = probe(target)

    suspend fun nRefreshProvider(id: String): JsonObject {
        val op = hPostNoBody("/providers/" + enc(id) + "/refresh", 60_000)
        val done = waitOp(op.s("operation_id"), 120_000)
        mapsAt = 0
        return done
    }

    suspend fun nReload(): JsonObject {
        val op = hPostNoBody("/operations/reload")
        val done = waitOp(op.s("operation_id"), 60_000)
        mapsAt = 0
        return done
    }

    // ---------------- config outbound mode (catch-all rule) ----------------

    suspend fun nConfigSources(): List<JsonObject> = hObj("GET", "/config").arrOf("sources")

    /** The main config source with full content (falls back to the single-source read). */
    private suspend fun mainConfigSource(): JsonObject? {
        val sources = nConfigSources()
        var main = sources.firstOrNull { it.s("kind") == "main" } ?: sources.firstOrNull()
            ?: return null
        val content = main.s("content")
        if (content.isEmpty() || content.contains("<redacted>")) {
            runCatching {
                val one = hObj("GET", "/config/sources/" + enc(main.s("id")))
                if (one.s("content").isNotEmpty()) main = one
            }
        }
        return main
    }

    suspend fun nModeState(): HonkModeState {
        val st = HonkModeState()
        val main = mainConfigSource() ?: return st
        val content = main.s("content")
        st.writable = main.b("writable") && content.isNotEmpty() && !content.contains("<redacted>")
        st.target = if (content.isNotEmpty()) readModeTarget(content) else ""
        return st
    }

    /** Set the catch-all target ('' removes it = back to auto). */
    suspend fun nSetModeTarget(target: String) = writeMainConfig { writeModeTarget(it, target) }

    /** Insert routing rules built from connections; one validate + PUT. */
    suspend fun nInsertRules(inserts: List<RoutingInsert>) =
        writeMainConfig { insertRoutingRules(it, inserts) }

    suspend fun nRoutingSummary(): RoutingSummary {
        val main = mainConfigSource() ?: return RoutingSummary()
        return routingSummary(main.s("content"))
    }

    /** Outbound choices for a new rule: direct/block plus every group. */
    suspend fun nOutboundNames(): List<String> {
        val names = mutableListOf("direct", "block")
        for (g in hGroups()) {
            val n = g.s("name")
            if (n.isNotEmpty() && n !in names) names += n
        }
        return names
    }

    /**
     * Transform the config source that holds the routing block, validate,
     * then PUT with If-Match; the PUT itself activates + reloads server-side.
     * 1.5.30 (HarmonyOS 1.5.28): the routing block may live in an include,
     * and a main file that declares a listener secret is read-only +
     * redacted in the listing — writing only ever targeted main, so Apply
     * always refused there. Pick the first writable, unredacted source
     * carrying routing (main preferred); when none qualifies, report the
     * real read_only_reason in plain language.
     */
    private suspend fun writeMainConfig(transform: (String) -> DaeModeWrite) {
        val sources = nConfigSources()
        if (sources.isEmpty()) throw ApiException(0, t("rule_write_no_source"))
        var target: JsonObject? = null
        var routingSeen: JsonObject? = null
        for (s in sources) {
            val c = s.s("content")
            if (c.isEmpty() || !hasRoutingBlock(c)) continue
            if (routingSeen == null || s.s("kind") == "main") routingSeen = s
            if (s.b("writable") && !c.contains("<redacted>")) {
                if (target == null || s.s("kind") == "main") target = s
                if (s.s("kind") == "main") break
            }
        }
        if (target == null) {
            val seen = routingSeen ?: throw ApiException(0, t("rule_write_no_routing"))
            val reason = seen.s("read_only_reason")
            throw ApiException(0, when {
                reason == "listener_secret_source" || reason == "listener_secret_in_content" ||
                    seen.s("content").contains("<redacted>") -> t("rule_write_readonly_secret")
                reason == "writes_disabled" -> t("rule_write_readonly_disabled")
                else -> t("rule_write_readonly", reason.ifEmpty { "read-only" })
            })
        }
        val content = target.s("content")
        val w = transform(content)
        if (!w.ok) throw ApiException(0, when {
            w.error == "no routing block in config" -> t("rule_write_no_routing")
            // outbound-mode catch-all only: no valid insertion point
            w.error.contains("interleaved") -> t("rule_write_must_interleaved")
            else -> w.error
        })
        if (w.text == content) return
        val bodyText = buildJsonObject { put("content", w.text) }.toString()
        // honk caps HTTP JSON bodies at 64 KiB (config.max_bytes 61440)
        if (bodyText.length > 61440) throw ApiException(0, t("rule_write_too_large"))
        // Validate: main target keeps the proven full-mode single-document
        // check (full mode follows includes from disk). An include target
        // cannot be the full-mode entry document, and redacted text would
        // poison full validation, so syntax-check the target only — PUT
        // admission still runs the full candidate check server-side.
        val vBody = buildJsonObject {
            if (target.s("kind") == "main") {
                put("mode", "full")
                putJsonArray("sources") {
                    add(buildJsonObject {
                        put("id", target.s("id")); put("path", target.s("path")); put("content", w.text)
                    })
                }
            } else {
                put("mode", "syntax")
                putJsonArray("sources") {
                    add(buildJsonObject {
                        put("id", target.s("id")); put("content", w.text)
                    })
                }
            }
        }
        val v = hObj("POST", "/config/validate", vBody.toString(), 60_000)
        if (!v.b("valid")) {
            val msg = v.arr("diagnostics")?.firstNotNullOfOrNull {
                (it as? JsonObject)?.s("message")?.ifBlank { null }
            } ?: ""
            throw ApiException(0, t("rule_write_validate_failed", msg.ifEmpty { "valid=false" }))
        }
        val headers = mutableMapOf<String, String>()
        val sha = target.s("content_sha256")
        if (sha.isNotEmpty()) headers["If-Match"] = "\"$sha\""
        val r = hCall("PUT", "/config/sources/" + enc(target.s("id")), bodyText, 60_000, headers)
        val op = runCatching { json.parseToJsonElement(r.text).jsonObject }.getOrNull()
        val opId = op?.s("operation_id") ?: ""
        if (opId.isNotEmpty()) waitOp(opId, 120_000)
        mapsAt = 0
    }

    suspend fun nDnsLog(nameFilter: String, limit: Int): JsonObject {
        var p = "/dns/log?limit=$limit"
        if (nameFilter.isNotEmpty()) p += "&name=" + enc(nameFilter)
        return hObj("GET", p)
    }

    suspend fun nCapabilities(): JsonObject = hObj("GET", "/capabilities")
    suspend fun nVersionRaw(): JsonObject = hObj("GET", "/version")
}
