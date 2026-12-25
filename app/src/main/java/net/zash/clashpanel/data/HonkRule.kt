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
