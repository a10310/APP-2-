package com.example.hetranslator

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.Executors
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity() {

    private data class InstalledAppItem(
        val label: String,
        val packageName: String,
        val sourceDir: String
    )

    private lateinit var btnPickInstalledApp: Button
    private lateinit var btnPickFile: Button
    private lateinit var inputSource: EditText
    private lateinit var inputChunkSize: EditText
    private lateinit var previewOutput: EditText
    private lateinit var tvMapStatus: TextView
    private lateinit var tvChunkInfo: TextView
    private lateinit var tvImportStatus: TextView

    private val entries = mutableListOf<StringEntry>()
    private var currentChunk = 0
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private val openFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            loadFromUri(uri)
        } else {
            toast("לא נבחר קובץ")
        }
    }

    private val exportXmlLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("text/xml")) { uri: Uri? ->
        if (uri != null) {
            writeTextToUri(uri, TranslationEngine.exportStringsXml(entries))
        }
    }

    private val exportJsonLauncher = registerForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        if (uri != null) {
            writeTextToUri(uri, TranslationEngine.exportBundleJson(entries))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        btnPickInstalledApp = findViewById(R.id.btnPickInstalledApp)
        btnPickFile = findViewById(R.id.btnPickFile)
        inputSource = findViewById(R.id.inputSource)
        inputChunkSize = findViewById(R.id.inputChunkSize)
        previewOutput = findViewById(R.id.previewOutput)
        tvMapStatus = findViewById(R.id.tvMapStatus)
        tvChunkInfo = findViewById(R.id.tvChunkInfo)
        tvImportStatus = findViewById(R.id.tvImportStatus)

        btnPickInstalledApp.setOnClickListener {
            showInstalledAppsPicker()
        }

        btnPickFile.setOnClickListener {
            openFileLauncher.launch(arrayOf("*/*"))
        }

        findViewById<Button>(R.id.btnParsePaste).setOnClickListener {
            val raw = inputSource.text.toString()
            val result = TranslationEngine.extractFromPlainOrXml(raw)
            setEntries(result)
            toast(result.note)
        }

        findViewById<Button>(R.id.btnPrevChunk).setOnClickListener {
            if (entries.isEmpty()) return@setOnClickListener
            currentChunk = max(0, currentChunk - 1)
            updateChunkUi()
            previewOutput.setText(TranslationEngine.buildMarkedBlock(currentChunkEntries()))
        }

        findViewById<Button>(R.id.btnNextChunk).setOnClickListener {
            val totalChunks = totalChunkCount()
            if (totalChunks == 0) return@setOnClickListener
            currentChunk = min(totalChunks - 1, currentChunk + 1)
            updateChunkUi()
            previewOutput.setText(TranslationEngine.buildMarkedBlock(currentChunkEntries()))
        }

        findViewById<Button>(R.id.btnCopyChunk).setOnClickListener {
            copyCurrentChunk()
        }

        findViewById<Button>(R.id.btnOpenTranslate).setOnClickListener {
            if (entries.isEmpty()) {
                toast("טען קובץ או חלץ מחרוזות לפני פתיחת התרגום")
                return@setOnClickListener
            }
            copyCurrentChunk()
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://translate.google.com/?sl=auto&tl=iw"))
            try {
                startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                toast("לא נמצא דפדפן לפתיחת גוגל תרגום")
            }
        }

        findViewById<Button>(R.id.btnImportClipboard).setOnClickListener {
            importFromClipboard()
        }

        findViewById<Button>(R.id.btnExportXml).setOnClickListener {
            if (entries.isEmpty()) {
                toast("אין מחרוזות לייצוא")
                return@setOnClickListener
            }
            exportXmlLauncher.launch("strings_he.xml")
        }

        findViewById<Button>(R.id.btnExportJson).setOnClickListener {
            if (entries.isEmpty()) {
                toast("אין מחרוזות לייצוא")
                return@setOnClickListener
            }
            exportJsonLauncher.launch("translated_bundle.json")
        }

        findViewById<Button>(R.id.btnClearAll).setOnClickListener {
            entries.clear()
            currentChunk = 0
            inputSource.setText("")
            previewOutput.setText("")
            tvMapStatus.text = "טרם נטענו מחרוזות."
            tvChunkInfo.text = "מנה: 0 / 0"
            tvImportStatus.text = ""
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        ioExecutor.shutdownNow()
    }

    private fun showInstalledAppsPicker() {
        btnPickInstalledApp.isEnabled = false
        tvMapStatus.text = "סורק אפליקציות מותקנות במכשיר..."

        ioExecutor.execute {
            val pm = packageManager
            val apps: List<InstalledAppItem> = try {
                val installed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getInstalledApplications(0)
                }

                installed
                    .asSequence()
                    .filter { it.packageName != packageName }
                    .filter { it.sourceDir != null && File(it.sourceDir).canRead() }
                    .filter { info ->
                        val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
                        val isUpdatedSystem = (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
                        !isSystem || isUpdatedSystem
                    }
                    .map { info ->
                        val label = try {
                            pm.getApplicationLabel(info).toString()
                        } catch (_: Exception) {
                            info.packageName
                        }
                        InstalledAppItem(label, info.packageName, info.sourceDir)
                    }
                    .sortedBy { it.label.lowercase() }
                    .toList()
            } catch (_: Throwable) {
                emptyList()
            }

            runOnUiThread {
                btnPickInstalledApp.isEnabled = true
                if (apps.isEmpty()) {
                    tvMapStatus.text = "לא נמצאו אפליקציות מותקנות שניתן לקרוא."
                    toast("לא נמצאו אפליקציות זמינות לקריאה")
                    return@runOnUiThread
                }

                val labels = apps.map { "${it.label}\n${it.packageName}" }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("בחר אפליקציה מותקנת (${apps.size})")
                    .setItems(labels) { _, which ->
                        loadFromInstalledApp(apps[which])
                    }
                    .setNegativeButton("ביטול", null)
                    .show()
            }
        }
    }

    private fun loadFromInstalledApp(app: InstalledAppItem) {
        val displayName = "${app.label}.apk"
        setLoadBusy(true, "טוען ומנתח את ${app.label} (${app.packageName})...")

        ioExecutor.execute {
            val result: LoadResult = try {
                val apkFile = File(app.sourceDir)
                BufferedInputStream(FileInputStream(apkFile)).use { stream ->
                    TranslationEngine.extractFromZipOrApk(stream, displayName)
                }
            } catch (t: Throwable) {
                LoadResult(emptyList(), "שגיאה בקריאת האפליקציה ${app.label}: ${t.message ?: t.javaClass.simpleName}")
            }

            runOnUiThread {
                setLoadBusy(false, null)
                setEntries(result)
                toast(
                    if (result.entries.isNotEmpty()) {
                        "נטענו ${result.entries.size} מחרוזות מתוך ${app.label}"
                    } else {
                        result.note
                    }
                )
            }
        }
    }

    private fun loadFromUri(uri: Uri) {
        val fileName = resolveFileName(uri)
        val mime = contentResolver.getType(uri)?.lowercase().orEmpty()
        setLoadBusy(true, "טוען ומנתח את הקובץ $fileName...")

        ioExecutor.execute {
            var pastePreview: String? = null
            val result: LoadResult = try {
                val lower = fileName.lowercase()
                val rawStream = contentResolver.openInputStream(uri)
                if (rawStream == null) {
                    LoadResult(emptyList(), "לא ניתן לפתוח את הקובץ $fileName.")
                } else {
                    BufferedInputStream(rawStream).use { stream ->
                        stream.mark(8)
                        val header = ByteArray(4)
                        val readHeader = stream.read(header)
                        stream.reset()

                        val looksLikeZip = (readHeader == 4 && TranslationEngine.isZipHeader(header)) ||
                            lower.endsWith(".apk") ||
                            lower.endsWith(".zip") ||
                            mime == "application/vnd.android.package-archive" ||
                            mime == "application/zip"

                        if (looksLikeZip) {
                            TranslationEngine.extractFromZipOrApk(stream, fileName)
                        } else {
                            val bytes = readStreamCapped(stream, 2 * 1024 * 1024)
                            if (bytes == null) {
                                LoadResult(emptyList(), "הקובץ גדול מדי לקריאה כטקסט (מעל 2MB).")
                            } else {
                                val content = String(bytes, Charsets.UTF_8)
                                pastePreview = content.take(4000)
                                TranslationEngine.extractFromPlainOrXml(content, fileName)
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                LoadResult(emptyList(), "שגיאה בקריאת הקובץ $fileName: ${t.message ?: t.javaClass.simpleName}")
            }

            runOnUiThread {
                setLoadBusy(false, null)
                if (pastePreview != null) {
                    inputSource.setText(pastePreview)
                }
                setEntries(result)
                toast(
                    if (result.entries.isNotEmpty()) {
                        "נטענו ${result.entries.size} מחרוזות מתוך $fileName"
                    } else {
                        result.note
                    }
                )
            }
        }
    }

    private fun setLoadBusy(busy: Boolean, statusText: String?) {
        btnPickInstalledApp.isEnabled = !busy
        btnPickFile.isEnabled = !busy
        if (busy && statusText != null) {
            tvMapStatus.text = statusText
            tvImportStatus.text = ""
        }
    }

    private fun readStreamCapped(stream: BufferedInputStream, maxBytes: Int): ByteArray? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun setEntries(result: LoadResult) {
        entries.clear()
        entries.addAll(result.entries)
        currentChunk = 0
        tvMapStatus.text = result.note
        tvImportStatus.text = ""
        updateChunkUi()
        if (entries.isNotEmpty()) {
            previewOutput.setText(TranslationEngine.buildMarkedBlock(currentChunkEntries()))
        } else {
            previewOutput.setText("")
        }
    }

    private fun chunkSize(): Int {
        val parsed = inputChunkSize.text.toString().toIntOrNull() ?: 50
        return parsed.coerceIn(5, 500)
    }

    private fun totalChunkCount(): Int {
        if (entries.isEmpty()) return 0
        return ceil(entries.size.toDouble() / chunkSize().toDouble()).toInt()
    }

    private fun currentChunkEntries(): List<StringEntry> {
        if (entries.isEmpty()) return emptyList()
        val size = chunkSize()
        val start = currentChunk * size
        val end = min(entries.size, start + size)
        return if (start < end) entries.subList(start, end) else emptyList()
    }

    private fun updateChunkUi() {
        val total = totalChunkCount()
        if (total == 0) {
            tvChunkInfo.text = "מנה: 0 / 0"
            return
        }
        val slice = currentChunkEntries()
        val first = slice.firstOrNull()?.index ?: 0
        val last = slice.lastOrNull()?.index ?: 0
        tvChunkInfo.text = "מנה: ${currentChunk + 1} / $total (מחרוזות $first–$last מתוך ${entries.size})"
    }

    private fun copyCurrentChunk() {
        val slice = currentChunkEntries()
        if (slice.isEmpty()) {
            toast("טען קובץ או חלץ מחרוזות קודם")
            return
        }
        val block = TranslationEngine.buildMarkedBlock(slice)
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("he-translator-chunk", block))
        previewOutput.setText(block)
        toast("הועתקו ${slice.size} מחרוזות מסומנות ללוח")
    }

    private fun importFromClipboard() {
        if (entries.isEmpty()) {
            toast("אין מפת מחרוזות טעונה — טען קובץ קודם")
            return
        }
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val text = clipboard.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        if (text.isBlank()) {
            toast("הלוח ריק")
            return
        }
        val res = TranslationEngine.applyTranslatedClipboard(entries, text)
        if (res.matchedCount == 0) {
            tvImportStatus.text = "לא זוהו סימוני [[STR_0001]] בטקסט שבלוח. ודא שהדבקת את התרגום כולל הסימונים."
            toast("לא זוהו סימוני תרגום בלוח")
            return
        }
        tvImportStatus.text = "פוענחו ונשמרו ${res.matchedCount} מחרוזות. חסרות עדיין: ${res.missingCount}."
        previewOutput.setText(TranslationEngine.exportStringsXml(entries))
        toast("יובאו ${res.matchedCount} מחרוזות")
    }

    private fun resolveFileName(uri: Uri): String {
        try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0 && cursor.moveToFirst()) {
                    return cursor.getString(nameIndex) ?: "file"
                }
            }
        } catch (_: Exception) {
            // Fall back to URI segment below.
        }
        return uri.lastPathSegment ?: "file"
    }

    private fun writeTextToUri(uri: Uri, content: String) {
        try {
            contentResolver.openOutputStream(uri)?.bufferedWriter(Charsets.UTF_8)?.use { it.write(content) }
            toast("הקובץ נשמר בהצלחה")
        } catch (e: Exception) {
            toast("שגיאה בשמירת הקובץ: ${e.message}")
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }
}
