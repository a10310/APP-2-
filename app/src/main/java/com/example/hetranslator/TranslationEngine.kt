package com.example.hetranslator

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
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

    private const val MAX_TEXT_ENTRY_BYTES = 2 * 1024 * 1024
    private const val MAX_ARSC_BYTES = 16 * 1024 * 1024
    private const val MAX_ARSC_STRINGS = 20000

    private val stringTagRegex = Regex("""<string\b([^>]*)>([\s\S]*?)</string>""")
    private val nameAttrRegex = Regex("""name\s*=\s*"([^"]+)""")
    private val nonTranslatableRegex = Regex("""translatable\s*=\s*"false""")
    private val itemTagRegex = Regex("""<item\b([^>]*)>([\s\S]*?)</item>""")

    // Tolerates whitespace or bracket variations that Google Translate occasionally inserts.
    private val markerRegex = Regex("""\[\[\s*\[\s*STR[\s_\-]*(\d{1,6})\s*\]\s*\]""", RegexOption.IGNORE_CASE)

    fun isZipHeader(header: ByteArray): Boolean {
        return header.size >= 4 &&
            header[0] == 0x50.toByte() &&
            header[1] == 0x4B.toByte() &&
            ((header[2] == 0x03.toByte() && header[3] == 0x04.toByte()) ||
                (header[2] == 0x05.toByte() && header[3] == 0x06.toByte()) ||
                (header[2] == 0x07.toByte() && header[3] == 0x08.toByte()))
    }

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
        var arscBytes: ByteArray? = null
        var textFilesScanned = 0

        ZipInputStream(inputStream).use { zis ->
            var zipEntry = zis.nextEntry
            while (zipEntry != null) {
                val name = zipEntry.name
                if (!zipEntry.isDirectory) {
                    if (name == "resources.arsc") {
                        sawBinaryArsc = true
                        arscBytes = readBoundedBytes(zis, MAX_ARSC_BYTES)
                    } else if (isSupportedTextEntry(name)) {
                        val rawBytes = readBoundedBytes(zis, MAX_TEXT_ENTRY_BYTES)
                        if (rawBytes != null) {
                            val content = String(rawBytes, Charsets.UTF_8)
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
                }
                zis.closeEntry()
                zipEntry = zis.nextEntry
            }
        }

        // If this is a compiled APK without plain strings.xml, extract strings directly from resources.arsc.
        if (entries.isEmpty() && arscBytes != null) {
            val arscEntries = extractStringsFromArsc(arscBytes!!, nextIndex)
            if (arscEntries.isNotEmpty()) {
                entries.addAll(arscEntries)
                return LoadResult(
                    entries,
                    "חולצו ${entries.size} מחרוזות ישירות מתוך resources.arsc ב-$fileName (APK מקומפל). " +
                        "ליישום מלא בתוך APK חתום נדרש apktool במחשב."
                )
            }
        }

        val note = when {
            entries.isNotEmpty() ->
                "נמצאו ${entries.size} מחרוזות ב-$textFilesScanned קבצים מתוך $fileName."
            sawBinaryArsc ->
                "זוהה קובץ resources.arsc מקומפל ב-$fileName אך לא נמצאו בו מחרוזות קריאות."
            else ->
                "לא נמצאו מחרוזות טקסט (XML/JSON/TXT) בתוך $fileName."
        }

        return LoadResult(entries, note)
    }

    fun extractStringsFromArsc(bytes: ByteArray, startIndex: Int = 1): List<StringEntry> {
        if (bytes.size < 12) return emptyList()
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val tableType = buf.getShort(0).toInt() and 0xFFFF
        val tableHeaderSize = buf.getShort(2).toInt() and 0xFFFF
        if (tableType != 0x0002 || tableHeaderSize < 12 || tableHeaderSize > bytes.size) {
            return emptyList()
        }

        var offset = tableHeaderSize
        while (offset + 8 <= bytes.size) {
            val chunkType = buf.getShort(offset).toInt() and 0xFFFF
            val chunkHeaderSize = buf.getShort(offset + 2).toInt() and 0xFFFF
            val chunkSize = buf.getInt(offset + 4)
            if (chunkSize <= 0 || offset.toLong() + chunkSize.toLong() > bytes.size.toLong()) {
                break
            }

            if (chunkType == 0x0001 && chunkHeaderSize >= 28) {
                return readStringPool(bytes, buf, offset, chunkHeaderSize, chunkSize, startIndex)
            }
            offset += chunkSize
        }

        return emptyList()
    }

    private fun readStringPool(
        bytes: ByteArray,
        buf: ByteBuffer,
        chunkOffset: Int,
        chunkHeaderSize: Int,
        chunkSize: Int,
        startIndex: Int
    ): List<StringEntry> {
        val stringCount = buf.getInt(chunkOffset + 8)
        val flags = buf.getInt(chunkOffset + 16)
        val stringsStart = buf.getInt(chunkOffset + 20)
        if (stringCount <= 0 || stringsStart < chunkHeaderSize) return emptyList()

        val chunkEnd = (chunkOffset.toLong() + chunkSize.toLong()).coerceAtMost(bytes.size.toLong()).toInt()
        val offsetsStart = chunkOffset + chunkHeaderSize
        val dataStart = chunkOffset + stringsStart
        if (offsetsStart.toLong() + stringCount.toLong() * 4L > chunkEnd.toLong() || dataStart >= chunkEnd) {
            return emptyList()
        }

        val isUtf8 = (flags and (1 shl 8)) != 0
        val seen = HashSet<String>()
        val result = mutableListOf<StringEntry>()
        var nextIndex = startIndex

        for (i in 0 until stringCount) {
            if (result.size >= MAX_ARSC_STRINGS) break
            val relOffset = buf.getInt(offsetsStart + i * 4)
            if (relOffset < 0) continue
            val strPos = dataStart + relOffset
            if (strPos < dataStart || strPos >= chunkEnd) continue

            val decoded = if (isUtf8) {
                decodeUtf8PoolString(bytes, strPos, chunkEnd)
            } else {
                decodeUtf16PoolString(bytes, strPos, chunkEnd)
            } ?: continue

            val cleaned = decoded.trim()
            if (isReadableAppString(cleaned) && seen.add(cleaned)) {
                result.add(StringEntry(nextIndex, "resources.arsc", "arsc_$i", cleaned))
                nextIndex++
            }
        }

        return result
    }

    private fun decodeUtf8PoolString(data: ByteArray, start: Int, limit: Int): String? {
        val posRef = intArrayOf(start)
        val utf16Len = readUtf8Length(data, posRef, limit)
        if (utf16Len < 0) return null
        val byteLen = readUtf8Length(data, posRef, limit)
        if (byteLen < 0 || posRef[0] + byteLen > limit) return null
        return String(data, posRef[0], byteLen, Charsets.UTF_8)
    }

    private fun readUtf8Length(data: ByteArray, posRef: IntArray, limit: Int): Int {
        val pos = posRef[0]
        if (pos >= limit) return -1
        val first = data[pos].toInt() and 0xFF
        if ((first and 0x80) != 0) {
            if (pos + 1 >= limit) return -1
            val second = data[pos + 1].toInt() and 0xFF
            posRef[0] = pos + 2
            return ((first and 0x7F) shl 8) or second
        }
        posRef[0] = pos + 1
        return first
    }

    private fun decodeUtf16PoolString(data: ByteArray, start: Int, limit: Int): String? {
        val posRef = intArrayOf(start)
        val charLen = readUtf16Length(data, posRef, limit)
        val byteLen = charLen * 2
        if (charLen < 0 || posRef[0] + byteLen > limit) return null
        return String(data, posRef[0], byteLen, Charsets.UTF_16LE)
    }

    private fun readUtf16Length(data: ByteArray, posRef: IntArray, limit: Int): Int {
        val pos = posRef[0]
        if (pos + 1 >= limit) return -1
        val first = (data[pos].toInt() and 0xFF) or ((data[pos + 1].toInt() and 0xFF) shl 8)
        if ((first and 0x8000) != 0) {
            if (pos + 3 >= limit) return -1
            val second = (data[pos + 2].toInt() and 0xFF) or ((data[pos + 3].toInt() and 0xFF) shl 8)
            posRef[0] = pos + 4
            return ((first and 0x7FFF) shl 16) or second
        }
        posRef[0] = pos + 2
        return first
    }

    private fun isReadableAppString(text: String): Boolean {
        if (text.length < 2 || text.length > 500) return false
        if (text.any { it == '\u0000' }) return false
        val lower = text.lowercase()
        if (lower.startsWith("res/") ||
            lower.startsWith("assets/") ||
            lower.startsWith("meta-inf/") ||
            lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.startsWith("android.") ||
            lower.startsWith("androidx.") ||
            lower.startsWith("com.") ||
            lower.startsWith("org.") ||
            lower.startsWith("m12") ||
            lower.startsWith("m0,")
        ) {
            return false
        }
        val ignoredExtensions = listOf(
            ".png", ".jpg", ".jpeg", ".webp", ".gif", ".xml", ".ttf",
            ".otf", ".so", ".dex", ".json", ".mp3", ".wav", ".ogg", ".svg"
        )
        if (ignoredExtensions.any { lower.endsWith(it) }) return false
        if (text.none { it.isLetter() }) return false
        return true
    }

    private fun readBoundedBytes(stream: InputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(8192)
        var total = 0
        while (true) {
            val read = stream.read(buffer)
            if (read <= 0) break
            total += read
            if (total > maxBytes) return null
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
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
