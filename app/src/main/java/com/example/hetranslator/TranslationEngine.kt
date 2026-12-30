package com.example.hetranslator

import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.util.zip.ZipInputStream

data class StringEntry(
    val index: Int,
    val entryName: String,
    val key: String,
    val original: String,
    var translated: String? = null
) {
    fun marker(): String = "[[STR_${index.toString().padStart(4, '0')}]]"
}

data class LoadResult(
    val entries: List<StringEntry>,
    val note: String
)

data class ImportResult(
    val matchedCount: Int,
    val missingCount: Int
)

object TranslationEngine {

    private val stringTagRegex = Regex("""<string\b([^>]*)>([\s\S]*?)</string>""")
    private val nameAttrRegex = Regex("""name\s*=\s*"([^"]+)"""")
    private val nonTranslatableRegex = Regex("""translatable\s*=\s*"false"""")
    private val itemTagRegex = Regex("""<item\b([^>]*)>([\s\S]*?)</item>""")

    // Tolerates whitespace or bracket variations that Google Translate occasionally inserts.
    private val markerRegex = Regex("""\[\s*\[\s*STR[\s_\-]*(\d{1,6})\s*\]\s*\]""", RegexOption.IGNORE_CASE)

    fun extractFromXmlText(entryName: String, content: String, startIndex: Int = 1): List<StringEntry> {
        val list = mutableListOf<StringEntry>()
        var nextIndex = startIndex

        stringTagRegex.findAll(content).forEach { match ->
            val attrs = match.groupValues[1]
            val body = match.groupValues[2]
            if (!nonTranslatableRegex.containsMatchIn(attrs) && body.trim().isNotEmpty()) {
                val key = nameAttrRegex.find(attrs)?.groupValues?.get(1) ?: "str_$nextIndex"
                list.add(StringEntry(nextIndex, entryName, key, unescapeXml(body)))
                nextIndex++
            }
        }

        if (list.isEmpty()) {
            itemTagRegex.findAll(content).forEach { match ->
                val attrs = match.groupValues[1]
                val body = match.groupValues[2]
                if (!nonTranslatableRegex.containsMatchIn(attrs) && body.trim().isNotEmpty()) {
                    list.add(StringEntry(nextIndex, entryName, "item_$nextIndex", unescapeXml(body)))
                    nextIndex++
                }
            }
        }

        return list
    }

    fun extractFromPlainOrXml(content: String, entryName: String = "strings.xml"): LoadResult {
        val trimmed = content.trim()
        if (trimmed.isEmpty()) {
            return LoadResult(emptyList(), "הקובץ או הטקסט ריקים.")
        }

        if (trimmed.contains("<string") || trimmed.contains("<item")) {
            val entries = extractFromXmlText(entryName, trimmed)
            return LoadResult(entries, "חולצו ${entries.size} מחרוזות XML מתוך $entryName.")
        }

        if (trimmed.startsWith("{")) {
            return try {
                val obj = JSONObject(trimmed)
                val entries = mutableListOf<StringEntry>()
                var idx = 1
                obj.keys().forEach { key ->
                    val value = obj.optString(key, "")
                    if (value.isNotBlank()) {
                        entries.add(StringEntry(idx, entryName, key, value))
                        idx++
                    }
                }
                LoadResult(entries, "חולצו ${entries.size} מפתחות JSON מתוך $entryName.")
            } catch (_: Exception) {
                extractLines(trimmed, entryName)
            }
        }

        return extractLines(trimmed, entryName)
    }

    private fun extractLines(text: String, entryName: String): LoadResult {
        val entries = mutableListOf<StringEntry>()
        var idx = 1
        text.lines().forEachIndexed { lineNo, line ->
            val value = line.trim()
            if (value.isNotEmpty()) {
                entries.add(StringEntry(idx, entryName, "line_${lineNo + 1}", value))
                idx++
            }
        }
        return LoadResult(entries, "חולצו ${entries.size} שורות טקסט מתוך $entryName.")
    }

    fun extractFromZipOrApk(inputStream: InputStream, fileName: String): LoadResult {
        val entries = mutableListOf<StringEntry>()
        var nextIndex = 1
        var sawBinaryArsc = false
        var textFilesScanned = 0

        ZipInputStream(inputStream).use { zis ->
            var zipEntry = zis.nextEntry
            while (zipEntry != null) {
                val name = zipEntry.name
                if (!zipEntry.isDirectory) {
                    if (name == "resources.arsc") {
                        sawBinaryArsc = true
                    } else if (isSupportedTextEntry(name)) {
                        val content = zis.bufferedReader(Charsets.UTF_8).readText()
                        if (!looksBinary(content)) {
                            textFilesScanned++
                            val extracted = if (name.endsWith(".xml", ignoreCase = true)) {
                                extractFromXmlText(name, content, nextIndex)
                            } else {
                                extractFromPlainOrXml(content, name).entries.mapIndexed { offset, item ->
                                    item.copy(index = nextIndex + offset)
                                }
                            }
                            entries.addAll(extracted)
                            nextIndex += extracted.size
                        }
                    }
                }
                zis.closeEntry()
                zipEntry = zis.nextEntry
            }
        }

        val note = when {
            entries.isNotEmpty() ->
                "נמצאו ${entries.size} מחרוזות ב-$textFilesScanned קבצים מתוך $fileName."
            sawBinaryArsc ->
                "זוהה קובץ resources.arsc מקומפל בלבד (APK סגור). לחילוץ מלא יש לפתוח עם apktool במחשב ואז לטעון את strings.xml."
            else ->
                "לא נמצאו מחרוזות טקסט (XML/JSON/TXT) בתוך $fileName."
        }

        return LoadResult(entries, note)
    }

    fun buildMarkedBlock(entries: List<StringEntry>): String {
        return entries.joinToString("\n") { entry ->
            "${entry.marker()} ${entry.original.replace("\n", "\\n")}"
        }
    }

    fun applyTranslatedClipboard(entries: MutableList<StringEntry>, clipboardText: String): ImportResult {
        val byIndex = entries.associateBy { it.index }
        val matches = markerRegex.findAll(clipboardText).toList()

        if (matches.isEmpty()) {
            return ImportResult(0, entries.size)
        }

        var matched = 0
        for (i in matches.indices) {
            val match = matches[i]
            val idx = match.groupValues[1].toIntOrNull() ?: continue
            val contentStart = match.range.last + 1
            val contentEnd = if (i + 1 < matches.size) matches[i + 1].range.first else clipboardText.length
            val value = clipboardText.substring(contentStart, contentEnd)
                .trim()
                .replace("\\n", "\n")

            val entry = byIndex[idx]
            if (entry != null && value.isNotEmpty()) {
                entry.translated = value
                matched++
            }
        }

        val missing = entries.count { it.translated.isNullOrBlank() }
        return ImportResult(matched, missing)
    }

    fun exportStringsXml(entries: List<StringEntry>): String {
        val sb = StringBuilder()
        sb.appendLine("""<?xml version="1.0" encoding="utf-8"?>""")
        sb.appendLine("<resources>")
        entries.forEach { entry ->
            val value = entry.translated?.takeIf { it.isNotBlank() } ?: entry.original
            val safeKey = escapeXmlAttr(entry.key)
            val safeVal = escapeXmlText(value)
            sb.appendLine("""    <string name="$safeKey">$safeVal</string>""")
        }
        sb.append("</resources>")
        return sb.toString()
    }

    fun exportBundleJson(entries: List<StringEntry>): String {
        val arr = JSONArray()
        entries.forEach { entry ->
            val obj = JSONObject()
            obj.put("index", entry.index)
            obj.put("marker", entry.marker())
            obj.put("entryName", entry.entryName)
            obj.put("key", entry.key)
            obj.put("original", entry.original)
            obj.put("translated", entry.translated ?: JSONObject.NULL)
            arr.put(obj)
        }
        val root = JSONObject()
        root.put("format", "he-apk-translator-bundle-v1")
        root.put("total", entries.size)
        root.put("translated", entries.count { !it.translated.isNullOrBlank() })
        root.put("items", arr)
        return root.toString(2)
    }

    private fun isSupportedTextEntry(name: String): Boolean {
        val lower = name.lowercase()
        return lower.endsWith("strings.xml") ||
            lower.endsWith(".json") ||
            lower.endsWith(".txt") ||
            (lower.startsWith("assets/") && (lower.endsWith(".xml") || lower.endsWith(".csv")))
    }

    private fun looksBinary(text: String): Boolean {
        val sample = text.take(256)
        return sample.any { it == '\u0000' }
    }

    private fun unescapeXml(text: String): String = text
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&apos;", "'")

    private fun escapeXmlAttr(text: String): String = text
        .replace("&", "&amp;")
        .replace("\"", "&quot;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")

    private fun escapeXmlText(text: String): String = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace(Regex("""(?<!\\)'"""), """\\'""")
}
