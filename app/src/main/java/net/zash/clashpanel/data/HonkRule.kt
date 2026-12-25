package net.zash.clashpanel.data

/** 1.5.25: rule condition bases from a live connection (web panel order). */
class RuleBasis(val kind: String, val condition: String)

private fun isIp(s: String): Boolean =
    s.contains(':') || Regex("^[0-9]+\\.[0-9]+\\.[0-9]+\\.[0-9]+$").matches(s)

private fun cidr(ip: String): String = ip + if (ip.contains(':')) "/128" else "/32"

fun ruleBases(host: String, dstIp: String, srcIp: String): List<RuleBasis> {
    val out = mutableListOf<RuleBasis>()
    val h = host.trim()
    if (h.isNotEmpty() && !isIp(h)) {
        out += RuleBasis("domain_full", "domain(full: $h)")
        out += RuleBasis("domain_suffix", "domain(suffix: $h)")
        val labels = h.split('.').filter { it.isNotEmpty() }
        val kw = if (labels.size >= 2) labels[labels.size - 2] else h
        out += RuleBasis("domain_keyword", "domain(keyword: $kw)")
    }
    if (dstIp.isNotBlank()) out += RuleBasis("dip", "dip(${cidr(dstIp.trim())})")
    if (srcIp.isNotBlank()) out += RuleBasis("sip", "sip(${cidr(srcIp.trim())})")
    return out
}

/**
 * 1.5.26: build a condition from a hand-typed basis (rules-page menu entry).
 * Returns null when the input is not a usable domain / keyword / IP(-CIDR).
 */
fun manualRuleCondition(kind: String, raw: String): String? {
    var s = raw.trim()
    if (s.isEmpty()) return null
    return when (kind) {
        "domain_full", "domain_suffix", "domain_keyword" -> {
            // tolerate a pasted URL: drop scheme, path/query/fragment and port
            s = s.substringAfter("://").substringBefore('/').substringBefore('?').substringBefore('#')
            if (kind != "domain_keyword") s = s.substringBefore(':').removePrefix("*.").trimStart('.').trimEnd('.')
            s = s.lowercase()
            val ok = if (kind == "domain_keyword")
                Regex("^[a-z0-9._-]+$").matches(s)
            else
                Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*$").matches(s)
            if (!ok) null else when (kind) {
                "domain_full" -> "domain(full: $s)"
                "domain_suffix" -> "domain(suffix: $s)"
                else -> "domain(keyword: $s)"
            }
        }
        "dip", "sip" -> {
            val addr = s.substringBefore('/')
            val prefix = if ('/' in s) s.substringAfter('/').toIntOrNull() else null
            if ('/' in s && prefix == null) return null
            val v4 = Regex("^([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})$").matchEntire(addr)
            val ok = when {
                v4 != null -> v4.groupValues.drop(1).all { it.toInt() in 0..255 } && (prefix == null || prefix in 0..32)
                addr.contains(':') -> Regex("^[0-9a-fA-F:.]+$").matches(addr) && (prefix == null || prefix in 0..128)
                else -> false
            }
            if (!ok) null else "$kind(${if (prefix == null) cidr(addr) else s})"
        }
        else -> null
    }
}
