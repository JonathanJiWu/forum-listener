package app.forumlistener.digest.thread

import java.text.Normalizer
import java.util.Locale

// markdown.py's domain_of(): the host of a link, as urllib.parse.urlsplit(url).hostname finds it (Python
// 3.13), without "www.". Python's urlsplit refuses some netlocs with a ValueError (unbalanced brackets, a
// bracketed host that is no IPv6 address, characters that NFKC turns into URL delimiters); the domain is
// then "link".

private class UrlValueError(message: String) : Exception(message)

/** The domain of a link ("example.com" for https://www.example.com/a), or "link". */
fun domainOf(url: String): String {
    val host = try {
        pyLower(urlHostname(if ("://" in url) url else "https://$url") ?: "")
    } catch (e: UrlValueError) {
        return "link"
    }
    return if (host.startsWith("www.")) host.substring(4) else host.ifEmpty { "link" }
}

/**
 * str.lower(): each character's full lower case (U+0130 becomes "i" and U+0307). A capital sigma becomes a
 * final sigma by Python's rule (skipping case-ignorable characters), not by the word boundaries that Java's
 * lowercase() uses.
 */
internal fun pyLower(text: String): String {
    if (text.all { it < '\u0080' }) return text.lowercase(Locale.ROOT)
    val out = StringBuilder(text.length)
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        when (cp) {
            0x130 -> out.append("i\u0307") // the only character whose lower case is two
            0x3a3 -> out.append(if (isFinalSigma(text, i)) '\u03c2' else '\u03c3')
            else -> out.appendCodePoint(Character.toLowerCase(cp))
        }
        i += Character.charCount(cp)
    }
    return out.toString()
}

/** CPython's handle_capital_sigma(): \p{cased}\p{case-ignorable}* U+03A3 !(\p{case-ignorable}* \p{cased}). */
private fun isFinalSigma(text: String, index: Int): Boolean {
    var j = index
    var before = -1
    while (j > 0) {
        before = text.codePointBefore(j)
        j -= Character.charCount(before)
        if (!isCaseIgnorable(before)) break
        before = -1
    }
    if (before == -1 || !isCased(before)) return false
    j = index + 1
    while (j < text.length) {
        val after = text.codePointAt(j)
        if (!isCaseIgnorable(after)) return !isCased(after)
        j += Character.charCount(after)
    }
    return true
}

/** The Unicode Cased property: lower case, upper case (both with their Other_ characters) or title case. */
private fun isCased(cp: Int): Boolean = Character.isLowerCase(cp) || Character.isUpperCase(cp) || Character.isTitleCase(cp)

/** Case_Ignorable: Mn, Me, Cf, Lm, Sk, and Word_Break MidLetter, MidNumLet or Single_Quote. */
private fun isCaseIgnorable(cp: Int): Boolean = when (Character.getType(cp).toByte()) {
    Character.NON_SPACING_MARK, Character.ENCLOSING_MARK, Character.FORMAT, Character.MODIFIER_LETTER,
    Character.MODIFIER_SYMBOL -> true
    else -> cp in WORD_BREAK_MID
}

private val WORD_BREAK_MID = setOf(
    0x27, 0x2e, 0x3a, 0xb7, 0x387, 0x55f, 0x5f4, 0x2018, 0x2019, 0x2024, 0x2027, 0xfe13, 0xfe52, 0xfe55, 0xff07,
    0xff0e, 0xff1a,
)

private const val SCHEME_CHARS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789+-."

/** urlsplit(url).hostname (lower case, except an IPv6 zone after "%"). */
private fun urlHostname(input: String): String? {
    var url = input.trimStart { it <= ' ' } // _WHATWG_C0_CONTROL_OR_SPACE
    url = url.replace("\t", "").replace("\r", "").replace("\n", "")
    val colon = url.indexOf(':')
    if (colon > 0 && url[0].isAsciiLetter() && url.substring(0, colon).all { it in SCHEME_CHARS }) {
        url = url.substring(colon + 1)
    }
    var netloc = ""
    if (url.startsWith("//")) {
        var delim = url.length
        for (c in "/?#") {
            val at = url.indexOf(c, 2)
            if (at >= 0) delim = minOf(delim, at)
        }
        netloc = url.substring(2, delim)
        if (('[' in netloc) != (']' in netloc)) throw UrlValueError("Invalid IPv6 URL")
        if ('[' in netloc && ']' in netloc) checkBracketedNetloc(netloc)
    }
    checkNetloc(netloc)
    // SplitResult.hostname
    val hostinfo = netloc.substringAfterLast('@')
    val hostname = if ('[' in hostinfo) {
        hostinfo.substringAfter('[').substringBefore(']')
    } else {
        hostinfo.substringBefore(':')
    }
    if (hostname.isEmpty()) return null
    val percent = hostname.indexOf('%')
    return if (percent < 0) pyLower(hostname) else pyLower(hostname.substring(0, percent)) + hostname.substring(percent)
}

private fun Char.isAsciiLetter(): Boolean = this in 'a'..'z' || this in 'A'..'Z'

private fun checkBracketedNetloc(netloc: String) {
    val hostAndPort = netloc.substringAfterLast('@')
    val open = hostAndPort.indexOf('[')
    val hostname = if (open >= 0) {
        if (open > 0) throw UrlValueError("Invalid IPv6 URL") // nothing may come before the bracket
        val bracketed = hostAndPort.substring(open + 1)
        val close = bracketed.indexOf(']')
        val port = if (close >= 0) bracketed.substring(close + 1) else ""
        if (port.isNotEmpty() && !port.startsWith(":")) throw UrlValueError("Invalid IPv6 URL")
        if (close >= 0) bracketed.substring(0, close) else bracketed
    } else {
        hostAndPort.substringBefore(':')
    }
    checkBracketedHost(hostname)
}

private val IPV_FUTURE = Regex("[vV][a-fA-F0-9]+\\.(?s:.)+")

private fun checkBracketedHost(hostname: String) {
    if (hostname.startsWith("v") || hostname.startsWith("V")) {
        if (!IPV_FUTURE.matches(hostname)) throw UrlValueError("IPvFuture address is invalid")
    } else {
        // ipaddress.ip_address(): an IPv4 address is refused in brackets, and so is anything else but IPv6.
        if (isIpv4(hostname)) throw UrlValueError("An IPv4 address cannot be in brackets")
        if (!isIpv6(hostname)) throw UrlValueError("'$hostname' does not appear to be an IPv4 or IPv6 address")
    }
}

/** _checknetloc(): characters that NFKC normalization turns into URL delimiters are refused. */
private fun checkNetloc(netloc: String) {
    if (netloc.isEmpty() || netloc.all { it.code < 128 }) return
    val n = netloc.replace("@", "").replace(":", "").replace("#", "").replace("?", "")
    val normalized = Normalizer.normalize(n, Normalizer.Form.NFKC)
    if (n == normalized) return
    for (c in "/?#@:") {
        if (c in normalized) throw UrlValueError("netloc '$netloc' contains invalid characters under NFKC normalization")
    }
}

// ipaddress.IPv4Address / IPv6Address parsing of a string.
private fun isIpv4(text: String): Boolean {
    if (text.isEmpty() || '/' in text) return false
    val octets = text.split('.')
    if (octets.size != 4) return false
    return octets.all { octet ->
        octet.isNotEmpty() && octet.all { it in '0'..'9' } && octet.length <= 3 &&
            (octet == "0" || octet[0] != '0') && octet.toInt() <= 255
    }
}

private const val HEXTETS = 8

private fun isIpv6(text: String): Boolean {
    if ('/' in text) return false
    var address = text
    val percent = text.indexOf('%')
    if (percent >= 0) {
        val scope = text.substring(percent + 1)
        if (scope.isEmpty() || '%' in scope) return false
        address = text.substring(0, percent)
    }
    if (address.isEmpty() || address.codePointCount(0, address.length) > 45) return false
    val parts = address.split(':', limit = HEXTETS + 2).toMutableList()
    if (parts.size < 3) return false
    if ('.' in parts.last()) {
        if (!isIpv4(parts.removeAt(parts.size - 1))) return false
        parts.add("0")
        parts.add("0")
    }
    if (parts.size > HEXTETS + 1) return false
    var skipIndex = -1
    for (i in 1 until parts.size - 1) {
        if (parts[i].isEmpty()) {
            if (skipIndex >= 0) return false
            skipIndex = i
        }
    }
    val hi: Int
    val lo: Int
    if (skipIndex >= 0) {
        var partsHi = skipIndex
        var partsLo = parts.size - skipIndex - 1
        if (parts[0].isEmpty()) {
            partsHi--
            if (partsHi != 0) return false
        }
        if (parts.last().isEmpty()) {
            partsLo--
            if (partsLo != 0) return false
        }
        if (HEXTETS - (partsHi + partsLo) < 1) return false
        hi = partsHi
        lo = partsLo
    } else {
        if (parts.size != HEXTETS || parts[0].isEmpty() || parts.last().isEmpty()) return false
        hi = parts.size
        lo = 0
    }
    val hextets = parts.subList(0, hi) + parts.subList(parts.size - lo, parts.size)
    return hextets.all { h -> h.isNotEmpty() && h.length <= 4 && h.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' } }
}
