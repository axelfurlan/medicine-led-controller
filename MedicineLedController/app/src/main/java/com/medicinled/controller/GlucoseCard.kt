package com.medicinled.controller

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import kotlin.math.ceil

private val IN_RANGE = Color.rgb(76, 217, 100)
private val HIGH = Color.rgb(255, 193, 7)
private val VERY_HIGH = Color.rgb(255, 140, 50)
private val LOW = Color.rgb(255, 92, 92)
private val STALE = Color.rgb(150, 156, 166)
private val MUTED = Color.rgb(184, 190, 201)

/** Readings older than this are shown grey: the sensor or the patient's phone has stopped sending. */
private const val STALE_MS = 15 * 60_000L

fun glucoseColor(mgdl: Int, low: Int, high: Int): Int = when {
    mgdl < low -> LOW
    mgdl > 250 -> VERY_HIGH
    mgdl > high -> HIGH
    else -> IN_RANGE
}

/**
 * Dark card for [CommandPanel]: current glucose (LibreLinkUp) with its trend, and the graph of the last 12 hours.
 * Tapping the value row shows or hides the graph. Hidden while no LibreLinkUp account is set; it reads only while
 * it is on screen.
 */
class GlucoseCard(context: Context) : LinearLayout(context) {
    private val value = TextView(context)
    private val unit = TextView(context)
    private val detail = TextView(context)
    private val arrow = TextView(context)
    private val toggle = TextView(context)
    private val sensor = TextView(context)
    private val message = TextView(context)
    private val chart = GlucoseChartView(context)
    private var expanded = AppSettings.glucoseChartExpanded(context)
    private var subscribed = false
    private val listener: (GlucoseMonitor.State) -> Unit = { render(it) }
    private val tick = object : Runnable {
        override fun run() { render(GlucoseMonitor.state); postDelayed(this, 30_000) }
    }

    init {
        orientation = VERTICAL
        background = context.rounded(Color.rgb(34, 38, 46), 22)
        setPadding(context.dp(14), context.dp(10), context.dp(14), context.dp(12))
        visibility = GONE

        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setOnClickListener { setExpanded(!expanded) }
        }
        value.apply { textSize = 34f; setTypeface(typeface, Typeface.BOLD) }
        row.addView(value)
        val texts = LinearLayout(context).apply { orientation = VERTICAL; setPadding(context.dp(8), 0, 0, 0) }
        unit.apply { textSize = 13f; setTypeface(typeface, Typeface.BOLD); setTextColor(MUTED); text = "mg/dL" }
        detail.apply { textSize = 13f; setTextColor(MUTED) }
        texts.addView(unit)
        texts.addView(detail)
        row.addView(texts, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
        arrow.apply { textSize = 30f; setTypeface(typeface, Typeface.BOLD) }
        row.addView(arrow, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { rightMargin = context.dp(10) })
        toggle.apply { textSize = 18f; setTextColor(MUTED) }
        row.addView(toggle)
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))

        sensor.apply { textSize = 13f; visibility = GONE }
        addView(sensor, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(2) })
        message.apply { textSize = 14f; setTextColor(Color.rgb(255, 170, 160)); visibility = GONE }
        addView(message, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply { topMargin = context.dp(4) })
        addView(chart, LayoutParams(LayoutParams.MATCH_PARENT, context.dp(170)).apply { topMargin = context.dp(6) })
        chart.visibility = if (expanded) VISIBLE else GONE
        toggle.text = if (expanded) "▴" else "▾"
        contentDescription = "Glicemia"
    }

    private fun setExpanded(value: Boolean) {
        expanded = value
        AppSettings.setGlucoseChartExpanded(context, value)
        chart.visibility = if (value) VISIBLE else GONE
        toggle.text = if (value) "▴" else "▾"
    }

    // Read only while the card can be seen: attached to a visible window (the activity in front, or the open panel).
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateSubscription()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        updateSubscription()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateSubscription()
    }

    private fun updateSubscription() {
        val want = isAttachedToWindow && windowVisibility == VISIBLE
        if (want == subscribed) return
        subscribed = want
        if (want) {
            GlucoseMonitor.addListener(context, listener)
            postDelayed(tick, 30_000)
        } else {
            GlucoseMonitor.removeListener(listener)
            removeCallbacks(tick)
        }
    }

    private fun render(state: GlucoseMonitor.State) {
        visibility = if (state.configured) VISIBLE else GONE
        if (!state.configured) return
        val reading = state.reading
        val current = reading?.current
        message.visibility = if (state.error != null) VISIBLE else GONE
        message.text = state.error

        renderSensor(reading?.sensorStart)
        if (reading == null || current == null) {
            value.text = "—"
            value.setTextColor(STALE)
            arrow.text = ""
            detail.text = if (state.loading) "Lettura da LibreLinkUp…" else "Nessuna lettura"
            chart.setData(emptyList(), 70, 180)
            return
        }
        val age = System.currentTimeMillis() - current.time
        val stale = age > STALE_MS
        val color = if (stale) STALE else glucoseColor(current.mgdl, reading.targetLow, reading.targetHigh)
        value.text = when {
            reading.isLow && current.mgdl <= 40 -> "LO"
            reading.isHigh && current.mgdl >= 500 -> "HI"
            else -> current.mgdl.toString()
        }
        value.setTextColor(color)
        arrow.text = if (stale) "" else TREND_ARROWS.getOrElse(reading.trend) { "" }
        arrow.setTextColor(color)
        val minutes = (age / 60_000).coerceAtLeast(0)
        val ageText = when {
            minutes < 1 -> "adesso"
            minutes < 60 -> "$minutes min fa"
            else -> "alle " + android.text.format.DateFormat.getTimeFormat(context).format(current.time)
        }
        detail.text = listOfNotNull(
            if (stale) "$ageText · dato non aggiornato" else ageText,
            reading.patientName.takeIf { it.isNotBlank() },
        ).joinToString(" · ")
        contentDescription = "Glicemia ${value.text} mg/dL, $ageText"
        chart.setData(state.points, reading.targetLow, reading.targetHigh)
    }

    /** "Sensore: scade tra 5 giorni (mar 31 dic, 14:30)", yellow on the last day, red once expired. */
    private fun renderSensor(start: Long?) {
        sensor.visibility = if (start == null) GONE else VISIBLE
        if (start == null) return
        val now = System.currentTimeMillis()
        val end = start + AppSettings.sensorDays(context) * 86_400_000L
        val left = end - now
        val time = android.text.format.DateFormat.getTimeFormat(context)
        val day = SimpleDateFormat("EEE d MMM", Locale.ITALIAN)
        val warmUpEnd = start + 60 * 60_000L
        sensor.text = when {
            now < warmUpEnd -> "Sensore in avvio: pronto alle ${time.format(warmUpEnd)}"
            left <= 0 -> "Sensore scaduto: va sostituito"
            left < 60 * 60_000L -> "Sensore: scade tra ${left / 60_000 + 1} min"
            left < 86_400_000L -> "Sensore: scade tra ${left / 3_600_000} ${if (left / 3_600_000 == 1L) "ora" else "ore"} (alle ${time.format(end)})"
            else -> {
                val days = left / 86_400_000L
                "Sensore: scade tra $days ${if (days == 1L) "giorno" else "giorni"} (${day.format(end)}, ${time.format(end)})"
            }
        }
        sensor.setTextColor(when {
            now < warmUpEnd -> MUTED
            left <= 0 -> LOW
            left < 86_400_000L -> HIGH
            else -> MUTED
        })
    }

    private companion object {
        /** LibreLinkUp TrendArrow: 1 falling fast, 2 falling, 3 stable, 4 rising, 5 rising fast. */
        val TREND_ARROWS = listOf("", "↓", "↘", "→", "↗", "↑")
    }
}

/** Line graph of the last 12 hours, like the FreeStyle Libre app: target band, hour marks, colored readings. */
class GlucoseChartView(context: Context) : View(context) {
    private var points: List<LibreLinkUp.Point> = emptyList()
    private var low = 70
    private var high = 180
    /** Reading under the finger (vertical line + time and value), cleared a few seconds after lifting it. */
    private var selected: LibreLinkUp.Point? = null
    private val clearSelection = Runnable { selected = null; invalidate() }
    // Geometry of the last drawing, to map a touch back to a time.
    private var drawnStart = 0L
    private var drawnEnd = 1L
    private var drawnRight = 1f

    private val band = Paint().apply { color = Color.argb(46, 76, 217, 100); style = Paint.Style.FILL }
    private val grid = Paint().apply { color = Color.argb(50, 255, 255, 255); strokeWidth = context.dp(1).toFloat() }
    private val limit = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(1).toFloat()
        pathEffect = DashPathEffect(floatArrayOf(context.dp(4).toFloat(), context.dp(4).toFloat()), 0f)
    }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = context.dp(2.5f).toFloat(); strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = MUTED; textSize = context.dp(11).toFloat() }
    private val cursor = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 255, 255, 255); strokeWidth = context.dp(1.5f).toFloat()
    }
    private val tipBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(240, 18, 21, 26) }
    private val tipBorder = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = context.dp(1.5f).toFloat() }
    private val tipValue = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = context.dp(15).toFloat(); typeface = Typeface.DEFAULT_BOLD
    }
    private val tipTime = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = MUTED; textSize = context.dp(12).toFloat() }
    private val tipRect = RectF()
    private val empty = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MUTED; textSize = context.dp(14).toFloat(); textAlign = Paint.Align.CENTER
    }

    fun setData(points: List<LibreLinkUp.Point>, low: Int, high: Int) {
        this.points = points
        this.low = low
        this.high = high
        contentDescription = if (points.isEmpty()) "Grafico glicemia: nessun dato" else
            "Grafico glicemia delle ultime 12 ore: minimo ${points.minOf { it.mgdl }}, massimo ${points.maxOf { it.mgdl }} mg/dL"
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val now = System.currentTimeMillis()
        val start = now - 12 * 60 * 60_000L
        val labelW = label.measureText("000") + context.dp(6)
        val left = 0f
        val right = width - labelW
        val top = context.dp(6).toFloat()
        val bottom = height - label.textSize - context.dp(8)
        val maxValue = points.maxOfOrNull { it.mgdl } ?: 0
        val yMax = maxOf(300, (ceil((maxValue + 20) / 50.0) * 50).toInt())
        val yMin = 40
        fun x(t: Long) = left + (right - left) * (t - start) / (now - start).toFloat()
        fun y(v: Int) = bottom - (bottom - top) * (v.coerceIn(yMin, yMax) - yMin) / (yMax - yMin).toFloat()

        // Target range band and its limits, with their values on the right.
        canvas.drawRect(left, y(high), right, y(low), band)
        limit.color = Color.argb(160, 255, 193, 7)
        canvas.drawLine(left, y(high), right, y(high), limit)
        limit.color = Color.argb(160, 255, 92, 92)
        canvas.drawLine(left, y(low), right, y(low), limit)
        canvas.drawText(high.toString(), right + context.dp(6), y(high) + label.textSize / 3, label)
        canvas.drawText(low.toString(), right + context.dp(6), y(low) + label.textSize / 3, label)
        if (yMax - high >= 60) canvas.drawText(yMax.toString(), right + context.dp(6), top + label.textSize / 2, label)

        // Hour marks every 3 hours.
        val cal = Calendar.getInstance().apply {
            timeInMillis = start; set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            add(Calendar.HOUR_OF_DAY, 1)
            while (get(Calendar.HOUR_OF_DAY) % 3 != 0) add(Calendar.HOUR_OF_DAY, 1)
        }
        label.textAlign = Paint.Align.CENTER
        while (cal.timeInMillis < now) {
            val gx = x(cal.timeInMillis)
            canvas.drawLine(gx, top, gx, bottom, grid)
            canvas.drawText("%02d:00".format(cal.get(Calendar.HOUR_OF_DAY)), gx, height - context.dp(2).toFloat(), label)
            cal.add(Calendar.HOUR_OF_DAY, 3)
        }
        label.textAlign = Paint.Align.LEFT
        canvas.drawLine(left, bottom, right, bottom, grid)

        drawnStart = start
        drawnEnd = now
        drawnRight = right
        val visible = points.filter { it.time in start..now }
        if (visible.isEmpty()) {
            canvas.drawText("Nessun dato nelle ultime 12 ore", (left + right) / 2, (top + bottom) / 2, empty)
            return
        }
        // Each stretch is colored by its range; the line breaks where the sensor sent nothing for over 30 minutes.
        var previous: LibreLinkUp.Point? = null
        for (p in visible) {
            val prev = previous
            if (prev == null || p.time - prev.time > 30 * 60_000L) {
                dot.color = glucoseColor(p.mgdl, low, high)
                canvas.drawCircle(x(p.time), y(p.mgdl), line.strokeWidth, dot)
            } else {
                line.color = glucoseColor((prev.mgdl + p.mgdl) / 2, low, high)
                canvas.drawLine(x(prev.time), y(prev.mgdl), x(p.time), y(p.mgdl), line)
            }
            previous = p
        }
        val last = visible.last()
        dot.color = glucoseColor(last.mgdl, low, high)
        canvas.drawCircle(x(last.time), y(last.mgdl), context.dp(5).toFloat(), dot)

        selected?.let { p -> drawSelection(canvas, p, x(p.time), y(p.mgdl), top, bottom) }
    }

    private fun drawSelection(canvas: Canvas, p: LibreLinkUp.Point, px: Float, py: Float, top: Float, bottom: Float) {
        val color = glucoseColor(p.mgdl, low, high)
        canvas.drawLine(px, top, px, bottom, cursor)
        dot.color = color
        canvas.drawCircle(px, py, context.dp(6).toFloat(), dot)
        canvas.drawCircle(px, py, context.dp(6).toFloat(), cursor.apply { style = Paint.Style.STROKE })
        cursor.style = Paint.Style.FILL

        val valueText = "${p.mgdl} mg/dL"
        val timeText = timeLabel(p.time)
        val pad = context.dp(8).toFloat()
        val w = maxOf(tipValue.measureText(valueText), tipTime.measureText(timeText)) + 2 * pad
        val h = tipValue.textSize + tipTime.textSize + pad * 1.6f
        // Beside the line, on the side with more room, and above or below the point so it is not covered.
        val tx = if (px + context.dp(10) + w <= width) px + context.dp(10) else px - context.dp(10) - w
        val ty = if (py - top > h + context.dp(8)) top else bottom - h
        tipRect.set(tx.coerceIn(0f, width - w), ty, tx.coerceIn(0f, width - w) + w, ty + h)
        val r = context.dp(10).toFloat()
        canvas.drawRoundRect(tipRect, r, r, tipBg)
        tipBorder.color = color
        canvas.drawRoundRect(tipRect, r, r, tipBorder)
        canvas.drawText(valueText, tipRect.left + pad, tipRect.top + pad * 0.6f + tipValue.textSize, tipValue)
        canvas.drawText(timeText, tipRect.left + pad, tipRect.bottom - pad * 0.7f, tipTime)
    }

    /** "14:35", or "ieri 23:10" for readings from the day before. */
    private fun timeLabel(t: Long): String {
        val time = android.text.format.DateFormat.getTimeFormat(context).format(t)
        val today = Calendar.getInstance()
        val then = Calendar.getInstance().apply { timeInMillis = t }
        return if (then.get(Calendar.DAY_OF_YEAR) == today.get(Calendar.DAY_OF_YEAR)) "ore $time" else "ieri, ore $time"
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (points.isEmpty()) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Dragging along the graph must not scroll the panel.
                parent?.requestDisallowInterceptTouchEvent(true)
                removeCallbacks(clearSelection)
                select(e.x)
            }
            MotionEvent.ACTION_MOVE -> select(e.x)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                postDelayed(clearSelection, 4_000)
                if (e.actionMasked == MotionEvent.ACTION_UP) performClick()
            }
        }
        return true
    }

    override fun performClick(): Boolean = super.performClick()

    private fun select(x: Float) {
        val t = drawnStart + ((x / drawnRight).coerceIn(0f, 1f) * (drawnEnd - drawnStart)).toLong()
        val nearest = points.filter { it.time in drawnStart..drawnEnd }.minByOrNull { kotlin.math.abs(it.time - t) } ?: return
        if (nearest != selected) {
            selected = nearest
            performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            invalidate()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        removeCallbacks(clearSelection)
        selected = null
    }
}
