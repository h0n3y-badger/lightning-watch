package com.honeybadger.lightningwatch

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Typeface
import android.os.Bundle
import android.os.Parcelable
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The map. Coastlines, roads and radar are pictures made in the background;
 * your position, the rings, lightning and town names are drawn fresh in every
 * frame from the same camera, so they can't drift away from the map while it
 * moves.
 */
class StormMap @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    // ---- Camera: the point of the world in the middle of the view, and the zoom ----

    private var cx = Mercator.x(-96.0)
    private var cy = Mercator.y(38.0)
    private var zoom = MapLabels.MIN_ZOOM
    private var world = worldAt(zoom)
    private var cameraMovedAt = 0L

    /** The world's width in pixels. Zoom levels are the usual ones for web maps. */
    private fun worldAt(z: Float) = 256.0 * density * 2.0.pow(z.toDouble())
    private fun sx(x: Double) = ((x - cx) * world + width / 2.0).toFloat()
    private fun sy(y: Double) = ((y - cy) * world + height / 2.0).toFloat()

    private fun setCamera(x: Double, y: Double, z: Float) {
        zoom = z.coerceIn(MapLabels.MIN_ZOOM, MapLabels.MAX_ZOOM)
        world = worldAt(zoom)
        // Stay on the part of the world the map covers, or around the user if that is elsewhere.
        val hereX = if (located) meX else WEST
        val hereY = if (located) meY else NORTH
        cx = x.coerceIn(minOf(WEST, hereX), maxOf(EAST, hereX))
        cy = y.coerceIn(minOf(NORTH, hereY), maxOf(SOUTH, hereY))
        cameraMovedAt = android.os.SystemClock.uptimeMillis()
        invalidate()
    }

    private fun panBy(dx: Float, dy: Float) = setCamera(cx - dx / world, cy - dy / world, zoom)

    /** Zoom while the map under (px, py) stays where it is. */
    private fun zoomTo(z: Float, px: Float, py: Float) {
        val to = z.coerceIn(MapLabels.MIN_ZOOM, MapLabels.MAX_ZOOM)
        val x = cx + (px - width / 2.0) / world
        val y = cy + (py - height / 2.0) / world
        val w = worldAt(to)
        setCamera(x - (px - width / 2.0) / w, y - (py - height / 2.0) / w, to)
    }

    // ---- What to show ----

    private var located = false
    private var meX = 0.0
    private var meY = 0.0
    private var meLat = 0.0
    private var dangerKm = 0.0
    private var rangeKm = 0.0

    /** The map stays centred on the user until they move it themselves. */
    private var following = true
    private var centredLat = Double.NaN
    private var centredLon = Double.NaN

    private class Dots(val x: DoubleArray, val y: DoubleArray)
    private var dots = emptyArray<Dots>()
    private var shownFlashes: List<Flash>? = null
    private var shownMinute = 0L

    fun show(lat: Double, lon: Double, dangerKm: Double, rangeKm: Double, flashes: List<Flash>, now: Long) {
        this.dangerKm = dangerKm
        this.rangeKm = rangeKm
        if (!lat.isNaN() && !lon.isNaN()) {
            val moved = !located || Mercator.x(lon) != meX || Mercator.y(lat) != meY
            located = true
            meX = Mercator.x(lon)
            meY = Mercator.y(lat)
            meLat = lat
            val region = Radar.regionFor(lat, lon)
            if (region != radar.region) {
                radar.region = region
                radarTiles.clear()
            }
            // After a real trip, show where the user is now even if they had moved the map.
            val travelled = centredLat.isNaN() || Geo.distanceKm(centredLat, centredLon, lat, lon) > 50
            if (travelled) {
                following = true
                centredLat = lat
                centredLon = lon
                stopMoving()
                setCamera(meX, meY, HOME_ZOOM)
            } else if (following && moved && !touching) {
                animateCamera(meX, meY, zoom)
            }
        }
        if (flashes !== shownFlashes || now / 60_000 != shownMinute) {
            shownFlashes = flashes
            shownMinute = now / 60_000
            val groups = flashes.groupBy { val min = (now - it.timeMillis) / 60_000; if (min < 5) 2 else if (min < 15) 1 else 0 }
            dots = Array(3) { g ->
                val f = groups[g].orEmpty()
                Dots(DoubleArray(f.size) { Mercator.x(f[it].lon) }, DoubleArray(f.size) { Mercator.y(f[it].lat) })
            }
        }
        invalidate()
    }

    fun zoomIn() = animateZoom(1f)
    fun zoomOut() = animateZoom(-1f)

    fun recentre() {
        if (!located) return
        following = true
        animateCamera(meX, meY, maxOf(zoom, HOME_ZOOM))
    }

    /** Drops pictures that can be made again; the app is no longer visible. */
    fun release() {
        stopMoving()
        baseTiles.clear()
        radarTiles.clear()
        radar.sleep()
    }

    // ---- Tiles ----

    private val base = BaseMap(ctx, density)
    private val radar = Radar()
    private val baseTiles = TileStore(2, 110, base::tile, ::postInvalidateOnAnimation)
    private val radarTiles = TileStore(Radar.THREADS, 40, radar::tile, ::postInvalidateOnAnimation)
    private val basePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val radarPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 145 }
    private val from = Rect()
    private val to = Rect()
    private val missing = ArrayList<Long>()

    /**
     * Draws every tile of level [z] on screen and lists the ones to make,
     * middle first. Until a tile is ready, the nearest level that is stands in.
     */
    private fun drawTiles(canvas: Canvas, store: TileStore, z: Int, paint: Paint, stamp: Long, ahead: Int) {
        missing.clear()
        val n = 1 shl z
        val size = world / n
        val x0 = floor((cx - width / 2.0 / world) * n).toInt()
        val x1 = floor((cx + width / 2.0 / world) * n).toInt()
        val y0 = floor((cy - height / 2.0 / world) * n).toInt()
        val y1 = floor((cy + height / 2.0 / world) * n).toInt()
        for (y in y0 - ahead..y1 + ahead) for (x in x0 - ahead..x1 + ahead) {
            if (x !in 0 until n || y !in 0 until n) continue
            val key = TileKey.of(z, x, y)
            val tile = store[key]
            if (tile == null || tile.stamp != stamp) missing += key
            if (x !in x0..x1 || y !in y0..y1) continue
            // Rounding shared edges the same way leaves no gaps between tiles.
            to.set(
                floor(sx(x.toDouble() / n)).toInt(), floor(sy(y.toDouble() / n)).toInt(),
                floor(sx((x + 1.0) / n)).toInt(), floor(sy((y + 1.0) / n)).toInt()
            )
            if (tile != null) tile.bitmap?.let { canvas.drawBitmap(it, null, to, paint) }
            else standIn(canvas, store, z, x, y, paint)
        }
        val mx = cx * n - 0.5
        val my = cy * n - 0.5
        missing.sortBy { val dx = TileKey.x(it) - mx; val dy = TileKey.y(it) - my; dx * dx + dy * dy }
    }

    private fun standIn(canvas: Canvas, store: TileStore, z: Int, x: Int, y: Int, paint: Paint) {
        val children = if (z < 20) Array(4) { store[TileKey.of(z + 1, 2 * x + it % 2, 2 * y + it / 2)] } else arrayOfNulls(4)
        if (children.any { it == null }) for (up in 1..minOf(z, 5)) {
            val t = store[TileKey.of(z - up, x shr up, y shr up)] ?: continue
            val b: Bitmap = t.bitmap ?: return
            val part = b.width shr up
            val px = (x and (1 shl up) - 1) * part
            val py = (y and (1 shl up) - 1) * part
            from.set(px, py, px + part, py + part)
            canvas.drawBitmap(b, from, to, paint)
            return
        }
        val midX = (to.left + to.right) / 2
        val midY = (to.top + to.bottom) / 2
        val l = to.left; val t = to.top; val r = to.right; val b = to.bottom
        for ((i, c) in children.withIndex()) {
            val bmp = c?.bitmap ?: continue
            to.set(if (i % 2 == 0) l else midX, if (i < 2) t else midY, if (i % 2 == 0) midX else r, if (i < 2) midY else b)
            canvas.drawBitmap(bmp, null, to, paint)
        }
    }

    // ---- Drawing ----

    private val water = ctx.getColor(R.color.map_water)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val point = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
        textSize = 12 * density * resources.configuration.fontScale.coerceIn(1f, 1.5f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        strokeJoin = Paint.Join.ROUND
    }
    private val dashes = DashPathEffect(floatArrayOf(dp(6f), dp(5f)), 0f)
    private val ring = Path()
    private var points = FloatArray(512)
    private val flashColors = intArrayOf(
        ctx.getColor(R.color.flash_old), ctx.getColor(R.color.flash_mid), ctx.getColor(R.color.flash_new)
    )
    private val labelColor = ctx.getColor(R.color.map_label)
    private val labelHalo = ctx.getColor(R.color.map_label_halo)
    private val dangerColor = ctx.getColor(R.color.ring_danger)
    private val rangeColor = ctx.getColor(R.color.ring_range)
    private val meColor = ctx.getColor(R.color.map_me)

    @Volatile private var labels: List<MapLabels.Label> = emptyList()

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(water)
        val level = ln(world / BaseMap.SIZE) / ln(2.0)

        drawTiles(canvas, baseTiles, floor(level + 0.6).toInt().coerceAtLeast(0), basePaint, 0, 1)
        baseTiles.want(missing)

        drawTiles(canvas, radarTiles, floor(level - 0.4).toInt().coerceIn(0, Radar.MAX_LEVEL), radarPaint, Radar.stamp(), 0)
        if (missing.isNotEmpty()) {
            // Don't download every level passed through on the way in or out.
            val still = android.os.SystemClock.uptimeMillis() - cameraMovedAt
            if (still >= SETTLE_MS) {
                radarTiles.want(missing)
                postInvalidateDelayed(TileStore.RETRY_MS + 500)
            } else postInvalidateDelayed(SETTLE_MS - still + 1)
        }

        if (located) drawRings(canvas)
        drawFlashes(canvas)
        drawLabels(canvas)
        if (located) drawMe(canvas)
    }

    private fun drawRings(canvas: Canvas) {
        val x = sx(meX)
        val y = sy(meY)
        fun radius(km: Double) = (Mercator.span(km, meLat) * world).toFloat()
        line.color = dangerColor
        line.strokeWidth = dp(2.5f)
        canvas.drawCircle(x, y, radius(dangerKm), line)
        if (rangeKm > 0) {
            ring.rewind()
            ring.addCircle(x, y, radius(rangeKm), Path.Direction.CW)
            line.color = rangeColor
            line.strokeWidth = dp(1.5f)
            line.pathEffect = dashes
            canvas.drawPath(ring, line)
            line.pathEffect = null
        }
    }

    private fun drawFlashes(canvas: Canvas) {
        val size = dp((4.5f + (zoom - 5f).coerceIn(0f, 5f) * 0.8f))
        val edge = size
        for ((g, d) in dots.withIndex()) {
            if (points.size < 2 * d.x.size) points = FloatArray(2 * d.x.size)
            var n = 0
            for (i in d.x.indices) {
                val x = sx(d.x[i])
                val y = sy(d.y[i])
                if (x < -edge || y < -edge || x > width + edge || y > height + edge) continue
                points[n++] = x
                points[n++] = y
            }
            if (n == 0) continue
            point.color = 0xB0000000.toInt()
            point.strokeWidth = size + dp(1.6f)
            canvas.drawPoints(points, 0, n, point)
            point.color = flashColors[g]
            point.strokeWidth = size
            canvas.drawPoints(points, 0, n, point)
        }
    }

    private fun drawLabels(canvas: Canvas) {
        val gap = dp(5f)
        val drop = -(text.ascent() + text.descent()) / 2
        for (l in labels) {
            if (l.fromZoom > zoom) continue
            val x = sx(l.x)
            val y = sy(l.y)
            if (x < -dp(160f) || y < -dp(20f) || x > width + dp(5f) || y > height + dp(20f)) continue
            fill.color = labelHalo
            canvas.drawCircle(x, y, dp(2.8f), fill)
            fill.color = labelColor
            canvas.drawCircle(x, y, dp(1.8f), fill)
            text.style = Paint.Style.STROKE
            text.strokeWidth = dp(2.5f)
            text.color = labelHalo
            canvas.drawText(l.name, x + gap, y + drop, text)
            text.style = Paint.Style.FILL
            text.color = labelColor
            canvas.drawText(l.name, x + gap, y + drop, text)
        }
    }

    private fun drawMe(canvas: Canvas) {
        val x = sx(meX)
        val y = sy(meY)
        fill.color = (meColor and 0xFFFFFF) or 0x33000000
        canvas.drawCircle(x, y, dp(18f), fill)
        fill.color = 0xFFFFFFFF.toInt()
        canvas.drawCircle(x, y, dp(9f), fill)
        fill.color = meColor
        canvas.drawCircle(x, y, dp(6.5f), fill)
    }

    // ---- Moving by itself ----

    private val scroller = OverScroller(ctx)
    private var flungX = 0
    private var flungY = 0
    private var animator: ValueAnimator? = null
    private var zoomGoal = Float.NaN

    private fun stopMoving() {
        scroller.forceFinished(true)
        animator?.cancel()
        animator = null
    }

    private fun animate(step: (Float) -> Unit) {
        stopMoving()
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            interpolator = DecelerateInterpolator(1.6f)
            addUpdateListener { step(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) { zoomGoal = Float.NaN }
            })
            start()
        }
    }

    private fun animateZoom(by: Float, px: Float = width / 2f, py: Float = height / 2f) {
        // Quick repeated taps add up instead of restarting from halfway.
        val goal = ((if (zoomGoal.isNaN()) zoom else zoomGoal) + by).coerceIn(MapLabels.MIN_ZOOM, MapLabels.MAX_ZOOM)
        val start = zoom
        animate { zoomTo(start + (goal - start) * it, px, py) }
        zoomGoal = goal
    }

    private fun animateCamera(x: Double, y: Double, z: Float) {
        val x0 = cx
        val y0 = cy
        val z0 = zoom
        // Too far to glide there sensibly: jump.
        if (hypot(x - x0, y - y0) * world > 4 * maxOf(width, height)) {
            stopMoving()
            setCamera(x, y, z)
        } else animate { setCamera(x0 + (x - x0) * it, y0 + (y - y0) * it, z0 + (z - z0) * it) }
    }

    override fun computeScroll() {
        if (!scroller.computeScrollOffset()) return
        panBy((scroller.currX - flungX).toFloat(), (scroller.currY - flungY).toFloat())
        flungX = scroller.currX
        flungY = scroller.currY
        postInvalidateOnAnimation()
    }

    // ---- Touch: drag, pinch, fling, double tap, double tap and drag, two-finger tap ----

    private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
    private val maxFling = ViewConfiguration.get(ctx).scaledMaximumFlingVelocity.toFloat()
    private val minFling = ViewConfiguration.get(ctx).scaledMinimumFlingVelocity.toFloat()
    private var velocity: VelocityTracker? = null
    private var touching = false
    private var dragging = false
    private var fingers = 0
    private var lastX = 0f
    private var lastY = 0f
    private var lastSpan = 0f
    private var downX = 0f
    private var downY = 0f
    private var downAt = 0L
    private var pinchEndedAt = 0L
    private var tapAt = 0L
    private var tapX = 0f
    private var tapY = 0f
    private var doubleTap = false
    private var doubleTapZoom = 0f
    private var twoFingerTap = false

    /** Middle of the fingers and their average distance from it; [without] is a finger being lifted. */
    private fun measure(e: MotionEvent, without: Int = -1) {
        var x = 0f
        var y = 0f
        fingers = e.pointerCount - if (without >= 0) 1 else 0
        for (i in 0 until e.pointerCount) if (i != without) { x += e.getX(i); y += e.getY(i) }
        lastX = x / fingers
        lastY = y / fingers
        var span = 0f
        for (i in 0 until e.pointerCount) if (i != without) span += hypot(e.getX(i) - lastX, e.getY(i) - lastY)
        lastSpan = span / fingers
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        val tracker = velocity ?: VelocityTracker.obtain().also { velocity = it }
        tracker.addMovement(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopMoving()
                parent?.requestDisallowInterceptTouchEvent(true)
                touching = true
                dragging = false
                twoFingerTap = false
                measure(e)
                downX = e.x
                downY = e.y
                downAt = e.eventTime
                doubleTap = e.eventTime - tapAt < ViewConfiguration.getDoubleTapTimeout() &&
                    hypot(e.x - tapX, e.y - tapY) < dp(48f)
                doubleTapZoom = zoom
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                doubleTap = false
                twoFingerTap = !dragging && e.pointerCount == 2
                dragging = true
                measure(e)
                downX = lastX
                downY = lastY
            }
            MotionEvent.ACTION_POINTER_UP -> {
                measure(e, e.actionIndex)
                pinchEndedAt = e.eventTime
                tracker.clear()
            }
            MotionEvent.ACTION_MOVE -> move(e)
            MotionEvent.ACTION_UP -> {
                touching = false
                val quick = e.eventTime - downAt < ViewConfiguration.getLongPressTimeout()
                when {
                    twoFingerTap && quick -> animateZoom(-1f)
                    doubleTap && !dragging -> animateZoom(1f, e.x, e.y)
                    doubleTap -> {}
                    dragging -> if (e.eventTime - pinchEndedAt > 120) fling(tracker)
                    quick -> {
                        tapAt = e.eventTime
                        tapX = e.x
                        tapY = e.y
                        performClick()
                    }
                }
                endTouch()
            }
            MotionEvent.ACTION_CANCEL -> {
                touching = false
                endTouch()
            }
        }
        return true
    }

    private fun move(e: MotionEvent) {
        val oldX = lastX
        val oldY = lastY
        val oldSpan = lastSpan
        if (!dragging) {
            if (hypot(e.x - downX, e.y - downY) < slop) return
            dragging = true     // from here, not from where the finger landed: no jump
            downY = e.y
            measure(e)
            return
        }
        measure(e)
        if (doubleTap) {        // one-handed zoom: down is in, up is out
            zoomTo(doubleTapZoom + (e.y - downY) / dp(90f), tapX, tapY)
            return
        }
        if (twoFingerTap && (hypot(lastX - downX, lastY - downY) > slop || abs(lastSpan - oldSpan) > slop / 4f)) twoFingerTap = false
        if (lastX != oldX || lastY != oldY) {
            following = false
            panBy(lastX - oldX, lastY - oldY)
        }
        if (fingers > 1 && oldSpan > dp(8f) && lastSpan > dp(8f)) {
            zoomTo(zoom + (ln(lastSpan / oldSpan) / ln(2f)), lastX, lastY)
        }
    }

    private fun fling(tracker: VelocityTracker) {
        tracker.computeCurrentVelocity(1000, maxFling)
        val vx = tracker.xVelocity
        val vy = tracker.yVelocity
        if (hypot(vx, vy) < minFling) return
        flungX = 0
        flungY = 0
        scroller.fling(0, 0, vx.roundToInt(), vy.roundToInt(), -FAR, FAR, -FAR, FAR)
        postInvalidateOnAnimation()
    }

    private fun endTouch() {
        velocity?.recycle()
        velocity = null
    }

    override fun performClick(): Boolean = super.performClick()

    // ---- Life cycle ----

    init {
        isClickable = true
        // Reading the towns and fitting their names takes a moment.
        Thread({
            labels = try {
                MapLabels.place(Places.towns(ctx), worldAt(0f), text.textSize * 1.25f) { Paint(text).measureText(it) + dp(10f) }
            } catch (_: Exception) { emptyList() }
            postInvalidate()
        }, "labels").start()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = invalidate()

    override fun onDetachedFromWindow() {
        stopMoving()
        baseTiles.close()
        radarTiles.close()
        super.onDetachedFromWindow()
    }

    /** Keeps the view of the map when the phone is turned. */
    override fun onSaveInstanceState(): Parcelable = Bundle().apply {
        putParcelable("view", super.onSaveInstanceState())
        putDouble("x", cx)
        putDouble("y", cy)
        putFloat("zoom", zoom)
        putBoolean("following", following)
        putDouble("lat", centredLat)
        putDouble("lon", centredLon)
    }

    override fun onRestoreInstanceState(state: Parcelable?) {
        val b = state as? Bundle ?: return super.onRestoreInstanceState(state)
        super.onRestoreInstanceState(b.getParcelable("view", Parcelable::class.java))
        following = b.getBoolean("following", true)
        centredLat = b.getDouble("lat", Double.NaN)
        centredLon = b.getDouble("lon", Double.NaN)
        cx = b.getDouble("x", cx)
        cy = b.getDouble("y", cy)
        zoom = b.getFloat("zoom", zoom)
        world = worldAt(zoom)
    }

    private companion object {
        const val HOME_ZOOM = 7f
        const val SETTLE_MS = 180L
        const val FAR = 1_000_000
        val WEST = Mercator.x(-170.0)
        val EAST = Mercator.x(-50.0)
        val NORTH = Mercator.y(72.0)
        val SOUTH = Mercator.y(14.0)
    }
}
