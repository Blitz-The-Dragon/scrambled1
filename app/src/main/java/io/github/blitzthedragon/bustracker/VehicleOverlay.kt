package io.github.blitzthedragon.bustracker

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Point
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Overlay
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Draws every vehicle in one pass (much faster than one Marker per bus) and handles taps.
 * Zoomed in, each bus is a coloured badge with its route; zoomed out, a small dot.
 * Both show an arrow for the direction of travel when the feed provides it.
 */
class VehicleOverlay(
    context: Context,
    private val onVehicleTapped: (Vehicle) -> Unit,
) : Overlay() {

    var vehicles: List<Vehicle> = emptyList()
    var selectedKey: String? = null

    private val density = context.resources.displayMetrics.density
    private val point = Point()
    private val rect = RectF()
    private val arrow = Path()
    private val labelWidths = HashMap<String, Float>()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = 1.75f * density
    }
    private val haloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0x66000000
        strokeWidth = 6f * density
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = BADGE_TEXT_SP * density
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    override fun draw(c: Canvas, osmv: MapView, shadow: Boolean) {
        if (shadow) return
        val list = vehicles
        if (list.isEmpty()) return
        val projection = osmv.projection
        val detailed = osmv.zoomLevelDouble >= DETAIL_ZOOM
        val margin = 40f * density
        val right = osmv.width + margin
        val bottom = osmv.height + margin
        var selected: Vehicle? = null
        for (vehicle in list) {
            if (vehicle.key == selectedKey) {
                selected = vehicle
                continue
            }
            projection.toPixels(vehicle.point, point)
            val x = point.x.toFloat()
            val y = point.y.toFloat()
            if (x < -margin || y < -margin || x > right || y > bottom) continue
            drawVehicle(c, vehicle, x, y, detailed, highlighted = false)
        }
        if (selected != null) {
            projection.toPixels(selected.point, point)
            drawVehicle(c, selected, point.x.toFloat(), point.y.toFloat(), detailed = true, highlighted = true)
        }
    }

    private fun drawVehicle(c: Canvas, vehicle: Vehicle, x: Float, y: Float, detailed: Boolean, highlighted: Boolean) {
        val scale = if (highlighted) 1.25f else 1f
        val label = if (detailed) vehicle.badge else ""
        val halfHeight: Float
        val halfWidth: Float
        if (label.isNotEmpty()) {
            halfHeight = 10f * density * scale
            val textWidth = labelWidths.getOrPut(label) { textPaint.measureText(label) } * scale
            halfWidth = max(halfHeight, textWidth / 2f + 6f * density * scale)
        } else {
            halfHeight = (if (detailed) 8f else 5.5f) * density * scale
            halfWidth = halfHeight
        }
        fillPaint.color = vehicle.color

        val bearing = vehicle.record.bearing
        if (!bearing.isNaN()) {
            // Distance from the centre to the badge edge along the direction of travel.
            val radians = Math.toRadians(bearing.toDouble())
            val sx = sin(radians).toFloat() * halfHeight
            val cy = cos(radians).toFloat() * halfWidth
            val edge = halfWidth * halfHeight / sqrt(sx * sx + cy * cy)
            val half = (if (detailed) 5f else 4f) * density * scale
            c.save()
            c.rotate(bearing, x, y)
            arrow.reset()
            arrow.moveTo(x, y - edge - half * 1.2f)
            arrow.lineTo(x - half, y - edge + 1.5f * density)
            arrow.lineTo(x + half, y - edge + 1.5f * density)
            arrow.close()
            c.drawPath(arrow, fillPaint)
            c.restore()
        }

        rect.set(x - halfWidth, y - halfHeight, x + halfWidth, y + halfHeight)
        if (highlighted) c.drawRoundRect(rect, halfHeight, halfHeight, haloPaint)
        c.drawRoundRect(rect, halfHeight, halfHeight, fillPaint)
        c.drawRoundRect(rect, halfHeight, halfHeight, outlinePaint)

        if (label.isNotEmpty()) {
            textPaint.textSize = BADGE_TEXT_SP * density * scale
            val baseline = y - (textPaint.descent() + textPaint.ascent()) / 2f
            c.drawText(label, x, baseline, textPaint)
            textPaint.textSize = BADGE_TEXT_SP * density
        }
    }

    override fun onSingleTapConfirmed(e: MotionEvent, mapView: MapView): Boolean {
        val list = vehicles
        if (list.isEmpty()) return false
        val projection = mapView.projection
        val reach = 24f * density
        var best: Vehicle? = null
        var bestDistance = reach * reach
        for (vehicle in list) {
            projection.toPixels(vehicle.point, point)
            val dx = point.x - e.x
            val dy = point.y - e.y
            val distance = dx * dx + dy * dy
            if (distance < bestDistance) {
                bestDistance = distance
                best = vehicle
            }
        }
        val hit = best ?: return false
        onVehicleTapped(hit)
        return true
    }

    companion object {
        const val DETAIL_ZOOM = 13.5
        private const val BADGE_TEXT_SP = 11f
    }
}
