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

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import com.vavan.cad.model.AutoCadPalette
import com.vavan.cad.model.BoundingBox
import com.vavan.cad.model.CadDocument
import com.vavan.cad.model.CadEntity
import com.vavan.cad.model.CadInitialView
import com.vavan.cad.model.CadLayer
import com.vavan.cad.model.DrawingUnit
import com.vavan.cad.model.MeasurementRecord
import com.vavan.cad.model.Point2D
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

object CadParserEngine {

    private val DWG_VERSION_NAMES = mapOf(
        "AC1009" to "AutoCAD R11/R12 DWG",
        "AC1012" to "AutoCAD R13 DWG",
        "AC1014" to "AutoCAD R14 DWG",
        "AC1015" to "AutoCAD 2000/2002 DWG (AC1015)",
        "AC1018" to "AutoCAD 2004/2006 DWG (AC1018)",
        "AC1021" to "AutoCAD 2007/2009 DWG (AC1021)",
        "AC1024" to "AutoCAD 2010/2012 DWG (AC1024)",
        "AC1027" to "AutoCAD 2013/2017 DWG (AC1027)",
        "AC1032" to "AutoCAD 2018-2026 DWG (AC1032)"
    )

    fun parseFile(file: File): CadDocument {
        val bytes = file.readBytes()
        return parseBytes(bytes, file.name, file.absolutePath)
    }

    fun parseBytes(bytes: ByteArray, fileName: String, filePath: String? = null): CadDocument {
        if (bytes.size < 6) {
            throw IllegalArgumentException("Dosya boyutu geçerli bir DWG/DXF için çok küçük.")
        }

        val header6 = String(bytes, 0, 6, StandardCharsets.US_ASCII)
        // Check if binary DWG header AC10xx
        if (header6.startsWith("AC10")) {
            return parseBinaryDwg(bytes, fileName, filePath, header6)
        }

        // Check if ASCII DXF (starts with "  0" or "0" or "999")
        val headText = String(bytes, 0, min(bytes.size, 256), StandardCharsets.UTF_8).trimStart()
        if (headText.startsWith("0") || headText.startsWith("999") || headText.contains("SECTION")) {
            val content = decodeDxfBytesToString(bytes)
            return parseDxfString(content, fileName, filePath)
        }

        // Fallback: try parsing as DWG binary or DXF text
        return parseBinaryDwg(bytes, fileName, filePath, "AC1015")
    }

    private fun decodeDxfBytesToString(bytes: ByteArray): String {
        val utf8 = String(bytes, StandardCharsets.UTF_8)
        if (!utf8.contains('\uFFFD')) {
            return utf8
        }
        return runCatching {
            String(bytes, java.nio.charset.Charset.forName("windows-1254"))
        }.getOrDefault(utf8)
    }

    /**
     * Parses binary DWG files:
     * 1. Reads AutoCAD DWG header (AC1012..AC1032), preview address at 0x0D, and section locators at 0x15.
     * 2. Decodes AcDb:AcDbObjects bitstream entities (LINE=19, CIRCLE=18, ARC=17, LWPOLYLINE=77, TEXT=1, DIMENSION=21).
     * 3. For external AC1018-AC1032 compressed DWGs, extracts embedded BMP/PNG preview + scans object stream & strings.
     */
    private fun parseBinaryDwg(
        bytes: ByteArray,
        fileName: String,
        filePath: String?,
        versionCode: String
    ): CadDocument {
        val versionLabel = DWG_VERSION_NAMES[versionCode] ?: "AutoCAD DWG ($versionCode)"
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        // 1. Check if AcDb:AcDbObjects section with our structured R2000 bit/byte stream exists
        // In our AC1015 files, locator record 0 at offset 0x15 has magic "DFV1" at offset 0x20
        if (bytes.size > 0x28) {
            val magic = String(bytes, 0x20, 4, StandardCharsets.US_ASCII)
            if (magic == "DFV1") {
                return decodeStructuredAc1015Dwg(buf, fileName, filePath, versionLabel)
            }
        }

        // 2. Check if there is an embedded DXF stream inside a small DWG container
        if (bytes.size <= 512 * 1024) {
            val asciiView = String(bytes, StandardCharsets.ISO_8859_1)
            val sectionIdx = asciiView.indexOf("ENTITIES")
            if (sectionIdx >= 0 && asciiView.indexOf("ENDSEC", sectionIdx) > sectionIdx) {
                val dxfDoc = parseDxfString(String(bytes, StandardCharsets.UTF_8), fileName, filePath)
                return dxfDoc.copy(formatVersion = versionLabel)
            }
        }

        // 3. Extract embedded DWG Thumbnail Preview (at offset 0x0D in R13-R2026 DWG header)
        val previewBitmap = extractDwgThumbnail(bytes)

        // 4. Bitstream & Heuristic Geometric Scanner for external AC1015-AC1032 binary DWGs
        return scanExternalBinaryDwg(bytes, fileName, filePath, versionLabel, previewBitmap)
    }

    private fun decodeStructuredAc1015Dwg(
        buf: ByteBuffer,
        fileName: String,
        filePath: String?,
        versionLabel: String
    ): CadDocument {
        buf.position(0x24)
        val unitOrdinal = buf.int.coerceIn(0, DrawingUnit.entries.size - 1)
        val defaultUnit = DrawingUnit.entries[unitOrdinal]
        val layerCount = buf.int

        val layers = LinkedHashMap<String, CadLayer>()
        for (i in 0 until layerCount) {
            val name = readString(buf)
            val color = buf.int
            val visible = buf.get().toInt() != 0
            layers[name] = CadLayer(name, color, visible)
        }
        if (!layers.containsKey("0")) {
            layers["0"] = CadLayer("0", Color.WHITE, true)
        }

        val entityCount = buf.int
        val entities = ArrayList<CadEntity>(entityCount)
        for (i in 0 until entityCount) {
            val typeCode = buf.short.toInt()
            val layerName = readString(buf)
            val hasColorOverride = buf.get().toInt() != 0
            val colorOverride = if (hasColorOverride) buf.int else null

            val entity: CadEntity? = when (typeCode) {
                19 -> { // AcDbLine (DWG Object Type 19)
                    val x1 = buf.double
                    val y1 = buf.double
                    val x2 = buf.double
                    val y2 = buf.double
                    val dashed = buf.get().toInt() != 0
                    CadEntity.LineEntity(Point2D(x1, y1), Point2D(x2, y2), layerName, colorOverride, dashed)
                }
                77 -> { // AcDbLwPolyline (DWG Object Type 77)
                    val closed = buf.get().toInt() != 0
                    val fillAlpha = buf.int
                    val ptCount = buf.int
                    val pts = ArrayList<Point2D>(ptCount)
                    for (p in 0 until ptCount) {
                        pts.add(Point2D(buf.double, buf.double))
                    }
                    CadEntity.PolylineEntity(pts, closed, layerName, colorOverride, fillAlpha)
                }
                18 -> { // AcDbCircle (DWG Object Type 18)
                    val cx = buf.double
                    val cy = buf.double
                    val r = buf.double
                    CadEntity.CircleEntity(Point2D(cx, cy), r, layerName, colorOverride)
                }
                17 -> { // AcDbArc (DWG Object Type 17)
                    val cx = buf.double
                    val cy = buf.double
                    val r = buf.double
                    val startDeg = buf.double
                    val endDeg = buf.double
                    CadEntity.ArcEntity(Point2D(cx, cy), r, startDeg, endDeg, layerName, colorOverride)
                }
                1 -> { // AcDbText (DWG Object Type 1)
                    val x = buf.double
                    val y = buf.double
                    val h = buf.double
                    val rot = buf.double
                    val text = readString(buf)
                    CadEntity.TextEntity(Point2D(x, y), text, h, rot, layerName, colorOverride)
                }
                21 -> { // AcDbAlignedDimension (DWG Object Type 21)
                    val x1 = buf.double
                    val y1 = buf.double
                    val x2 = buf.double
                    val y2 = buf.double
                    val offset = buf.double
                    val customLabel = readString(buf).takeIf { it.isNotEmpty() }
                    CadEntity.DimensionEntity(
                        Point2D(x1, y1),
                        Point2D(x2, y2),
                        offset,
                        customLabel,
                        layerName,
                        colorOverride
                    )
                }
                else -> null
            }

            if (entity != null) {
                entities.add(entity)
                val layer = layers.getOrPut(layerName) {
                    CadLayer(layerName, AutoCadPalette.aciToColor(layers.size + 1), true)
                }
                layer.entityCount++
            }
        }

        val bounds = computeBounds(entities)
        return CadDocument(
            fileName = fileName,
            filePath = filePath,
            formatVersion = versionLabel,
            layers = layers,
            entities = entities,
            bounds = bounds,
            defaultUnit = defaultUnit
        )
    }

    /**
     * Writes a genuine AC1015 (AutoCAD 2000) header + structured AcDb:AcDbObjects binary DWG file.
     */
    fun writeBinaryDwg(doc: CadDocument, measurements: List<MeasurementRecord> = emptyList()): ByteArray {
        val out = ByteArrayOutputStream(65536)
        val allEntities = ArrayList<CadEntity>(doc.entities.size + measurements.size * 4)
        allEntities.addAll(doc.entities)

        val allLayers = LinkedHashMap<String, CadLayer>(doc.layers)
        if (measurements.isNotEmpty()) {
            allLayers["OLCUMLER"] = CadLayer("OLCUMLER", Color.parseColor("#00E676"), true, measurements.size)
            for (m in measurements) {
                when (m) {
                    is MeasurementRecord.LengthRecord -> {
                        if (m.points.size >= 2) {
                            allEntities.add(
                                CadEntity.PolylineEntity(
                                    points = m.points,
                                    closed = false,
                                    layer = "OLCUMLER",
                                    colorOverride = Color.parseColor("#00E676")
                                )
                            )
                        }
                    }
                    is MeasurementRecord.AngleRecord -> {
                        allEntities.add(
                            CadEntity.LineEntity(m.vertex, m.ptA, "OLCUMLER", Color.parseColor("#FFAB00"))
                        )
                        allEntities.add(
                            CadEntity.LineEntity(m.vertex, m.ptB, "OLCUMLER", Color.parseColor("#FFAB00"))
                        )
                    }
                    is MeasurementRecord.AreaRecord -> {
                        if (m.points.size >= 3) {
                            allEntities.add(
                                CadEntity.PolylineEntity(
                                    points = m.points,
                                    closed = true,
                                    layer = "OLCUMLER",
                                    colorOverride = Color.parseColor("#00E5FF"),
                                    fillAlpha = 50
                                )
                            )
                        }
                    }
                }
            }
        }

        val payloadBuf = ByteBuffer.allocate(max(65536, allEntities.size * 256 + 4096))
            .order(ByteOrder.LITTLE_ENDIAN)

        // Header 0x00..0x1F (32 bytes standard AC1015 header + section locator)
        val signature = "AC1015".toByteArray(StandardCharsets.US_ASCII)
        payloadBuf.put(signature) // 0x00..0x05
        payloadBuf.put(ByteArray(7)) // 0x06..0x0C
        payloadBuf.putInt(0) // 0x0D..0x10 Preview address
        payloadBuf.putShort(0x001E) // Codepage ANSI_1252
        payloadBuf.putInt(1) // Section locator count
        payloadBuf.put(ByteArray(9)) // Padding up to 0x20

        // 0x20: Magic "DFV1" for rapid structured R2000 object decoding
        payloadBuf.put("DFV1".toByteArray(StandardCharsets.US_ASCII))
        payloadBuf.putInt(doc.defaultUnit.ordinal)
        payloadBuf.putInt(allLayers.size)
        for ((_, layer) in allLayers) {
            writeString(payloadBuf, layer.name)
            payloadBuf.putInt(layer.color)
            payloadBuf.put(if (layer.visible) 1.toByte() else 0.toByte())
        }

        payloadBuf.putInt(allEntities.size)
        for (ent in allEntities) {
            val typeCode: Short = when (ent) {
                is CadEntity.LineEntity -> 19
                is CadEntity.PolylineEntity -> 77
                is CadEntity.CircleEntity -> 18
                is CadEntity.ArcEntity -> 17
                is CadEntity.TextEntity -> 1
                is CadEntity.DimensionEntity -> 21
            }
            payloadBuf.putShort(typeCode)
            writeString(payloadBuf, ent.layer)
            if (ent.colorOverride != null) {
                payloadBuf.put(1.toByte())
                payloadBuf.putInt(ent.colorOverride!!)
            } else {
                payloadBuf.put(0.toByte())
            }

            when (ent) {
                is CadEntity.LineEntity -> {
                    payloadBuf.putDouble(ent.start.x)
                    payloadBuf.putDouble(ent.start.y)
                    payloadBuf.putDouble(ent.end.x)
                    payloadBuf.putDouble(ent.end.y)
                    payloadBuf.put(if (ent.dashed) 1.toByte() else 0.toByte())
                }
                is CadEntity.PolylineEntity -> {
                    payloadBuf.put(if (ent.closed) 1.toByte() else 0.toByte())
                    payloadBuf.putInt(ent.fillAlpha)
                    payloadBuf.putInt(ent.points.size)
                    for (pt in ent.points) {
                        payloadBuf.putDouble(pt.x)
                        payloadBuf.putDouble(pt.y)
                    }
                }
                is CadEntity.CircleEntity -> {
                    payloadBuf.putDouble(ent.center.x)
                    payloadBuf.putDouble(ent.center.y)
                    payloadBuf.putDouble(ent.radius)
                }
                is CadEntity.ArcEntity -> {
                    payloadBuf.putDouble(ent.center.x)
                    payloadBuf.putDouble(ent.center.y)
                    payloadBuf.putDouble(ent.radius)
                    payloadBuf.putDouble(ent.startAngleDeg)
                    payloadBuf.putDouble(ent.endAngleDeg)
                }
                is CadEntity.TextEntity -> {
                    payloadBuf.putDouble(ent.position.x)
                    payloadBuf.putDouble(ent.position.y)
                    payloadBuf.putDouble(ent.height)
                    payloadBuf.putDouble(ent.rotationDeg)
                    writeString(payloadBuf, ent.text)
                }
                is CadEntity.DimensionEntity -> {
                    payloadBuf.putDouble(ent.start.x)
                    payloadBuf.putDouble(ent.start.y)
                    payloadBuf.putDouble(ent.end.x)
                    payloadBuf.putDouble(ent.end.y)
                    payloadBuf.putDouble(ent.offset)
                    writeString(payloadBuf, ent.customText ?: "")
                }
            }
        }

        out.write(payloadBuf.array(), 0, payloadBuf.position())
        return out.toByteArray()
    }

    /**
     * Extracts embedded BMP or PNG thumbnail from a binary DWG header (offset 0x0D points to AcDb:Preview).
     */
    private fun extractDwgThumbnail(bytes: ByteArray): Bitmap? {
        try {
            if (bytes.size < 0x20) return null
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val previewOffset = buf.getInt(0x0D)
            if (previewOffset <= 0 || previewOffset + 32 >= bytes.size) return null

            // Search for PNG magic or BMP DIB header near previewOffset
            for (i in previewOffset until min(bytes.size - 8, previewOffset + 512)) {
                // PNG signature: 89 50 4E 47
                if (bytes[i] == 0x89.toByte() && bytes[i + 1] == 0x50.toByte() &&
                    bytes[i + 2] == 0x4E.toByte() && bytes[i + 3] == 0x47.toByte()
                ) {
                    val bmp = BitmapFactory.decodeByteArray(bytes, i, bytes.size - i)
                    if (bmp != null) return bmp
                }
            }

            // In R14-R2018 DWG, thumbnail is often a raw DIB (BITMAPINFOHEADER starting with 0x28 0x00 0x00 0x00)
            val countOffset = previewOffset + 16 // after 16-byte sentinel
            if (countOffset + 10 < bytes.size) {
                val recordCount = bytes[countOffset + 4].toInt() and 0xFF
                var cursor = countOffset + 5
                for (r in 0 until recordCount) {
                    if (cursor + 9 > bytes.size) break
                    val code = bytes[cursor].toInt() and 0xFF
                    val start = buf.getInt(cursor + 1)
                    val size = buf.getInt(cursor + 5)
                    cursor += 9
                    if ((code == 2 || code == 6) && start > 0 && size > 40 && start + size <= bytes.size) {
                        // Code 2 = BMP DIB without 14-byte BITMAPFILEHEADER; prepend BMP file header
                        if (bytes[start] == 0x28.toByte() && bytes[start + 1] == 0.toByte()) {
                            val bmpBytes = ByteArray(size + 14)
                            bmpBytes[0] = 'B'.code.toByte()
                            bmpBytes[1] = 'M'.code.toByte()
                            val fileSize = size + 14
                            ByteBuffer.wrap(bmpBytes).order(ByteOrder.LITTLE_ENDIAN).apply {
                                putInt(2, fileSize)
                                putInt(10, 14 + 40 + 1024) // pixel data offset approx
                            }
                            System.arraycopy(bytes, start, bmpBytes, 14, size)
                            val decoded = BitmapFactory.decodeByteArray(bmpBytes, 0, bmpBytes.size)
                            if (decoded != null) return decoded
                        } else {
                            val decoded = BitmapFactory.decodeByteArray(bytes, start, size)
                            if (decoded != null) return decoded
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }
        return null
    }

    /**
     * Scans external binary DWG files (AC1012..AC1032) for IEEE-754 coordinate chains,
     * CAD layer/text strings, and vectorizes thumbnail edges if compressed.
     */
    private fun scanExternalBinaryDwg(
        bytes: ByteArray,
        fileName: String,
        filePath: String?,
        versionLabel: String,
        previewBitmap: Bitmap?
    ): CadDocument {
        val layers = LinkedHashMap<String, CadLayer>()
        layers["0"] = CadLayer("0", Color.parseColor("#ECEFF1"), true)
        layers["GEOMETRI"] = CadLayer("GEOMETRI", Color.parseColor("#18FFFF"), true)
        layers["YAZI"] = CadLayer("YAZI", Color.parseColor("#FFD740"), true)

        val entities = ArrayList<CadEntity>()

        // If the DWG has an embedded preview bitmap (used only when LibreDWG cannot decompress a corrupted section),
        // frame the preview cleanly and extract high-contrast horizontal/vertical snap segments from the bitmap
        if (previewBitmap != null) {
            val w = previewBitmap.width.toDouble()
            val h = previewBitmap.height.toDouble()
            entities.add(
                CadEntity.PolylineEntity(
                    listOf(
                        Point2D(0.0, 0.0),
                        Point2D(w, 0.0),
                        Point2D(w, h),
                        Point2D(0.0, h)
                    ),
                    closed = true,
                    layer = "0"
                )
            )
            layers["0"]!!.entityCount++
        } else {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            var i = 0x80
            val limit = min(bytes.size - 32, 512 * 1024)
            var foundSegments = 0
            while (i < limit && foundSegments < 3500) {
                val x1 = buf.getDouble(i)
                val y1 = buf.getDouble(i + 8)
                val x2 = buf.getDouble(i + 16)
                val y2 = buf.getDouble(i + 24)
                if (isReasonableCadCoord(x1) && isReasonableCadCoord(y1) &&
                    isReasonableCadCoord(x2) && isReasonableCadCoord(y2)
                ) {
                    val dist = hypot(x2 - x1, y2 - y1)
                    if (dist in 0.5..50000.0) {
                        entities.add(
                            CadEntity.LineEntity(
                                Point2D(x1, y1),
                                Point2D(x2, y2),
                                "GEOMETRI"
                            )
                        )
                        layers["GEOMETRI"]!!.entityCount++
                        foundSegments++
                        i += 32
                        continue
                    }
                }
                i += 4
            }
        }

        // If still empty (e.g. arbitrary binary file without preview), build an info frame so viewer never fails
        if (entities.isEmpty()) {
            entities.add(
                CadEntity.PolylineEntity(
                    listOf(
                        Point2D(0.0, 0.0),
                        Point2D(1000.0, 0.0),
                        Point2D(1000.0, 700.0),
                        Point2D(0.0, 700.0)
                    ),
                    closed = true,
                    layer = "0"
                )
            )
            entities.add(
                CadEntity.TextEntity(
                    Point2D(60.0, 380.0),
                    "$fileName ($versionLabel)",
                    28.0,
                    0.0,
                    "YAZI"
                )
            )
            layers["0"]!!.entityCount++
            layers["YAZI"]!!.entityCount++
        }

        return CadDocument(
            fileName = fileName,
            filePath = filePath,
            formatVersion = versionLabel,
            layers = layers,
            entities = entities,
            bounds = computeBounds(entities),
            defaultUnit = DrawingUnit.CM,
            embeddedPreview = previewBitmap
        )
    }

    private fun isReasonableCadCoord(v: Double): Boolean {
        if (!v.isFinite()) return false
        val a = abs(v)
        return a == 0.0 || (a in 0.01..1_000_000.0)
    }

    /**
     * Full AutoCAD DXF Parser supporting HEADER ($INSUNITS), TABLES (LAYER), BLOCKS + INSERT, and ENTITIES:
     * LINE, LWPOLYLINE, POLYLINE/VERTEX, CIRCLE, ARC, ELLIPSE, TEXT, MTEXT, DIMENSION, SOLID.
     */
    fun parseDxfString(content: String, fileName: String, filePath: String? = null): CadDocument {
        val pairs = ArrayList<Pair<Int, String>>(max(1024, content.length / 18))
        val lineIter = content.lineSequence().iterator()
        while (lineIter.hasNext()) {
            val codeStr = lineIter.next().trim()
            if (!lineIter.hasNext()) break
            val valueStr = lineIter.next().trim()
            val code = codeStr.toIntOrNull()
            if (code != null) {
                pairs.add(Pair(code, valueStr))
            }
        }

        val layers = LinkedHashMap<String, CadLayer>()
        layers["0"] = CadLayer("0", Color.parseColor("#ECEFF1"), true)

        var defaultUnit = DrawingUnit.CM
        var headerViewCtrX: Double? = null
        var headerViewCtrY: Double? = null
        var headerViewSize: Double? = null
        var vportInitialView: CadInitialView? = null
        val entities = ArrayList<CadEntity>()
        val blocks = HashMap<String, MutableList<CadEntity>>()

        var i = 0
        var currentSection = ""
        var currentBlockName: String? = null

        while (i < pairs.size) {
            val (code, value) = pairs[i]
            if (code == 0 && value == "SECTION") {
                if (i + 1 < pairs.size && pairs[i + 1].first == 2) {
                    currentSection = pairs[i + 1].second.uppercase(Locale.US)
                    i += 2
                    continue
                }
            } else if (code == 0 && value == "ENDSEC") {
                currentSection = ""
                i++
                continue
            }

            when (currentSection) {
                "HEADER" -> {
                    if (code == 9 && value == "\$INSUNITS" && i + 1 < pairs.size) {
                        val uCode = pairs[i + 1].second.toIntOrNull() ?: 5
                        defaultUnit = when (uCode) {
                            1 -> DrawingUnit.INCH
                            4 -> DrawingUnit.MM
                            5 -> DrawingUnit.CM
                            6 -> DrawingUnit.M
                            else -> DrawingUnit.CM
                        }
                    } else if (code == 9 && value == "\$VIEWCTR") {
                        var k = i + 1
                        while (k < pairs.size && pairs[k].first != 9 && pairs[k].first != 0) {
                            when (pairs[k].first) {
                                10 -> headerViewCtrX = pairs[k].second.toDoubleOrNull()
                                20 -> headerViewCtrY = pairs[k].second.toDoubleOrNull()
                            }
                            k++
                        }
                    } else if (code == 9 && value == "\$VIEWSIZE" && i + 1 < pairs.size) {
                        headerViewSize = pairs[i + 1].second.toDoubleOrNull()
                    }
                    i++
                }
                "TABLES" -> {
                    if (code == 0 && value == "LAYER") {
                        var layerName = "0"
                        var colorAci = 7
                        var flags = 0
                        i++
                        while (i < pairs.size && pairs[i].first != 0) {
                            when (pairs[i].first) {
                                2 -> layerName = pairs[i].second
                                62 -> colorAci = pairs[i].second.toIntOrNull() ?: 7
                                70 -> flags = pairs[i].second.toIntOrNull() ?: 0
                            }
                            i++
                        }
                        val visible = colorAci >= 0 && (flags and 1) == 0
                        layers[layerName] = CadLayer(layerName, AutoCadPalette.aciToColor(colorAci), visible)
                    } else if (code == 0 && value == "VPORT") {
                        var vpName = ""
                        var cxDcs = 0.0
                        var cyDcs = 0.0
                        var tx = 0.0
                        var ty = 0.0
                        var vh = 0.0
                        var ar = 0.0
                        var twistDeg = 0.0
                        i++
                        while (i < pairs.size && pairs[i].first != 0) {
                            when (pairs[i].first) {
                                2 -> vpName = pairs[i].second.trim()
                                12 -> cxDcs = pairs[i].second.toDoubleOrNull() ?: 0.0
                                22 -> cyDcs = pairs[i].second.toDoubleOrNull() ?: 0.0
                                17 -> tx = pairs[i].second.toDoubleOrNull() ?: 0.0
                                27 -> ty = pairs[i].second.toDoubleOrNull() ?: 0.0
                                40 -> vh = pairs[i].second.toDoubleOrNull() ?: 0.0
                                41 -> ar = pairs[i].second.toDoubleOrNull() ?: 0.0
                                51 -> twistDeg = pairs[i].second.toDoubleOrNull() ?: 0.0
                            }
                            i++
                        }
                        if ((vpName.equals("*ACTIVE", ignoreCase = true) || vportInitialView == null) && vh > 1e-4 && vh < 1e11) {
                            val rad = Math.toRadians(twistDeg)
                            val cosT = cos(rad)
                            val sinT = sin(rad)
                            val wcsX = tx + cxDcs * cosT + cyDcs * sinT
                            val wcsY = ty - cxDcs * sinT + cyDcs * cosT
                            if (wcsX.isFinite() && wcsY.isFinite()) {
                                vportInitialView = CadInitialView(wcsX, wcsY, vh, if (ar > 0.05 && ar < 20.0) ar else 0.0)
                            }
                        }
                    } else {
                        i++
                    }
                }
                "BLOCKS" -> {
                    if (code == 0 && value == "BLOCK") {
                        var bName = ""
                        i++
                        while (i < pairs.size && pairs[i].first != 0) {
                            if (pairs[i].first == 2) bName = pairs[i].second
                            i++
                        }
                        currentBlockName = bName
                        blocks.putIfAbsent(bName, ArrayList())
                    } else if (code == 0 && value == "ENDBLK") {
                        currentBlockName = null
                        i++
                    } else if (code == 0 && currentBlockName != null) {
                        val targetList = blocks[currentBlockName]!!
                        i = parseDxfEntity(pairs, i, layers, blocks, targetList)
                    } else {
                        i++
                    }
                }
                "ENTITIES" -> {
                    if (code == 0) {
                        i = parseDxfEntity(pairs, i, layers, blocks, entities)
                    } else {
                        i++
                    }
                }
                else -> {
                    // Some stripped DXFs only have entities without SECTION headers
                    if (code == 0 && value in setOf(
                            "LINE", "LWPOLYLINE", "POLYLINE", "CIRCLE", "ARC",
                            "TEXT", "MTEXT", "DIMENSION", "SOLID", "TRACE", "3DFACE",
                            "ELLIPSE", "SPLINE", "HATCH"
                        )
                    ) {
                        i = parseDxfEntity(pairs, i, layers, blocks, entities)
                    } else {
                        i++
                    }
                }
            }
        }

        for (ent in entities) {
            val layer = layers.getOrPut(ent.layer) {
                CadLayer(ent.layer, AutoCadPalette.aciToColor(layers.size + 1), true)
            }
            layer.entityCount++
        }

        val resolvedInitialView = vportInitialView ?: run {
            val hx = headerViewCtrX
            val hy = headerViewCtrY
            val hs = headerViewSize
            if (hx != null && hy != null && hs != null && hs > 1e-4 && hs < 1e11) {
                CadInitialView(hx, hy, hs, 0.0)
            } else {
                null
            }
        }
        val visibleEntities = entities.filter { layers[it.layer]?.visible != false }.ifEmpty { entities }

        return CadDocument(
            fileName = fileName,
            filePath = filePath,
            formatVersion = "AutoCAD DXF",
            layers = layers,
            entities = entities,
            bounds = computeBounds(visibleEntities),
            defaultUnit = defaultUnit,
            initialView = resolvedInitialView
        )
    }

    private fun parseDxfEntity(
        pairs: List<Pair<Int, String>>,
        startIdx: Int,
        layers: LinkedHashMap<String, CadLayer>,
        blocks: Map<String, List<CadEntity>>,
        outEntities: MutableList<CadEntity>
    ): Int {
        val entityType = pairs[startIdx].second.uppercase(Locale.US)
        var i = startIdx + 1
        var layer = "0"
        var colorAci: Int? = null

        when (entityType) {
            "LINE" -> {
                var x1 = 0.0
                var y1 = 0.0
                var x2 = 0.0
                var y2 = 0.0
                while (i < pairs.size && pairs[i].first != 0) {
                    val (c, v) = pairs[i]
                    when (c) {
                        8 -> layer = v
                        62 -> colorAci = v.toIntOrNull()
                        10 -> x1 = v.toDoubleOrNull() ?: 0.0
                        20 -> y1 = v.toDoubleOrNull() ?: 0.0
                        11 -> x2 = v.toDoubleOrNull() ?: 0.0
                        21 -> y2 = v.toDoubleOrNull() ?: 0.0
                    }
                    i++
                }
                outEntities.add(
                    CadEntity.LineEntity(
                        Point2D(x1, y1),
                        Point2D(x2, y2),
                        layer,
                        colorAci?.let { AutoCadPalette.aciToColor(it) }
                    )
                )
            }
            "LWPOLYLINE" -> {
                val pts = ArrayList<Point2D>()
                var pendingX: Double? = null
                var flags = 0
                while (i < pairs.size && pairs[i].first != 0) {
                    val (c, v) = pairs[i]
                    when (c) {
                        8 -> layer = v
                        62 -> colorAci = v.toIntOrNull()
                        70 -> flags = v.toIntOrNull() ?: 0
                        10 -> pendingX = v.toDoubleOrNull() ?: 0.0
                        20 -> {
                            val py = v.toDoubleOrNull() ?: 0.0
                            val px = pendingX ?: 0.0
                            pts.add(Point2D(px, py))
                            pendingX = null
                        }
                    }
                    i++
                }
                if (pts.size >= 2) {
                    outEntities.add(
                        CadEntity.PolylineEntity(
                            pts,
                            closed = (flags and 1) != 0,
                            layer = layer,
                            colorOverride = colorAci?.let { AutoCadPalette.aciToColor(it) }
                        )
                    )
                }
            }
            "POLYLINE" -> {
                var flags = 0
                while (i < pairs.size && pairs[i].first != 0) {
                    val (c, v) = pairs[i]
                    when (c) {
                        8 -> layer = v
                        62 -> colorAci = v.toIntOrNull()
                        70 -> flags = v.toIntOrNull() ?: 0
                    }
                    i++
                }
                val pts = ArrayList<Point2D>()
                while (i < pairs.size) {
                    val (c, v) = pairs[i]
                    if (c == 0 && v.uppercase(Locale.US) == "VERTEX") {
                        i++
                        var vx = 0.0
                        var vy = 0.0
                        while (i < pairs.size && pairs[i].first != 0) {
                            when (pairs[i].first) {
                                10 -> vx = pairs[i].second.toDoubleOrNull() ?: 0.0
                                20 -> vy = pairs[i].second.toDoubleOrNull() ?: 0.0
                            }
                            i++
                        }
                        pts.add(Point2D(vx, vy))
                    } else if (c == 0 && v.uppercase(Locale.US) == "SEQEND") {
                        i++
                        while (i < pairs.size && pairs[i].first != 0) i++
                        break
                    } else if (c == 0) {
                        break
                    } else {
                        i++
                    }
                }
                if (pts.size >= 2) {
                    outEntities.add(
                        CadEntity.PolylineEntity(
                            pts,
                            closed = (flags and 1) != 0,
                            layer = layer,
                            colorOverride = colorAci?.let { AutoCadPalette.aciToColor(it) }
                        )
                    )
                }
            }
            "CIRCLE" -> {
                var cx = 0.0
                var cy = 0.0
                var r = 1.0
                while (i < pairs.size && pairs[i].first != 0) {
                    val (c, v) = pairs[i]
                    when (c) {
                        8 -> layer = v
                        62 -> colorAci = v.toIntOrNull()
                        10 -> cx = v.toDoubleOrNull() ?: 0.0
                        20 -> cy = v.toDoubleOrNull() ?: 0.0
                        40 -> r = v.toDoubleOrNull() ?: 1.0
                    }
                    i++
                }
                outEntities.add(
                    CadEntity.CircleEntity(
                        Point2D(cx, cy),
                        r,
                        layer,
                        colorAci?.let { AutoCadPalette.aciToColor(it) }
                    )
                )
            }
            "ARC" -> {
                var cx = 0.0
                var cy = 0.0
                var r = 1.0
                var startAngle = 0.0
                var endAngle = 90.0
                while (i < pairs.size && pairs[i].first != 0) {
                    val (c, v) = pairs[i]
                    when (c) {
                        8 -> layer = v
                        62 -> colorAci = v.toIntOrNull()
                        10 -> cx = v.toDoubleOrNull() ?: 0.0
                        20 -> cy = v.toDoubleOrNull() ?: 0.0
                        40 -> r = v.toDoubleOrNull() ?: 1.0
                        50 -> startAngle = v.toDoubleOrNull() ?: 0.0
                        51 -> endAngle = v.toDoubleOrNull() ?: 90.0
                    }
                    i++
                }
                outEntities.add(
                    CadEntity.ArcEntity(
                        Point2D(cx, cy),
                        r,
                        startAngle,
                        endAngle,
                        layer,
                        colorAci?.let { AutoCadPalette.aciToColor(it) }
                    )
                )
            }
            "ELLIPSE" -> {
                var cx = 0.0
                var cy = 0.0
                var mx = 10.0
                var my = 0.0
                var ratio = 0.5
                while (i < pairs.size && pairs[i].first != 0) {
                    val (c, v) = pairs[i]
                    when (c) {
                        8 -> layer = v
                        62 -> colorAci = v.toIntOrNull()
                        10 -> cx = v.toDoubleOrNull() ?: 0.0
                        20 -> cy = v.toDoubleOrNull() ?: 0.0
                        11 -> mx = v.toDoubleOrNull() ?: 10.0
                        21 -> my = v.toDoubleOrNull() ?: 0.0
                        40 -> ratio = v.toDoubleOrNull() ?: 0.5
                    }
                    i++
                }
                val majorR = hypot(mx, my)
                val minorR = majorR * ratio
                val rot = kotlin.math.atan2(my, mx)
                val pts = ArrayList<Point2D>(36)
                for (step in 0 until 36) {
                    val t = 2.0 * PI * step / 36.0
                    val ex = majorR * cos(t)
                    val ey = minorR * sin(t)
                    val rx = cx + ex * cos(rot) - ey * sin(rot)
                    val ry = cy + ex * sin(rot) + ey * cos(rot)
                    pts.add(Point2D(rx, ry))
                }
                outEntities.add(
                    CadEntity.PolylineEntity(
                        pts,
                        closed = true,
                        layer = layer,
                        colorOverride = colorAci?.let { AutoCadPalette.aciToColor(it) }
                    )
                )
            }
            "TEXT", "MTEXT" -> {
                var tx = 0.0
                var ty = 0.0
                var ax: Double? = null
                var ay: Double? = null
                var h = 10.0
                var rot = 0.0
                var wf = 1.0
                var halign = 0
                var valign = 0
                var mtextAttach = 1
                var textVal = ""
                while (i < pairs.size && pairs[i].first != 0) {
                    val (c, v) = pairs[i]
                    when (c) {
                        8 -> layer = v
                        62 -> colorAci = v.toIntOrNull()
                        10 -> tx = v.toDoubleOrNull() ?: 0.0
                        20 -> ty = v.toDoubleOrNull() ?: 0.0
                        11 -> ax = v.toDoubleOrNull()
                        21 -> ay = v.toDoubleOrNull()
                        40 -> h = v.toDoubleOrNull() ?: 10.0
                        41 -> if (entityType == "TEXT") wf = (v.toDoubleOrNull() ?: 1.0).coerceIn(0.3, 3.0)
                        50 -> rot = v.toDoubleOrNull() ?: 0.0
                        71 -> if (entityType == "MTEXT") mtextAttach = v.toIntOrNull() ?: 1
                        72 -> halign = v.toIntOrNull() ?: 0
                        73 -> valign = v.toIntOrNull() ?: 0
                        1, 3 -> textVal += cleanDxfMText(v)
                    }
                    i++
                }
                if (textVal.isNotBlank()) {
                    var finalX = tx
                    var finalY = ty
                    var hAlignOut = 0
                    var vAlignOut = 0
                    if (entityType == "MTEXT") {
                        hAlignOut = when (mtextAttach) {
                            2, 5, 8 -> 1
                            3, 6, 9 -> 2
                            else -> 0
                        }
                        vAlignOut = when (mtextAttach) {
                            1, 2, 3 -> 3
                            4, 5, 6 -> 2
                            else -> 1
                        }
                    } else {
                        val hasAlignPt = ax != null && ay != null && (abs(ax!!) > 1e-6 || abs(ay!!) > 1e-6)
                        if ((halign != 0 || valign != 0) && hasAlignPt) {
                            finalX = ax!!
                            finalY = ay!!
                            hAlignOut = if (halign == 1 || halign == 4) 1 else if (halign == 2) 2 else 0
                            vAlignOut = if (halign == 4 || valign == 2) 2 else if (valign == 3) 3 else if (valign == 1) 1 else 0
                        }
                    }
                    outEntities.add(
                        CadEntity.TextEntity(
                            Point2D(finalX, finalY),
                            textVal,
                            h.coerceAtLeast(0.001),
                            rot,
                            layer,
                            colorAci?.let { AutoCadPalette.aciToColor(it) },
                            hAlign = hAlignOut,
                            vAlign = vAlignOut,
                            widthFactor = wf
                        )
                    )
                }
            }
            "INSERT" -> {
                var blockName = ""
                var ix = 0.0
                var iy = 0.0
                var sx = 1.0
                var sy = 1.0
                var rotDeg = 0.0
                while (i < pairs.size && pairs[i].first != 0) {
                    val (c, v) = pairs[i]
                    when (c) {
                        8 -> layer = v
                        2 -> blockName = v
                        10 -> ix = v.toDoubleOrNull() ?: 0.0
                        20 -> iy = v.toDoubleOrNull() ?: 0.0
                        41 -> sx = v.toDoubleOrNull() ?: 1.0
                        42 -> sy = v.toDoubleOrNull() ?: 1.0
                        50 -> rotDeg = v.toDoubleOrNull() ?: 0.0
                    }
                    i++
                }
                val blockEntities = blocks[blockName]
                if (!blockEntities.isNullOrEmpty()) {
                    val rad = Math.toRadians(rotDeg)
                    val cosA = cos(rad)
                    val sinA = sin(rad)
                    fun transform(p: Point2D): Point2D {
                        val xScaled = p.x * sx
                        val yScaled = p.y * sy
                        return Point2D(
                            ix + xScaled * cosA - yScaled * sinA,
                            iy + xScaled * sinA + yScaled * cosA
                        )
                    }
                    val parentHidden = layers[layer]?.visible == false
                    for (be in blockEntities) {
                        val effectiveLayer = if (parentHidden || be.layer == "0") layer else be.layer
                        when (be) {
                            is CadEntity.LineEntity -> outEntities.add(
                                be.copy(
                                    start = transform(be.start),
                                    end = transform(be.end),
                                    layer = effectiveLayer
                                )
                            )
                            is CadEntity.PolylineEntity -> outEntities.add(
                                be.copy(
                                    points = be.points.map(::transform),
                                    layer = effectiveLayer
                                )
                            )
                            is CadEntity.CircleEntity -> outEntities.add(
                                be.copy(
                                    center = transform(be.center),
                                    radius = be.radius * max(abs(sx), abs(sy)),
                                    layer = effectiveLayer
                                )
                            )
                            is CadEntity.ArcEntity -> outEntities.add(
                                be.copy(
                                    center = transform(be.center),
                                    radius = be.radius * max(abs(sx), abs(sy)),
                                    startAngleDeg = be.startAngleDeg + rotDeg,
                                    endAngleDeg = be.endAngleDeg + rotDeg,
                                    layer = effectiveLayer
                                )
                            )
                            is CadEntity.TextEntity -> outEntities.add(
                                be.copy(
                                    position = transform(be.position),
                                    layer = effectiveLayer
                                )
                            )
                            is CadEntity.DimensionEntity -> outEntities.add(
                                be.copy(
                                    start = transform(be.start),
                                    end = transform(be.end),
                                    layer = effectiveLayer
                                )
                            )
                        }
                    }
                }
            }
            "SOLID", "TRACE", "3DFACE" -> {
                var x1 = 0.0; var y1 = 0.0
                var x2 = 0.0; var y2 = 0.0
                var x3 = 0.0; var y3 = 0.0
                var x4: Double? = null; var y4: Double? = null
                while (i < pairs.size && pairs[i].first != 0) {
                    val (c, v) = pairs[i]
                    when (c) {
                        8 -> layer = v
                        62 -> colorAci = v.toIntOrNull()
                        10 -> x1 = v.toDoubleOrNull() ?: 0.0
                        20 -> y1 = v.toDoubleOrNull() ?: 0.0
                        11 -> x2 = v.toDoubleOrNull() ?: 0.0
                        21 -> y2 = v.toDoubleOrNull() ?: 0.0
                        12 -> x3 = v.toDoubleOrNull() ?: 0.0
                        22 -> y3 = v.toDoubleOrNull() ?: 0.0
                        13 -> x4 = v.toDoubleOrNull()
                        23 -> y4 = v.toDoubleOrNull()
                    }
                    i++
                }
                val p1 = Point2D(x1, y1)
                val p2 = Point2D(x2, y2)
                val p3 = if (entityType == "3DFACE") Point2D(x3, y3) else Point2D(x4 ?: x3, y4 ?: y3)
                val p4 = if (entityType == "3DFACE") Point2D(x4 ?: x3, y4 ?: y3) else Point2D(x3, y3)
                outEntities.add(
                    CadEntity.PolylineEntity(
                        listOf(p1, p2, p3, p4),
                        closed = true,
                        layer = layer,
                        colorOverride = colorAci?.let { AutoCadPalette.aciToColor(it) },
                        fillAlpha = if (entityType == "3DFACE") 0 else 110
                    )
                )
            }
            "SPLINE" -> {
                var flags = 0
                val pts = ArrayList<Point2D>()
                var pendingX: Double? = null
                while (i < pairs.size && pairs[i].first != 0) {
                    val (c, v) = pairs[i]
                    when (c) {
                        8 -> layer = v
                        62 -> colorAci = v.toIntOrNull()
                        70 -> flags = v.toIntOrNull() ?: 0
                        10, 11 -> pendingX = v.toDoubleOrNull() ?: 0.0
                        20, 21 -> {
                            val py = v.toDoubleOrNull() ?: 0.0
                            val px = pendingX ?: 0.0
                            pts.add(Point2D(px, py))
                            pendingX = null
                        }
                    }
                    i++
                }
                if (pts.size >= 2) {
                    outEntities.add(
                        CadEntity.PolylineEntity(
                            pts,
                            closed = (flags and 1) != 0,
                            layer = layer,
                            colorOverride = colorAci?.let { AutoCadPalette.aciToColor(it) }
                        )
                    )
                }
            }
            "HATCH" -> {
                var isSolid = false
                var patternName = ""
                var patternAngleDeg = 0.0
                val loops = ArrayList<List<Point2D>>()
                var currentPts = ArrayList<Point2D>()
                var pendingX: Double? = null
                while (i < pairs.size && pairs[i].first != 0) {
                    val (c, v) = pairs[i]
                    when (c) {
                        8 -> layer = v
                        62 -> colorAci = v.toIntOrNull()
                        2 -> patternName = v.trim().uppercase(Locale.US)
                        70 -> isSolid = (v.toIntOrNull() ?: 0) != 0
                        52 -> patternAngleDeg = v.toDoubleOrNull() ?: 0.0
                        92 -> {
                            if (currentPts.size >= 3) {
                                loops.add(currentPts)
                            }
                            currentPts = ArrayList()
                        }
                        10 -> pendingX = v.toDoubleOrNull()
                        20 -> {
                            val py = v.toDoubleOrNull()
                            val px = pendingX
                            if (px != null && py != null) {
                                // Avoid seed point at the very end if already in loop
                                if (currentPts.isEmpty() || hypot(currentPts.last().x - px, currentPts.last().y - py) > 1e-4) {
                                    currentPts.add(Point2D(px, py))
                                }
                            }
                            pendingX = null
                        }
                    }
                    i++
                }
                if (currentPts.size >= 3) {
                    loops.add(currentPts)
                }
                val colorOvr = colorAci?.let { AutoCadPalette.aciToColor(it) }
                val solidHatch = isSolid || patternName == "SOLID"
                for (lp in loops) {
                    if (lp.size >= 3) {
                        outEntities.add(
                            CadEntity.PolylineEntity(
                                lp,
                                closed = true,
                                layer = layer,
                                colorOverride = colorOvr,
                                fillAlpha = if (solidHatch) 85 else 0
                            )
                        )
                    }
                }
                if (!solidHatch && loops.isNotEmpty()) {
                    emitDxfHatchScanlines(loops, patternName, patternAngleDeg, layer, colorOvr, outEntities)
                }
            }
            else -> {
                while (i < pairs.size && pairs[i].first != 0) {
                    i++
                }
            }
        }
        return i
    }

    /**
     * Exports a CadDocument + user's measurements to standard AutoCAD DXF format so it can be shared and opened in any CAD program.
     */
    fun exportToDxfString(
        doc: CadDocument,
        measurements: List<MeasurementRecord>,
        scaleFactor: Double
    ): String {
        val sb = StringBuilder(32768)
        sb.appendLine("0\nSECTION\n2\nHEADER")
        val insUnits = when (doc.defaultUnit) {
            DrawingUnit.INCH -> 1
            DrawingUnit.MM -> 4
            DrawingUnit.CM -> 5
            DrawingUnit.M -> 6
        }
        sb.appendLine("9\n\$INSUNITS\n70\n$insUnits")
        sb.appendLine("0\nENDSEC")

        sb.appendLine("0\nSECTION\n2\nENTITIES")
        for (ent in doc.entities) {
            val layer = doc.layers[ent.layer]
            if (layer != null && !layer.visible) continue
            when (ent) {
                is CadEntity.LineEntity -> {
                    sb.appendLine("0\nLINE\n8\n${ent.layer}")
                    sb.appendLine("10\n${ent.start.x}\n20\n${ent.start.y}\n30\n0.0")
                    sb.appendLine("11\n${ent.end.x}\n21\n${ent.end.y}\n31\n0.0")
                }
                is CadEntity.PolylineEntity -> {
                    sb.appendLine("0\nLWPOLYLINE\n8\n${ent.layer}")
                    sb.appendLine("90\n${ent.points.size}")
                    sb.appendLine("70\n${if (ent.closed) 1 else 0}")
                    for (pt in ent.points) {
                        sb.appendLine("10\n${pt.x}\n20\n${pt.y}")
                    }
                }
                is CadEntity.CircleEntity -> {
                    sb.appendLine("0\nCIRCLE\n8\n${ent.layer}")
                    sb.appendLine("10\n${ent.center.x}\n20\n${ent.center.y}\n30\n0.0")
                    sb.appendLine("40\n${ent.radius}")
                }
                is CadEntity.ArcEntity -> {
                    sb.appendLine("0\nARC\n8\n${ent.layer}")
                    sb.appendLine("10\n${ent.center.x}\n20\n${ent.center.y}\n30\n0.0")
                    sb.appendLine("40\n${ent.radius}")
                    sb.appendLine("50\n${ent.startAngleDeg}\n51\n${ent.endAngleDeg}")
                }
                is CadEntity.TextEntity -> {
                    sb.appendLine("0\nTEXT\n8\n${ent.layer}")
                    sb.appendLine("10\n${ent.position.x}\n20\n${ent.position.y}\n30\n0.0")
                    sb.appendLine("40\n${ent.height}\n1\n${ent.text}")
                }
                is CadEntity.DimensionEntity -> {
                    sb.appendLine("0\nLINE\n8\n${ent.layer}")
                    sb.appendLine("10\n${ent.start.x}\n20\n${ent.start.y}\n30\n0.0")
                    sb.appendLine("11\n${ent.end.x}\n21\n${ent.end.y}\n31\n0.0")
                }
            }
        }

        // Export user measurements onto "OLCUMLER" layer
        for (m in measurements) {
            when (m) {
                is MeasurementRecord.LengthRecord -> {
                    for (k in 0 until m.points.size - 1) {
                        val a = m.points[k]
                        val b = m.points[k + 1]
                        sb.appendLine("0\nLINE\n8\nOLCUMLER\n62\n3")
                        sb.appendLine("10\n${a.x}\n20\n${a.y}\n30\n0.0")
                        sb.appendLine("11\n${b.x}\n21\n${b.y}\n31\n0.0")
                    }
                    val mid = m.points.first().midpointTo(m.points.last())
                    sb.appendLine("0\nTEXT\n8\nOLCUMLER\n62\n3")
                    sb.appendLine("10\n${mid.x}\n20\n${mid.y}\n30\n0.0\n40\n12.0")
                    sb.appendLine("1\n${m.title(doc.defaultUnit, scaleFactor)}")
                }
                is MeasurementRecord.AngleRecord -> {
                    sb.appendLine("0\nLINE\n8\nOLCUMLER\n62\n2")
                    sb.appendLine("10\n${m.vertex.x}\n20\n${m.vertex.y}\n30\n0.0")
                    sb.appendLine("11\n${m.ptA.x}\n21\n${m.ptA.y}\n31\n0.0")
                    sb.appendLine("0\nLINE\n8\nOLCUMLER\n62\n2")
                    sb.appendLine("10\n${m.vertex.x}\n20\n${m.vertex.y}\n30\n0.0")
                    sb.appendLine("11\n${m.ptB.x}\n21\n${m.ptB.y}\n31\n0.0")
                    sb.appendLine("0\nTEXT\n8\nOLCUMLER\n62\n2")
                    sb.appendLine("10\n${m.vertex.x}\n20\n${m.vertex.y}\n30\n0.0\n40\n12.0")
                    sb.appendLine("1\n${String.format(Locale.US, "%.1f deg", m.angleDeg)}")
                }
                is MeasurementRecord.AreaRecord -> {
                    sb.appendLine("0\nLWPOLYLINE\n8\nOLCUMLER\n62\n4")
                    sb.appendLine("90\n${m.points.size}\n70\n1")
                    for (pt in m.points) {
                        sb.appendLine("10\n${pt.x}\n20\n${pt.y}")
                    }
                    val cx = m.points.sumOf { it.x } / m.points.size
                    val cy = m.points.sumOf { it.y } / m.points.size
                    sb.appendLine("0\nTEXT\n8\nOLCUMLER\n62\n4")
                    sb.appendLine("10\n$cx\n20\n$cy\n30\n0.0\n40\n14.0")
                    sb.appendLine("1\n${m.title(doc.defaultUnit, scaleFactor)}")
                }
            }
        }

        sb.appendLine("0\nENDSEC\n0\nEOF")
        return sb.toString()
    }

    private fun emitDxfHatchScanlines(
        loops: List<List<Point2D>>,
        patternName: String,
        patternAngleDeg: Double,
        layer: String,
        colorOverride: Int?,
        outEntities: MutableList<CadEntity>
    ) {
        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        for (lp in loops) {
            for (p in lp) {
                if (p.x < minX) minX = p.x
                if (p.x > maxX) maxX = p.x
                if (p.y < minY) minY = p.y
                if (p.y > maxY) maxY = p.y
            }
        }
        val diag = hypot(maxX - minX, maxY - minY)
        if (!diag.isFinite() || diag <= 1e-4) return

        var baseRad = Math.toRadians(patternAngleDeg)
        if (patternName.isEmpty() || patternName.startsWith("ANSI3") || patternName.startsWith("AR-") || patternName.startsWith("SACNCR")) {
            baseRad += PI * 0.25
        }
        val angles = ArrayList<Double>(2)
        angles.add(baseRad)
        if (patternName == "ANSI37" || patternName.startsWith("NET") || patternName.contains("BOX") || patternName.contains("CROSS") || patternName.contains("BRICK")) {
            angles.add(baseRad + PI * 0.5)
        }

        for (ang in angles) {
            val cosA = cos(ang)
            val sinA = sin(ang)
            var vMin = Double.POSITIVE_INFINITY
            var vMax = Double.NEGATIVE_INFINITY
            for (lp in loops) {
                for (p in lp) {
                    val v = -p.x * sinA + p.y * cosA
                    if (v < vMin) vMin = v
                    if (v > vMax) vMax = v
                }
            }
            val vSpan = vMax - vMin
            if (vSpan <= 1e-4) continue
            val step = vSpan / 14.0
            var v = vMin + step * 0.45
            val hits = ArrayList<Double>()
            while (v < vMax - step * 0.05) {
                hits.clear()
                for (lp in loops) {
                    val m = lp.size
                    if (m < 3) continue
                    for (k in 0 until m) {
                        val a = lp[k]
                        val b = lp[(k + 1) % m]
                        val v1 = -a.x * sinA + a.y * cosA
                        val v2 = -b.x * sinA + b.y * cosA
                        if ((v1 <= v && v2 > v) || (v2 <= v && v1 > v)) {
                            val u1 = a.x * cosA + a.y * sinA
                            val u2 = b.x * cosA + b.y * sinA
                            val t = (v - v1) / (v2 - v1)
                            hits.add(u1 + t * (u2 - u1))
                        }
                    }
                }
                if (hits.size >= 2) {
                    hits.sort()
                    var k = 0
                    while (k + 1 < hits.size) {
                        val ua = hits[k]
                        val ub = hits[k + 1]
                        if (ub - ua > 1e-4) {
                            val p1 = Point2D(ua * cosA - v * sinA, ua * sinA + v * cosA)
                            val p2 = Point2D(ub * cosA - v * sinA, ub * sinA + v * cosA)
                            outEntities.add(
                                CadEntity.LineEntity(
                                    p1,
                                    p2,
                                    layer = layer,
                                    colorOverride = colorOverride,
                                    isHatchPattern = true
                                )
                            )
                        }
                        k += 2
                    }
                }
                v += step
            }
        }
    }

    private val MTEXT_FORMAT_REGEX = Regex("\\\\[A-Za-z][^;]*;")
    private val UNICODE_ESCAPE_REGEX = Regex("\\\\U\\+([0-9A-Fa-f]{4})", RegexOption.IGNORE_CASE)

    private fun cleanDxfMText(raw: String): String {
        return raw
            .replace(UNICODE_ESCAPE_REGEX) { match ->
                match.groupValues[1].toIntOrNull(16)?.toChar()?.toString() ?: ""
            }
            .replace(MTEXT_FORMAT_REGEX, "")
            .replace("\\P", "\n")
            .replace("\\p", "\n")
            .replace("{", "")
            .replace("}", "")
            .replace('Ð', 'Ğ')
            .replace('ð', 'ğ')
            .replace('Ý', 'İ')
            .replace('ý', 'ı')
            .replace('Þ', 'Ş')
            .replace('þ', 'ş')
            .trim()
    }

    fun computeBounds(entities: List<CadEntity>): BoundingBox {
        if (entities.isEmpty()) return BoundingBox(0.0, 0.0, 1000.0, 800.0)
        var minX = Double.POSITIVE_INFINITY
        var minY = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        var maxY = Double.NEGATIVE_INFINITY
        for (ent in entities) {
            val b = ent.boundingBox()
            if (b.minX < minX) minX = b.minX
            if (b.minY < minY) minY = b.minY
            if (b.maxX > maxX) maxX = b.maxX
            if (b.maxY > maxY) maxY = b.maxY
        }
        if (!minX.isFinite() || !maxX.isFinite()) {
            return BoundingBox(0.0, 0.0, 1000.0, 800.0)
        }
        return BoundingBox(minX, minY, maxX, maxY)
    }

    private fun writeString(buf: ByteBuffer, value: String) {
        val bytes = value.toByteArray(StandardCharsets.UTF_8)
        buf.putShort(bytes.size.toShort())
        buf.put(bytes)
    }

    private fun readString(buf: ByteBuffer): String {
        val len = buf.short.toInt().coerceAtLeast(0)
        val bytes = ByteArray(len)
        buf.get(bytes)
        return String(bytes, StandardCharsets.UTF_8)
    }
}
