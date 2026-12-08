/*
 * Vavan - 2D CAD (DWG/DXF) Viewer & Measurement Application for Android
 * Copyright (C) 2026 Vavan Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.vavan.cad.model

import android.graphics.Bitmap
import android.graphics.Color
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

data class Point2D(val x: Double, val y: Double) {
    fun distanceTo(other: Point2D): Double = hypot(other.x - x, other.y - y)

    fun midpointTo(other: Point2D): Point2D = Point2D((x + other.x) * 0.5, (y + other.y) * 0.5)

    fun angleDegTo(other: Point2D): Double {
        var deg = Math.toDegrees(atan2(other.y - y, other.x - x))
        if (deg < 0.0) deg += 360.0
        return deg
    }
}

data class BoundingBox(
    val minX: Double,
    val minY: Double,
    val maxX: Double,
    val maxY: Double
) {
    val width: Double get() = max(1e-6, maxX - minX)
    val height: Double get() = max(1e-6, maxY - minY)
    val centerX: Double get() = (minX + maxX) * 0.5
    val centerY: Double get() = (minY + maxY) * 0.5

    fun expand(marginRatio: Double = 0.08): BoundingBox {
        val mx = width * marginRatio
        val my = height * marginRatio
        return BoundingBox(minX - mx, minY - my, maxX + mx, maxY + my)
    }

    fun intersects(other: BoundingBox): Boolean {
        return !(other.minX > maxX || other.maxX < minX || other.minY > maxY || other.maxY < minY)
    }
}

data class CadLayer(
    val name: String,
    val color: Int,
    var visible: Boolean = true,
    var entityCount: Int = 0
)

sealed class CadEntity {
    abstract val layer: String
    abstract val colorOverride: Int?

    abstract fun boundingBox(): BoundingBox
    abstract fun snapCandidates(): List<SnapPoint>
    abstract fun distanceToPoint(p: Point2D): Pair<Double, Point2D>
    abstract fun summaryText(unit: DrawingUnit, scaleFactor: Double): String

    fun transformed(
        insX: Double,
        insY: Double,
        scaleX: Double,
        scaleY: Double,
        rotationDeg: Double,
        newLayer: String
    ): CadEntity {
        val rad = Math.toRadians(rotationDeg)
        val cosA = cos(rad)
        val sinA = sin(rad)
        val uniScale = hypot(scaleX, scaleY) / kotlin.math.sqrt(2.0)

        fun txPt(p: Point2D): Point2D {
            val sx = p.x * scaleX
            val sy = p.y * scaleY
            return Point2D(
                insX + sx * cosA - sy * sinA,
                insY + sx * sinA + sy * cosA
            )
        }

        return when (this) {
            is LineEntity -> copy(start = txPt(start), end = txPt(end), layer = newLayer)
            is PolylineEntity -> copy(points = points.map(::txPt), layer = newLayer)
            is CircleEntity -> copy(
                center = txPt(center),
                radius = (radius * uniScale).coerceAtLeast(1e-4),
                layer = newLayer
            )
            is ArcEntity -> copy(
                center = txPt(center),
                radius = (radius * uniScale).coerceAtLeast(1e-4),
                startAngleDeg = (startAngleDeg + rotationDeg + 360.0) % 360.0,
                endAngleDeg = (endAngleDeg + rotationDeg + 360.0) % 360.0,
                layer = newLayer
            )
            is TextEntity -> copy(
                position = txPt(position),
                height = (height * uniScale).coerceAtLeast(0.01),
                rotationDeg = rotationDeg + this.rotationDeg,
                layer = newLayer
            )
            is DimensionEntity -> copy(
                start = txPt(start),
                end = txPt(end),
                offset = offset * uniScale,
                layer = newLayer
            )
        }
    }

    data class LineEntity(
        val start: Point2D,
        val end: Point2D,
        override val layer: String = "0",
        override val colorOverride: Int? = null,
        val dashed: Boolean = false,
        val isHatchPattern: Boolean = false
    ) : CadEntity() {
        val length: Double get() = start.distanceTo(end)

        private val cachedBounds: BoundingBox = BoundingBox(
            min(start.x, end.x),
            min(start.y, end.y),
            max(start.x, end.x),
            max(start.y, end.y)
        )

        override fun boundingBox(): BoundingBox = cachedBounds

        override fun snapCandidates(): List<SnapPoint> = if (isHatchPattern) {
            emptyList()
        } else {
            listOf(
                SnapPoint(start, SnapType.ENDPOINT, "Uç Nokta"),
                SnapPoint(end, SnapType.ENDPOINT, "Uç Nokta"),
                SnapPoint(start.midpointTo(end), SnapType.MIDPOINT, "Orta Nokta")
            )
        }

        override fun distanceToPoint(p: Point2D): Pair<Double, Point2D> {
            return GeometryMath.pointToSegmentDistance(p, start, end)
        }

        override fun summaryText(unit: DrawingUnit, scaleFactor: Double): String {
            val scaledLen = length * scaleFactor
            val angle = start.angleDegTo(end)
            return "ÇİZGİ [Katman: $layer] • Uzunluk: ${unit.formatLength(scaledLen)} • Açı: ${
                String.format(Locale.US, "%.1f°", angle)
            }"
        }
    }

    data class PolylineEntity(
        val points: List<Point2D>,
        val closed: Boolean = false,
        override val layer: String = "0",
        override val colorOverride: Int? = null,
        val fillAlpha: Int = 0
    ) : CadEntity() {
        private val cachedBounds: BoundingBox = run {
            if (points.isEmpty()) {
                BoundingBox(0.0, 0.0, 1.0, 1.0)
            } else {
                var minX = Double.POSITIVE_INFINITY
                var minY = Double.POSITIVE_INFINITY
                var maxX = Double.NEGATIVE_INFINITY
                var maxY = Double.NEGATIVE_INFINITY
                for (pt in points) {
                    if (pt.x < minX) minX = pt.x
                    if (pt.y < minY) minY = pt.y
                    if (pt.x > maxX) maxX = pt.x
                    if (pt.y > maxY) maxY = pt.y
                }
                BoundingBox(minX, minY, maxX, maxY)
            }
        }

        val totalLength: Double
            get() {
                if (points.size < 2) return 0.0
                var sum = 0.0
                for (i in 0 until points.size - 1) {
                    sum += points[i].distanceTo(points[i + 1])
                }
                if (closed && points.size > 2) {
                    sum += points.last().distanceTo(points.first())
                }
                return sum
            }

        val area: Double
            get() = if (points.size >= 3) GeometryMath.polygonArea(points) else 0.0

        override fun boundingBox(): BoundingBox = cachedBounds

        override fun snapCandidates(): List<SnapPoint> {
            val snaps = ArrayList<SnapPoint>(points.size * 2 + 1)
            for (pt in points) {
                snaps.add(SnapPoint(pt, SnapType.ENDPOINT, "Köşe Noktası"))
            }
            for (i in 0 until points.size - 1) {
                snaps.add(SnapPoint(points[i].midpointTo(points[i + 1]), SnapType.MIDPOINT, "Orta Nokta"))
            }
            if (closed && points.size > 2) {
                snaps.add(SnapPoint(points.last().midpointTo(points.first()), SnapType.MIDPOINT, "Orta Nokta"))
                val cx = points.sumOf { it.x } / points.size
                val cy = points.sumOf { it.y } / points.size
                snaps.add(SnapPoint(Point2D(cx, cy), SnapType.CENTER, "Poligon Merkezi"))
            }
            return snaps
        }

        override fun distanceToPoint(p: Point2D): Pair<Double, Point2D> {
            if (points.isEmpty()) return Pair(Double.POSITIVE_INFINITY, p)
            if (points.size == 1) return Pair(p.distanceTo(points[0]), points[0])
            var bestDist = Double.POSITIVE_INFINITY
            var bestPt = points[0]
            for (i in 0 until points.size - 1) {
                val (d, proj) = GeometryMath.pointToSegmentDistance(p, points[i], points[i + 1])
                if (d < bestDist) {
                    bestDist = d
                    bestPt = proj
                }
            }
            if (closed && points.size > 2) {
                val (d, proj) = GeometryMath.pointToSegmentDistance(p, points.last(), points.first())
                if (d < bestDist) {
                    bestDist = d
                    bestPt = proj
                }
            }
            return Pair(bestDist, bestPt)
        }

        override fun summaryText(unit: DrawingUnit, scaleFactor: Double): String {
            val lenStr = unit.formatLength(totalLength * scaleFactor)
            return if (closed && points.size >= 3) {
                val areaStr = unit.formatArea(area * scaleFactor * scaleFactor)
                "KAPALI POLİGON [Katman: $layer] • Çevre: $lenStr • Alan: $areaStr"
            } else {
                "ÇOKLU ÇİZGİ [Katman: $layer] • Toplam Uzunluk: $lenStr (${points.size} nokta)"
            }
        }
    }

    data class CircleEntity(
        val center: Point2D,
        val radius: Double,
        override val layer: String = "0",
        override val colorOverride: Int? = null
    ) : CadEntity() {
        private val cachedBounds: BoundingBox = BoundingBox(
            center.x - radius,
            center.y - radius,
            center.x + radius,
            center.y + radius
        )

        override fun boundingBox(): BoundingBox = cachedBounds

        override fun snapCandidates(): List<SnapPoint> = listOf(
            SnapPoint(center, SnapType.CENTER, "Çember Merkezi"),
            SnapPoint(Point2D(center.x + radius, center.y), SnapType.ENDPOINT, "Kuadrant (0°)"),
            SnapPoint(Point2D(center.x - radius, center.y), SnapType.ENDPOINT, "Kuadrant (180°)"),
            SnapPoint(Point2D(center.x, center.y + radius), SnapType.ENDPOINT, "Kuadrant (90°)"),
            SnapPoint(Point2D(center.x, center.y - radius), SnapType.ENDPOINT, "Kuadrant (270°)")
        )

        override fun distanceToPoint(p: Point2D): Pair<Double, Point2D> {
            val distToCenter = center.distanceTo(p)
            if (distToCenter < 1e-9) {
                return Pair(radius, Point2D(center.x + radius, center.y))
            }
            val nx = center.x + (p.x - center.x) / distToCenter * radius
            val ny = center.y + (p.y - center.y) / distToCenter * radius
            val onCircle = Point2D(nx, ny)
            return Pair(abs(distToCenter - radius), onCircle)
        }

        override fun summaryText(unit: DrawingUnit, scaleFactor: Double): String {
            val r = radius * scaleFactor
            val d = 2.0 * r
            val circumference = 2.0 * PI * r
            val area = PI * r * r
            return "ÇEMBER [Katman: $layer] • R=${unit.formatLength(r)} (Ø=${unit.formatLength(d)}) • Çevre: ${unit.formatLength(circumference)} • Alan: ${unit.formatArea(area)}"
        }
    }

    data class ArcEntity(
        val center: Point2D,
        val radius: Double,
        val startAngleDeg: Double,
        val endAngleDeg: Double,
        override val layer: String = "0",
        override val colorOverride: Int? = null
    ) : CadEntity() {
        private val cachedBounds: BoundingBox = BoundingBox(
            center.x - radius,
            center.y - radius,
            center.x + radius,
            center.y + radius
        )

        val startPoint: Point2D
            get() = Point2D(
                center.x + radius * cos(Math.toRadians(startAngleDeg)),
                center.y + radius * sin(Math.toRadians(startAngleDeg))
            )

        val endPoint: Point2D
            get() = Point2D(
                center.x + radius * cos(Math.toRadians(endAngleDeg)),
                center.y + radius * sin(Math.toRadians(endAngleDeg))
            )

        val sweepAngleDeg: Double
            get() {
                var sweep = (endAngleDeg - startAngleDeg) % 360.0
                if (sweep <= 0.0) sweep += 360.0
                return sweep
            }

        val midPoint: Point2D
            get() {
                val midAngle = startAngleDeg + sweepAngleDeg * 0.5
                return Point2D(
                    center.x + radius * cos(Math.toRadians(midAngle)),
                    center.y + radius * sin(Math.toRadians(midAngle))
                )
            }

        val arcLength: Double
            get() = 2.0 * PI * radius * (sweepAngleDeg / 360.0)

        override fun boundingBox(): BoundingBox = cachedBounds

        override fun snapCandidates(): List<SnapPoint> = listOf(
            SnapPoint(startPoint, SnapType.ENDPOINT, "Yay Başlangıcı"),
            SnapPoint(endPoint, SnapType.ENDPOINT, "Yay Bitişi"),
            SnapPoint(midPoint, SnapType.MIDPOINT, "Yay Orta Noktası"),
            SnapPoint(center, SnapType.CENTER, "Yay Merkezi")
        )

        override fun distanceToPoint(p: Point2D): Pair<Double, Point2D> {
            val angle = center.angleDegTo(p)
            val inArc = GeometryMath.isAngleInArc(angle, startAngleDeg, sweepAngleDeg)
            return if (inArc) {
                val distToCenter = center.distanceTo(p)
                val proj = Point2D(
                    center.x + radius * cos(Math.toRadians(angle)),
                    center.y + radius * sin(Math.toRadians(angle))
                )
                Pair(abs(distToCenter - radius), proj)
            } else {
                val sp = startPoint
                val ep = endPoint
                val d1 = p.distanceTo(sp)
                val d2 = p.distanceTo(ep)
                if (d1 <= d2) Pair(d1, sp) else Pair(d2, ep)
            }
        }

        override fun summaryText(unit: DrawingUnit, scaleFactor: Double): String {
            return "YAY [Katman: $layer] • R=${unit.formatLength(radius * scaleFactor)} • Yay Uzunluğu: ${
                unit.formatLength(arcLength * scaleFactor)
            } • Açı: ${String.format(Locale.US, "%.1f°", sweepAngleDeg)}"
        }
    }

    data class TextEntity(
        val position: Point2D,
        val text: String,
        val height: Double = 12.0,
        val rotationDeg: Double = 0.0,
        override val layer: String = "YAZI",
        override val colorOverride: Int? = null,
        val hAlign: Int = 0,
        val vAlign: Int = 0,
        val widthFactor: Double = 1.0
    ) : CadEntity() {
        val lines: List<String> = if (text.indexOf('\n') < 0) listOf(text) else text.split('\n')

        private val cachedBounds: BoundingBox = run {
            val approxW = max(height * 2.0, text.length * height * 0.65 * widthFactor)
            BoundingBox(
                position.x - approxW,
                position.y - approxW,
                position.x + approxW,
                position.y + approxW
            )
        }

        override fun boundingBox(): BoundingBox = cachedBounds

        override fun snapCandidates(): List<SnapPoint> = listOf(
            SnapPoint(position, SnapType.ENDPOINT, "Yazı Noktası")
        )

        override fun distanceToPoint(p: Point2D): Pair<Double, Point2D> {
            return Pair(p.distanceTo(position), position)
        }

        override fun summaryText(unit: DrawingUnit, scaleFactor: Double): String {
            return "METİN [Katman: $layer] • \"$text\""
        }
    }

    data class DimensionEntity(
        val start: Point2D,
        val end: Point2D,
        val offset: Double = 25.0,
        val customText: String? = null,
        override val layer: String = "OLCU",
        override val colorOverride: Int? = null
    ) : CadEntity() {
        val measuredDistance: Double get() = start.distanceTo(end)

        private val cachedBounds: BoundingBox = BoundingBox(
            min(start.x, end.x) - abs(offset),
            min(start.y, end.y) - abs(offset),
            max(start.x, end.x) + abs(offset),
            max(start.y, end.y) + abs(offset)
        )

        override fun boundingBox(): BoundingBox = cachedBounds

        override fun snapCandidates(): List<SnapPoint> = listOf(
            SnapPoint(start, SnapType.ENDPOINT, "Ölçü Başlangıcı"),
            SnapPoint(end, SnapType.ENDPOINT, "Ölçü Bitişi"),
            SnapPoint(start.midpointTo(end), SnapType.MIDPOINT, "Ölçü Ortası")
        )

        override fun distanceToPoint(p: Point2D): Pair<Double, Point2D> {
            return GeometryMath.pointToSegmentDistance(p, start, end)
        }

        override fun summaryText(unit: DrawingUnit, scaleFactor: Double): String {
            return "ÖLÇÜ ÇİZGİSİ [Katman: $layer] • ${
                customText ?: unit.formatLength(measuredDistance * scaleFactor)
            }"
        }
    }
}

enum class DrawingUnit(
    val symbol: String,
    val labelTr: String,
    val toMeterFactor: Double
) {
    CM("cm", "Santimetre (cm)", 0.01),
    MM("mm", "Milimetre (mm)", 0.001),
    M("m", "Metre (m)", 1.0),
    INCH("in", "İnç (in)", 0.0254);

    fun formatLength(rawUnits: Double): String {
        val meters = rawUnits * toMeterFactor
        return when (this) {
            MM -> {
                if (rawUnits >= 1000.0) {
                    String.format(Locale.US, "%.1f mm (%.2f m)", rawUnits, meters)
                } else {
                    String.format(Locale.US, "%.2f mm", rawUnits)
                }
            }
            CM -> {
                if (rawUnits >= 100.0) {
                    String.format(Locale.US, "%.1f cm (%.2f m)", rawUnits, meters)
                } else {
                    String.format(Locale.US, "%.2f cm", rawUnits)
                }
            }
            M -> String.format(Locale.US, "%.3f m (%.1f cm)", rawUnits, rawUnits * 100.0)
            INCH -> String.format(Locale.US, "%.2f in (%.1f cm)", rawUnits, meters * 100.0)
        }
    }

    fun formatShortLength(rawUnits: Double): String {
        return when (this) {
            MM -> String.format(Locale.US, "%.1f mm", rawUnits)
            CM -> String.format(Locale.US, "%.1f cm", rawUnits)
            M -> String.format(Locale.US, "%.2f m", rawUnits)
            INCH -> String.format(Locale.US, "%.2f in", rawUnits)
        }
    }

    fun formatArea(rawAreaUnitsSq: Double): String {
        val sqMeters = rawAreaUnitsSq * toMeterFactor * toMeterFactor
        return when (this) {
            MM -> {
                if (sqMeters >= 0.01) {
                    String.format(Locale.US, "%.2f m² (%.0f mm²)", sqMeters, rawAreaUnitsSq)
                } else {
                    String.format(Locale.US, "%.1f mm² (%.2f cm²)", rawAreaUnitsSq, rawAreaUnitsSq / 100.0)
                }
            }
            CM -> {
                if (sqMeters >= 0.1) {
                    String.format(Locale.US, "%.2f m² (%.0f cm²)", sqMeters, rawAreaUnitsSq)
                } else {
                    String.format(Locale.US, "%.1f cm² (%.4f m²)", rawAreaUnitsSq, sqMeters)
                }
            }
            M -> String.format(Locale.US, "%.2f m²", rawAreaUnitsSq)
            INCH -> String.format(Locale.US, "%.2f sq.in (%.3f m²)", rawAreaUnitsSq, sqMeters)
        }
    }
}

enum class SnapType(val labelTr: String, val color: Int) {
    ENDPOINT("Uç Nokta", Color.parseColor("#00E676")),
    MIDPOINT("Orta Nokta", Color.parseColor("#00E5FF")),
    CENTER("Merkez", Color.parseColor("#FF4081")),
    INTERSECTION("Kesişim", Color.parseColor("#FFD600")),
    NEAREST("Üzerinde", Color.parseColor("#FF9100"))
}

data class SnapPoint(
    val point: Point2D,
    val type: SnapType,
    val description: String
)

enum class ToolMode(val titleTr: String, val hintTr: String) {
    PAN_SELECT(
        "Gezin & Seç",
        "Yakınlaştırmak için iki parmak kullanın. Nesne bilgisi için çizgiye dokunun."
    ),
    MEASURE_LENGTH(
        "Uzunluk Ölç",
        "Mesafe ve toplam uzunluk ölçmek için noktalara dokunun. OSNAP otomatik yakalar."
    ),
    MEASURE_ANGLE(
        "Açı Ölç",
        "1. Kol Noktası → Köşe (Merkez) Noktası → 2. Kol Noktası sırasıyla 3 nokta seçin."
    ),
    MEASURE_AREA(
        "Alan & Çevre Ölç",
        "Kapalı alan ve çevre hesabı için en az 3 köşe noktasına dokunun."
    )
}

sealed class MeasurementRecord {
    abstract val id: Long
    abstract fun title(unit: DrawingUnit, scaleFactor: Double): String
    abstract fun details(unit: DrawingUnit, scaleFactor: Double): String

    data class LengthRecord(
        override val id: Long,
        val points: List<Point2D>,
        val totalLengthRaw: Double
    ) : MeasurementRecord() {
        override fun title(unit: DrawingUnit, scaleFactor: Double): String {
            return "Uzunluk: ${unit.formatLength(totalLengthRaw * scaleFactor)}"
        }

        override fun details(unit: DrawingUnit, scaleFactor: Double): String {
            if (points.size < 2) return ""
            val p0 = points.first()
            val p1 = points.last()
            val dx = abs(p1.x - p0.x) * scaleFactor
            val dy = abs(p1.y - p0.y) * scaleFactor
            val angle = p0.angleDegTo(p1)
            return if (points.size == 2) {
                "ΔX: ${unit.formatShortLength(dx)} | ΔY: ${unit.formatShortLength(dy)} | Eğim Açısı: ${
                    String.format(Locale.US, "%.1f°", angle)
                }"
            } else {
                "${points.size - 1} parça çoklu çizgi | Kuş uçuşu: ${
                    unit.formatShortLength(p0.distanceTo(p1) * scaleFactor)
                }"
            }
        }
    }

    data class AngleRecord(
        override val id: Long,
        val ptA: Point2D,
        val vertex: Point2D,
        val ptB: Point2D,
        val angleDeg: Double
    ) : MeasurementRecord() {
        override fun title(unit: DrawingUnit, scaleFactor: Double): String {
            return String.format(Locale.US, "Açı: %.2f° (Tümleyen: %.2f°)", angleDeg, 360.0 - angleDeg)
        }

        override fun details(unit: DrawingUnit, scaleFactor: Double): String {
            val arm1 = vertex.distanceTo(ptA) * scaleFactor
            val arm2 = vertex.distanceTo(ptB) * scaleFactor
            return "1. Kol: ${unit.formatShortLength(arm1)} | 2. Kol: ${unit.formatShortLength(arm2)}"
        }
    }

    data class AreaRecord(
        override val id: Long,
        val points: List<Point2D>,
        val areaRaw: Double,
        val perimeterRaw: Double
    ) : MeasurementRecord() {
        override fun title(unit: DrawingUnit, scaleFactor: Double): String {
            return "Alan: ${unit.formatArea(areaRaw * scaleFactor * scaleFactor)}"
        }

        override fun details(unit: DrawingUnit, scaleFactor: Double): String {
            return "Çevre: ${unit.formatLength(perimeterRaw * scaleFactor)} (${points.size} köşeli poligon)"
        }
    }
}

data class XrefInsertTransform(
    val insX: Double,
    val insY: Double,
    val scaleX: Double,
    val scaleY: Double,
    val rotationDeg: Double,
    val layerName: String
)

data class CadXrefInfo(
    val blockName: String,
    val rawXrefPath: String,
    val inserts: List<XrefInsertTransform>,
    var resolvedFilePath: String? = null,
    var isLoaded: Boolean = false,
    var loadedEntityCount: Int = 0
) {
    val expectedFileName: String
        get() {
            val fromPath = rawXrefPath.substringAfterLast('\\').substringAfterLast('/').trim()
            return if (fromPath.endsWith(".dwg", true) || fromPath.endsWith(".dxf", true)) {
                fromPath
            } else {
                "$blockName.dwg"
            }
        }
}

data class CadInitialView(
    val centerX: Double,
    val centerY: Double,
    val viewHeight: Double,
    val aspectRatio: Double = 0.0
)

data class CadDocument(
    val fileName: String,
    val filePath: String?,
    val formatVersion: String,
    val layers: LinkedHashMap<String, CadLayer>,
    var entities: List<CadEntity>,
    var bounds: BoundingBox,
    val defaultUnit: DrawingUnit = DrawingUnit.CM,
    val embeddedPreview: Bitmap? = null,
    val xrefs: MutableList<CadXrefInfo> = mutableListOf(),
    val initialView: CadInitialView? = null
)

object GeometryMath {
    fun pointToSegmentDistance(p: Point2D, a: Point2D, b: Point2D): Pair<Double, Point2D> {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val lenSq = dx * dx + dy * dy
        if (lenSq < 1e-12) return Pair(p.distanceTo(a), a)
        val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / lenSq).coerceIn(0.0, 1.0)
        val proj = Point2D(a.x + t * dx, a.y + t * dy)
        return Pair(p.distanceTo(proj), proj)
    }

    fun polygonArea(points: List<Point2D>): Double {
        if (points.size < 3) return 0.0
        var sum = 0.0
        for (i in points.indices) {
            val j = (i + 1) % points.size
            sum += points[i].x * points[j].y - points[j].x * points[i].y
        }
        return abs(sum) * 0.5
    }

    fun polygonPerimeter(points: List<Point2D>): Double {
        if (points.size < 2) return 0.0
        var sum = 0.0
        for (i in 0 until points.size - 1) {
            sum += points[i].distanceTo(points[i + 1])
        }
        if (points.size > 2) {
            sum += points.last().distanceTo(points.first())
        }
        return sum
    }

    fun interiorAngleDeg(ptA: Point2D, vertex: Point2D, ptB: Point2D): Double {
        val a1 = atan2(ptA.y - vertex.y, ptA.x - vertex.x)
        val a2 = atan2(ptB.y - vertex.y, ptB.x - vertex.x)
        var diff = Math.toDegrees(abs(a2 - a1)) % 360.0
        if (diff > 180.0) diff = 360.0 - diff
        return diff
    }

    fun isAngleInArc(angleDeg: Double, startDeg: Double, sweepDeg: Double): Boolean {
        var norm = (angleDeg - startDeg) % 360.0
        if (norm < 0.0) norm += 360.0
        return norm <= sweepDeg
    }

    fun segmentIntersection(a1: Point2D, a2: Point2D, b1: Point2D, b2: Point2D): Point2D? {
        val d1x = a2.x - a1.x
        val d1y = a2.y - a1.y
        val d2x = b2.x - b1.x
        val d2y = b2.y - b1.y
        val denom = d1x * d2y - d1y * d2x
        if (abs(denom) < 1e-9) return null
        val t = ((b1.x - a1.x) * d2y - (b1.y - a1.y) * d2x) / denom
        val u = ((b1.x - a1.x) * d1y - (b1.y - a1.y) * d1x) / denom
        if (t in 0.0..1.0 && u in 0.0..1.0) {
            return Point2D(a1.x + t * d1x, a1.y + t * d1y)
        }
        return null
    }
}

object AutoCadPalette {
    private val ACI_TABLE = IntArray(256) { idx ->
        when (idx) {
            1 -> 0xFFFF5252.toInt() // Red
            2 -> 0xFFFFD740.toInt() // Yellow
            3 -> 0xFF69F0AE.toInt() // Green
            4 -> 0xFF18FFFF.toInt() // Cyan
            5 -> 0xFF448AFF.toInt() // Blue
            6 -> 0xFFE040FB.toInt() // Magenta
            7 -> 0xFFECEFF1.toInt() // White / Default CAD line
            8 -> 0xFF90A4AE.toInt() // Dark Gray
            9 -> 0xFFCFD8DC.toInt() // Light Gray
            10, 11, 12 -> 0xFFFF6E40.toInt()
            30, 31, 32 -> 0xFFFFAB40.toInt()
            40, 41, 42 -> 0xFFFFD740.toInt()
            50, 51, 52 -> 0xFFEEFF41.toInt()
            70, 80, 90 -> 0xFF69F0AE.toInt()
            130, 140, 150 -> 0xFF40C4FF.toInt()
            170, 180, 190 -> 0xFF7C4DFF.toInt()
            210, 220, 230 -> 0xFFFF4081.toInt()
            250, 251, 252, 253, 254, 255 -> 0xFF78909C.toInt()
            else -> {
                val hue = ((idx * 37) % 360).toFloat()
                Color.HSVToColor(floatArrayOf(hue, 0.75f, 0.95f))
            }
        }
    }

    fun aciToColor(aci: Int): Int = ACI_TABLE[abs(aci) and 0xFF]
}
