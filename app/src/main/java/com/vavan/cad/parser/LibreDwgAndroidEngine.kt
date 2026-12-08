/*
 * Vavan - 2D CAD (DWG/DXF) Viewer & Measurement Application for Android
 * Copyright (C) 2026 Vavan Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.vavan.cad.parser

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.JsonReader
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.vavan.cad.model.AutoCadPalette
import com.vavan.cad.model.BoundingBox
import com.vavan.cad.model.CadDocument
import com.vavan.cad.model.CadEntity
import com.vavan.cad.model.CadInitialView
import com.vavan.cad.model.CadLayer
import com.vavan.cad.model.CadXrefInfo
import com.vavan.cad.model.DrawingUnit
import com.vavan.cad.model.Point2D
import com.vavan.cad.model.XrefInsertTransform
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.StringReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/**
 * Full offline GNU LibreDWG (WebAssembly) engine for Android.
 * Parses real AutoCAD binary DWG files (R13, R14, 2000, 2004, 2007, 2010, 2013, 2018-2026: AC1012..AC1032).
 */
@SuppressLint("SetJavaScriptEnabled")
class LibreDwgAndroidEngine(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor()

    private var webView: WebView? = null
    private var isPageLoaded = false
    private val pendingQueue = ArrayList<Runnable>()

    @Volatile
    private var currentDwgBytes: ByteArray = ByteArray(0)

    private var activeJobId: Int = 0
    private var activeFileName: String = ""
    private var activeFilePath: String? = null
    private var activeFingerprint: Long = 0L
    private val chunkBuffer = StringBuilder(512 * 1024)
    private var onSuccessCallback: ((CadDocument) -> Unit)? = null
    private var onErrorCallback: ((String) -> Unit)? = null

    // Lightweight in-memory cache of the most recently parsed project for instant re-open
    @Volatile
    private var lastCachedFingerprint: Long = 0L
    @Volatile
    private var lastCachedDoc: CadDocument? = null

    init {
        initWebView()
    }

    private fun buildOkResponse(
        mimeType: String,
        encoding: String?,
        stream: InputStream,
        contentLength: Int? = null,
        noCache: Boolean = false
    ): WebResourceResponse {
        val headers = LinkedHashMap<String, String>()
        headers["Access-Control-Allow-Origin"] = "*"
        headers["Access-Control-Allow-Methods"] = "GET, HEAD, OPTIONS"
        headers["Cache-Control"] = if (noCache) {
            "no-store, no-cache, must-revalidate"
        } else {
            "public, max-age=86400"
        }
        if (contentLength != null && contentLength >= 0) {
            headers["Content-Length"] = contentLength.toString()
        }
        return WebResourceResponse(mimeType, encoding, 200, "OK", headers, stream)
    }

    private fun initWebView() {
        val wv = WebView(context.applicationContext)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            cacheMode = WebSettings.LOAD_DEFAULT
        }
        wv.addJavascriptInterface(JsBridge(), "AndroidDwgBridge")
        wv.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                return true
            }
        }
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url ?: return null
                if (url.host != "dwgengine.local") return null
                val path = url.path?.trimStart('/') ?: ""
                return try {
                    when (path) {
                        "dwg_worker.html" -> buildOkResponse(
                            "text/html",
                            "UTF-8",
                            context.assets.open("libredwg/dwg_worker.html")
                        )
                        "libredwg-web.js" -> buildOkResponse(
                            "application/javascript",
                            "UTF-8",
                            context.assets.open("libredwg/libredwg-web.js")
                        )
                        "libredwg-web.umd.js" -> buildOkResponse(
                            "application/javascript",
                            "UTF-8",
                            context.assets.open("libredwg/libredwg-web.umd.js")
                        )
                        "libredwg-web.wasm" -> buildOkResponse(
                            "application/wasm",
                            null,
                            context.assets.open("libredwg/libredwg-web.wasm")
                        )
                        "current.dwg" -> {
                            val snapshot = currentDwgBytes
                            buildOkResponse(
                                "application/octet-stream",
                                null,
                                ByteArrayInputStream(snapshot),
                                contentLength = snapshot.size,
                                noCache = true
                            )
                        }
                        else -> null
                    }
                } catch (e: Exception) {
                    null
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                isPageLoaded = true
                val tasks = ArrayList(pendingQueue)
                pendingQueue.clear()
                tasks.forEach { it.run() }
            }
        }
        wv.loadUrl("https://dwgengine.local/dwg_worker.html")
        webView = wv
    }

    private fun computeFastFingerprint(bytes: ByteArray, fileName: String): Long {
        var h = -3750763034362895579L xor bytes.size.toLong()
        for (i in 0 until fileName.length) {
            h = (h xor fileName[i].code.toLong()) * 1099511628211L
        }
        val n = bytes.size
        if (n > 0) {
            val step = max(1, n / 256)
            var idx = 0
            while (idx < n) {
                h = (h xor (bytes[idx].toLong() and 0xFFL)) * 1099511628211L
                idx += step
            }
            val tailStart = max(0, n - 64)
            for (k in tailStart until n) {
                h = (h xor (bytes[k].toLong() and 0xFFL)) * 1099511628211L
            }
        }
        return if (h == 0L) 1L else h
    }

    private fun cloneCachedDocument(src: CadDocument, fileName: String, filePath: String?): CadDocument {
        val clonedLayers = LinkedHashMap<String, CadLayer>(src.layers.size)
        for ((k, v) in src.layers) {
            clonedLayers[k] = v.copy()
        }
        val clonedXrefs = ArrayList<CadXrefInfo>(src.xrefs.size)
        for (x in src.xrefs) {
            clonedXrefs.add(x.copy(isLoaded = false, resolvedFilePath = null, loadedEntityCount = 0))
        }
        return CadDocument(
            fileName = fileName,
            filePath = filePath ?: src.filePath,
            formatVersion = src.formatVersion,
            layers = clonedLayers,
            entities = ArrayList(src.entities),
            bounds = src.bounds,
            defaultUnit = src.defaultUnit,
            embeddedPreview = src.embeddedPreview,
            xrefs = clonedXrefs,
            initialView = src.initialView
        )
    }

    fun parseCadBytesAsync(
        bytes: ByteArray,
        fileName: String,
        filePath: String?,
        onSuccess: (CadDocument) -> Unit,
        onError: (String) -> Unit
    ) {
        val fingerprint = computeFastFingerprint(bytes, fileName)
        val cached = lastCachedDoc
        if (cached != null && lastCachedFingerprint == fingerprint) {
            val copy = cloneCachedDocument(cached, fileName, filePath)
            mainHandler.post { onSuccess(copy) }
            return
        }

        // Fast path 1: Our structured DFV1 sample DWG or ASCII DXF
        val isStructuredSample = bytes.size > 0x28 &&
            String(bytes, 0x20, 4, StandardCharsets.US_ASCII) == "DFV1"
        val isDxf = !String(bytes, 0, min(bytes.size, 6), StandardCharsets.US_ASCII).startsWith("AC10")

        if (isStructuredSample || isDxf) {
            bgExecutor.execute {
                try {
                    val doc = CadParserEngine.parseBytes(bytes, fileName, filePath)
                    lastCachedFingerprint = fingerprint
                    lastCachedDoc = cloneCachedDocument(doc, fileName, filePath)
                    mainHandler.post { onSuccess(doc) }
                } catch (e: Exception) {
                    mainHandler.post { onError(e.message ?: "Dosya ayrıştırılamadı") }
                }
            }
            return
        }

        // Real AutoCAD binary DWG (AC1012..AC1032) -> Run GNU LibreDWG WASM Engine
        val task = Runnable {
            activeJobId++
            val jobId = activeJobId
            currentDwgBytes = bytes
            activeFileName = fileName
            activeFilePath = filePath
            activeFingerprint = fingerprint
            chunkBuffer.setLength(0)
            onSuccessCallback = onSuccess
            onErrorCallback = onError
            webView?.evaluateJavascript("window.parseCurrentDwg($jobId);", null)
        }

        if (isPageLoaded) {
            task.run()
        } else {
            pendingQueue.add(task)
        }
    }

    private inner class JsBridge {
        @JavascriptInterface
        fun getDwgBase64(): String {
            val snapshot = currentDwgBytes
            if (snapshot.isEmpty()) return ""
            return android.util.Base64.encodeToString(snapshot, android.util.Base64.NO_WRAP)
        }

        @JavascriptInterface
        fun onJsonChunk(jobId: Int, chunk: String) {
            if (jobId != activeJobId) return
            synchronized(chunkBuffer) {
                chunkBuffer.append(chunk)
            }
        }

        @JavascriptInterface
        fun onParseSuccess(jobId: Int) {
            if (jobId != activeJobId) return
            val fullJson = synchronized(chunkBuffer) {
                val s = chunkBuffer.toString()
                chunkBuffer.setLength(0)
                if (chunkBuffer.capacity() > 2 * 1024 * 1024) {
                    chunkBuffer.trimToSize()
                }
                s
            }
            val fName = activeFileName
            val fPath = activeFilePath
            val fp = activeFingerprint
            val rawBytes = currentDwgBytes

            bgExecutor.execute {
                try {
                    val doc = decodeFlattenedJson(fullJson, fName, fPath, rawBytes)
                    lastCachedFingerprint = fp
                    lastCachedDoc = cloneCachedDocument(doc, fName, fPath)
                    mainHandler.post { onSuccessCallback?.invoke(doc) }
                } catch (e: Exception) {
                    mainHandler.post {
                        onErrorCallback?.invoke("DWG verisi işlenirken hata: ${e.message}")
                    }
                }
            }
        }

        @JavascriptInterface
        fun onParseError(jobId: Int, message: String) {
            if (jobId != activeJobId) return
            val fName = activeFileName
            val fPath = activeFilePath
            val rawBytes = currentDwgBytes

            // Fallback to CadParserEngine if LibreDWG fails on a damaged file
            bgExecutor.execute {
                try {
                    val doc = CadParserEngine.parseBytes(rawBytes, fName, fPath)
                    mainHandler.post { onSuccessCallback?.invoke(doc) }
                } catch (_: Exception) {
                    mainHandler.post { onErrorCallback?.invoke(message) }
                }
            }
        }
    }

    /**
     * Zero-allocation fast JSON decoder with automatic fallback to Android's JsonReader.
     */
    private fun decodeFlattenedJson(
        json: String,
        fileName: String,
        filePath: String?,
        rawBytes: ByteArray
    ): CadDocument {
        return try {
            decodeFlattenedJsonFast(json, fileName, filePath, rawBytes)
        } catch (_: Exception) {
            decodeFlattenedJsonFallback(json, fileName, filePath, rawBytes)
        }
    }

    private fun decodeFlattenedJsonFast(
        json: String,
        fileName: String,
        filePath: String?,
        rawBytes: ByteArray
    ): CadDocument {
        var versionStr = "AutoCAD DWG"
        var insUnits = 0
        var initialView: CadInitialView? = null
        val layerNames = ArrayList<String>(64)
        val layerList = ArrayList<CadLayer>(64)
        val layers = LinkedHashMap<String, CadLayer>(64)
        val entities = ArrayList<CadEntity>(16384)
        val xrefs = ArrayList<CadXrefInfo>()

        val reader = FastJsonCursor(json)
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextString()) {
                "version" -> versionStr = reader.nextString()
                "insUnits" -> insUnits = reader.nextInt()
                "layers" -> {
                    reader.beginArray()
                    while (reader.hasNext()) {
                        reader.beginArray()
                        val name = reader.nextString()
                        val aci = reader.nextInt()
                        val rgb = reader.nextInt()
                        val visible = reader.nextInt() != 0
                        reader.endArray()

                        val color = if (rgb > 0) {
                            (0xFF000000.toInt() or (rgb and 0xFFFFFF))
                        } else {
                            AutoCadPalette.aciToColor(aci)
                        }
                        val cadLayer = CadLayer(name, color, visible)
                        layerNames.add(name)
                        layerList.add(cadLayer)
                        layers[name] = cadLayer
                    }
                    reader.endArray()
                }
                "entities" -> {
                    reader.beginArray()
                    while (reader.hasNext()) {
                        reader.beginArray()
                        val typeCode = reader.nextInt()
                        val layerIdx = reader.nextInt()
                        val rawColorOverride = reader.nextLong()
                        val layerObj: CadLayer = if (layerIdx in 0 until layerList.size) {
                            layerList[layerIdx]
                        } else {
                            layers.getOrPut("0") {
                                val l = CadLayer("0", Color.WHITE, true)
                                layerNames.add("0")
                                layerList.add(l)
                                l
                            }
                        }
                        val layerName = layerObj.name
                        val colorOverride: Int? = when {
                            rawColorOverride <= 0L -> null
                            rawColorOverride < 256L -> AutoCadPalette.aciToColor(rawColorOverride.toInt())
                            else -> rawColorOverride.toInt()
                        }

                        val ent: CadEntity? = when (typeCode) {
                            0 -> { // LINE
                                val x1 = reader.nextDouble()
                                val y1 = reader.nextDouble()
                                val x2 = reader.nextDouble()
                                val y2 = reader.nextDouble()
                                val isHatch = if (reader.hasNext()) reader.nextInt() != 0 else false
                                while (reader.hasNext()) reader.skipValue()
                                if (x1.isFinite() && y1.isFinite() && x2.isFinite() && y2.isFinite()) {
                                    CadEntity.LineEntity(
                                        Point2D(x1, y1),
                                        Point2D(x2, y2),
                                        layerName,
                                        colorOverride,
                                        isHatchPattern = isHatch
                                    )
                                } else null
                            }
                            1 -> { // POLYLINE
                                val closed = reader.nextInt() != 0
                                val pts = ArrayList<Point2D>(8)
                                reader.beginArray()
                                while (reader.hasNext()) {
                                    val px = reader.nextDouble()
                                    val py = if (reader.hasNext()) reader.nextDouble() else 0.0
                                    if (px.isFinite() && py.isFinite()) {
                                        pts.add(Point2D(px, py))
                                    }
                                }
                                reader.endArray()
                                val fillAlpha = if (reader.hasNext()) reader.nextInt().coerceIn(0, 255) else 0
                                while (reader.hasNext()) reader.skipValue()
                                if (pts.size >= 2) {
                                    CadEntity.PolylineEntity(
                                        pts,
                                        closed,
                                        layerName,
                                        colorOverride,
                                        fillAlpha = fillAlpha
                                    )
                                } else null
                            }
                            2 -> { // CIRCLE
                                val cx = reader.nextDouble()
                                val cy = reader.nextDouble()
                                val r = reader.nextDouble()
                                if (cx.isFinite() && cy.isFinite() && r.isFinite() && r > 0.0) {
                                    CadEntity.CircleEntity(Point2D(cx, cy), r, layerName, colorOverride)
                                } else null
                            }
                            3 -> { // ARC
                                val cx = reader.nextDouble()
                                val cy = reader.nextDouble()
                                val r = reader.nextDouble()
                                val sDeg = reader.nextDouble()
                                val eDeg = reader.nextDouble()
                                if (cx.isFinite() && cy.isFinite() && r.isFinite() && r > 0.0) {
                                    CadEntity.ArcEntity(
                                        Point2D(cx, cy),
                                        r,
                                        sDeg,
                                        eDeg,
                                        layerName,
                                        colorOverride
                                    )
                                } else null
                            }
                            4 -> { // TEXT
                                val tx = reader.nextDouble()
                                val ty = reader.nextDouble()
                                val th = reader.nextDouble()
                                val rot = reader.nextDouble()
                                val text = reader.nextString()
                                val hAlign = if (reader.hasNext()) reader.nextInt() else 0
                                val vAlign = if (reader.hasNext()) reader.nextInt() else 0
                                val wf = if (reader.hasNext()) reader.nextDouble() else 1.0
                                while (reader.hasNext()) reader.skipValue()
                                if (tx.isFinite() && ty.isFinite() && text.isNotBlank()) {
                                    CadEntity.TextEntity(
                                        Point2D(tx, ty),
                                        text,
                                        th.coerceAtLeast(0.001),
                                        rot,
                                        layerName,
                                        colorOverride,
                                        hAlign = hAlign,
                                        vAlign = vAlign,
                                        widthFactor = wf.coerceIn(0.3, 3.0)
                                    )
                                } else null
                            }
                            else -> {
                                while (reader.hasNext()) reader.skipValue()
                                null
                            }
                        }
                        reader.endArray()

                        if (ent != null) {
                            entities.add(ent)
                            layerObj.entityCount++
                        }
                    }
                    reader.endArray()
                }
                "xrefs" -> {
                    reader.beginArray()
                    while (reader.hasNext()) {
                        reader.beginArray()
                        val blockName = reader.nextString()
                        val xrefPath = reader.nextString()
                        val inserts = ArrayList<XrefInsertTransform>()
                        reader.beginArray()
                        while (reader.hasNext()) {
                            reader.beginArray()
                            val ix = reader.nextDouble()
                            val iy = reader.nextDouble()
                            val sx = reader.nextDouble()
                            val sy = reader.nextDouble()
                            val rotDeg = reader.nextDouble()
                            val lyr = if (reader.hasNext()) reader.nextString() else "0"
                            while (reader.hasNext()) reader.skipValue()
                            reader.endArray()
                            inserts.add(
                                XrefInsertTransform(
                                    insX = if (ix.isFinite()) ix else 0.0,
                                    insY = if (iy.isFinite()) iy else 0.0,
                                    scaleX = if (sx.isFinite() && sx != 0.0) sx else 1.0,
                                    scaleY = if (sy.isFinite() && sy != 0.0) sy else 1.0,
                                    rotationDeg = if (rotDeg.isFinite()) rotDeg else 0.0,
                                    layerName = lyr
                                )
                            )
                        }
                        reader.endArray()
                        while (reader.hasNext()) reader.skipValue()
                        reader.endArray()
                        if (blockName.isNotBlank()) {
                            xrefs.add(
                                CadXrefInfo(
                                    blockName = blockName,
                                    rawXrefPath = xrefPath,
                                    inserts = inserts
                                )
                            )
                        }
                    }
                    reader.endArray()
                }
                "initialView" -> {
                    reader.beginArray()
                    val cx = if (reader.hasNext()) reader.nextDouble() else 0.0
                    val cy = if (reader.hasNext()) reader.nextDouble() else 0.0
                    val vh = if (reader.hasNext()) reader.nextDouble() else 0.0
                    val ar = if (reader.hasNext()) reader.nextDouble() else 0.0
                    while (reader.hasNext()) reader.skipValue()
                    reader.endArray()
                    if (cx.isFinite() && cy.isFinite() && vh.isFinite() && vh > 1e-4) {
                        initialView = CadInitialView(cx, cy, vh, if (ar.isFinite() && ar > 0.0) ar else 0.0)
                    }
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()

        return buildDocumentResult(versionStr, insUnits, layers, entities, xrefs, initialView, fileName, filePath, rawBytes)
    }

    private fun decodeFlattenedJsonFallback(
        json: String,
        fileName: String,
        filePath: String?,
        rawBytes: ByteArray
    ): CadDocument {
        var versionStr = "AutoCAD DWG"
        var insUnits = 0
        var initialView: CadInitialView? = null
        val layerNames = ArrayList<String>()
        val layers = LinkedHashMap<String, CadLayer>()
        val entities = ArrayList<CadEntity>(4096)
        val xrefs = ArrayList<CadXrefInfo>()

        JsonReader(StringReader(json)).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "version" -> versionStr = reader.nextString()
                    "insUnits" -> insUnits = reader.nextInt()
                    "layers" -> {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            reader.beginArray()
                            val name = reader.nextString()
                            val aci = reader.nextInt()
                            val rgb = reader.nextInt()
                            val visible = reader.nextInt() != 0
                            reader.endArray()

                            val color = if (rgb > 0) {
                                (0xFF000000.toInt() or (rgb and 0xFFFFFF))
                            } else {
                                AutoCadPalette.aciToColor(aci)
                            }
                            layerNames.add(name)
                            layers[name] = CadLayer(name, color, visible)
                        }
                        reader.endArray()
                    }
                    "entities" -> {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            reader.beginArray()
                            val typeCode = reader.nextInt()
                            val layerIdx = reader.nextInt()
                            val rawColorOverride = reader.nextLong()
                            val layerName = layerNames.getOrElse(layerIdx) { "0" }
                            val colorOverride: Int? = when {
                                rawColorOverride <= 0L -> null
                                rawColorOverride < 256L -> AutoCadPalette.aciToColor(rawColorOverride.toInt())
                                else -> rawColorOverride.toInt()
                            }

                            val ent: CadEntity? = when (typeCode) {
                                0 -> {
                                    val x1 = reader.nextDouble()
                                    val y1 = reader.nextDouble()
                                    val x2 = reader.nextDouble()
                                    val y2 = reader.nextDouble()
                                    val isHatch = if (reader.hasNext()) reader.nextInt() != 0 else false
                                    while (reader.hasNext()) reader.skipValue()
                                    if (x1.isFinite() && y1.isFinite() && x2.isFinite() && y2.isFinite()) {
                                        CadEntity.LineEntity(
                                            Point2D(x1, y1),
                                            Point2D(x2, y2),
                                            layerName,
                                            colorOverride,
                                            isHatchPattern = isHatch
                                        )
                                    } else null
                                }
                                1 -> {
                                    val closed = reader.nextInt() != 0
                                    val pts = ArrayList<Point2D>()
                                    reader.beginArray()
                                    while (reader.hasNext()) {
                                        val px = reader.nextDouble()
                                        val py = if (reader.hasNext()) reader.nextDouble() else 0.0
                                        if (px.isFinite() && py.isFinite()) {
                                            pts.add(Point2D(px, py))
                                        }
                                    }
                                    reader.endArray()
                                    val fillAlpha = if (reader.hasNext()) reader.nextInt().coerceIn(0, 255) else 0
                                    while (reader.hasNext()) reader.skipValue()
                                    if (pts.size >= 2) {
                                        CadEntity.PolylineEntity(
                                            pts,
                                            closed,
                                            layerName,
                                            colorOverride,
                                            fillAlpha = fillAlpha
                                        )
                                    } else null
                                }
                                2 -> {
                                    val cx = reader.nextDouble()
                                    val cy = reader.nextDouble()
                                    val r = reader.nextDouble()
                                    if (cx.isFinite() && cy.isFinite() && r.isFinite() && r > 0.0) {
                                        CadEntity.CircleEntity(Point2D(cx, cy), r, layerName, colorOverride)
                                    } else null
                                }
                                3 -> {
                                    val cx = reader.nextDouble()
                                    val cy = reader.nextDouble()
                                    val r = reader.nextDouble()
                                    val sDeg = reader.nextDouble()
                                    val eDeg = reader.nextDouble()
                                    if (cx.isFinite() && cy.isFinite() && r.isFinite() && r > 0.0) {
                                        CadEntity.ArcEntity(
                                            Point2D(cx, cy),
                                            r,
                                            sDeg,
                                            eDeg,
                                            layerName,
                                            colorOverride
                                        )
                                    } else null
                                }
                                4 -> {
                                    val tx = reader.nextDouble()
                                    val ty = reader.nextDouble()
                                    val th = reader.nextDouble()
                                    val rot = reader.nextDouble()
                                    val text = reader.nextString()
                                    val hAlign = if (reader.hasNext()) reader.nextInt() else 0
                                    val vAlign = if (reader.hasNext()) reader.nextInt() else 0
                                    val wf = if (reader.hasNext()) reader.nextDouble() else 1.0
                                    while (reader.hasNext()) reader.skipValue()
                                    if (tx.isFinite() && ty.isFinite() && text.isNotBlank()) {
                                        CadEntity.TextEntity(
                                            Point2D(tx, ty),
                                            text,
                                            th.coerceAtLeast(0.001),
                                            rot,
                                            layerName,
                                            colorOverride,
                                            hAlign = hAlign,
                                            vAlign = vAlign,
                                            widthFactor = wf.coerceIn(0.3, 3.0)
                                        )
                                    } else null
                                }
                                else -> {
                                    while (reader.hasNext()) reader.skipValue()
                                    null
                                }
                            }
                            reader.endArray()

                            if (ent != null) {
                                entities.add(ent)
                                val layer = layers.getOrPut(layerName) {
                                    CadLayer(layerName, Color.WHITE, true)
                                }
                                layer.entityCount++
                            }
                        }
                        reader.endArray()
                    }
                    "xrefs" -> {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            reader.beginArray()
                            val blockName = reader.nextString()
                            val xrefPath = reader.nextString()
                            val inserts = ArrayList<XrefInsertTransform>()
                            reader.beginArray()
                            while (reader.hasNext()) {
                                reader.beginArray()
                                val ix = reader.nextDouble()
                                val iy = reader.nextDouble()
                                val sx = reader.nextDouble()
                                val sy = reader.nextDouble()
                                val rotDeg = reader.nextDouble()
                                val lyr = if (reader.hasNext()) reader.nextString() else "0"
                                while (reader.hasNext()) reader.skipValue()
                                reader.endArray()
                                inserts.add(
                                    XrefInsertTransform(
                                        insX = if (ix.isFinite()) ix else 0.0,
                                        insY = if (iy.isFinite()) iy else 0.0,
                                        scaleX = if (sx.isFinite() && sx != 0.0) sx else 1.0,
                                        scaleY = if (sy.isFinite() && sy != 0.0) sy else 1.0,
                                        rotationDeg = if (rotDeg.isFinite()) rotDeg else 0.0,
                                        layerName = lyr
                                    )
                                )
                            }
                            reader.endArray()
                            while (reader.hasNext()) reader.skipValue()
                            reader.endArray()
                            if (blockName.isNotBlank()) {
                                xrefs.add(
                                    CadXrefInfo(
                                        blockName = blockName,
                                        rawXrefPath = xrefPath,
                                        inserts = inserts
                                    )
                                )
                            }
                        }
                        reader.endArray()
                    }
                    "initialView" -> {
                        reader.beginArray()
                        val cx = if (reader.hasNext()) reader.nextDouble() else 0.0
                        val cy = if (reader.hasNext()) reader.nextDouble() else 0.0
                        val vh = if (reader.hasNext()) reader.nextDouble() else 0.0
                        val ar = if (reader.hasNext()) reader.nextDouble() else 0.0
                        while (reader.hasNext()) reader.skipValue()
                        reader.endArray()
                        if (cx.isFinite() && cy.isFinite() && vh.isFinite() && vh > 1e-4) {
                            initialView = CadInitialView(cx, cy, vh, if (ar.isFinite() && ar > 0.0) ar else 0.0)
                        }
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
        }

        return buildDocumentResult(versionStr, insUnits, layers, entities, xrefs, initialView, fileName, filePath, rawBytes)
    }

    private fun buildDocumentResult(
        versionStr: String,
        insUnits: Int,
        layers: LinkedHashMap<String, CadLayer>,
        entities: List<CadEntity>,
        xrefs: MutableList<CadXrefInfo>,
        initialView: CadInitialView?,
        fileName: String,
        filePath: String?,
        rawBytes: ByteArray
    ): CadDocument {
        // If the DWG file was corrupted and LibreDWG returned 0 entities and 0 xrefs, fall back to CadParserEngine
        if (entities.isEmpty() && xrefs.isEmpty()) {
            return CadParserEngine.parseBytes(rawBytes, fileName, filePath)
        }

        val bounds = computeSmartBounds(entities, layers)
        val unit = when (insUnits) {
            1 -> DrawingUnit.INCH
            4 -> DrawingUnit.MM
            5 -> DrawingUnit.CM
            6 -> DrawingUnit.M
            else -> {
                // Auto-infer unit from drawing span if INSUNITS == 0 (Unspecified)
                val span = max(bounds.width, bounds.height)
                when {
                    span in 5.0..350.0 -> DrawingUnit.M
                    span > 15000.0 -> DrawingUnit.MM
                    else -> DrawingUnit.CM
                }
            }
        }

        return CadDocument(
            fileName = fileName,
            filePath = filePath,
            formatVersion = versionStr,
            layers = layers,
            entities = entities,
            bounds = bounds,
            defaultUnit = unit,
            xrefs = xrefs,
            initialView = initialView
        )
    }

    /**
     * Computes outlier-resistant bounding box using visible entities and at most 2,048 sampled centers
     * so hidden layers or stray construction points at (0,0) in UTM drawings don't distort Zoom Extents.
     */
    private fun computeSmartBounds(
        entities: List<CadEntity>,
        layers: Map<String, CadLayer>? = null
    ): BoundingBox {
        if (entities.isEmpty()) return BoundingBox(0.0, 0.0, 1000.0, 800.0)
        val activeEntities = if (layers != null) {
            val vis = entities.filter { layers[it.layer]?.visible != false }
            if (vis.isNotEmpty()) vis else entities
        } else {
            entities
        }
        val n = activeEntities.size
        if (n < 20) return CadParserEngine.computeBounds(activeEntities)

        val step = max(1, n / 2048)
        val sampleCap = (n + step - 1) / step
        val xs = DoubleArray(sampleCap)
        val ys = DoubleArray(sampleCap)
        var sCount = 0

        var fullMinX = Double.POSITIVE_INFINITY
        var fullMinY = Double.POSITIVE_INFINITY
        var fullMaxX = Double.NEGATIVE_INFINITY
        var fullMaxY = Double.NEGATIVE_INFINITY

        for (i in 0 until n) {
            val b = activeEntities[i].boundingBox()
            if (b.minX < fullMinX) fullMinX = b.minX
            if (b.minY < fullMinY) fullMinY = b.minY
            if (b.maxX > fullMaxX) fullMaxX = b.maxX
            if (b.maxY > fullMaxY) fullMaxY = b.maxY

            if (i % step == 0 && sCount < sampleCap) {
                xs[sCount] = b.centerX
                ys[sCount] = b.centerY
                sCount++
            }
        }

        if (!fullMinX.isFinite() || !fullMaxX.isFinite()) {
            return BoundingBox(0.0, 0.0, 1000.0, 800.0)
        }
        val full = BoundingBox(fullMinX, fullMinY, fullMaxX, fullMaxY)
        if (sCount < 10) return full

        xs.sort(0, sCount)
        ys.sort(0, sCount)

        // Check both 10%..90% (to reject secondary side sheets/tables far away) and 2%..98% (for stray outliers)
        val p10 = (sCount * 0.10).toInt().coerceIn(0, sCount - 1)
        val p90 = (sCount * 0.90).toInt().coerceIn(0, sCount - 1)
        val iqrMinX = xs[p10]
        val iqrMaxX = xs[p90]
        val iqrMinY = ys[p10]
        val iqrMaxY = ys[p90]
        val iqrW = max(1e-3, iqrMaxX - iqrMinX)
        val iqrH = max(1e-3, iqrMaxY - iqrMinY)

        if (full.width > iqrW * 5.0 || full.height > iqrH * 5.0) {
            val allowedIqr = BoundingBox(
                iqrMinX - iqrW * 0.85,
                iqrMinY - iqrH * 0.85,
                iqrMaxX + iqrW * 0.85,
                iqrMaxY + iqrH * 0.85
            )
            var minX = Double.POSITIVE_INFINITY
            var minY = Double.POSITIVE_INFINITY
            var maxX = Double.NEGATIVE_INFINITY
            var maxY = Double.NEGATIVE_INFINITY
            var count = 0
            for (ent in activeEntities) {
                val b = ent.boundingBox()
                if (b.intersects(allowedIqr)) {
                    if (b.minX < minX) minX = b.minX
                    if (b.minY < minY) minY = b.minY
                    if (b.maxX > maxX) maxX = b.maxX
                    if (b.maxY > maxY) maxY = b.maxY
                    count++
                }
            }
            if (count >= (n * 0.65).toInt() && minX.isFinite() && maxX.isFinite()) {
                return BoundingBox(minX, minY, maxX, maxY)
            }
        }

        val p02 = (sCount * 0.02).toInt().coerceIn(0, sCount - 1)
        val p98 = (sCount * 0.98).toInt().coerceIn(0, sCount - 1)

        val coreMinX = xs[p02]
        val coreMaxX = xs[p98]
        val coreMinY = ys[p02]
        val coreMaxY = ys[p98]

        val coreW = max(1e-3, coreMaxX - coreMinX)
        val coreH = max(1e-3, coreMaxY - coreMinY)

        // If full bounds are > 3.5x larger than the 2%..98% core cluster, filter to entities near the core cluster
        if (full.width > coreW * 3.5 || full.height > coreH * 3.5) {
            val marginX = coreW * 0.65
            val marginY = coreH * 0.65
            val allowedBox = BoundingBox(
                coreMinX - marginX,
                coreMinY - marginY,
                coreMaxX + marginX,
                coreMaxY + marginY
            )
            var minX = Double.POSITIVE_INFINITY
            var minY = Double.POSITIVE_INFINITY
            var maxX = Double.NEGATIVE_INFINITY
            var maxY = Double.NEGATIVE_INFINITY
            var count = 0
            for (ent in activeEntities) {
                val b = ent.boundingBox()
                if (b.intersects(allowedBox)) {
                    if (b.minX < minX) minX = b.minX
                    if (b.minY < minY) minY = b.minY
                    if (b.maxX > maxX) maxX = b.maxX
                    if (b.maxY > maxY) maxY = b.maxY
                    count++
                }
            }
            if (count > n / 2 && minX.isFinite() && maxX.isFinite()) {
                return BoundingBox(minX, minY, maxX, maxY)
            }
        }
        return full
    }

    /**
     * Lock-free, zero-allocation primitive JSON cursor for LibreDWG flattened arrays.
     */
    private class FastJsonCursor(private val src: String) {
        private val len = src.length
        private var pos = 0
        private val sb = StringBuilder(64)

        fun skipWsAndSeparators() {
            var i = pos
            val n = len
            while (i < n) {
                val c = src[i]
                if (c <= ' ' || c == ',' || c == ':') {
                    i++
                } else {
                    break
                }
            }
            pos = i
        }

        fun beginObject() {
            skipWsAndSeparators()
            if (pos < len && src[pos] == '{') pos++
        }

        fun endObject() {
            skipWsAndSeparators()
            if (pos < len && src[pos] == '}') pos++
        }

        fun beginArray() {
            skipWsAndSeparators()
            if (pos < len && src[pos] == '[') pos++
        }

        fun endArray() {
            skipWsAndSeparators()
            if (pos < len && src[pos] == ']') pos++
        }

        fun hasNext(): Boolean {
            skipWsAndSeparators()
            if (pos >= len) return false
            val c = src[pos]
            return c != ']' && c != '}'
        }

        fun nextString(): String {
            skipWsAndSeparators()
            var i = pos
            val n = len
            if (i >= n || src[i] != '"') {
                throw IllegalStateException("Expected '\"' at $i")
            }
            i++
            val start = i
            var hasEscape = false
            while (i < n) {
                val c = src[i]
                if (c == '"') {
                    pos = i + 1
                    if (!hasEscape) {
                        return src.substring(start, i)
                    }
                    break
                } else if (c == '\\') {
                    hasEscape = true
                    i += 2
                } else {
                    i++
                }
            }
            sb.setLength(0)
            var k = start
            val end = pos - 1
            while (k < end) {
                val c = src[k++]
                if (c == '\\' && k <= end) {
                    when (val esc = src[k++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (k + 4 <= end) {
                                val hex = src.substring(k, k + 4).toInt(16)
                                sb.append(hex.toChar())
                                k += 4
                            }
                        }
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(c)
                }
            }
            return sb.toString()
        }

        fun nextInt(): Int = nextLong().toInt()

        fun nextLong(): Long {
            skipWsAndSeparators()
            var i = pos
            val n = len
            if (i >= n) return 0L
            var neg = false
            val first = src[i]
            if (first == '-') {
                neg = true
                i++
            } else if (first == '+') {
                i++
            }
            var acc = 0L
            while (i < n) {
                val c = src[i]
                if (c in '0'..'9') {
                    acc = acc * 10L + (c.code - 48)
                    i++
                } else if (c == '.' || c == 'e' || c == 'E') {
                    return nextDouble().toLong()
                } else {
                    break
                }
            }
            pos = i
            return if (neg) -acc else acc
        }

        fun nextDouble(): Double {
            skipWsAndSeparators()
            var i = pos
            val n = len
            if (i >= n) return 0.0
            val start = i
            var neg = false
            val first = src[i]
            if (first == '-') {
                neg = true
                i++
            } else if (first == '+') {
                i++
            }
            var intPart = 0L
            var digits = 0
            while (i < n) {
                val c = src[i]
                if (c in '0'..'9') {
                    intPart = intPart * 10L + (c.code - 48)
                    digits++
                    i++
                } else {
                    break
                }
            }
            var fracPart = 0L
            var fracDiv = 1.0
            if (i < n && src[i] == '.') {
                i++
                while (i < n) {
                    val c = src[i]
                    if (c in '0'..'9') {
                        if (fracDiv < 1e15) {
                            fracPart = fracPart * 10L + (c.code - 48)
                            fracDiv *= 10.0
                        }
                        digits++
                        i++
                    } else {
                        break
                    }
                }
            }
            if (i < n && (src[i] == 'e' || src[i] == 'E' || digits > 17)) {
                while (i < n) {
                    val c = src[i]
                    if (c <= ' ' || c == ',' || c == ']' || c == '}') break
                    i++
                }
                pos = i
                return src.substring(start, i).toDoubleOrNull() ?: 0.0
            }
            pos = i
            val res = intPart.toDouble() + (if (fracDiv > 1.0) fracPart.toDouble() / fracDiv else 0.0)
            return if (neg) -res else res
        }

        fun skipValue() {
            skipWsAndSeparators()
            if (pos >= len) return
            when (src[pos]) {
                '"' -> nextString()
                '[', '{' -> {
                    var depth = 0
                    var inStr = false
                    var i = pos
                    val n = len
                    while (i < n) {
                        val c = src[i]
                        if (inStr) {
                            if (c == '\\') {
                                i += 2
                                continue
                            } else if (c == '"') {
                                inStr = false
                            }
                        } else {
                            if (c == '"') {
                                inStr = true
                            } else if (c == '[' || c == '{') {
                                depth++
                            } else if (c == ']' || c == '}') {
                                depth--
                                if (depth <= 0) {
                                    pos = i + 1
                                    return
                                }
                            }
                        }
                        i++
                    }
                    pos = n
                }
                else -> {
                    var i = pos
                    val n = len
                    while (i < n) {
                        val c = src[i]
                        if (c <= ' ' || c == ',' || c == ']' || c == '}' || c == ':') break
                        i++
                    }
                    pos = i
                }
            }
        }
    }

    fun destroy() {
        webView?.destroy()
        webView = null
        bgExecutor.shutdownNow()
    }
}
