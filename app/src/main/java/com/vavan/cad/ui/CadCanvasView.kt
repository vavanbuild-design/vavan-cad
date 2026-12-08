/*
 * Vavan - 2D CAD (DWG/DXF) Viewer & Measurement Application for Android
 * Copyright (C) 2026 Vavan Contributors
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */
package com.vavan.cad.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import com.vavan.cad.model.BoundingBox
import com.vavan.cad.model.CadDocument
import com.vavan.cad.model.CadEntity
import com.vavan.cad.model.CadLayer
import com.vavan.cad.model.DrawingUnit
import com.vavan.cad.model.GeometryMath
import com.vavan.cad.model.MeasurementRecord
import com.vavan.cad.model.Point2D
import com.vavan.cad.model.SnapPoint
import com.vavan.cad.model.SnapType
import com.vavan.cad.model.ToolMode
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

class CadCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    interface Listener {
        fun onStatusChanged(
            cursorWorld: Point2D,
            activeSnap: SnapPoint?,
            liveReadoutTitle: String,
            liveReadoutSubtitle: String
        )

        fun onEntitySelected(entity: CadEntity?)
        fun onMeasurementsUpdated(records: List<MeasurementRecord>, draftPointsCount: Int)
    }

    var listener: Listener? = null

    var document: CadDocument? = null
        private set

    var currentUnit: DrawingUnit = DrawingUnit.CM
        set(value) {
            field = value
            notifyLiveReadout()
            invalidate()
        }

    var scaleFactor: Double = 1.0
        set(value) {
            field = value.coerceIn(0.0001, 100000.0)
            notifyLiveReadout()
            invalidate()
        }

    var toolMode: ToolMode = ToolMode.PAN_SELECT
        set(value) {
            field = value
            draftPoints.clear()
            activeSnap = null
            selectedEntity = null
            notifyLiveReadout()
            listener?.onMeasurementsUpdated(measurements.toList(), draftPoints.size)
            invalidate()
        }

    var osnapEnabled: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var showGrid: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    var darkThemeCanvas: Boolean = true
        set(value) {
            field = value
            invalidate()
        }

    // Camera state: screenX = (worldX - camCenterX) * zoom + width/2
    //               screenY = (camCenterY - worldY) * zoom + height/2
    private var camCenterX: Double = 500.0
    private var camCenterY: Double = 400.0
    private var zoom: Double = 1.0
    private var isShowingFullExtents: Boolean = false
    private val viewPrefs = context.getSharedPreferences("vavan_view_state", Context.MODE_PRIVATE)

    // Measurements & active draft state
    private val measurements = ArrayList<MeasurementRecord>()
    private val draftPoints = ArrayList<Point2D>()
    private var selectedEntity: CadEntity? = null

    // Touch & Loupe state
    private var isTouching = false
    private var isScaling = false
    private var wasMultiTouch = false
    private var prevScaleFocusX = 0f
    private var prevScaleFocusY = 0f
    private var touchScreenX = 0f
    private var touchScreenY = 0f
    private var downScreenX = 0f
    private var downScreenY = 0f
    private var movedSignificantly = false
    private var cursorWorld = Point2D(0.0, 0.0)
    private var activeSnap: SnapPoint? = null

    private val density = resources.displayMetrics.density
    private val scaledDensity = resources.displayMetrics.scaledDensity

    // Paints
    private val bgPaint = Paint()
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f
    }
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0f
    }
    // Lineweight OFF (LWDISPLAY = 0): strokeWidth = 0f uses hardware hairline (always 1 physical pixel)
    private val entityStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 0f
        strokeCap = Paint.Cap.BUTT
        strokeJoin = Paint.Join.MITER
    }
    private val entityFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val refTextSize = 48f
    private val textPaint = Paint(
        Paint.ANTI_ALIAS_FLAG or Paint.LINEAR_TEXT_FLAG or Paint.SUBPIXEL_TEXT_FLAG
    ).apply {
        typeface = Typeface.create("sans-serif-light", Typeface.NORMAL)
        style = Paint.Style.FILL
        strokeWidth = 0f
        isFakeBoldText = false
        textSize = refTextSize
    }
    private val refCapHeight: Float = run {
        val bounds = android.graphics.Rect()
        textPaint.getTextBounds("H", 0, 1, bounds)
        bounds.height().toFloat().coerceAtLeast(refTextSize * 0.7f)
    }
    private val dashEffect = DashPathEffect(floatArrayOf(10f * density, 6f * density), 0f)
    private val measureDashEffect = DashPathEffect(floatArrayOf(8f * density, 5f * density), 0f)

    // Precomputed zero-allocation render & spatial index cache
    private var cachedEntityCount = 0
    private var cachedEntities: Array<CadEntity> = emptyArray()
    private var entMinX = DoubleArray(0)
    private var entMinY = DoubleArray(0)
    private var entMaxX = DoubleArray(0)
    private var entMaxY = DoubleArray(0)
    private var entSpan = DoubleArray(0)
    private var entLayer: Array<CadLayer?> = emptyArray()
    private var entColorDark = IntArray(0)
    private var entColorLight = IntArray(0)

    // 2D Spatial Grid Index (48x48) for instant O(1) OSNAP & tap selection
    private val gridDim = 48
    private var gridOriginX = 0.0
    private var gridOriginY = 0.0
    private var gridCellW = 1.0
    private var gridCellH = 1.0
    private var spatialGrid: Array<IntArray> = emptyArray()
    private var oversizedEntities = IntArray(0)
    private var visitedStamp = IntArray(0)
    private var currentVisitToken = 1

    // Hardware-accelerated line batch buffer (4096 segments = 16384 floats)
    private val batchLines = FloatArray(16384)
    private var batchCount = 0
    private var batchColor = 0

    private val measureLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f * density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val measureFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#E6101820")
    }
    private val badgeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * density
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 11.5f * scaledDensity
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    private val snapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * density
    }
    private val loupeBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        color = Color.parseColor("#00E5FF")
    }

    private val reusablePath = Path()
    private val reusableRect = RectF()

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScaleBegin(detector: ScaleGestureDetector): Boolean {
                isScaling = true
                wasMultiTouch = true
                prevScaleFocusX = detector.focusX
                prevScaleFocusY = detector.focusY
                return true
            }

            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor.toDouble()
                if (factor.isFinite() && factor > 0.0) {
                    // Anchor the world point that was under the previous focus point
                    // to the current focus point so zoom + two-finger pan never drifts
                    val focusWorld = screenToWorld(prevScaleFocusX, prevScaleFocusY)
                    zoom = (zoom * factor).coerceIn(1e-5, 1e6)
                    camCenterX = focusWorld.x - (detector.focusX - width * 0.5) / zoom
                    camCenterY = focusWorld.y + (detector.focusY - height * 0.5) / zoom
                    prevScaleFocusX = detector.focusX
                    prevScaleFocusY = detector.focusY
                    invalidate()
                }
                return true
            }

            override fun onScaleEnd(detector: ScaleGestureDetector) {
                isScaling = false
                saveUserCameraState()
            }
        }
    ).apply {
        isQuickScaleEnabled = false
    }

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (toolMode != ToolMode.PAN_SELECT && draftPoints.size >= 2) {
                    commitActiveDraft()
                } else {
                    zoomAtScreenPoint(e.x, e.y, 2.0)
                }
                return true
            }
        }
    )

    fun zoomAtScreenPoint(sx: Float, sy: Float, factor: Double) {
        if (!factor.isFinite() || factor <= 0.0) return
        val focusWorld = screenToWorld(sx, sy)
        zoom = (zoom * factor).coerceIn(1e-5, 1e6)
        camCenterX = focusWorld.x - (sx - width * 0.5) / zoom
        camCenterY = focusWorld.y + (sy - height * 0.5) / zoom
        saveUserCameraState()
        invalidate()
    }

    private fun docViewKey(doc: CadDocument): String {
        return "${doc.fileName.lowercase(Locale.US)}_${doc.entities.size}"
    }

    private fun saveUserCameraState() {
        val doc = document ?: return
        if (!camCenterX.isFinite() || !camCenterY.isFinite() || !zoom.isFinite() || zoom <= 0.0) return
        val key = docViewKey(doc)
        viewPrefs.edit()
            .putString(key, "$camCenterX|$camCenterY|$zoom")
            .apply()
    }

    private fun restoreUserCameraState(doc: CadDocument): Boolean {
        val raw = viewPrefs.getString(docViewKey(doc), null) ?: return false
        val parts = raw.split('|')
        if (parts.size < 3) return false
        val cx = parts[0].toDoubleOrNull() ?: return false
        val cy = parts[1].toDoubleOrNull() ?: return false
        val zm = parts[2].toDoubleOrNull() ?: return false
        if (!cx.isFinite() || !cy.isFinite() || !zm.isFinite() || zm <= 1e-5) return false
        if (!hasVisibleGeometryNear(cx, cy, max(width, height).coerceAtLeast(800) / zm)) return false
        camCenterX = cx
        camCenterY = cy
        zoom = zm.coerceIn(1e-5, 1e6)
        invalidate()
        return true
    }

    private fun hasVisibleGeometryNear(cx: Double, cy: Double, viewSpan: Double): Boolean {
        val n = cachedEntityCount
        if (n == 0) return false
        val r = max(1.0, viewSpan * 1.6)
        val minX = cx - r
        val maxX = cx + r
        val minY = cy - r
        val maxY = cy + r
        for (i in 0 until n) {
            val lyr = entLayer[i]
            if (lyr != null && !lyr.visible) continue
            if (entMaxX[i] >= minX && entMinX[i] <= maxX && entMaxY[i] >= minY && entMinY[i] <= maxY) {
                return true
            }
        }
        return false
    }

    fun hasValidCadSavedView(): Boolean {
        val doc = document ?: return false
        val iv = doc.initialView ?: return false
        if (!iv.centerX.isFinite() || !iv.centerY.isFinite() || !iv.viewHeight.isFinite() || iv.viewHeight <= 1e-4) {
            return false
        }
        return hasVisibleGeometryNear(iv.centerX, iv.centerY, iv.viewHeight)
    }

    fun zoomToCadSavedView(): Boolean {
        val doc = document ?: return false
        val iv = doc.initialView ?: return false
        if (!hasValidCadSavedView()) return false
        val w = (width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels).toDouble()
        val h = (height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels).toDouble()
        val viewH = iv.viewHeight * 1.05
        val viewW = if (iv.aspectRatio in 0.1..15.0) viewH * iv.aspectRatio else viewH * (w / max(1.0, h))
        camCenterX = iv.centerX
        camCenterY = iv.centerY
        zoom = min(w / max(1e-4, viewW), h / max(1e-4, viewH)).coerceIn(1e-5, 1e6)
        isShowingFullExtents = false
        saveUserCameraState()
        invalidate()
        return true
    }

    fun applyInitialOrSavedCamera() {
        val doc = document ?: return
        // 1. Restore user's own last focused point in this project if they viewed it before
        if (restoreUserCameraState(doc)) {
            isShowingFullExtents = false
            return
        }
        // 2. Otherwise open at the CAD author's saved active viewport (*ACTIVE VPORT / VIEWCTR+VIEWSIZE)
        if (zoomToCadSavedView()) {
            return
        }
        // 3. Fallback to smart visible core bounds
        zoomExtents()
    }

    fun cycleFitView(): String {
        return if (hasValidCadSavedView()) {
            if (!isShowingFullExtents) {
                zoomExtents()
                isShowingFullExtents = true
                saveUserCameraState()
                "Tüm çizim ekrana sığdırıldı (Kayıtlı odak için tekrar dokunun)"
            } else {
                zoomToCadSavedView()
                "Proje kayıtlı görünümüne (son odak) odaklandı"
            }
        } else {
            zoomExtents()
            saveUserCameraState()
            "Çizim ekrana sığdırıldı"
        }
    }

    fun setCadDocument(doc: CadDocument) {
        this.document = doc
        this.currentUnit = doc.defaultUnit
        this.scaleFactor = 1.0
        this.measurements.clear()
        this.draftPoints.clear()
        this.selectedEntity = null
        this.activeSnap = null
        rebuildRenderCache()
        post {
            applyInitialOrSavedCamera()
            notifyLiveReadout()
            listener?.onMeasurementsUpdated(measurements.toList(), draftPoints.size)
        }
    }

    /**
     * Rebuilds the zero-allocation primitive arrays and 48x48 spatial grid index
     * whenever the document is loaded or XREF entities/layers are added.
     */
    fun onDocumentUpdated(fitView: Boolean = false) {
        rebuildRenderCache()
        if (fitView) {
            zoomExtents()
        } else {
            invalidate()
        }
        notifyLiveReadout()
    }

    private fun rebuildRenderCache() {
        val doc = document
        if (doc == null || doc.entities.isEmpty()) {
            cachedEntityCount = 0
            cachedEntities = emptyArray()
            entMinX = DoubleArray(0)
            entMinY = DoubleArray(0)
            entMaxX = DoubleArray(0)
            entMaxY = DoubleArray(0)
            entSpan = DoubleArray(0)
            entLayer = emptyArray()
            entColorDark = IntArray(0)
            entColorLight = IntArray(0)
            spatialGrid = emptyArray()
            oversizedEntities = IntArray(0)
            visitedStamp = IntArray(0)
            return
        }

        val list = doc.entities
        val n = list.size
        cachedEntityCount = n
        cachedEntities = list.toTypedArray()
        entMinX = DoubleArray(n)
        entMinY = DoubleArray(n)
        entMaxX = DoubleArray(n)
        entMaxY = DoubleArray(n)
        entSpan = DoubleArray(n)
        entLayer = arrayOfNulls(n)
        entColorDark = IntArray(n)
        entColorLight = IntArray(n)
        visitedStamp = IntArray(n)
        currentVisitToken = 1

        val defaultCadWhite = Color.parseColor("#ECEFF1")
        val lightCadInk = Color.parseColor("#1A237E")

        val db = doc.bounds
        gridOriginX = db.minX
        gridOriginY = db.minY
        gridCellW = max(1e-3, db.width / gridDim)
        gridCellH = max(1e-3, db.height / gridDim)

        val tempGrid = Array(gridDim * gridDim) { IntArray(8) }
        val tempCounts = IntArray(gridDim * gridDim)
        var oversizedBuf = IntArray(32)
        var oversizedCount = 0

        for (i in 0 until n) {
            val ent = cachedEntities[i]
            val b = ent.boundingBox()
            entMinX[i] = b.minX
            entMinY[i] = b.minY
            entMaxX[i] = b.maxX
            entMaxY[i] = b.maxY
            entSpan[i] = max(b.width, b.height)

            val layer = doc.layers[ent.layer]
            entLayer[i] = layer
            val baseColor = ent.colorOverride ?: layer?.color ?: Color.WHITE
            entColorDark[i] = baseColor
            entColorLight[i] = if (baseColor == defaultCadWhite || baseColor == Color.WHITE) {
                lightCadInk
            } else {
                baseColor
            }

            val gx0 = ((b.minX - gridOriginX) / gridCellW).toInt().coerceIn(0, gridDim - 1)
            val gx1 = ((b.maxX - gridOriginX) / gridCellW).toInt().coerceIn(0, gridDim - 1)
            val gy0 = ((b.minY - gridOriginY) / gridCellH).toInt().coerceIn(0, gridDim - 1)
            val gy1 = ((b.maxY - gridOriginY) / gridCellH).toInt().coerceIn(0, gridDim - 1)

            val cellSpan = (gx1 - gx0 + 1) * (gy1 - gy0 + 1)
            if (cellSpan > 49) {
                if (oversizedCount == oversizedBuf.size) {
                    oversizedBuf = oversizedBuf.copyOf(oversizedBuf.size * 2)
                }
                oversizedBuf[oversizedCount++] = i
            } else {
                for (gy in gy0..gy1) {
                    val rowOffset = gy * gridDim
                    for (gx in gx0..gx1) {
                        val cellIdx = rowOffset + gx
                        var arr = tempGrid[cellIdx]
                        val cnt = tempCounts[cellIdx]
                        if (cnt == arr.size) {
                            arr = arr.copyOf(arr.size * 2)
                            tempGrid[cellIdx] = arr
                        }
                        arr[cnt] = i
                        tempCounts[cellIdx] = cnt + 1
                    }
                }
            }
        }

        spatialGrid = Array(gridDim * gridDim) { cellIdx ->
            val cnt = tempCounts[cellIdx]
            if (cnt == 0) IntArray(0) else tempGrid[cellIdx].copyOf(cnt)
        }
        oversizedEntities = oversizedBuf.copyOf(oversizedCount)
    }

    fun zoomExtents() {
        val doc = document ?: return
        val w = width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val h = height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val b = doc.bounds.expand(0.12)
        camCenterX = b.centerX
        camCenterY = b.centerY
        val zx = w.toDouble() / b.width
        val zy = h.toDouble() / b.height
        zoom = min(zx, zy).coerceIn(1e-5, 1e6)
        invalidate()
    }

    fun focusOnEntity(ent: CadEntity) {
        val w = width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val h = height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val b = ent.boundingBox()
        val span = max(b.width, b.height).coerceAtLeast(25.0) * 4.5
        camCenterX = b.centerX
        camCenterY = b.centerY
        zoom = (min(w, h).toDouble() / span).coerceIn(1e-5, 1e6)
        selectedEntity = ent
        saveUserCameraState()
        listener?.onEntitySelected(ent)
        notifyLiveReadout()
        invalidate()
    }

    fun getMeasurements(): List<MeasurementRecord> = measurements.toList()

    fun hasDraftPoints(): Boolean = draftPoints.isNotEmpty()

    fun undoLastAction() {
        if (draftPoints.isNotEmpty()) {
            draftPoints.removeAt(draftPoints.lastIndex)
            notifyLiveReadout()
            listener?.onMeasurementsUpdated(measurements.toList(), draftPoints.size)
            invalidate()
        } else if (measurements.isNotEmpty()) {
            measurements.removeAt(measurements.lastIndex)
            notifyLiveReadout()
            listener?.onMeasurementsUpdated(measurements.toList(), draftPoints.size)
            invalidate()
        }
    }

    fun clearAllMeasurements() {
        draftPoints.clear()
        measurements.clear()
        selectedEntity = null
        notifyLiveReadout()
        listener?.onMeasurementsUpdated(measurements.toList(), draftPoints.size)
        invalidate()
    }

    fun commitActiveDraft() {
        when (toolMode) {
            ToolMode.MEASURE_LENGTH -> {
                if (draftPoints.size >= 2) {
                    var sum = 0.0
                    for (i in 0 until draftPoints.size - 1) {
                        sum += draftPoints[i].distanceTo(draftPoints[i + 1])
                    }
                    measurements.add(
                        MeasurementRecord.LengthRecord(
                            System.currentTimeMillis(),
                            draftPoints.toList(),
                            sum
                        )
                    )
                    draftPoints.clear()
                }
            }
            ToolMode.MEASURE_ANGLE -> {
                if (draftPoints.size >= 3) {
                    val a = draftPoints[0]
                    val v = draftPoints[1]
                    val b = draftPoints[2]
                    val deg = GeometryMath.interiorAngleDeg(a, v, b)
                    measurements.add(
                        MeasurementRecord.AngleRecord(
                            System.currentTimeMillis(),
                            a,
                            v,
                            b,
                            deg
                        )
                    )
                    draftPoints.clear()
                }
            }
            ToolMode.MEASURE_AREA -> {
                if (draftPoints.size >= 3) {
                    val area = GeometryMath.polygonArea(draftPoints)
                    val perim = GeometryMath.polygonPerimeter(draftPoints)
                    measurements.add(
                        MeasurementRecord.AreaRecord(
                            System.currentTimeMillis(),
                            draftPoints.toList(),
                            area,
                            perim
                        )
                    )
                    draftPoints.clear()
                }
            }
            ToolMode.PAN_SELECT -> {}
        }
        notifyLiveReadout()
        listener?.onMeasurementsUpdated(measurements.toList(), draftPoints.size)
        invalidate()
    }

    fun worldToScreen(wx: Double, wy: Double): PointF {
        val sx = ((wx - camCenterX) * zoom + width * 0.5).toFloat()
        val sy = ((camCenterY - wy) * zoom + height * 0.5).toFloat()
        return PointF(sx, sy)
    }

    fun screenToWorld(sx: Float, sy: Float): Point2D {
        val wx = (sx - width * 0.5) / zoom + camCenterX
        val wy = camCenterY - (sy - height * 0.5) / zoom
        return Point2D(wx, wy)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        val action = event.actionMasked
        when (action) {
            MotionEvent.ACTION_DOWN -> {
                downScreenX = event.x
                downScreenY = event.y
                touchScreenX = event.x
                touchScreenY = event.y
                movedSignificantly = false
                wasMultiTouch = false
                isTouching = true
                if (toolMode != ToolMode.PAN_SELECT) {
                    updateCursorAndSnap(event.x, event.y)
                }
                invalidate()
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                isScaling = true
                wasMultiTouch = true
                movedSignificantly = true
                prevScaleFocusX = scaleDetector.focusX
                prevScaleFocusY = scaleDetector.focusY
                invalidate()
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val upIndex = event.actionIndex
                val remainingIndex = if (upIndex == 0) 1 else 0
                if (remainingIndex < event.pointerCount) {
                    touchScreenX = event.getX(remainingIndex)
                    touchScreenY = event.getY(remainingIndex)
                }
                if (event.pointerCount <= 2) {
                    isScaling = false
                }
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = event.x - touchScreenX
                val dy = event.y - touchScreenY
                if (hypot(event.x - downScreenX, event.y - downScreenY) > 10f * density) {
                    movedSignificantly = true
                }

                if (!isScaling && event.pointerCount == 1) {
                    if (toolMode == ToolMode.PAN_SELECT || wasMultiTouch) {
                        camCenterX -= dx / zoom
                        camCenterY += dy / zoom
                    } else {
                        // In measurement mode: dragging with 1 finger moves the precision crosshair + loupe!
                        updateCursorAndSnap(event.x, event.y)
                    }
                }
                touchScreenX = event.x
                touchScreenY = event.y
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (action == MotionEvent.ACTION_UP && !isScaling && !wasMultiTouch) {
                    if (toolMode == ToolMode.PAN_SELECT) {
                        if (!movedSignificantly) {
                            cursorWorld = screenToWorld(event.x, event.y)
                            handleEntityTapSelection(cursorWorld)
                        }
                    } else {
                        updateCursorAndSnap(event.x, event.y)
                        val targetPt = activeSnap?.point ?: cursorWorld
                        handleMeasurementPointAdded(targetPt)
                    }
                }
                if (movedSignificantly) {
                    saveUserCameraState()
                }
                isTouching = false
                isScaling = false
                wasMultiTouch = false
                invalidate()
            }
        }
        return true
    }

    private fun updateCursorAndSnap(sx: Float, sy: Float) {
        cursorWorld = screenToWorld(sx, sy)
        activeSnap = if (osnapEnabled && toolMode != ToolMode.PAN_SELECT) {
            findBestSnapPoint(cursorWorld)
        } else {
            null
        }
        notifyLiveReadout()
    }

    private inline fun forEachSpatialCandidate(
        minX: Double,
        minY: Double,
        maxX: Double,
        maxY: Double,
        action: (Int) -> Unit
    ) {
        if (cachedEntityCount == 0 || spatialGrid.isEmpty()) return
        currentVisitToken++
        if (currentVisitToken >= Int.MAX_VALUE - 2) {
            visitedStamp.fill(0)
            currentVisitToken = 1
        }
        val token = currentVisitToken

        val gx0 = ((minX - gridOriginX) / gridCellW).toInt().coerceIn(0, gridDim - 1)
        val gx1 = ((maxX - gridOriginX) / gridCellW).toInt().coerceIn(0, gridDim - 1)
        val gy0 = ((minY - gridOriginY) / gridCellH).toInt().coerceIn(0, gridDim - 1)
        val gy1 = ((maxY - gridOriginY) / gridCellH).toInt().coerceIn(0, gridDim - 1)

        for (gy in gy0..gy1) {
            val rowOffset = gy * gridDim
            for (gx in gx0..gx1) {
                val cell = spatialGrid[rowOffset + gx]
                for (k in cell.indices) {
                    val idx = cell[k]
                    if (visitedStamp[idx] != token) {
                        visitedStamp[idx] = token
                        action(idx)
                    }
                }
            }
        }
        for (k in oversizedEntities.indices) {
            val idx = oversizedEntities[k]
            if (visitedStamp[idx] != token) {
                visitedStamp[idx] = token
                action(idx)
            }
        }
    }

    private fun handleEntityTapSelection(worldPt: Point2D) {
        if (cachedEntityCount == 0) return
        val maxDistWorld = (22.0 * density) / zoom
        val sMinX = worldPt.x - maxDistWorld
        val sMinY = worldPt.y - maxDistWorld
        val sMaxX = worldPt.x + maxDistWorld
        val sMaxY = worldPt.y + maxDistWorld

        var bestEnt: CadEntity? = null
        var bestDist = maxDistWorld

        forEachSpatialCandidate(sMinX, sMinY, sMaxX, sMaxY) { idx ->
            val layer = entLayer[idx]
            if (layer == null || layer.visible) {
                if (entMaxX[idx] >= sMinX && entMinX[idx] <= sMaxX &&
                    entMaxY[idx] >= sMinY && entMinY[idx] <= sMaxY
                ) {
                    val ent = cachedEntities[idx]
                    if (ent is CadEntity.LineEntity && ent.isHatchPattern) {
                        return@forEachSpatialCandidate
                    }
                    val (d, _) = ent.distanceToPoint(worldPt)
                    if (d < bestDist) {
                        bestDist = d
                        bestEnt = ent
                    }
                }
            }
        }
        selectedEntity = bestEnt
        listener?.onEntitySelected(bestEnt)
        notifyLiveReadout()
    }

    private fun handleMeasurementPointAdded(pt: Point2D) {
        draftPoints.add(pt)
        if (toolMode == ToolMode.MEASURE_ANGLE && draftPoints.size == 3) {
            commitActiveDraft()
            return
        }
        notifyLiveReadout()
        listener?.onMeasurementsUpdated(measurements.toList(), draftPoints.size)
    }

    private fun findBestSnapPoint(worldPt: Point2D): SnapPoint? {
        if (cachedEntityCount == 0) return null
        val snapRadiusWorld = (28.0 * density) / zoom
        val sMinX = worldPt.x - snapRadiusWorld
        val sMinY = worldPt.y - snapRadiusWorld
        val sMaxX = worldPt.x + snapRadiusWorld
        val sMaxY = worldPt.y + snapRadiusWorld

        var bestSnap: SnapPoint? = null
        var bestScore = Double.POSITIVE_INFINITY
        val nearbyLines = ArrayList<CadEntity.LineEntity>(16)

        forEachSpatialCandidate(sMinX, sMinY, sMaxX, sMaxY) { idx ->
            val layer = entLayer[idx]
            if (layer == null || layer.visible) {
                if (entMaxX[idx] >= sMinX && entMinX[idx] <= sMaxX &&
                    entMaxY[idx] >= sMinY && entMinY[idx] <= sMaxY
                ) {
                    val ent = cachedEntities[idx]
                    if (ent is CadEntity.LineEntity && ent.isHatchPattern) {
                        return@forEachSpatialCandidate
                    }
                    if (ent is CadEntity.LineEntity && nearbyLines.size < 24) {
                        nearbyLines.add(ent)
                    }

                    for (cand in ent.snapCandidates()) {
                        val dist = worldPt.distanceTo(cand.point)
                        if (dist <= snapRadiusWorld) {
                            val weight = when (cand.type) {
                                SnapType.ENDPOINT -> 0.75
                                SnapType.CENTER -> 0.80
                                SnapType.INTERSECTION -> 0.80
                                SnapType.MIDPOINT -> 0.90
                                SnapType.NEAREST -> 1.35
                            }
                            val score = dist * weight
                            if (score < bestScore) {
                                bestScore = score
                                bestSnap = cand
                            }
                        }
                    }

                    val (edgeDist, projPt) = ent.distanceToPoint(worldPt)
                    if (edgeDist <= snapRadiusWorld * 0.7) {
                        val score = edgeDist * 1.45
                        if (score < bestScore) {
                            bestScore = score
                            bestSnap = SnapPoint(projPt, SnapType.NEAREST, "Çizgi Üzerinde")
                        }
                    }
                }
            }
        }

        // Check line-line intersections among nearby lines
        if (nearbyLines.size in 2..24) {
            for (i in 0 until nearbyLines.size - 1) {
                for (j in i + 1 until nearbyLines.size) {
                    val inter = GeometryMath.segmentIntersection(
                        nearbyLines[i].start,
                        nearbyLines[i].end,
                        nearbyLines[j].start,
                        nearbyLines[j].end
                    )
                    if (inter != null) {
                        val dist = worldPt.distanceTo(inter)
                        if (dist <= snapRadiusWorld) {
                            val score = dist * 0.78
                            if (score < bestScore) {
                                bestScore = score
                                bestSnap = SnapPoint(inter, SnapType.INTERSECTION, "Kesişim Noktası")
                            }
                        }
                    }
                }
            }
        }

        return bestSnap
    }

    private fun notifyLiveReadout() {
        val effectivePt = activeSnap?.point ?: cursorWorld
        val (title, subtitle) = when (toolMode) {
            ToolMode.PAN_SELECT -> {
                val sel = selectedEntity
                if (sel != null) {
                    Pair(
                        sel.summaryText(currentUnit, scaleFactor),
                        "Başka bir çizgiye dokunarak detay görebilir veya alt menüden ölçüm moduna geçebilirsiniz."
                    )
                } else {
                    val totalSaved = measurements.size
                    Pair(
                        "Gezinme & Nesne Seçim Modu",
                        if (totalSaved > 0) "$totalSaved kayıtlı ölçüm mevcut • Çizgiye dokunarak hızlı ölçüsünü görün"
                        else toolMode.hintTr
                    )
                }
            }
            ToolMode.MEASURE_LENGTH -> {
                if (draftPoints.isEmpty()) {
                    Pair("Uzunluk Ölçümü: 1. Noktayı Seçin", toolMode.hintTr)
                } else {
                    var sum = 0.0
                    for (i in 0 until draftPoints.size - 1) {
                        sum += draftPoints[i].distanceTo(draftPoints[i + 1])
                    }
                    val lastPt = draftPoints.last()
                    val previewSeg = if (isTouching) lastPt.distanceTo(effectivePt) else 0.0
                    val total = (sum + previewSeg) * scaleFactor
                    val lastSegLen = if (isTouching) {
                        previewSeg * scaleFactor
                    } else if (draftPoints.size >= 2) {
                        draftPoints[draftPoints.size - 2].distanceTo(lastPt) * scaleFactor
                    } else {
                        0.0
                    }
                    val angle = if (draftPoints.size >= 2) {
                        draftPoints[draftPoints.size - 2].angleDegTo(lastPt)
                    } else {
                        lastPt.angleDegTo(effectivePt)
                    }
                    Pair(
                        "Toplam Uzunluk: ${currentUnit.formatLength(total)}",
                        "Son Parça: ${currentUnit.formatShortLength(lastSegLen)} • Açı: ${
                            String.format(Locale.US, "%.1f°", angle)
                        } • Nokta: ${draftPoints.size}"
                    )
                }
            }
            ToolMode.MEASURE_ANGLE -> {
                when (draftPoints.size) {
                    0 -> Pair("Açı Ölçümü: 1. Kol Noktasını Seçin", toolMode.hintTr)
                    1 -> Pair("Açı Ölçümü: Köşe (Merkez) Noktasını Seçin", "1. nokta sabitlendi, şimdi açı köşesine dokunun.")
                    else -> {
                        val a = draftPoints[0]
                        val v = draftPoints[1]
                        val b = if (draftPoints.size >= 3) draftPoints[2] else effectivePt
                        val deg = GeometryMath.interiorAngleDeg(a, v, b)
                        Pair(
                            String.format(Locale.US, "Ölçülen Açı: %.2f° (Dış: %.2f°)", deg, 360.0 - deg),
                            "2. kol noktasını bıraktığınızda açı kaydedilir."
                        )
                    }
                }
            }
            ToolMode.MEASURE_AREA -> {
                when {
                    draftPoints.isEmpty() -> Pair("Alan Ölçümü: 1. Köşe Noktasını Seçin", toolMode.hintTr)
                    draftPoints.size == 1 -> Pair(
                        "Alan Ölçümü: 2. Köşe Noktasını Seçin",
                        "En az 3 köşe seçildiğinde kapalı alan (m²) ve çevre hesaplanır."
                    )
                    draftPoints.size == 2 && !isTouching -> Pair(
                        "Alan Ölçümü: 3. Köşe Noktasını Seçin",
                        "Kenar Uzunluğu: ${currentUnit.formatLength(draftPoints[0].distanceTo(draftPoints[1]) * scaleFactor)}"
                    )
                    else -> {
                        val poly = if (isTouching) draftPoints + effectivePt else draftPoints
                        val area = GeometryMath.polygonArea(poly) * scaleFactor * scaleFactor
                        val perim = GeometryMath.polygonPerimeter(poly) * scaleFactor
                        Pair(
                            "Alan: ${currentUnit.formatArea(area)}",
                            "Çevre: ${currentUnit.formatLength(perim)} • Köşe Sayısı: ${poly.size}"
                        )
                    }
                }
            }
        }
        listener?.onStatusChanged(effectivePt, activeSnap, title, subtitle)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        drawScene(canvas, includeLoupe = true)
    }

    private fun flushLineBatch(canvas: Canvas) {
        if (batchCount > 0) {
            entityStrokePaint.color = batchColor
            entityStrokePaint.strokeWidth = 0f // Hairline (1 physical pixel)
            entityStrokePaint.pathEffect = null
            canvas.drawLines(batchLines, 0, batchCount, entityStrokePaint)
            batchCount = 0
        }
    }

    private inline fun appendLineToBatch(
        canvas: Canvas,
        color: Int,
        x0: Float,
        y0: Float,
        x1: Float,
        y1: Float
    ) {
        if (batchCount > 0 && batchColor != color) {
            flushLineBatch(canvas)
        }
        if (batchCount >= batchLines.size - 4) {
            flushLineBatch(canvas)
        }
        batchColor = color
        val idx = batchCount
        batchLines[idx] = x0
        batchLines[idx + 1] = y0
        batchLines[idx + 2] = x1
        batchLines[idx + 3] = y1
        batchCount = idx + 4
    }

    private fun drawScene(canvas: Canvas, includeLoupe: Boolean) {
        val bgColor = if (darkThemeCanvas) Color.parseColor("#0B0F17") else Color.parseColor("#F4F6F9")
        bgPaint.color = bgColor
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)

        if (showGrid) {
            drawCadGrid(canvas)
        }

        val doc = document ?: return
        if (cachedEntityCount != doc.entities.size) {
            rebuildRenderCache()
        }

        val halfW = width * 0.5
        val halfH = height * 0.5

        // Draw embedded bitmap if external compressed DWG has a preview image
        doc.embeddedPreview?.let { bmp ->
            val tlx = ((0.0 - camCenterX) * zoom + halfW).toFloat()
            val tly = ((camCenterY - bmp.height.toDouble()) * zoom + halfH).toFloat()
            val brx = ((bmp.width.toDouble() - camCenterX) * zoom + halfW).toFloat()
            val bry = ((camCenterY - 0.0) * zoom + halfH).toFloat()
            reusableRect.set(tlx, tly, brx, bry)
            canvas.drawBitmap(bmp, null, reusableRect, null)
        }

        val viewMinX = (0.0 - halfW) / zoom + camCenterX
        val viewMaxX = (width.toDouble() - halfW) / zoom + camCenterX
        val viewMinY = camCenterY - (height.toDouble() - halfH) / zoom
        val viewMaxY = camCenterY - (0.0 - halfH) / zoom

        // Sub-pixel Level-of-Detail (LOD) culling threshold in world coordinates:
        // While panning/scaling fast on huge drawings, skip tiny sub-pixel details < 1.8px;
        // when stationary, skip sub-pixel details < 0.65px (unless inside the 3.2x loupe).
        val isFastPanOrZoom = includeLoupe && (isScaling || (isTouching && (toolMode == ToolMode.PAN_SELECT || wasMultiTouch)))
        val minPixelSpan = when {
            !includeLoupe -> 0.25 // Inside 3.2x magnifier loupe
            isFastPanOrZoom && cachedEntityCount > 8000 -> 1.85
            cachedEntityCount > 8000 -> 0.65
            else -> 0.0
        }
        val minWorldSpan = minPixelSpan / zoom
        val minTextPx = if (isFastPanOrZoom && cachedEntityCount > 8000) 6.5f else 2.6f

        batchCount = 0
        val colorArr = if (darkThemeCanvas) entColorDark else entColorLight
        val sel = selectedEntity
        val n = cachedEntityCount

        for (i in 0 until n) {
            val layer = entLayer[i]
            if (layer != null && !layer.visible) continue
            if (entMaxX[i] < viewMinX || entMinX[i] > viewMaxX ||
                entMaxY[i] < viewMinY || entMinY[i] > viewMaxY
            ) continue
            if (entSpan[i] < minWorldSpan) continue

            val ent = cachedEntities[i]
            val isSelected = (ent === sel)
            val drawColor = if (isSelected) Color.parseColor("#00E676") else colorArr[i]

            if (!isSelected) {
                if (ent is CadEntity.LineEntity && !ent.dashed) {
                    val x0 = ((ent.start.x - camCenterX) * zoom + halfW).toFloat()
                    val y0 = ((camCenterY - ent.start.y) * zoom + halfH).toFloat()
                    val x1 = ((ent.end.x - camCenterX) * zoom + halfW).toFloat()
                    val y1 = ((camCenterY - ent.end.y) * zoom + halfH).toFloat()
                    appendLineToBatch(canvas, drawColor, x0, y0, x1, y1)
                    continue
                } else if (ent is CadEntity.PolylineEntity && ent.fillAlpha == 0) {
                    val pts = ent.points
                    val ptSize = pts.size
                    if (ptSize >= 2) {
                        // Sub-pixel vertex decimation for dense polylines
                        var prevX = ((pts[0].x - camCenterX) * zoom + halfW).toFloat()
                        var prevY = ((camCenterY - pts[0].y) * zoom + halfH).toFloat()
                        val firstX = prevX
                        val firstY = prevY
                        for (k in 1 until ptSize) {
                            val pt = pts[k]
                            val cx = ((pt.x - camCenterX) * zoom + halfW).toFloat()
                            val cy = ((camCenterY - pt.y) * zoom + halfH).toFloat()
                            if (k < ptSize - 1 && kotlin.math.abs(cx - prevX) < 0.6f && kotlin.math.abs(cy - prevY) < 0.6f) {
                                continue
                            }
                            appendLineToBatch(canvas, drawColor, prevX, prevY, cx, cy)
                            prevX = cx
                            prevY = cy
                        }
                        if (ent.closed && ptSize >= 3) {
                            appendLineToBatch(canvas, drawColor, prevX, prevY, firstX, firstY)
                        }
                    }
                    continue
                }
            }

            flushLineBatch(canvas)
            entityStrokePaint.color = drawColor
            // Lineweight OFF: 0f hairline for all normal entities, 2.2f only for highlighted selection
            entityStrokePaint.strokeWidth = if (isSelected) 2.2f * density else 0f
            entityStrokePaint.pathEffect = if (ent is CadEntity.LineEntity && ent.dashed) dashEffect else null

            drawCadEntity(canvas, ent, drawColor, halfW, halfH, minTextPx)
        }
        flushLineBatch(canvas)

        // Draw saved measurements
        for (m in measurements) {
            drawSavedMeasurement(canvas, m, inLoupe = !includeLoupe)
        }

        // Draw active in-progress measurement draft
        drawActiveDraftMeasurement(canvas, inLoupe = !includeLoupe)

        // Draw active OSNAP indicator on main canvas only (loupe draws its own unscaled, compact marker)
        if (includeLoupe) {
            activeSnap?.let { snap ->
                val sp = worldToScreen(snap.point.x, snap.point.y)
                drawSnapMarker(canvas, sp.x, sp.y, snap.type, radiusDp = 5.5f, strokeDp = 1.35f)
            }
        }

        // Draw Precision Magnifier Loupe when finger is dragging in a measurement mode
        if (includeLoupe && isTouching && !isScaling && !wasMultiTouch && toolMode != ToolMode.PAN_SELECT) {
            drawMagnifierLoupe(canvas)
        }
    }

    private fun drawCadGrid(canvas: Canvas) {
        val targetPx = 85.0 * density
        val rawStep = targetPx / zoom
        val mag = 10.0.pow(floor(log10(max(1e-6, rawStep))))
        val residual = rawStep / mag
        val stepWorld = when {
            residual > 5.0 -> 10.0 * mag
            residual > 2.0 -> 5.0 * mag
            residual > 1.0 -> 2.0 * mag
            else -> mag
        }

        val halfW = width * 0.5
        val halfH = height * 0.5
        val minWorldX = (0.0 - halfW) / zoom + camCenterX
        val maxWorldX = (width.toDouble() - halfW) / zoom + camCenterX
        val minWorldY = camCenterY - (height.toDouble() - halfH) / zoom
        val maxWorldY = camCenterY - (0.0 - halfH) / zoom

        gridPaint.color = if (darkThemeCanvas) Color.parseColor("#162232") else Color.parseColor("#DCE2EC")
        val firstX = floor(minWorldX / stepWorld) * stepWorld
        var x = firstX
        var count = 0
        while (x <= maxWorldX && count < 150) {
            val sx = ((x - camCenterX) * zoom + halfW).toFloat()
            canvas.drawLine(sx, 0f, sx, height.toFloat(), gridPaint)
            x += stepWorld
            count++
        }

        val firstY = floor(minWorldY / stepWorld) * stepWorld
        var y = firstY
        count = 0
        while (y <= maxWorldY && count < 150) {
            val sy = ((camCenterY - y) * zoom + halfH).toFloat()
            canvas.drawLine(0f, sy, width.toFloat(), sy, gridPaint)
            y += stepWorld
            count++
        }

        // Draw Origin (0,0) X/Y UCS Icon
        val ox = ((0.0 - camCenterX) * zoom + halfW).toFloat()
        val oy = ((camCenterY - 0.0) * zoom + halfH).toFloat()
        if (ox in -100f..(width + 100f) && oy in -100f..(height + 100f)) {
            axisPaint.color = Color.parseColor("#EF5350") // X Axis Red
            canvas.drawLine(ox, oy, ox + 36f * density, oy, axisPaint)
            axisPaint.color = Color.parseColor("#66BB6A") // Y Axis Green
            canvas.drawLine(ox, oy, ox, oy - 36f * density, axisPaint)
        }
    }

    private fun drawCadEntity(
        canvas: Canvas,
        ent: CadEntity,
        drawColor: Int,
        halfW: Double,
        halfH: Double,
        minTextPx: Float
    ) {
        when (ent) {
            is CadEntity.LineEntity -> {
                val x1 = ((ent.start.x - camCenterX) * zoom + halfW).toFloat()
                val y1 = ((camCenterY - ent.start.y) * zoom + halfH).toFloat()
                val x2 = ((ent.end.x - camCenterX) * zoom + halfW).toFloat()
                val y2 = ((camCenterY - ent.end.y) * zoom + halfH).toFloat()
                canvas.drawLine(x1, y1, x2, y2, entityStrokePaint)
            }
            is CadEntity.PolylineEntity -> {
                val pts = ent.points
                if (pts.size < 2) return
                reusablePath.reset()
                val fx = ((pts[0].x - camCenterX) * zoom + halfW).toFloat()
                val fy = ((camCenterY - pts[0].y) * zoom + halfH).toFloat()
                reusablePath.moveTo(fx, fy)
                for (i in 1 until pts.size) {
                    val px = ((pts[i].x - camCenterX) * zoom + halfW).toFloat()
                    val py = ((camCenterY - pts[i].y) * zoom + halfH).toFloat()
                    reusablePath.lineTo(px, py)
                }
                if (ent.closed) {
                    reusablePath.close()
                    if (ent.fillAlpha > 0) {
                        entityFillPaint.color = Color.argb(
                            ent.fillAlpha,
                            Color.red(drawColor),
                            Color.green(drawColor),
                            Color.blue(drawColor)
                        )
                        canvas.drawPath(reusablePath, entityFillPaint)
                    }
                }
                canvas.drawPath(reusablePath, entityStrokePaint)
            }
            is CadEntity.CircleEntity -> {
                val cx = ((ent.center.x - camCenterX) * zoom + halfW).toFloat()
                val cy = ((camCenterY - ent.center.y) * zoom + halfH).toFloat()
                val rPx = (ent.radius * zoom).toFloat()
                canvas.drawCircle(cx, cy, rPx, entityStrokePaint)
            }
            is CadEntity.ArcEntity -> {
                val cx = ((ent.center.x - camCenterX) * zoom + halfW).toFloat()
                val cy = ((camCenterY - ent.center.y) * zoom + halfH).toFloat()
                val rPx = (ent.radius * zoom).toFloat()
                reusableRect.set(cx - rPx, cy - rPx, cx + rPx, cy + rPx)
                val androidStart = -ent.startAngleDeg.toFloat()
                val androidSweep = -ent.sweepAngleDeg.toFloat()
                canvas.drawArc(reusableRect, androidStart, androidSweep, false, entityStrokePaint)
            }
            is CadEntity.TextEntity -> {
                val targetHeightPx = (ent.height * zoom).toFloat()
                if (targetHeightPx < minTextPx) return
                val px = ((ent.position.x - camCenterX) * zoom + halfW).toFloat()
                val py = ((camCenterY - ent.position.y) * zoom + halfH).toFloat()
                val scale = targetHeightPx / refCapHeight
                if (!scale.isFinite() || scale <= 0f) return

                textPaint.color = drawColor
                val lines = ent.lines
                val lineStep = refCapHeight * 1.35f
                val totalHeight = refCapHeight + (lines.size - 1) * lineStep

                canvas.save()
                canvas.translate(px, py)
                if (ent.rotationDeg != 0.0) {
                    canvas.rotate(-ent.rotationDeg.toFloat())
                }
                val wf = ent.widthFactor.toFloat().coerceIn(0.3f, 3.0f)
                canvas.scale(scale * wf, scale)

                val baseStartY = when (ent.vAlign) {
                    3 -> refCapHeight
                    2 -> -totalHeight * 0.5f + refCapHeight
                    else -> 0f
                }

                for (idx in lines.indices) {
                    val line = lines[idx]
                    if (line.isEmpty()) continue
                    val drawX = when (ent.hAlign) {
                        1 -> -textPaint.measureText(line) * 0.5f
                        2 -> -textPaint.measureText(line)
                        else -> 0f
                    }
                    val drawY = baseStartY + idx * lineStep
                    canvas.drawText(line, drawX, drawY, textPaint)
                }
                canvas.restore()
            }
            is CadEntity.DimensionEntity -> {
                val a = ent.start
                val b = ent.end
                val angle = atan2(b.y - a.y, b.x - a.x)
                val nx = -sin(angle) * ent.offset
                val ny = cos(angle) * ent.offset
                val dax = a.x + nx
                val day = a.y + ny
                val dbx = b.x + nx
                val dby = b.y + ny

                val sax = ((a.x - camCenterX) * zoom + halfW).toFloat()
                val say = ((camCenterY - a.y) * zoom + halfH).toFloat()
                val sbx = ((b.x - camCenterX) * zoom + halfW).toFloat()
                val sby = ((camCenterY - b.y) * zoom + halfH).toFloat()
                val sdax = ((dax - camCenterX) * zoom + halfW).toFloat()
                val sday = ((camCenterY - day) * zoom + halfH).toFloat()
                val sdbx = ((dbx - camCenterX) * zoom + halfW).toFloat()
                val sdby = ((camCenterY - dby) * zoom + halfH).toFloat()

                canvas.drawLine(sax, say, sdax, sday, entityStrokePaint)
                canvas.drawLine(sbx, sby, sdbx, sdby, entityStrokePaint)
                canvas.drawLine(sdax, sday, sdbx, sdby, entityStrokePaint)

                val worldTextH = max(kotlin.math.abs(ent.offset) * 0.28, ent.measuredDistance * 0.025).coerceAtLeast(1.0)
                val targetHeightPx = (worldTextH * zoom).toFloat()
                if (targetHeightPx >= minTextPx) {
                    val midWorldX = (dax + dbx) * 0.5 + nx * 0.12
                    val midWorldY = (day + dby) * 0.5 + ny * 0.12
                    val msx = ((midWorldX - camCenterX) * zoom + halfW).toFloat()
                    val msy = ((camCenterY - midWorldY) * zoom + halfH).toFloat()
                    val scale = targetHeightPx / refCapHeight
                    val label = ent.customText ?: currentUnit.formatShortLength(ent.measuredDistance * scaleFactor)
                    textPaint.color = drawColor
                    val tw = textPaint.measureText(label)
                    var rotDeg = Math.toDegrees(angle).toFloat()
                    if (rotDeg > 90f || rotDeg < -90f) rotDeg += 180f
                    canvas.save()
                    canvas.translate(msx, msy)
                    canvas.rotate(-rotDeg)
                    canvas.scale(scale, scale)
                    canvas.drawText(label, -tw * 0.5f, 0f, textPaint)
                    canvas.restore()
                }
            }
        }
    }

    private fun drawSavedMeasurement(canvas: Canvas, record: MeasurementRecord, inLoupe: Boolean = false) {
        when (record) {
            is MeasurementRecord.LengthRecord -> {
                drawLengthMeasurementChain(
                    canvas,
                    record.points,
                    Color.parseColor("#00E676"),
                    dashed = false,
                    inLoupe = inLoupe,
                    hasLivePreviewTip = false
                )
            }
            is MeasurementRecord.AngleRecord -> {
                drawAngleMeasurementGraphic(
                    canvas,
                    record.ptA,
                    record.vertex,
                    record.ptB,
                    Color.parseColor("#FFAB00"),
                    inLoupe = inLoupe,
                    hasLivePreviewTip = false
                )
            }
            is MeasurementRecord.AreaRecord -> {
                drawAreaMeasurementPolygon(
                    canvas,
                    record.points,
                    Color.parseColor("#00E5FF"),
                    inLoupe = inLoupe,
                    hasLivePreviewTip = false
                )
            }
        }
    }

    private fun drawActiveDraftMeasurement(canvas: Canvas, inLoupe: Boolean = false) {
        if (draftPoints.isEmpty()) return
        val previewPt = activeSnap?.point ?: cursorWorld
        val pts = if (isTouching) draftPoints + previewPt else draftPoints

        when (toolMode) {
            ToolMode.MEASURE_LENGTH -> {
                drawLengthMeasurementChain(
                    canvas,
                    pts,
                    Color.parseColor("#69F0AE"),
                    dashed = true,
                    inLoupe = inLoupe,
                    hasLivePreviewTip = isTouching
                )
            }
            ToolMode.MEASURE_ANGLE -> {
                if (pts.size == 2) {
                    val p0 = worldToScreen(pts[0].x, pts[0].y)
                    val p1 = worldToScreen(pts[1].x, pts[1].y)
                    measureLinePaint.color = Color.parseColor("#FFAB00")
                    measureLinePaint.strokeWidth = if (inLoupe) 0.7f * density else 2.0f * density
                    measureLinePaint.pathEffect = if (inLoupe) null else measureDashEffect
                    canvas.drawLine(p0.x, p0.y, p1.x, p1.y, measureLinePaint)
                    drawVertexNode(canvas, p0.x, p0.y, Color.parseColor("#FFAB00"), inLoupe)
                    if (!isTouching) {
                        drawVertexNode(canvas, p1.x, p1.y, Color.parseColor("#FFAB00"), inLoupe)
                    }
                } else if (pts.size >= 3) {
                    drawAngleMeasurementGraphic(
                        canvas,
                        pts[0],
                        pts[1],
                        pts[2],
                        Color.parseColor("#FFAB00"),
                        inLoupe = inLoupe,
                        hasLivePreviewTip = isTouching
                    )
                } else if (pts.size == 1) {
                    val p0 = worldToScreen(pts[0].x, pts[0].y)
                    drawVertexNode(canvas, p0.x, p0.y, Color.parseColor("#FFAB00"), inLoupe)
                }
            }
            ToolMode.MEASURE_AREA -> {
                drawAreaMeasurementPolygon(
                    canvas,
                    pts,
                    Color.parseColor("#00E5FF"),
                    inLoupe = inLoupe,
                    hasLivePreviewTip = isTouching
                )
            }
            ToolMode.PAN_SELECT -> {}
        }
    }

    private fun drawLengthMeasurementChain(
        canvas: Canvas,
        pts: List<Point2D>,
        color: Int,
        dashed: Boolean,
        inLoupe: Boolean = false,
        hasLivePreviewTip: Boolean = false
    ) {
        if (pts.isEmpty()) return
        measureLinePaint.color = color
        measureLinePaint.strokeWidth = if (inLoupe) 0.7f * density else 2.0f * density
        measureLinePaint.pathEffect = if (dashed && !inLoupe) measureDashEffect else null

        var totalRaw = 0.0
        for (i in 0 until pts.size - 1) {
            val a = pts[i]
            val b = pts[i + 1]
            val sa = worldToScreen(a.x, a.y)
            val sb = worldToScreen(b.x, b.y)
            canvas.drawLine(sa.x, sa.y, sb.x, sb.y, measureLinePaint)

            val segLen = a.distanceTo(b) * scaleFactor
            totalRaw += a.distanceTo(b)
            if (!inLoupe && pts.size > 2) {
                val midX = (sa.x + sb.x) * 0.5f
                val midY = (sa.y + sb.y) * 0.5f
                drawCanvasBadge(canvas, midX, midY - 12f * density, currentUnit.formatShortLength(segLen), color)
            }
        }

        // Do not draw solid vertex circle on the live cursor/snap tip so the corner remains visible
        val nodeLimit = if (hasLivePreviewTip) pts.size - 1 else pts.size
        for (i in 0 until nodeLimit) {
            val pt = pts[i]
            val sp = worldToScreen(pt.x, pt.y)
            drawVertexNode(canvas, sp.x, sp.y, color, inLoupe)
        }

        if (!inLoupe && pts.size >= 2) {
            val last = worldToScreen(pts.last().x, pts.last().y)
            val prev = worldToScreen(pts[pts.size - 2].x, pts[pts.size - 2].y)
            val bx = (last.x + prev.x) * 0.5f
            val by = (last.y + prev.y) * 0.5f - 18f * density
            val label = "L = ${currentUnit.formatLength(totalRaw * scaleFactor)}"
            drawCanvasBadge(canvas, bx, by, label, color)
        }
    }

    private fun drawAngleMeasurementGraphic(
        canvas: Canvas,
        ptA: Point2D,
        vertex: Point2D,
        ptB: Point2D,
        color: Int,
        inLoupe: Boolean = false,
        hasLivePreviewTip: Boolean = false
    ) {
        val sa = worldToScreen(ptA.x, ptA.y)
        val sv = worldToScreen(vertex.x, vertex.y)
        val sb = worldToScreen(ptB.x, ptB.y)

        measureLinePaint.color = color
        measureLinePaint.strokeWidth = if (inLoupe) 0.7f * density else 2.0f * density
        measureLinePaint.pathEffect = null
        canvas.drawLine(sv.x, sv.y, sa.x, sa.y, measureLinePaint)
        canvas.drawLine(sv.x, sv.y, sb.x, sb.y, measureLinePaint)

        // Draw angle arc in screen coordinates
        val arm1Px = hypot(sa.x - sv.x, sa.y - sv.y)
        val arm2Px = hypot(sb.x - sv.x, sb.y - sv.y)
        val arcR = min(min(arm1Px, arm2Px) * 0.45f, 48f * density).coerceAtLeast(18f * density)

        val a1Deg = Math.toDegrees(atan2((sa.y - sv.y).toDouble(), (sa.x - sv.x).toDouble())).toFloat()
        val a2Deg = Math.toDegrees(atan2((sb.y - sv.y).toDouble(), (sb.x - sv.x).toDouble())).toFloat()
        var sweep = (a2Deg - a1Deg) % 360f
        if (sweep > 180f) sweep -= 360f
        if (sweep < -180f) sweep += 360f

        reusableRect.set(sv.x - arcR, sv.y - arcR, sv.x + arcR, sv.y + arcR)
        measureFillPaint.color = Color.argb(if (inLoupe) 28 else 55, Color.red(color), Color.green(color), Color.blue(color))
        canvas.drawArc(reusableRect, a1Deg, sweep, true, measureFillPaint)
        canvas.drawArc(reusableRect, a1Deg, sweep, false, measureLinePaint)

        drawVertexNode(canvas, sa.x, sa.y, color, inLoupe)
        drawVertexNode(canvas, sv.x, sv.y, color, inLoupe)
        if (!hasLivePreviewTip) {
            drawVertexNode(canvas, sb.x, sb.y, color, inLoupe)
        }

        if (!inLoupe) {
            val deg = GeometryMath.interiorAngleDeg(ptA, vertex, ptB)
            val midAngleRad = Math.toRadians((a1Deg + sweep * 0.5f).toDouble())
            val bx = sv.x + (arcR + 24f * density) * cos(midAngleRad).toFloat()
            val by = sv.y + (arcR + 24f * density) * sin(midAngleRad).toFloat()
            drawCanvasBadge(canvas, bx, by, String.format(Locale.US, "∠ %.2f°", deg), color)
        }
    }

    private fun drawAreaMeasurementPolygon(
        canvas: Canvas,
        pts: List<Point2D>,
        color: Int,
        inLoupe: Boolean = false,
        hasLivePreviewTip: Boolean = false
    ) {
        if (pts.isEmpty()) return
        reusablePath.reset()
        val first = worldToScreen(pts[0].x, pts[0].y)
        reusablePath.moveTo(first.x, first.y)
        for (i in 1 until pts.size) {
            val sp = worldToScreen(pts[i].x, pts[i].y)
            reusablePath.lineTo(sp.x, sp.y)
        }
        if (pts.size >= 3) {
            reusablePath.close()
            measureFillPaint.color = Color.argb(if (inLoupe) 24 else 52, Color.red(color), Color.green(color), Color.blue(color))
            canvas.drawPath(reusablePath, measureFillPaint)
        }

        measureLinePaint.color = color
        measureLinePaint.strokeWidth = if (inLoupe) 0.7f * density else 2.0f * density
        measureLinePaint.pathEffect = null
        canvas.drawPath(reusablePath, measureLinePaint)

        val nodeLimit = if (hasLivePreviewTip) pts.size - 1 else pts.size
        for (i in 0 until nodeLimit) {
            val pt = pts[i]
            val sp = worldToScreen(pt.x, pt.y)
            drawVertexNode(canvas, sp.x, sp.y, color, inLoupe)
        }

        if (!inLoupe && pts.size >= 3) {
            val cxWorld = pts.sumOf { it.x } / pts.size
            val cyWorld = pts.sumOf { it.y } / pts.size
            val centerScreen = worldToScreen(cxWorld, cyWorld)
            val area = GeometryMath.polygonArea(pts) * scaleFactor * scaleFactor
            val perim = GeometryMath.polygonPerimeter(pts) * scaleFactor
            val text = "Alan: ${currentUnit.formatArea(area)} | Çevre: ${currentUnit.formatShortLength(perim)}"
            drawCanvasBadge(canvas, centerScreen.x, centerScreen.y, text, color)
        }
    }

    private fun drawVertexNode(canvas: Canvas, sx: Float, sy: Float, color: Int, inLoupe: Boolean = false) {
        val r = if (inLoupe) 1.3f * density else 3.8f * density
        measureFillPaint.color = color
        canvas.drawCircle(sx, sy, r, measureFillPaint)
        badgeBorderPaint.color = Color.BLACK
        badgeBorderPaint.strokeWidth = if (inLoupe) 0.4f * density else 1.2f * density
        canvas.drawCircle(sx, sy, r, badgeBorderPaint)
        badgeBorderPaint.strokeWidth = 1.2f * density
    }

    private fun drawCanvasBadge(canvas: Canvas, cx: Float, cy: Float, text: String, borderColor: Int) {
        val padH = 8f * density
        val padV = 5f * density
        val tw = badgeTextPaint.measureText(text)
        val boxW = tw + padH * 2f
        val boxH = badgeTextPaint.textSize + padV * 2f
        reusableRect.set(cx - boxW * 0.5f, cy - boxH * 0.5f, cx + boxW * 0.5f, cy + boxH * 0.5f)
        canvas.drawRoundRect(reusableRect, 6f * density, 6f * density, badgeBgPaint)
        badgeBorderPaint.color = borderColor
        canvas.drawRoundRect(reusableRect, 6f * density, 6f * density, badgeBorderPaint)
        val textY = cy + (badgeTextPaint.textSize * 0.35f)
        canvas.drawText(text, cx - tw * 0.5f, textY, badgeTextPaint)
    }

    private fun drawSnapMarker(
        canvas: Canvas,
        sx: Float,
        sy: Float,
        type: SnapType,
        radiusDp: Float = 5.5f,
        strokeDp: Float = 1.35f
    ) {
        val r = radiusDp * density
        snapPaint.color = type.color
        snapPaint.strokeWidth = strokeDp * density
        when (type) {
            SnapType.ENDPOINT -> {
                // Hollow AutoCAD Green Square — center remains completely clear
                canvas.drawRect(sx - r, sy - r, sx + r, sy + r, snapPaint)
            }
            SnapType.MIDPOINT -> {
                // Hollow AutoCAD Cyan Triangle — center remains completely clear
                reusablePath.reset()
                reusablePath.moveTo(sx, sy - r * 1.12f)
                reusablePath.lineTo(sx - r * 1.05f, sy + r * 0.88f)
                reusablePath.lineTo(sx + r * 1.05f, sy + r * 0.88f)
                reusablePath.close()
                canvas.drawPath(reusablePath, snapPaint)
            }
            SnapType.CENTER -> {
                // Hollow AutoCAD Magenta Circle with outer ticks so center stays unobstructed
                canvas.drawCircle(sx, sy, r, snapPaint)
                canvas.drawLine(sx - r * 1.45f, sy, sx - r, sy, snapPaint)
                canvas.drawLine(sx + r, sy, sx + r * 1.45f, sy, snapPaint)
                canvas.drawLine(sx, sy - r * 1.45f, sx, sy - r, snapPaint)
                canvas.drawLine(sx, sy + r, sx, sy + r * 1.45f, snapPaint)
            }
            SnapType.INTERSECTION -> {
                // Open-center AutoCAD Yellow X so exact line intersection stays visible
                val gap = r * 0.42f
                canvas.drawLine(sx - r, sy - r, sx - gap, sy - gap, snapPaint)
                canvas.drawLine(sx + gap, sy + gap, sx + r, sy + r, snapPaint)
                canvas.drawLine(sx - r, sy + r, sx - gap, sy + gap, snapPaint)
                canvas.drawLine(sx + gap, sy - gap, sx + r, sy - r, snapPaint)
            }
            SnapType.NEAREST -> {
                // Hollow Diamond — center remains completely clear
                reusablePath.reset()
                reusablePath.moveTo(sx, sy - r)
                reusablePath.lineTo(sx + r, sy)
                reusablePath.lineTo(sx, sy + r)
                reusablePath.lineTo(sx - r, sy)
                reusablePath.close()
                canvas.drawPath(reusablePath, snapPaint)
            }
        }
    }

    /**
     * Renders a circular Magnifier Loupe positioned cleanly below the top HUD card so it never
     * overlaps the top readout card, the right quick bar, or the user's finger.
     */
    private fun drawMagnifierLoupe(canvas: Canvas) {
        val loupeRadius = 52f * density
        val margin = 14f * density

        val parentView = parent as? View
        val hudView = parentView?.findViewById<View>(com.vavan.cad.R.id.hudCard)
        val quickBarView = parentView?.findViewById<View>(com.vavan.cad.R.id.rightQuickBar)

        val hudBottomLocal = if (hudView != null && hudView.visibility == View.VISIBLE && hudView.height > 0) {
            (hudView.bottom - this.top).toFloat().coerceAtLeast(0f)
        } else {
            148f * density
        }
        val quickBarLeftLocal = if (quickBarView != null && quickBarView.visibility == View.VISIBLE && quickBarView.width > 0) {
            (quickBarView.left - this.left).toFloat()
        } else {
            width - 68f * density
        }

        val safeTopCy = (hudBottomLocal + margin + loupeRadius).coerceAtMost(height - loupeRadius - 36f * density)
        val leftCx = loupeRadius + margin
        val rightCx = (quickBarLeftLocal - margin - loupeRadius).coerceAtLeast(leftCx)

        // Place below HUD card on the left unless the user's finger is close to that spot
        val distToLeft = hypot(touchScreenX - leftCx, touchScreenY - safeTopCy)
        val useRightSide = distToLeft < (loupeRadius + 48f * density)
        val loupeCx = if (useRightSide) rightCx else leftCx
        val loupeCy = safeTopCy

        val targetWorld = activeSnap?.point ?: cursorWorld
        val focusScreen = worldToScreen(targetWorld.x, targetWorld.y)

        canvas.save()
        reusablePath.reset()
        reusablePath.addCircle(loupeCx, loupeCy, loupeRadius, Path.Direction.CW)
        canvas.clipPath(reusablePath)

        // Translate and zoom 3.2x around focusScreen
        val magFactor = 3.2f
        canvas.translate(loupeCx, loupeCy)
        canvas.scale(magFactor, magFactor)
        canvas.translate(-focusScreen.x, -focusScreen.y)
        drawScene(canvas, includeLoupe = false)
        canvas.restore()

        // Draw gapped precision reticle so the exact center point is 100% unobstructed
        val snap = activeSnap
        val reticleColor = snap?.type?.color ?: Color.parseColor("#00E5FF")
        val centerGap = 5.6f * density
        val armOuter = 15f * density
        snapPaint.color = reticleColor
        snapPaint.strokeWidth = 0.9f * density
        canvas.drawLine(loupeCx - armOuter, loupeCy, loupeCx - centerGap, loupeCy, snapPaint)
        canvas.drawLine(loupeCx + centerGap, loupeCy, loupeCx + armOuter, loupeCy, snapPaint)
        canvas.drawLine(loupeCx, loupeCy - armOuter, loupeCx, loupeCy - centerGap, snapPaint)
        canvas.drawLine(loupeCx, loupeCy + centerGap, loupeCx, loupeCy + armOuter, snapPaint)

        // Draw compact, thin, hollow OSNAP symbol around the open center
        if (snap != null) {
            drawSnapMarker(canvas, loupeCx, loupeCy, snap.type, radiusDp = 4.0f, strokeDp = 1.0f)
        }

        loupeBorderPaint.color = reticleColor
        canvas.drawCircle(loupeCx, loupeCy, loupeRadius, loupeBorderPaint)

        val snapLabel = snap?.type?.labelTr ?: "Hassas İmleç"
        drawCanvasBadge(canvas, loupeCx, loupeCy + loupeRadius + 14f * density, snapLabel, loupeBorderPaint.color)
    }

    /**
     * Renders a high-resolution annotated PNG snapshot of the CAD view + measurements + engineering footer stamp.
     */
    fun exportAnnotatedBitmap(): Bitmap {
        val w = max(1200, width)
        val h = max(900, height)
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        drawScene(c, includeLoupe = false)

        // Draw footer title block overlay
        val doc = document
        val footerH = 54f * density
        val footerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#E60D1520")
            style = Paint.Style.FILL
        }
        c.drawRect(0f, h - footerH, w.toFloat(), h.toFloat(), footerPaint)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#00E5FF")
            textSize = 13f * scaledDensity
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#CFD8DC")
            textSize = 11f * scaledDensity
        }

        val name = doc?.fileName ?: "CAD_Cizim.dwg"
        c.drawText(
            "Vavan • $name (${doc?.formatVersion ?: "DWG"})",
            16f * density,
            h - footerH + 22f * density,
            titlePaint
        )
        c.drawText(
            "Birim: ${currentUnit.labelTr} | Kayıtlı Ölçüm: ${measurements.size} adet",
            16f * density,
            h - footerH + 42f * density,
            subPaint
        )
        return bmp
    }
}
