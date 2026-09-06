package com.chiking.jdownloader

/**
 * Undoes the escaping that inline JSON blobs carry when they are embedded in a
 * page (or nested inside another JSON string). Shared by the Facebook and
 * Instagram scrapers and by the YouTube visitor-token lookup.
 */
internal fun unescapeJson(s: String): String {
    var out = s.replace("\\/", "/").replace("\\\\", "\\")
    out = Regex("\\\\u([0-9a-fA-F]{4})").replace(out) {
        it.groupValues[1].toInt(16).toChar().toString()
    }
    return out
}
