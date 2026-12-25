package net.zash.clashpanel.data

/**
 * dae/honk config text surgery for the outbound-mode catch-all rule
 * (HarmonyOS 1.5.4, common/DaeMode.ets) — the same mechanism doona uses: a
 * marked rule near the top of the routing block (after any leading must
 * rules) forces ALL traffic to one outbound; removing the line returns
 * routing to the authored rules ("auto"). The marker comment identifies the
 * line as managed, so a hand-edited condition or spacing still reads back
 * and is still removed cleanly. Two markers are recognised: doona's and ours.
 */

class DaeModeWrite(val ok: Boolean, val text: String = "", val error: String = "")

private val MARKS = listOf("# doona: outbound mode", "# mimipanel: outbound mode")
private const val OUR_MARK = "# mimipanel: outbound mode"

private class BlockRange(val start: Int, val end: Int) // start: first index inside braces; end: closing brace

private fun isWordChar(c: Char): Boolean =
    c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_' || c == '-'

/** Find the top-level `routing { ... }` block body; string/comment aware. */
private fun routingBlock(text: String): BlockRange? {
    val n = text.length
    var depth = 0
    var state = 0 // 0 code, 1 single-quote, 2 double-quote, 3 comment
    var i = 0
    while (i < n) {
        val c = text[i]
        if (state == 3) {
            if (c == '\n') state = 0
            i++; continue
        }
        if (state == 1 || state == 2) {
            if (c == '\\') { i += 2; continue }
            if ((state == 1 && c == '\'') || (state == 2 && c == '"')) state = 0
            i++; continue
        }
        when (c) {
            '#' -> { state = 3; i++; continue }
            '\'' -> { state = 1; i++; continue }
            '"' -> { state = 2; i++; continue }
            '{' -> { depth++; i++; continue }
            '}' -> { depth--; i++; continue }
        }
        if (depth == 0 && c == 'r' && text.startsWith("routing", i) &&
            (i == 0 || !isWordChar(text[i - 1])) &&
            (i + 7 >= n || !isWordChar(text[i + 7]))
        ) {
            var j = i + 7
            var open = -1
            while (j < n) {
                val cj = text[j]
                if (cj == '#') {
                    while (j < n && text[j] != '\n') j++
                    continue
                }
                if (cj == ' ' || cj == '\t' || cj == '\r' || cj == '\n') { j++; continue }
                if (cj == '{') open = j
                break
            }
            if (open >= 0) {
                var d = 1
                var st = 0
                var k = open + 1
                while (k < n) {
                    val ck = text[k]
                    if (st == 3) {
                        if (ck == '\n') st = 0
                        k++; continue
                    }
                    if (st == 1 || st == 2) {
                        if (ck == '\\') { k += 2; continue }
                        if ((st == 1 && ck == '\'') || (st == 2 && ck == '"')) st = 0
                        k++; continue
                    }
                    when (ck) {
                        '#' -> st = 3
                        '\'' -> st = 1
                        '"' -> st = 2
                        '{' -> d++
                        '}' -> {
                            d--
                            if (d == 0) return BlockRange(open + 1, k)
                        }
                    }
                    k++
                }
                return null // unbalanced
            }
            i += 7
            continue
        }
        i++
    }
    return null
}

private class LineRec(
    val start: Int, // absolute offset of the line start
    val end: Int, // offset just past the trailing newline (or text end)
    val depthStart: Int, // brace depth at line start, routing body = 1
    val parenDelta: Int,
    val hasArrow: Boolean,
    val marked: Boolean,
    val blank: Boolean,
    val text: String,
)

/** Split [start, end) of text into line records with scan metadata. */
private fun scanLines(text: String, start: Int, end: Int): List<LineRec> {
    val out = mutableListOf<LineRec>()
    var depth = 1
    var i = start
    while (i < end) {
        var j = text.indexOf('\n', i)
        if (j < 0 || j >= end) j = end
        val lineEnd = if (j < end) j + 1 else end
        val raw = text.substring(i, j)
        val depthStart = depth
        var state = 0
        var paren = 0
        var arrow = false
        var hasCode = false
        var p = 0
        while (p < raw.length) {
            val c = raw[p]
            if (state == 3) break
            if (state == 1 || state == 2) {
                if (c == '\\') { p += 2; continue }
                if ((state == 1 && c == '\'') || (state == 2 && c == '"')) state = 0
                p++; continue
            }
            if (c == '#') { state = 3; break }
            if (c == '\'') { state = 1; hasCode = true; p++; continue }
            if (c == '"') { state = 2; hasCode = true; p++; continue }
            when (c) {
                '(' -> paren++
                ')' -> paren--
                '{' -> depth++
                '}' -> depth--
                '-' -> if (p + 1 < raw.length && raw[p + 1] == '>') arrow = true
            }
            if (c != ' ' && c != '\t' && c != '\r') hasCode = true
            p++
        }
        out += LineRec(
            start = i, end = lineEnd, depthStart = depthStart, parenDelta = paren,
            hasArrow = arrow, marked = MARKS.any { raw.contains(it) },
            blank = !hasCode, text = raw,
        )
        i = lineEnd
    }
    return out
}

private fun markIndex(line: String): Int =
    MARKS.map { line.indexOf(it) }.filter { it >= 0 }.minOrNull() ?: -1

/** True when the text carries a top-level routing block (1.5.30). */
fun hasRoutingBlock(text: String): Boolean = routingBlock(text) != null

/**
 * True when the text after a rule's arrow carries the (must) attribute,
 * for plain and quoted targets alike: `direct (must)`, `'my group'(must)`
 * (1.5.30, HarmonyOS 1.5.29).
 */
private fun isMustAfterArrow(after: String): Boolean =
    Regex("^\\s*(?:'[^']*'|\"[^\"]*\"|\\S+)\\s*\\(\\s*must\\b").containsMatchIn(after)

/** Target of the marked catch-all rule ('' = none / auto, 'direct' allowed). */
fun readModeTarget(text: String): String {
    val block = routingBlock(text) ?: return ""
    for (rec in scanLines(text, block.start, block.end)) {
        if (!rec.marked) continue
        val mi = markIndex(rec.text)
        val seg = if (mi >= 0) rec.text.substring(0, mi) else rec.text
        val arrow = seg.lastIndexOf("->")
        if (arrow < 0) continue
        var target = seg.substring(arrow + 2).trim()
        val paren = target.indexOf('(')
        if (paren >= 0) target = target.substring(0, paren).trim()
        if (target.length >= 2 && target.startsWith("'") && target.endsWith("'")) {
            target = target.substring(1, target.length - 1)
        }
        if (target.isNotEmpty()) return target
    }
    return ""
}

/**
 * Return the config with the catch-all set to [target] (a group name), or
 * removed when target is ''. Mirrors doona's placement: after the leading
 * run of must rules, before ordinary rules; refuses when must rules are
 * interleaved with ordinary ones.
 */
fun writeModeTarget(text: String, target: String): DaeModeWrite {
    val block = routingBlock(text) ?: return DaeModeWrite(false, error = "no routing block in config")
    // 1) drop existing marked lines inside the routing block
    val rebuilt = buildString {
        append(text.substring(0, block.start))
        for (rec in scanLines(text, block.start, block.end)) {
            if (!rec.marked) append(text.substring(rec.start, rec.end))
        }
        append(text.substring(block.end))
    }
    if (target.isEmpty()) return DaeModeWrite(true, rebuilt)
    // 2) locate the block again in the rebuilt text and chunk its rules
    val b2 = routingBlock(rebuilt) ?: return DaeModeWrite(false, error = "no routing block in config")
    val recs = scanLines(rebuilt, b2.start, b2.end)
    class Chunk(val end: Int, val isRule: Boolean, val isMust: Boolean)
    val chunks = mutableListOf<Chunk>()
    var indent = ""
    var idx = 0
    while (idx < recs.size) {
        val first = recs[idx]
        if (first.blank || first.depthStart != 1) { idx++; continue }
        if (indent.isEmpty()) {
            indent = Regex("^[ \\t]+").find(first.text)?.value ?: ""
        }
        var paren = 0
        val chunkText = StringBuilder()
        var end = first.end
        var j = idx
        while (j < recs.size) {
            val r = recs[j]
            paren += r.parenDelta
            chunkText.append(r.text).append('\n')
            end = r.end
            j++
            if (paren <= 0) {
                if (j < recs.size && recs[j].depthStart > 1 && !recs[j].blank) continue
                break
            }
        }
        val arrow = chunkText.lastIndexOf("->")
        val isRule = arrow >= 0
        val isMust = isRule && isMustAfterArrow(chunkText.substring(arrow + 2))
        chunks += Chunk(end, isRule, isMust)
        idx = j
    }
    if (indent.isEmpty()) indent = "    "
    // 3) insertion point: after the leading must-rule run
    var insertPos = b2.start
    if (insertPos < rebuilt.length && rebuilt[insertPos] == '\n') insertPos++
    var seenOrdinary = false
    for (ch in chunks) {
        if (!ch.isRule) continue
        if (ch.isMust) {
            if (seenOrdinary) {
                return DaeModeWrite(false, error = "must rules are interleaved with ordinary rules; refusing to insert the catch-all")
            }
            insertPos = ch.end
        } else {
            seenOrdinary = true
        }
    }
    val line = indent + "l4proto(tcp, udp) -> " + target + " " + OUR_MARK + "\n"
    val prefix = if (insertPos > 0 && rebuilt[insertPos - 1] != '\n') "\n" else ""
    return DaeModeWrite(true, rebuilt.substring(0, insertPos) + prefix + line + rebuilt.substring(insertPos))
}

/** One rule to insert into the routing block (from-connection rule creation). */
class RoutingInsert(
    val condition: String,
    val target: String,
    /** 'beforeMatched' | 'bottom' | 'top' */
    val position: String = "beforeMatched",
    val matched: String = "",
)

private fun normExpr(s: String): String = s.replace(Regex("\\s+"), "")

/**
 * Insert rules into the routing block, web-panel semantics (HarmonyOS
 * 1.5.25 DaeMode.ets): beforeMatched = right before the rule the
 * connection hit (fallback top), bottom = just before fallback,
 * top = after the leading must-rule run.
 */
fun insertRoutingRules(text: String, inserts: List<RoutingInsert>): DaeModeWrite {
    var cur = text
    for (ins in inserts) {
        val block = routingBlock(cur) ?: return DaeModeWrite(false, error = "no routing block in config")
        val recs = scanLines(cur, block.start, block.end)
        class Chunk(val start: Int, val end: Int, val isRule: Boolean, val isMust: Boolean,
            val isFallback: Boolean, val text: String)
        val chunks = mutableListOf<Chunk>()
        var indent = ""
        var idx = 0
        while (idx < recs.size) {
            val first = recs[idx]
            if (first.blank || first.depthStart != 1) { idx++; continue }
            if (indent.isEmpty()) indent = Regex("^[ \\t]+").find(first.text)?.value ?: ""
            var paren = 0
            val chunkText = StringBuilder()
            var end = first.end
            var j = idx
            while (j < recs.size) {
                val r = recs[j]
                paren += r.parenDelta
                chunkText.append(r.text).append('\n')
                end = r.end
                j++
                if (paren <= 0) {
                    if (j < recs.size && recs[j].depthStart > 1 && !recs[j].blank) continue
                    break
                }
            }
            val arrow = chunkText.lastIndexOf("->")
            val isRule = arrow >= 0
            val isMust = isRule && isMustAfterArrow(chunkText.substring(arrow + 2))
            chunks += Chunk(first.start, end, isRule, isMust,
                Regex("^\\s*fallback\\s*:").containsMatchIn(chunkText), chunkText.toString())
            idx = j
        }
        if (indent.isEmpty()) indent = "    "
        // top = after the leading must run (1.5.30, HarmonyOS 1.5.29).
        // Must rules may also appear later, interleaved with ordinary ones
        // (a common authored layout); that only ends the leading run — it
        // must not refuse the insert, and bottom / beforeMatched never
        // depended on it at all. Later must rules keep their authored
        // position and relative order.
        var topPos = block.start
        if (topPos < cur.length && cur[topPos] == '\n') topPos++
        for (ch in chunks) {
            if (!ch.isRule) continue
            if (!ch.isMust) break
            topPos = ch.end
        }
        var insertPos = topPos
        if (ins.position == "bottom") {
            insertPos = chunks.firstOrNull { it.isFallback }?.start ?: block.end
        } else if (ins.position == "beforeMatched" && ins.matched.isNotBlank()) {
            val want = normExpr(ins.matched)
            for (ch in chunks) {
                if (!ch.isRule) continue
                val arrow = ch.text.lastIndexOf("->")
                val cond = if (arrow >= 0) ch.text.substring(0, arrow) else ch.text
                if (normExpr(cond).contains(want) || want.contains(normExpr(cond))) {
                    insertPos = ch.start
                    break
                }
            }
        }
        val line = indent + ins.condition + " -> " + ins.target + "\n"
        val prefix = if (insertPos > 0 && cur[insertPos - 1] != '\n') "\n" else ""
        cur = cur.substring(0, insertPos) + prefix + line + cur.substring(insertPos)
    }
    return DaeModeWrite(true, cur)
}

/** First ordinary rule text + fallback line, for insert-position hints. */
class RoutingSummary(val firstRule: String = "", val fallback: String = "")

fun routingSummary(text: String): RoutingSummary {
    val block = routingBlock(text) ?: return RoutingSummary()
    var first = ""
    var fallback = ""
    for (rec in scanLines(text, block.start, block.end)) {
        if (rec.blank || rec.depthStart != 1) continue
        val line = rec.text.trim()
        if (Regex("^fallback\\s*:").containsMatchIn(line)) {
            fallback = line
            continue
        }
        if (first.isEmpty() && rec.hasArrow) first = line
    }
    return RoutingSummary(first, fallback)
}
