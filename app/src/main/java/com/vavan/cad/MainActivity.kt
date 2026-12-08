/*
 * Vavan - 2D CAD (DWG/DXF) Viewer & Measurement Application for Android
 * Copyright (C) 2026 Vavan Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 */
package com.vavan.cad

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.vavan.cad.model.BoundingBox
import com.vavan.cad.model.CadDocument
import com.vavan.cad.model.CadEntity
import com.vavan.cad.model.CadLayer
import com.vavan.cad.model.CadXrefInfo
import com.vavan.cad.model.DrawingUnit
import com.vavan.cad.model.MeasurementRecord
import com.vavan.cad.model.Point2D
import com.vavan.cad.model.SnapPoint
import com.vavan.cad.model.ToolMode
import com.vavan.cad.model.XrefInsertTransform
import com.vavan.cad.parser.CadParserEngine
import com.vavan.cad.parser.LibreDwgAndroidEngine
import com.vavan.cad.ui.CadCanvasView
import com.google.android.material.button.MaterialButton
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.URLDecoder
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

class MainActivity : AppCompatActivity(), CadCanvasView.Listener {

    private lateinit var cadCanvas: CadCanvasView
    private lateinit var tvFileName: TextView
    private lateinit var tvFileMeta: TextView
    private lateinit var tvReadoutTitle: TextView
    private lateinit var tvReadoutSubtitle: TextView
    private lateinit var tvSnapBadge: TextView
    private lateinit var tvCoordinates: TextView
    private lateinit var measureActionRow: LinearLayout

    private lateinit var btnOpenFile: MaterialButton
    private lateinit var btnLayers: MaterialButton
    private lateinit var btnUnits: MaterialButton
    private lateinit var btnShare: MaterialButton

    private lateinit var btnCommitDraft: MaterialButton
    private lateinit var btnUndo: MaterialButton
    private lateinit var btnClear: MaterialButton
    private lateinit var btnHistory: MaterialButton

    private lateinit var btnZoomFit: MaterialButton
    private lateinit var btnToggleOsnap: MaterialButton
    private lateinit var btnToggleGrid: MaterialButton
    private lateinit var btnToggleTheme: MaterialButton

    private lateinit var btnModePan: MaterialButton
    private lateinit var btnModeLength: MaterialButton
    private lateinit var btnModeAngle: MaterialButton
    private lateinit var btnModeArea: MaterialButton

    private lateinit var dwgEngine: LibreDwgAndroidEngine
    private var currentRawBytes: ByteArray? = null
    private var lastOpenedUri: Uri? = null
    private var pendingUriAfterPermission: Uri? = null
    private var pendingOpenPickerAfterPermission: Boolean = false
    private var pendingXrefTarget: CadXrefInfo? = null

    private val openDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            loadDwgFromUri(uri)
        }
    }

    private val getContentLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            loadDwgFromUri(uri)
        }
    }

    private val openXrefDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            loadXrefFromUri(uri, pendingXrefTarget)
        }
    }

    private val getXrefContentLauncher = registerForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            loadXrefFromUri(uri, pendingXrefTarget)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        setupWindowInsets()
        bindViews()
        setupListeners()

        // Initialize embedded GNU LibreDWG (WASM) engine first so WebView pre-warms immediately
        dwgEngine = LibreDwgAndroidEngine(this)

        // Clean up any previously cached DWG directories asynchronously off the UI thread
        Thread {
            runCatching {
                File(filesDir, "imported_dwg").deleteRecursively()
                File(filesDir, "dwg_samples").deleteRecursively()
            }
        }.start()

        // Check if launched via external .dwg / .dxf file intent (ACTION_VIEW or ACTION_SEND from WhatsApp / Files)
        val incomingUri = extractIncomingUri(intent)
        if (incomingUri != null) {
            loadDwgFromUri(incomingUri)
        } else {
            tvFileName.text = "Dosya Seçilmedi"
            tvFileMeta.text = "Dosya yöneticisinden .dwg / .dxf seçmek için 'DWG Aç'a dokunun"
            tvReadoutTitle.text = "DWG / DXF Proje Açın"
            tvReadoutSubtitle.text = "Üstteki 'DWG Aç' butonuna dokunarak dosya yöneticisinden çizim seçebilirsiniz."
        }
    }

    override fun onResume() {
        super.onResume()
        val waitingUri = pendingUriAfterPermission
        if (waitingUri != null && hasLegacyStoragePermission()) {
            pendingUriAfterPermission = null
            loadDwgFromUri(waitingUri)
            return
        }
        if (pendingOpenPickerAfterPermission && hasLegacyStoragePermission()) {
            pendingOpenPickerAfterPermission = false
            launchSystemPicker()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1001 && hasLegacyStoragePermission()) {
            val waitingUri = pendingUriAfterPermission
            if (waitingUri != null) {
                pendingUriAfterPermission = null
                loadDwgFromUri(waitingUri)
            } else if (pendingOpenPickerAfterPermission) {
                pendingOpenPickerAfterPermission = false
                launchSystemPicker()
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractIncomingUri(intent)?.let { uri ->
            loadDwgFromUri(uri)
        }
    }

    private fun hasLegacyStoragePermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            true
        } else {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.READ_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requestLegacyStoragePermission() {
        ActivityCompat.requestPermissions(
            this,
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE),
            1001
        )
    }

    private fun promptStoragePermissionDialog(message: String) {
        AlertDialog.Builder(this)
            .setTitle("📂 Dosya Erişimi İzni")
            .setMessage(message)
            .setPositiveButton("Depolama İzni Ver") { _, _ ->
                requestLegacyStoragePermission()
            }
            .setNeutralButton("Dosya Seçiciye Geç") { _, _ ->
                launchSystemPicker()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    @Suppress("DEPRECATION")
    private fun extractIncomingUri(intent: Intent?): Uri? {
        if (intent == null) return null
        intent.data?.let { return it }
        if (intent.action == Intent.ACTION_SEND) {
            val streamUri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
            if (streamUri != null) return streamUri
        }
        val clip = intent.clipData
        if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0)?.uri?.let { return it }
        }
        return null
    }

    override fun onDestroy() {
        super.onDestroy()
        if (::dwgEngine.isInitialized) {
            dwgEngine.destroy()
        }
    }

    private fun setupWindowInsets() {
        runCatching {
            WindowCompat.getInsetsController(window, window.decorView).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        }
        val rootContainer = findViewById<View>(R.id.rootContainer)
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, windowInsets ->
            val insets = windowInsets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(insets.left, insets.top, insets.right, insets.bottom)
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(rootContainer)
    }

    private fun bindViews() {
        cadCanvas = findViewById(R.id.cadCanvas)
        tvFileName = findViewById(R.id.tvFileName)
        tvFileMeta = findViewById(R.id.tvFileMeta)
        tvReadoutTitle = findViewById(R.id.tvReadoutTitle)
        tvReadoutSubtitle = findViewById(R.id.tvReadoutSubtitle)
        tvSnapBadge = findViewById(R.id.tvSnapBadge)
        tvCoordinates = findViewById(R.id.tvCoordinates)
        measureActionRow = findViewById(R.id.measureActionRow)

        btnOpenFile = findViewById(R.id.btnOpenFile)
        btnLayers = findViewById(R.id.btnLayers)
        btnUnits = findViewById(R.id.btnUnits)
        btnShare = findViewById(R.id.btnShare)

        btnCommitDraft = findViewById(R.id.btnCommitDraft)
        btnUndo = findViewById(R.id.btnUndo)
        btnClear = findViewById(R.id.btnClear)
        btnHistory = findViewById(R.id.btnHistory)

        btnZoomFit = findViewById(R.id.btnZoomFit)
        btnToggleOsnap = findViewById(R.id.btnToggleOsnap)
        btnToggleGrid = findViewById(R.id.btnToggleGrid)
        btnToggleTheme = findViewById(R.id.btnToggleTheme)

        btnModePan = findViewById(R.id.btnModePan)
        btnModeLength = findViewById(R.id.btnModeLength)
        btnModeAngle = findViewById(R.id.btnModeAngle)
        btnModeArea = findViewById(R.id.btnModeArea)

        cadCanvas.listener = this
    }

    private fun setupListeners() {
        btnOpenFile.setOnClickListener { handleOpenDwgAction() }
        findViewById<View>(R.id.titleContainer).setOnClickListener { handleOpenDwgAction() }

        btnLayers.setOnClickListener { showLayerManagerDialog() }
        btnUnits.setOnClickListener { showUnitAndScaleDialog() }
        btnShare.setOnClickListener { showShareDialog() }

        btnCommitDraft.setOnClickListener { cadCanvas.commitActiveDraft() }
        btnUndo.setOnClickListener { cadCanvas.undoLastAction() }
        btnClear.setOnClickListener { cadCanvas.clearAllMeasurements() }
        btnHistory.setOnClickListener { showMeasurementHistoryDialog() }

        btnZoomFit.setOnClickListener {
            val msg = cadCanvas.cycleFitView()
            Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        }

        btnZoomFit.setOnLongClickListener {
            val options = arrayOf(
                "🎯 Proje Kayıtlı Görünümü (Gönderenin Son Odağı)",
                "📐 Tüm Görünür Çizimi Ekrana Sığdır"
            )
            AlertDialog.Builder(this)
                .setTitle("Görünüm & Odak Seçimi")
                .setItems(options) { _, which ->
                    when (which) {
                        0 -> {
                            if (cadCanvas.zoomToCadSavedView()) {
                                Toast.makeText(this, "Projenin kaydedildiği son görünüme odaklandı", Toast.LENGTH_SHORT).show()
                            } else {
                                cadCanvas.zoomExtents()
                                Toast.makeText(this, "Ana çizim bölgesine odaklandı", Toast.LENGTH_SHORT).show()
                            }
                        }
                        1 -> {
                            cadCanvas.zoomExtents()
                            Toast.makeText(this, "Tüm görünür çizim ekrana sığdırıldı", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .show()
            true
        }

        btnToggleOsnap.setOnClickListener {
            cadCanvas.osnapEnabled = !cadCanvas.osnapEnabled
            updateQuickToggleStyles()
        }

        btnToggleGrid.setOnClickListener {
            cadCanvas.showGrid = !cadCanvas.showGrid
            updateQuickToggleStyles()
        }

        btnToggleTheme.setOnClickListener {
            cadCanvas.darkThemeCanvas = !cadCanvas.darkThemeCanvas
            updateQuickToggleStyles()
        }

        btnModePan.setOnClickListener { selectToolMode(ToolMode.PAN_SELECT) }
        btnModeLength.setOnClickListener { selectToolMode(ToolMode.MEASURE_LENGTH) }
        btnModeAngle.setOnClickListener { selectToolMode(ToolMode.MEASURE_ANGLE) }
        btnModeArea.setOnClickListener { selectToolMode(ToolMode.MEASURE_AREA) }

        updateQuickToggleStyles()
        selectToolMode(ToolMode.PAN_SELECT)
    }

    private fun selectToolMode(mode: ToolMode) {
        cadCanvas.toolMode = mode

        val modes = listOf(
            ToolMode.PAN_SELECT to btnModePan,
            ToolMode.MEASURE_LENGTH to btnModeLength,
            ToolMode.MEASURE_ANGLE to btnModeAngle,
            ToolMode.MEASURE_AREA to btnModeArea
        )

        for ((m, btn) in modes) {
            val active = (m == mode)
            if (active) {
                val highlight = when (m) {
                    ToolMode.PAN_SELECT -> Color.parseColor("#00E5FF")
                    ToolMode.MEASURE_LENGTH -> Color.parseColor("#00E676")
                    ToolMode.MEASURE_ANGLE -> Color.parseColor("#FFAB00")
                    ToolMode.MEASURE_AREA -> Color.parseColor("#00E5FF")
                }
                btn.setTextColor(highlight)
                btn.strokeColor = ColorStateList.valueOf(highlight)
                btn.strokeWidth = (2 * resources.displayMetrics.density).toInt()
                btn.backgroundTintList = ColorStateList.valueOf(Color.parseColor("#2400E5FF"))
            } else {
                btn.setTextColor(Color.parseColor("#ECEFF1"))
                btn.strokeColor = ColorStateList.valueOf(Color.parseColor("#28374E"))
                btn.strokeWidth = (1 * resources.displayMetrics.density).toInt()
                btn.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            }
        }
    }

    private fun updateQuickToggleStyles() {
        val green = Color.parseColor("#00E676")
        val cyan = Color.parseColor("#00E5FF")
        val muted = Color.parseColor("#90A4AE")
        val border = Color.parseColor("#28374E")

        if (cadCanvas.osnapEnabled) {
            btnToggleOsnap.setTextColor(green)
            btnToggleOsnap.strokeColor = ColorStateList.valueOf(green)
            tvSnapBadge.text = "OSNAP: AÇIK"
            tvSnapBadge.setTextColor(cyan)
        } else {
            btnToggleOsnap.setTextColor(muted)
            btnToggleOsnap.strokeColor = ColorStateList.valueOf(border)
            tvSnapBadge.text = "OSNAP: KAPALI"
            tvSnapBadge.setTextColor(muted)
        }

        if (cadCanvas.showGrid) {
            btnToggleGrid.setTextColor(cyan)
            btnToggleGrid.strokeColor = ColorStateList.valueOf(cyan)
        } else {
            btnToggleGrid.setTextColor(muted)
            btnToggleGrid.strokeColor = ColorStateList.valueOf(border)
        }

        btnToggleTheme.text = if (cadCanvas.darkThemeCanvas) "Koyu" else "Açık"
    }

    private fun showParsingStatus(fileName: String) {
        tvFileName.text = fileName
        tvFileMeta.text = "⏳ LibreDWG Motoru gerçek AutoCAD projesini çözümlüyor..."
        tvReadoutTitle.text = "⏳ DWG Motoru Çalışıyor: $fileName"
        tvReadoutSubtitle.text = "Katmanlar, bloklar (INSERT), ölçüler ve vektör geometrisi okunuyor..."
    }

    private fun handleOpenDwgAction() {
        val currentDoc = cadCanvas.document
        if (currentDoc == null) {
            openSystemFileManager()
            return
        }
        val totalXrefs = currentDoc.xrefs.size
        val loadedXrefs = currentDoc.xrefs.count { it.isLoaded }
        val xrefSubtitle = if (totalXrefs > 0) {
            "📎 XREF / Altlık DWG Yöneticisi ($loadedXrefs/$totalXrefs Yüklü)"
        } else {
            "📎 Mevcut Projeye XREF / Altlık DWG Bağla (Üst Üste Bindir)"
        }
        val options = arrayOf(
            "📂 Yeni DWG / DXF Projesi Aç (Dosya Yöneticisi)",
            xrefSubtitle,
            "ℹ️ Uygulama Hakkında, Gizlilik & Lisans (GPLv3)"
        )
        AlertDialog.Builder(this)
            .setTitle("DWG Proje & XREF İşlemleri")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> openSystemFileManager()
                    1 -> showXrefManagerDialog()
                    2 -> showLicenseAndAboutDialog()
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun openSystemFileManager() {
        launchSystemPicker()
    }

    private fun launchSystemPicker() {
        runCatching {
            openDocumentLauncher.launch(arrayOf("*/*"))
        }.onFailure {
            runCatching {
                getContentLauncher.launch("*/*")
            }.onFailure {
                Toast.makeText(this, "Dosya yöneticisi açılamadı", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openXrefFileManager(target: CadXrefInfo?) {
        pendingXrefTarget = target
        runCatching {
            openXrefDocumentLauncher.launch(arrayOf("*/*"))
        }.onFailure {
            runCatching {
                getXrefContentLauncher.launch("*/*")
            }.onFailure {
                Toast.makeText(this, "Dosya yöneticisi açılamadı", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun loadDwgFromUri(uri: Uri) {
        lastOpenedUri = uri
        val rawName = resolveFileName(uri) ?: "Proje_Cizim.dwg"
        val fileName = sanitizeFileName(rawName)
        showParsingStatus(fileName)

        // Read URI stream on background thread to avoid main-thread ContentProvider blocks
        Thread {
            val (bytes, errorDetail) = readBytesFromUriDetailed(uri, rawName)
            val resolvedFilePath = resolveCandidateFilesFromUri(uri)
                .firstOrNull { it.exists() && it.isFile }?.absolutePath
                ?: (if (uri.scheme == "file") uri.path else null)
            runOnUiThread {
                if (bytes == null || bytes.size < 16) {
                    if (uri.scheme == "file" && !hasLegacyStoragePermission()) {
                        pendingUriAfterPermission = uri
                        promptStoragePermissionDialog(
                            "'$fileName' dosyasının okunabilmesi için depolama erişim izni vermeniz gerekmektedir. İzin verdiğinizde proje otomatik olarak açılacaktır."
                        )
                    } else {
                        Toast.makeText(
                            this,
                            "Dosya okunamadı ($fileName): $errorDetail. Dosyayı 'DWG Aç' üzerinden sistem dosya seçicisiyle açmayı deneyin.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    return@runOnUiThread
                }

                currentRawBytes = bytes
                dwgEngine.parseCadBytesAsync(
                    bytes = bytes,
                    fileName = fileName,
                    filePath = resolvedFilePath,
                    onSuccess = { doc ->
                        applyDocument(doc)
                        Toast.makeText(
                            this,
                            "$fileName açıldı (${doc.entities.size} nesne, ${doc.layers.size} katman)",
                            Toast.LENGTH_SHORT
                        ).show()
                    },
                    onError = { err ->
                        Toast.makeText(this, "DWG ayrıştırma uyarısı: $err", Toast.LENGTH_LONG).show()
                    }
                )
            }
        }.start()
    }

    private fun loadXrefFromUri(uri: Uri, targetXref: CadXrefInfo?) {
        val hostDoc = cadCanvas.document ?: return
        val rawName = resolveFileName(uri) ?: (targetXref?.expectedFileName ?: "Altlik_Xref.dwg")
        val fileName = sanitizeFileName(rawName)
        Toast.makeText(this, "⏳ XREF çözümleniyor: $fileName...", Toast.LENGTH_SHORT).show()

        Thread {
            val (bytes, errorDetail) = readBytesFromUriDetailed(uri, rawName)
            val directPath = resolveCandidateFilesFromUri(uri)
                .firstOrNull { it.exists() && it.isFile }?.absolutePath
                ?: (if (uri.scheme == "file") uri.path else null)
            runOnUiThread {
                if (bytes == null || bytes.size < 16) {
                    Toast.makeText(
                        this,
                        "XREF dosyası okunamadı ($fileName): $errorDetail",
                        Toast.LENGTH_LONG
                    ).show()
                    return@runOnUiThread
                }
                dwgEngine.parseCadBytesAsync(
                    bytes = bytes,
                    fileName = fileName,
                    filePath = directPath,
                    onSuccess = { xrefDoc ->
                        val addedCount = mergeXrefIntoDocument(hostDoc, xrefDoc, targetXref)
                        Toast.makeText(
                            this,
                            "✅ XREF bağlandı: $fileName (+$addedCount nesne)",
                            Toast.LENGTH_LONG
                        ).show()
                    },
                    onError = { err ->
                        Toast.makeText(this, "XREF ayrıştırma hatası: $err", Toast.LENGTH_LONG).show()
                    }
                )
            }
        }.start()
    }

    private fun readStreamFully(stream: InputStream, sizeHint: Long = -1L): ByteArray {
        // Exact-size fast path: avoids ByteArrayOutputStream growth copies (3x peak memory on big DWGs)
        if (sizeHint in 16L..(256L * 1024 * 1024)) {
            val exact = ByteArray(sizeHint.toInt())
            var off = 0
            while (off < exact.size) {
                val r = stream.read(exact, off, exact.size - off)
                if (r <= 0) break
                off += r
            }
            if (off == exact.size) {
                // File may be larger than reported; append any remaining bytes
                val extra = ByteArrayOutputStream()
                val tmp = ByteArray(64 * 1024)
                while (true) {
                    val r = stream.read(tmp)
                    if (r <= 0) break
                    extra.write(tmp, 0, r)
                }
                return if (extra.size() == 0) exact else exact + extra.toByteArray()
            }
            return exact.copyOf(off)
        }
        val buffer = ByteArray(128 * 1024)
        val out = ByteArrayOutputStream(1024 * 1024)
        while (true) {
            val read = stream.read(buffer)
            if (read <= 0) break
            out.write(buffer, 0, read)
        }
        return out.toByteArray()
    }

    private fun querySizeFromUri(uri: Uri): Long {
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.SIZE)
                    if (idx >= 0 && !c.isNull(idx)) {
                        val s = c.getLong(idx)
                        if (s > 0) return s
                    }
                }
            }
        }
        runCatching {
            contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                if (afd.length > 0) return afd.length
            }
        }
        if (uri.scheme == "file") {
            uri.path?.let { p -> File(p).takeIf { it.isFile }?.let { return it.length() } }
        }
        return -1L
    }

    private fun describeReadError(t: Throwable): String = when (t) {
        is OutOfMemoryError -> "Bellek yetersiz"
        is SecurityException -> "Erişim izni yok"
        is java.io.FileNotFoundException -> "Dosya bulunamadı/erişilemedi"
        else -> t.javaClass.simpleName
    }

    // Multi-stage URI reader for the single file selected from the system File Manager:
    // 1. contentResolver.openInputStream (with size hint for efficient allocation)
    // 2. contentResolver.openAssetFileDescriptor
    // 3. contentResolver.openTypedAssetFileDescriptor
    // 4. contentResolver.openFileDescriptor + FileInputStream
    // 4B. MediaStore.Downloads / MediaStore.Files stream for msf: / numeric document IDs
    // 5. Direct filesystem path resolution for the selected URI (OEM FileProviders, SAF, etc.)
    // 5B. Phone storage filename search fallback (finds exact .dwg/.dxf by name across storage)
    // 6. Copy to cache and read from cache
    private fun readBytesFromUriDetailed(uri: Uri, rawFileNameHint: String? = null): Pair<ByteArray?, String> {
        val notes = ArrayList<String>()
        val sizeHint = querySizeFromUri(uri)

        // Stage 1: Standard ContentResolver InputStream
        runCatching {
            contentResolver.openInputStream(uri)?.use { stream ->
                val data = readStreamFully(stream, sizeHint)
                if (data.size >= 16) return Pair(data, "OK-InputStream(${data.size}B)")
                notes.add("InputStream:${data.size}B")
            } ?: notes.add("S1:null-stream")
        }.onFailure { notes.add("S1:${describeReadError(it)}") }

        // Stage 2: AssetFileDescriptor
        runCatching {
            contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                val afdLen = afd.length
                afd.createInputStream().use { stream ->
                    val data = readStreamFully(stream, if (afdLen > 0) afdLen else sizeHint)
                    if (data.size >= 16) return Pair(data, "OK-AFD(${data.size}B)")
                    notes.add("AFD:${data.size}B")
                }
            } ?: notes.add("S2:null-afd")
        }.onFailure { notes.add("S2:${describeReadError(it)}") }

        // Stage 3: TypedAssetFileDescriptor (for virtual / cloud / Google Drive / WhatsApp providers)
        runCatching {
            contentResolver.openTypedAssetFileDescriptor(uri, "*/*", null)?.use { afd ->
                afd.createInputStream().use { stream ->
                    val data = readStreamFully(stream, sizeHint)
                    if (data.size >= 16) return Pair(data, "OK-TypedAFD(${data.size}B)")
                    notes.add("TypedAFD:${data.size}B")
                }
            } ?: notes.add("S3:null-tafd")
        }.onFailure { notes.add("S3:${describeReadError(it)}") }

        // Stage 4: ParcelFileDescriptor
        runCatching {
            contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                FileInputStream(pfd.fileDescriptor).use { fis ->
                    val data = readStreamFully(fis, sizeHint)
                    if (data.size >= 16) return Pair(data, "OK-PFD(${data.size}B)")
                    notes.add("PFD:${data.size}B")
                }
            } ?: notes.add("S4:null-pfd")
        }.onFailure { notes.add("S4:${describeReadError(it)}") }

        // Stage 4B: MediaStore Downloads / Files stream by numeric ID (msf:12345 or document/12345)
        runCatching {
            val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull()
                ?: uri.lastPathSegment
            val numId = docId?.substringAfterLast(':')?.toLongOrNull()
                ?: docId?.removePrefix("msf:")?.toLongOrNull()
            if (numId != null) {
                val mediaUris = ArrayList<Uri>()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    mediaUris.add(ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, numId))
                }
                mediaUris.add(ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), numId))
                for (mUri in mediaUris) {
                    runCatching {
                        contentResolver.openInputStream(mUri)?.use { s ->
                            val data = readStreamFully(s, sizeHint)
                            if (data.size >= 16) return Pair(data, "OK-MediaStore(${data.size}B)")
                        }
                    }
                }
            }
        }

        // Stage 5: Resolve real filesystem path from the selected URI
        val candidateFiles = resolveCandidateFilesFromUri(uri)
        for (f in candidateFiles) {
            runCatching {
                if (f.exists() && f.isFile && f.length() >= 16L) {
                    val data = f.readBytes()
                    if (data.size >= 16) return Pair(data, "OK-File(${f.absolutePath})")
                }
            }.onFailure { notes.add("S5(${f.name}):${describeReadError(it)}") }
        }

        // Stage 5B: Search phone storage by file name & size hint (handles Xiaomi / OEM pickers & opaque msf: URIs)
        val searchName = rawFileNameHint ?: resolveFileName(uri)
        if (!searchName.isNullOrBlank()) {
            val foundByName = findMatchingFileByNameOnPhone(searchName, sizeHint)
            if (foundByName != null) {
                runCatching {
                    val data = foundByName.readBytes()
                    if (data.size >= 16) return Pair(data, "OK-PhoneSearch(${foundByName.absolutePath})")
                }.onFailure { notes.add("S5B:${describeReadError(it)}") }
            }
        }

        // Stage 6: Copy URI stream to private cache file, then read bytes from that file
        runCatching {
            val uriCacheDir = File(cacheDir, "uri_read_cache").apply { if (!exists()) mkdirs() }
            val tmpFile = File(uriCacheDir, "tmp_dwg_read.bin")
            contentResolver.openInputStream(uri)?.use { inStream ->
                FileOutputStream(tmpFile).use { outStream ->
                    val buf = ByteArray(128 * 1024)
                    while (true) {
                        val r = inStream.read(buf)
                        if (r <= 0) break
                        outStream.write(buf, 0, r)
                    }
                }
            }
            if (tmpFile.exists() && tmpFile.length() >= 16L) {
                val data = tmpFile.readBytes()
                tmpFile.delete()
                if (data.size >= 16) return Pair(data, "OK-CacheCopy(${data.size}B)")
            }
            notes.add("S6:cache-${tmpFile.length()}B")
            tmpFile.delete()
        }.onFailure { notes.add("S6:${describeReadError(it)}") }

        return Pair(null, notes.joinToString(", ").ifBlank { "0 bayt" })
    }

    private fun resolveCandidateFilesFromUri(uri: Uri): List<File> {
        val out = ArrayList<File>()
        val extRoot = Environment.getExternalStorageDirectory()

        fun addPathVariants(rawPath: String) {
            if (rawPath.isBlank()) return
            val variants = linkedSetOf(rawPath)
            runCatching { Uri.decode(rawPath)?.let { variants.add(it) } }
            runCatching { URLDecoder.decode(rawPath, "UTF-8")?.let { variants.add(it) } }

            val markers = listOf(
                "/storage/emulated/0/",
                "/sdcard/",
                "/external_files/",
                "/external_storage_root/",
                "/storage_root/",
                "/device_storage/",
                "/my_external/",
                "/files_root/",
                "/external/",
                "/root_path/",
                "/root/"
            )
            for (v in variants) {
                out.add(File(v))
                for (m in markers) {
                    val idx = v.indexOf(m)
                    if (idx >= 0) {
                        val rel = v.substring(idx + m.length).trimStart('/')
                        if (rel.isNotEmpty()) {
                            out.add(File(extRoot, rel))
                            out.add(File("/$rel"))
                        }
                    }
                }
            }
        }

        // 1. Direct path & encodedPath variants
        uri.path?.let { addPathVariants(it) }
        uri.encodedPath?.let { addPathVariants(it) }

        // 1B. Generic FileProvider segment stripping: content://<authority>/<alias>/<relative_path>
        runCatching {
            val segs = uri.pathSegments
            if (segs != null && segs.size >= 2) {
                val rel1 = segs.drop(1).joinToString("/") { Uri.decode(it) }
                out.add(File(extRoot, rel1))
                out.add(File("/$rel1"))
                if (segs.size >= 3) {
                    val rel2 = segs.drop(2).joinToString("/") { Uri.decode(it) }
                    out.add(File(extRoot, rel2))
                    out.add(File("/$rel2"))
                }
            }
        }

        // 2. DocumentsContract Document ID (both standard and wrapped document URIs)
        runCatching {
            val rawDocId = when {
                DocumentsContract.isDocumentUri(this, uri) -> DocumentsContract.getDocumentId(uri)
                uri.path?.contains("/document/") == true ->
                    Uri.decode(uri.path!!.substringAfterLast("/document/"))
                else -> null
            }
            if (!rawDocId.isNullOrBlank()) {
                val docId = Uri.decode(rawDocId)
                if (docId.startsWith("raw:")) {
                    addPathVariants(docId.removePrefix("raw:"))
                } else if (docId.contains(":")) {
                    val parts = docId.split(":", limit = 2)
                    val type = parts[0]
                    val relPath = parts.getOrElse(1) { "" }.trimStart('/')
                    when {
                        type.equals("primary", ignoreCase = true) -> out.add(File(extRoot, relPath))
                        type.equals("home", ignoreCase = true) -> {
                            out.add(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS), relPath))
                            out.add(File(extRoot, "Documents/$relPath"))
                        }
                        type.equals("msf", ignoreCase = true) -> {
                            val numId = relPath.toLongOrNull()
                            if (numId != null) {
                                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                    runCatching {
                                        val dUri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, numId)
                                        queryDataColumn(dUri)?.let { out.add(File(it)) }
                                    }
                                }
                                runCatching {
                                    val mUri = ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), numId)
                                    queryDataColumn(mUri)?.let { out.add(File(it)) }
                                }
                            }
                        }
                        else -> {
                            out.add(File("/storage/$type/$relPath"))
                            out.add(File(extRoot, relPath))
                        }
                    }
                } else {
                    val numId = docId.removePrefix("msf:").toLongOrNull()
                    if (numId != null) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                            runCatching {
                                val dUri = ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, numId)
                                queryDataColumn(dUri)?.let { out.add(File(it)) }
                            }
                        }
                        val dlUris = listOf(
                            "content://downloads/public_downloads",
                            "content://downloads/my_downloads",
                            "content://downloads/all_downloads"
                        )
                        for (base in dlUris) {
                            runCatching {
                                val cUri = ContentUris.withAppendedId(Uri.parse(base), numId)
                                queryDataColumn(cUri)?.let { out.add(File(it)) }
                            }
                        }
                        runCatching {
                            val mUri = ContentUris.withAppendedId(MediaStore.Files.getContentUri("external"), numId)
                            queryDataColumn(mUri)?.let { out.add(File(it)) }
                        }
                    }
                }
            }
        }

        // 3. Query _data column directly
        queryDataColumn(uri)?.let { out.add(File(it)) }

        return out.distinctBy { it.absolutePath }
    }

    private fun findMatchingFileByNameOnPhone(rawTargetName: String, sizeHint: Long): File? {
        val cleanTarget = rawTargetName.substringAfterLast('/').substringAfterLast(':').trim()
        if (cleanTarget.isBlank()) return null
        val targetLower = cleanTarget.lowercase(Locale.ROOT)
        val extRoot = Environment.getExternalStorageDirectory()

        val matches = ArrayList<File>()
        fun checkDir(dir: File?, depth: Int) {
            if (dir == null || depth < 0 || !dir.exists() || !dir.isDirectory) return
            val children = dir.listFiles() ?: return
            for (c in children) {
                if (c.isFile) {
                    if (c.name.lowercase(Locale.ROOT) == targetLower && c.length() >= 16L) {
                        matches.add(c)
                    }
                } else if (c.isDirectory && !c.name.startsWith(".")) {
                    checkDir(c, depth - 1)
                }
            }
        }

        val priorityDirs = listOf(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
            File(extRoot, "Download"),
            File(extRoot, "Documents"),
            File(extRoot, "WhatsApp/Media/WhatsApp Documents"),
            File(extRoot, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents"),
            File(extRoot, "Telegram/Telegram Documents"),
            File(extRoot, "Android/data/org.telegram.messenger/files/Telegram/Telegram Documents")
        )
        for (d in priorityDirs) {
            checkDir(d, 3)
            if (matches.isNotEmpty()) break
        }
        if (matches.isEmpty()) {
            checkDir(extRoot, 3)
        }
        if (matches.isEmpty()) return null
        if (sizeHint > 16L) {
            matches.firstOrNull { it.length() == sizeHint }?.let { return it }
        }
        return matches.maxByOrNull { it.lastModified() }
    }

    @Suppress("DEPRECATION")
    private fun queryDataColumn(uri: Uri): String? {
        runCatching {
            contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DATA),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                    if (idx >= 0) {
                        val path = cursor.getString(idx)
                        if (!path.isNullOrBlank()) return path
                    }
                }
            }
        }
        return null
    }

    private fun applyDocument(doc: CadDocument) {
        cadCanvas.setCadDocument(doc)
        tvFileName.text = doc.fileName
        updateHeaderMeta()
        if (doc.xrefs.isNotEmpty()) {
            autoResolveXrefs(doc)
        }
    }

    private fun updateHeaderMeta() {
        val doc = cadCanvas.document ?: return
        val scaleStr = if (cadCanvas.scaleFactor == 1.0) "" else String.format(Locale.US, " (x%.2f)", cadCanvas.scaleFactor)
        val xrefInfoStr = if (doc.xrefs.isNotEmpty()) {
            " • XREF:${doc.xrefs.count { it.isLoaded }}/${doc.xrefs.size}"
        } else {
            ""
        }
        tvFileMeta.text = "${doc.formatVersion} • ${doc.entities.size} Nesne • ${doc.layers.size} Katman$xrefInfoStr • ${cadCanvas.currentUnit.symbol}$scaleStr"
        btnUnits.text = "${cadCanvas.currentUnit.symbol}$scaleStr"
    }

    /**
     * Automatically searches phone storage ( starting with the host DWG's folder, Download, Documents,
     * WhatsApp, Telegram, and MediaStore ) for external reference (XREF) DWG/DXF files referenced by
     * the opened project, and binds them into the drawing at their exact INSERT coordinates.
     */
    private fun autoResolveXrefs(doc: CadDocument) {
        val unloaded = doc.xrefs.filter { !it.isLoaded }
        if (unloaded.isEmpty()) return

        Thread {
            val effectiveFilePath = doc.filePath ?: lastOpenedUri?.let { u ->
                resolveCandidateFilesFromUri(u).firstOrNull { it.exists() && it.isFile }?.absolutePath
            }
            val candidateFiles = findCandidateXrefFilesOnPhone(effectiveFilePath)
            val matchedPairs = ArrayList<Pair<CadXrefInfo, File>>()
            val stillMissing = ArrayList<CadXrefInfo>()

            for (xref in unloaded) {
                val expectedName = xref.expectedFileName.lowercase(Locale.ROOT)
                val expectedStem = expectedName.substringBeforeLast('.')
                val blockStem = xref.blockName.lowercase(Locale.ROOT).substringBeforeLast('.')

                val matchedFile = candidateFiles.firstOrNull { f ->
                    val fn = f.name.lowercase(Locale.ROOT)
                    val stem = f.nameWithoutExtension.lowercase(Locale.ROOT)
                    fn == expectedName || stem == expectedStem || stem == blockStem
                }

                if (matchedFile != null && matchedFile.exists() && matchedFile.length() >= 16L) {
                    matchedPairs.add(xref to matchedFile)
                } else {
                    stillMissing.add(xref)
                }
            }

            runOnUiThread {
                if (stillMissing.isNotEmpty()) {
                    addUnresolvedXrefMarkers(doc, stillMissing)
                }
                if (matchedPairs.isEmpty()) {
                    if (stillMissing.isNotEmpty()) {
                        val names = stillMissing.joinToString(", ") { it.expectedFileName }
                        Toast.makeText(
                            this,
                            "📎 Projede ${stillMissing.size} XREF altlık tespit edildi ($names). Bağlamak için 'DWG Aç > XREF Yöneticisi'ni kullanın.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    return@runOnUiThread
                }

                // Sequentially parse and merge each matched XREF file
                fun parseNext(index: Int, totalLoadedCount: Int) {
                    if (index >= matchedPairs.size) {
                        updateHeaderMeta()
                        Toast.makeText(
                            this,
                            "✅ ${matchedPairs.size} XREF altlık otomatik bulundu ve projeye bağlandı (+$totalLoadedCount nesne)",
                            Toast.LENGTH_LONG
                        ).show()
                        return
                    }
                    val (xrefInfo, file) = matchedPairs[index]
                    val bytes = runCatching { file.readBytes() }.getOrNull()
                    if (bytes == null || bytes.size < 16) {
                        parseNext(index + 1, totalLoadedCount)
                        return
                    }
                    dwgEngine.parseCadBytesAsync(
                        bytes = bytes,
                        fileName = file.name,
                        filePath = file.absolutePath,
                        onSuccess = { xrefDoc ->
                            val added = mergeXrefIntoDocument(doc, xrefDoc, xrefInfo)
                            parseNext(index + 1, totalLoadedCount + added)
                        },
                        onError = {
                            parseNext(index + 1, totalLoadedCount)
                        }
                    )
                }

                parseNext(0, 0)
            }
        }.start()
    }

    private fun findCandidateXrefFilesOnPhone(hostFilePath: String?): List<File> {
        val found = LinkedHashMap<String, File>()
        fun addFileIfCad(f: File) {
            if (!f.exists() || !f.isFile || f.length() < 16L) return
            val n = f.name.lowercase(Locale.ROOT)
            if (n.endsWith(".dwg") || n.endsWith(".dxf")) {
                found.putIfAbsent(f.absolutePath, f)
            }
        }
        fun scanDir(dir: File?, maxDepth: Int) {
            if (dir == null || maxDepth < 0 || !dir.exists() || !dir.isDirectory) return
            val children = dir.listFiles() ?: return
            for (c in children) {
                if (c.isFile) {
                    addFileIfCad(c)
                } else if (c.isDirectory && !c.name.startsWith(".") &&
                    !c.name.equals("Android", ignoreCase = true)
                ) {
                    scanDir(c, maxDepth - 1)
                }
            }
        }

        // Priority 1: Same folder & parent folder of the host DWG file
        if (!hostFilePath.isNullOrBlank()) {
            val hostFile = File(hostFilePath)
            scanDir(hostFile.parentFile, 2)
            scanDir(hostFile.parentFile?.parentFile, 1)
        }

        // Priority 2: Common phone folders (Download, Documents, WhatsApp, Telegram)
        val extRoot = Environment.getExternalStorageDirectory()
        val priorityDirs = listOf(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOCUMENTS),
            File(extRoot, "Download"),
            File(extRoot, "Documents"),
            File(extRoot, "WhatsApp/Media/WhatsApp Documents"),
            File(extRoot, "Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents"),
            File(extRoot, "Telegram/Telegram Documents")
        )
        for (dir in priorityDirs) {
            scanDir(dir, 2)
        }

        return found.values.toList()
    }

    private fun addUnresolvedXrefMarkers(doc: CadDocument, unresolvedList: List<CadXrefInfo>) {
        val markerLayerName = "XREF_REFERANS"
        val newEntities = ArrayList<CadEntity>(doc.entities.size + unresolvedList.size * 5)
        newEntities.addAll(doc.entities)

        val span = max(doc.bounds.width, doc.bounds.height).coerceAtLeast(100.0)
        val boxHalf = (span * 0.04).coerceIn(15.0, 600.0)
        val textH = (boxHalf * 0.28).coerceIn(4.0, 120.0)
        val markerColor = Color.parseColor("#FFAB40")
        var addedMarkers = 0

        for (xref in unresolvedList) {
            val transforms = xref.inserts.ifEmpty {
                listOf(XrefInsertTransform(doc.bounds.centerX, doc.bounds.centerY, 1.0, 1.0, 0.0, markerLayerName))
            }
            for (ins in transforms) {
                val cx = ins.insX
                val cy = ins.insY
                val p1 = Point2D(cx - boxHalf, cy - boxHalf)
                val p2 = Point2D(cx + boxHalf, cy - boxHalf)
                val p3 = Point2D(cx + boxHalf, cy + boxHalf)
                val p4 = Point2D(cx - boxHalf, cy + boxHalf)
                newEntities.add(
                    CadEntity.PolylineEntity(
                        points = listOf(p1, p2, p3, p4),
                        closed = true,
                        layer = markerLayerName,
                        colorOverride = markerColor
                    )
                )
                newEntities.add(
                    CadEntity.LineEntity(p1, p3, markerLayerName, markerColor, dashed = true)
                )
                newEntities.add(
                    CadEntity.LineEntity(p4, p2, markerLayerName, markerColor, dashed = true)
                )
                newEntities.add(
                    CadEntity.TextEntity(
                        position = Point2D(cx, cy + textH * 0.6),
                        text = "XREF: ${xref.expectedFileName}",
                        height = textH,
                        rotationDeg = 0.0,
                        layer = markerLayerName,
                        colorOverride = markerColor,
                        hAlign = 1,
                        vAlign = 2
                    )
                )
                addedMarkers += 4
            }
        }

        if (addedMarkers > 0) {
            doc.layers[markerLayerName] = CadLayer(
                name = markerLayerName,
                color = markerColor,
                visible = true,
                entityCount = (doc.layers[markerLayerName]?.entityCount ?: 0) + addedMarkers
            )
            doc.entities = newEntities
            cadCanvas.onDocumentUpdated(fitView = false)
            updateHeaderMeta()
        }
    }

    /**
     * Merges a parsed XREF or overlay CadDocument into the active host CadDocument,
     * applying all XREF INSERT transformations (or 0,0 overlay if attached manually)
     * and rebuilding the spatial/render caches.
     */
    private fun mergeXrefIntoDocument(
        hostDoc: CadDocument,
        xrefDoc: CadDocument,
        targetXref: CadXrefInfo?
    ): Int {
        val xrefShortName = xrefDoc.fileName.substringBeforeLast('.').take(20)
        val transforms = if (targetXref != null && targetXref.inserts.isNotEmpty()) {
            targetXref.inserts
        } else {
            listOf(XrefInsertTransform(0.0, 0.0, 1.0, 1.0, 0.0, "0"))
        }

        // Remove any previous placeholder markers if all XREFs will now be resolved
        val combined = ArrayList<CadEntity>(hostDoc.entities.size + xrefDoc.entities.size * transforms.size)
        for (ent in hostDoc.entities) {
            if (targetXref != null && ent.layer == "XREF_REFERANS" &&
                ent is CadEntity.TextEntity && ent.text.contains(targetXref.expectedFileName, ignoreCase = true)
            ) {
                continue
            }
            combined.add(ent)
        }

        var minX = hostDoc.bounds.minX
        var minY = hostDoc.bounds.minY
        var maxX = hostDoc.bounds.maxX
        var maxY = hostDoc.bounds.maxY
        var addedCount = 0

        for ((_, xLayer) in xrefDoc.layers) {
            val prefixedName = "XREF:$xrefShortName|${xLayer.name}"
            if (!hostDoc.layers.containsKey(prefixedName)) {
                hostDoc.layers[prefixedName] = CadLayer(
                    name = prefixedName,
                    color = xLayer.color,
                    visible = xLayer.visible,
                    entityCount = 0
                )
            }
        }

        for (ins in transforms) {
            for (ent in xrefDoc.entities) {
                val prefixedLayer = "XREF:$xrefShortName|${ent.layer}"
                val transformedEnt = ent.transformed(
                    insX = ins.insX,
                    insY = ins.insY,
                    scaleX = ins.scaleX,
                    scaleY = ins.scaleY,
                    rotationDeg = ins.rotationDeg,
                    newLayer = prefixedLayer
                )
                combined.add(transformedEnt)
                val b = transformedEnt.boundingBox()
                if (b.minX.isFinite() && b.maxX.isFinite() && b.minY.isFinite() && b.maxY.isFinite()) {
                    if (b.minX < minX) minX = b.minX
                    if (b.minY < minY) minY = b.minY
                    if (b.maxX > maxX) maxX = b.maxX
                    if (b.maxY > maxY) maxY = b.maxY
                }
                val layerObj = hostDoc.layers.getOrPut(prefixedLayer) {
                    CadLayer(prefixedLayer, Color.parseColor("#90A4AE"), true, 0)
                }
                layerObj.entityCount += 1
                addedCount++
            }
        }

        if (targetXref != null) {
            targetXref.isLoaded = true
            targetXref.resolvedFilePath = xrefDoc.filePath ?: xrefDoc.fileName
            targetXref.loadedEntityCount = addedCount
        } else {
            hostDoc.xrefs.add(
                CadXrefInfo(
                    blockName = xrefShortName,
                    rawXrefPath = xrefDoc.fileName,
                    inserts = transforms,
                    resolvedFilePath = xrefDoc.filePath ?: xrefDoc.fileName,
                    isLoaded = true,
                    loadedEntityCount = addedCount
                )
            )
        }

        hostDoc.entities = combined
        if (maxX > minX && maxY > minY) {
            hostDoc.bounds = BoundingBox(minX, minY, maxX, maxY)
        }
        cadCanvas.onDocumentUpdated(fitView = true)
        updateHeaderMeta()
        return addedCount
    }

    private fun showXrefManagerDialog() {
        val doc = cadCanvas.document ?: return
        val items = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()

        for (xref in doc.xrefs) {
            val insCount = xref.inserts.size.coerceAtLeast(1)
            if (xref.isLoaded) {
                items.add("✅ ${xref.expectedFileName} (Yüklü • ${xref.loadedEntityCount} nesne, $insCount referans)")
                actions.add {
                    // Allow re-binding if the user wants to pick a different version of the XREF
                    openXrefFileManager(xref)
                }
            } else {
                items.add("⚠️ ${xref.expectedFileName} (Eksik XREF • Dosya Seçmek İçin Dokunun)")
                actions.add {
                    openXrefFileManager(xref)
                }
            }
        }

        items.add("➕ Telefondan Yeni XREF / Altlık DWG Ekle (0,0 Koordinatına Bindir)")
        actions.add {
            openXrefFileManager(null)
        }

        if (doc.xrefs.any { !it.isLoaded }) {
            items.add("🔍 Eksik XREF Dosyalarını Telefonda Otomatik Ara")
            actions.add {
                autoResolveXrefs(doc)
            }
        }

        AlertDialog.Builder(this)
            .setTitle("📎 XREF / Altlık DWG Yöneticisi (${doc.fileName})")
            .setItems(items.toTypedArray()) { _, which ->
                actions[which].invoke()
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun resolveFileName(uri: Uri): String? {
        if (uri.scheme == "content") {
            runCatching {
                contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) {
                            val name = cursor.getString(idx)
                            if (!name.isNullOrBlank()) return name
                        }
                    }
                }
            }
        }
        val seg = uri.lastPathSegment ?: uri.path ?: return null
        return seg.substringAfterLast('/').substringAfterLast(':')
    }

    private fun sanitizeFileName(raw: String): String {
        var clean = raw.substringAfterLast('/').substringAfterLast('\\').substringAfterLast(':').trim()
        clean = clean.replace(Regex("[\\\\/:*?\"<>|]"), "_")
        if (clean.isBlank()) clean = "Proje_Cizim.dwg"
        if (!clean.endsWith(".dwg", ignoreCase = true) && !clean.endsWith(".dxf", ignoreCase = true)) {
            clean += ".dwg"
        }
        return clean
    }

    /**
     * Dialog 2: CAD Layer Manager (Turn layers On/Off, Toggle All, Search Text, or Manage XREFs)
     */
    private fun showLayerManagerDialog() {
        val doc = cadCanvas.document ?: return
        val layerList = doc.layers.values.toList()
        val names = layerList.map { "${it.name} (${it.entityCount} nesne)" }.toTypedArray()
        val checked = layerList.map { it.visible }.toBooleanArray()
        val allVisible = layerList.all { it.visible }
        val toggleAllLabel = if (allVisible) "Tümünü Kapat" else "Tümünü Aç"

        AlertDialog.Builder(this)
            .setTitle("CAD Katmanlar (${layerList.count { it.visible }}/${layerList.size} Açık)")
            .setMultiChoiceItems(names, checked) { _, which, isChecked ->
                layerList[which].visible = isChecked
                cadCanvas.invalidate()
            }
            .setNeutralButton(toggleAllLabel) { _, _ ->
                val targetState = !allVisible
                layerList.forEach { it.visible = targetState }
                cadCanvas.invalidate()
            }
            .setNegativeButton("🔍 Metin Ara / XREF") { _, _ ->
                showLayerExtraToolsDialog()
            }
            .setPositiveButton("Tamam", null)
            .show()
    }

    private fun showLayerExtraToolsDialog() {
        val doc = cadCanvas.document ?: return
        val options = arrayOf(
            "🔍 Çizimde Metin / Mahal / Aks Ara ve Odakla...",
            "📎 XREF / Altlık DWG Yöneticisi (${doc.xrefs.count { it.isLoaded }}/${doc.xrefs.size})",
            "👁️ Tüm Katmanları Aç",
            "🚫 Tüm Katmanları Kapat (Sadece Seçtiklerimi Açmak İçin)"
        )
        AlertDialog.Builder(this)
            .setTitle("Katman & Arama Araçları")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showTextSearchDialog()
                    1 -> showXrefManagerDialog()
                    2 -> {
                        doc.layers.values.forEach { it.visible = true }
                        cadCanvas.invalidate()
                    }
                    3 -> {
                        doc.layers.values.forEach { it.visible = false }
                        cadCanvas.invalidate()
                        showLayerManagerDialog()
                    }
                }
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun showTextSearchDialog() {
        val doc = cadCanvas.document ?: return
        val input = EditText(this).apply {
            hint = "Aranacak metin (Örn: SALON, PANO, AKS, 101)"
            setPadding(48, 32, 48, 32)
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("🔍 Çizimde Metin / Mahal Ara")
            .setView(input)
            .setPositiveButton("Ara") { _, _ ->
                val query = input.text.toString().trim()
                if (query.isEmpty()) return@setPositiveButton
                val matches = doc.entities.filterIsInstance<CadEntity.TextEntity>().filter {
                    it.text.contains(query, ignoreCase = true)
                }.take(60)

                if (matches.isEmpty()) {
                    Toast.makeText(this, "'$query' içeren metin bulunamadı", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                if (matches.size == 1) {
                    val m = matches.first()
                    doc.layers[m.layer]?.visible = true
                    cadCanvas.focusOnEntity(m)
                    Toast.makeText(this, "Odaklandı: ${m.text}", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val labels = matches.map {
                    "${it.text.replace('\n', ' ')}  [${it.layer}]"
                }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle("${matches.size} Sonuç Bulundu — Odaklamak İçin Seçin")
                    .setItems(labels) { _, idx ->
                        val chosen = matches[idx]
                        doc.layers[chosen.layer]?.visible = true
                        cadCanvas.focusOnEntity(chosen)
                    }
                    .setNegativeButton("Kapat", null)
                    .show()
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    /**
     * Dialog 3: Drawing Unit & Scale Multiplier Calibration
     */
    private fun showUnitAndScaleDialog() {
        val unitOptions = arrayOf(
            "Santimetre (cm) — Mimari Plan Standart",
            "Milimetre (mm) — Mekanik / İmalat Standart",
            "Metre (m) — Harita / Altyapı Standart",
            "İnç (in) — Imperial Standart",
            "📏 Son Ölçülen Uzunluğa Göre Otomatik Kalibre Et (Örn: Kapı = 90 cm)...",
            "⚙️ Özel Ölçek Çarpanı Gir (Örn: x0.1, x10, x50)..."
        )

        AlertDialog.Builder(this)
            .setTitle("Ölçüm Birimi ve Ölçek Ayarı")
            .setItems(unitOptions) { _, which ->
                when (which) {
                    0 -> {
                        cadCanvas.currentUnit = DrawingUnit.CM
                        cadCanvas.scaleFactor = 1.0
                        updateHeaderMeta()
                    }
                    1 -> {
                        cadCanvas.currentUnit = DrawingUnit.MM
                        cadCanvas.scaleFactor = 1.0
                        updateHeaderMeta()
                    }
                    2 -> {
                        cadCanvas.currentUnit = DrawingUnit.M
                        cadCanvas.scaleFactor = 1.0
                        updateHeaderMeta()
                    }
                    3 -> {
                        cadCanvas.currentUnit = DrawingUnit.INCH
                        cadCanvas.scaleFactor = 1.0
                        updateHeaderMeta()
                    }
                    4 -> showReferenceLengthCalibrationDialog()
                    5 -> showCustomScaleInputDialog()
                }
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    private fun showReferenceLengthCalibrationDialog() {
        val lastLengthRec = cadCanvas.getMeasurements()
            .filterIsInstance<MeasurementRecord.LengthRecord>()
            .lastOrNull()
        if (lastLengthRec == null || lastLengthRec.totalLengthRaw <= 1e-6) {
            Toast.makeText(
                this,
                "Önce 'Uzunluk Ölç' aracıyla gerçek ölçüsünü bildiğiniz bir yeri (örn. kapı genişliği) ölçüp kaydedin.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val currentMeasured = lastLengthRec.totalLengthRaw * cadCanvas.scaleFactor
        val unitSym = cadCanvas.currentUnit.symbol
        val input = EditText(this).apply {
            hint = "Gerçek uzunluk ($unitSym cinsinden, örn: 90)"
            setText(String.format(Locale.US, "%.2f", currentMeasured))
            setPadding(48, 32, 48, 32)
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("📏 Bilinen Uzunlukla Kalibrasyon")
            .setMessage(
                "Son ölçtüğünüz uzunluk şu an ${cadCanvas.currentUnit.formatLength(currentMeasured)} görünüyor.\n\n" +
                    "Bu mesafenin gerçekte kaç $unitSym olması gerektiğini girin:"
            )
            .setView(input)
            .setPositiveButton("Kalibre Et") { _, _ ->
                val targetVal = input.text.toString().replace(',', '.').toDoubleOrNull()
                if (targetVal != null && targetVal > 0.0) {
                    cadCanvas.scaleFactor = targetVal / lastLengthRec.totalLengthRaw
                    updateHeaderMeta()
                    Toast.makeText(
                        this,
                        "Ölçek kalibre edildi (x${String.format(Locale.US, "%.4f", cadCanvas.scaleFactor)})",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun showCustomScaleInputDialog() {
        val input = EditText(this).apply {
            hint = "Ölçek çarpanı (Örn: 1.0, 0.1, 50)"
            setText(String.format(Locale.US, "%.4f", cadCanvas.scaleFactor))
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle("Ölçek Çarpanı Kalibrasyonu")
            .setMessage("Çizimdeki 1 birim gerçekte kaç ${cadCanvas.currentUnit.symbol} ise o çarpanı girin:")
            .setView(input)
            .setPositiveButton("Uygula") { _, _ ->
                val v = input.text.toString().replace(',', '.').toDoubleOrNull()
                if (v != null && v > 0.0) {
                    cadCanvas.scaleFactor = v
                    updateHeaderMeta()
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    /**
     * Dialog 4: Fast DWG / Annotated Image / DXF / Report Sharing via Android FileProvider + GPLv3 About
     */
    private fun showShareDialog() {
        val doc = cadCanvas.document
        if (doc == null) {
            showLicenseAndAboutDialog()
            return
        }
        val measCount = cadCanvas.getMeasurements().size
        val options = arrayOf(
            "📤 DWG Dosyası Olarak Paylaş (.dwg) ${if (measCount > 0) "[+$measCount Ölçüm Dahil]" else ""}",
            "🖼️ Ölçümlü CAD Görseli Olarak Paylaş (.png) — WhatsApp İçin Hızlı",
            "📐 AutoCAD DXF + Ölçüm Katmanı Paylaş (.dxf)",
            "📋 Ölçüm Raporunu Metin Olarak Paylaş / Kopyala",
            "ℹ️ Vavan Hakkında & Açık Kaynak Lisansı (GPLv3)"
        )

        AlertDialog.Builder(this)
            .setTitle("Paylaş & Uygulama Bilgisi (${doc.fileName})")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> shareAsDwgFile(doc)
                    1 -> shareAsAnnotatedPng(doc)
                    2 -> shareAsDxfFile(doc)
                    3 -> shareMeasurementTextReport(doc)
                    4 -> showLicenseAndAboutDialog()
                }
            }
            .setNegativeButton("İptal", null)
            .show()
    }

    private fun showLicenseAndAboutDialog() {
        val licenseSummary = buildString {
            appendLine("Vavan CAD Görüntüleyici ve Ölçüm Uygulaması (v1.0.0)")
            appendLine("Telif Hakkı (C) 2026 Vavan")
            appendLine()
            appendLine("🔒 ÇEVRİMDIŞI GİZLİLİK GÜVENCESİ:")
            appendLine("Bu uygulama internet erişim izni (INTERNET) dahi istemez ve %100 cihaz içinde çevrimdışı çalışır. Hiçbir CAD çizimi, ölçüm verisi, konum veya kişisel veri sunuculara gönderilmez, toplanmaz ya da üçüncü taraflarla paylaşılmaz.")
            appendLine()
            appendLine("📜 ÖZGÜR YAZILIM & AÇIK KAYNAK LİSANSI (GNU GPLv3):")
            appendLine("Bu uygulama özgür bir yazılımdır; Özgür Yazılım Vakfı (Free Software Foundation) tarafından yayınlanan GNU Genel Kamu Lisansı'nın (GNU GPL) 3. sürümü veya (tercihinize bağlı olarak) daha sonraki herhangi bir sürümü kapsamında yeniden dağıtabilir ve/veya değiştirebilirsiniz.")
            appendLine()
            appendLine("Uygulama, gerçek AutoCAD DWG dosyalarını cihaz içinde çözümlemek için GPLv3 lisanslı GNU LibreDWG (WebAssembly) kütüphanesini kullanmaktadır.")
            appendLine()
            appendLine("📦 KAYNAK KODU ERİŞİMİ (GPLv3 Madde 6):")
            appendLine("GNU GPLv3 Madde 6 kapsamında, uygulamayı satın alan/edinen her kullanıcı tam kaynak koduna (GNU LibreDWG entegrasyonu dahil) erişim hakkına sahiptir. Kaynak kodu talepleri ve destek için geliştirici e-posta adresi: vavanbuild@gmail.com")
            appendLine()
            appendLine("Bu program faydalı olması ümidiyle dağıtılmaktadır, ancak HİÇBİR GARANTİSİ YOKTUR; hatta SATILABİLİRLİK veya BELİRLİ BİR AMACA UYGUNLUK zımni garantisi bile yoktur. Tam lisans metni için aşağıdaki 'Tam GPLv3 & Gizlilik Metni' butonuna dokunun.")
        }

        AlertDialog.Builder(this)
            .setTitle("ℹ️ Vavan — Gizlilik & GPLv3 Lisansı")
            .setMessage(licenseSummary)
            .setNeutralButton("Tam GPLv3 & Gizlilik Metni") { _, _ ->
                val fullText = runCatching {
                    assets.open("LICENSE.txt").bufferedReader().use { it.readText() }
                }.getOrDefault(licenseSummary)
                AlertDialog.Builder(this)
                    .setTitle("GNU GPLv3 Lisans & Gizlilik Bildirimi")
                    .setMessage(fullText)
                    .setPositiveButton("Kapat", null)
                    .show()
            }
            .setPositiveButton("Tamam", null)
            .show()
    }

    private fun shareAsDwgFile(doc: CadDocument) {
        try {
            val shareDir = File(cacheDir, "shared_cad").apply { if (!exists()) mkdirs() }
            val cleanBase = doc.fileName.substringBeforeLast('.').ifBlank { "Proje_Cizim" }
            val outFile = File(shareDir, "$cleanBase.dwg")

            val measurements = cadCanvas.getMeasurements()
            val bytesToWrite = if (measurements.isEmpty() && currentRawBytes != null && doc.fileName.endsWith(".dwg", true)) {
                currentRawBytes!!
            } else {
                CadParserEngine.writeBinaryDwg(doc, measurements)
            }
            outFile.writeBytes(bytesToWrite)

            shareFileViaProvider(
                file = outFile,
                mimeType = "application/acad",
                chooserTitle = "DWG Dosyasını Paylaş (${outFile.name})"
            )
        } catch (e: Exception) {
            Toast.makeText(this, "DWG paylaşım hatası: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun shareAsAnnotatedPng(doc: CadDocument) {
        try {
            val bmp = cadCanvas.exportAnnotatedBitmap()
            val shareDir = File(cacheDir, "shared_cad").apply { if (!exists()) mkdirs() }
            val cleanBase = doc.fileName.substringBeforeLast('.').ifBlank { "Proje_Cizim" }
            val outFile = File(shareDir, "${cleanBase}_Olcumlu.png")
            FileOutputStream(outFile).use { fos ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)
            }
            shareFileViaProvider(
                file = outFile,
                mimeType = "image/png",
                chooserTitle = "Ölçümlü CAD Görselini Paylaş"
            )
        } catch (e: Exception) {
            Toast.makeText(this, "Görsel paylaşım hatası: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun shareAsDxfFile(doc: CadDocument) {
        try {
            val shareDir = File(cacheDir, "shared_cad").apply { if (!exists()) mkdirs() }
            val cleanBase = doc.fileName.substringBeforeLast('.').ifBlank { "Proje_Cizim" }
            val outFile = File(shareDir, "${cleanBase}_Olcumlu.dxf")
            val dxfText = CadParserEngine.exportToDxfString(
                doc,
                cadCanvas.getMeasurements(),
                cadCanvas.scaleFactor
            )
            outFile.writeText(dxfText, Charsets.UTF_8)
            shareFileViaProvider(
                file = outFile,
                mimeType = "application/dxf",
                chooserTitle = "DXF Dosyasını Paylaş (${outFile.name})"
            )
        } catch (e: Exception) {
            Toast.makeText(this, "DXF paylaşım hatası: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun shareFileViaProvider(file: File, mimeType: String, chooserTitle: String) {
        val uri = FileProvider.getUriForFile(
            this,
            "${applicationContext.packageName}.fileprovider",
            file
        )
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            putExtra(
                Intent.EXTRA_TEXT,
                "Vavan ile paylaşıldı: ${file.name} (${cadCanvas.getMeasurements().size} ölçüm)"
            )
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(shareIntent, chooserTitle))
    }

    private fun buildMeasurementReportText(doc: CadDocument): String {
        val records = cadCanvas.getMeasurements()
        val unit = cadCanvas.currentUnit
        val sf = cadCanvas.scaleFactor
        val sb = StringBuilder()
        sb.appendLine("📐 Vavan - Ölçüm Raporu")
        sb.appendLine("Dosya: ${doc.fileName} (${doc.formatVersion})")
        sb.appendLine("Birim: ${unit.labelTr}")
        sb.appendLine("----------------------------------------")

        if (records.isEmpty()) {
            sb.appendLine("Henüz kayıtlı ölçüm bulunmuyor.")
        } else {
            var totalLen = 0.0
            var totalArea = 0.0
            records.forEachIndexed { idx, rec ->
                sb.appendLine("${idx + 1}. ${rec.title(unit, sf)}")
                val det = rec.details(unit, sf)
                if (det.isNotBlank()) {
                    sb.appendLine("   ↳ $det")
                }
                when (rec) {
                    is MeasurementRecord.LengthRecord -> totalLen += rec.totalLengthRaw * sf
                    is MeasurementRecord.AreaRecord -> totalArea += rec.areaRaw * sf * sf
                    else -> {}
                }
            }
            sb.appendLine("----------------------------------------")
            if (totalLen > 0.0) {
                sb.appendLine("Toplam Uzunluk: ${unit.formatLength(totalLen)}")
            }
            if (totalArea > 0.0) {
                sb.appendLine("Toplam Alan: ${unit.formatArea(totalArea)}")
            }
        }
        return sb.toString()
    }

    private fun shareMeasurementTextReport(doc: CadDocument) {
        val report = buildMeasurementReportText(doc)
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("DWG Ölçüm Raporu", report))
        Toast.makeText(this, "Rapor panoya kopyalandı", Toast.LENGTH_SHORT).show()

        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "DWG Ölçüm Raporu - ${doc.fileName}")
            putExtra(Intent.EXTRA_TEXT, report)
        }
        startActivity(Intent.createChooser(intent, "Ölçüm Raporunu Paylaş"))
    }

    private fun showMeasurementHistoryDialog() {
        val doc = cadCanvas.document ?: return
        val report = buildMeasurementReportText(doc)

        AlertDialog.Builder(this)
            .setTitle("Kayıtlı Ölçümler (${cadCanvas.getMeasurements().size})")
            .setMessage(report)
            .setPositiveButton("Raporu Paylaş") { _, _ ->
                shareMeasurementTextReport(doc)
            }
            .setNeutralButton("Tümünü Sil") { _, _ ->
                cadCanvas.clearAllMeasurements()
            }
            .setNegativeButton("Kapat", null)
            .show()
    }

    // CadCanvasView.Listener callbacks
    override fun onStatusChanged(
        cursorWorld: Point2D,
        activeSnap: SnapPoint?,
        liveReadoutTitle: String,
        liveReadoutSubtitle: String
    ) {
        tvReadoutTitle.text = liveReadoutTitle
        tvReadoutSubtitle.text = liveReadoutSubtitle

        val unitSym = cadCanvas.currentUnit.symbol
        val sf = cadCanvas.scaleFactor
        val snapStr = if (activeSnap != null) " • 🎯 ${activeSnap.type.labelTr}" else ""
        tvCoordinates.text = String.format(
            Locale.US,
            "X: %.2f %s   Y: %.2f %s%s",
            cursorWorld.x * sf,
            unitSym,
            cursorWorld.y * sf,
            unitSym,
            snapStr
        )
    }

    override fun onEntitySelected(entity: CadEntity?) {
        // Handled in liveReadout
    }

    override fun onMeasurementsUpdated(records: List<MeasurementRecord>, draftPointsCount: Int) {
        val mode = cadCanvas.toolMode
        val showRow = (mode != ToolMode.PAN_SELECT) || records.isNotEmpty()
        measureActionRow.visibility = if (showRow) View.VISIBLE else View.GONE

        val canCommit = when (mode) {
            ToolMode.MEASURE_LENGTH -> draftPointsCount >= 2
            ToolMode.MEASURE_AREA -> draftPointsCount >= 3
            ToolMode.MEASURE_ANGLE -> draftPointsCount >= 3
            ToolMode.PAN_SELECT -> false
        }
        btnCommitDraft.visibility = if (canCommit) View.VISIBLE else View.GONE
        btnHistory.text = "Liste (${records.size})"
    }
}
