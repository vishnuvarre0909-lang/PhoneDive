package com.phonedive.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.os.SystemClock
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

enum class Mood { IDLE, LISTENING, THINKING, ACTING, DONE, ERROR }

/**
 * Draws PhoneDive's guide: a small parachute with a face. Its strings meet at one point,
 * and that point is what touches the screen, so you can see what is about to be tapped.
 * Everything is drawn in a 100 x 100 box; the tip is at (TIP_X, TIP_Y).
 */
class ParachutePainter {

    companion object {
        const val TIP_X = 50f
        const val TIP_Y = 96f
        private const val INK = 0xFF0F1F3D.toInt()
        private const val WHITE = 0xFFFFFFFF.toInt()
    }

    var mood = Mood.IDLE
    var voice = 0f       // 0..1, how loud you are speaking
    var awake = false    // waiting for "Dive": the point turns red
    var tilt = 0f        // degrees, leans while gliding
    var lookX = 0f       // -1..1, where the eyes point
    var lookY = 0f
    var upsideDown = false // hangs from below when the target is at the top of the screen

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    private fun canopyColor() = when (mood) {
        Mood.IDLE -> 0xFF2563EB
        Mood.LISTENING -> 0xFFDC2646
        Mood.THINKING, Mood.ACTING -> 0xFFF07B16
        Mood.DONE -> 0xFF159A50
        Mood.ERROR -> 0xFF64708A
    }.toInt()

    private fun panelColor() = when (mood) {
        Mood.IDLE -> 0xFF5B8DF5
        Mood.LISTENING -> 0xFFF0627A
        Mood.THINKING, Mood.ACTING -> 0xFFFFA64D
        Mood.DONE -> 0xFF4CC27F
        Mood.ERROR -> 0xFF8E99AF
    }.toInt()

    /** [t] is seconds, [blink] is 0 (open) to 1 (closed). */
    fun draw(c: Canvas, size: Float, t: Float, blink: Float) {
        c.save()
        c.scale(size / 100f, size / 100f)
        if (upsideDown) c.rotate(180f, 50f, 50f)
        c.rotate(tilt, TIP_X, TIP_Y)

        // The canopy fills with air as you speak
        val puff = if (mood == Mood.LISTENING) voice * 5f else 0f

        // Strings: dark underneath, white on top, so they show on any background
        for (pass in 0..1) {
            line.color = if (pass == 0) INK else WHITE
            line.strokeWidth = if (pass == 0) 4.4f else 2f
            for (x in floatArrayOf(14f, 38f, 62f, 86f)) {
                val top = if (x < 20f || x > 80f) 51f else 47f
                c.drawLine(x, top, TIP_X, 86f, line)
            }
        }

        // Canopy with a scalloped hem
        canopy(puff)
        fill.color = canopyColor()
        c.drawPath(path, fill)
        // Lighter middle panel
        path.reset()
        path.moveTo(50f, 8f - puff)
        path.cubicTo(35f, 14f - puff, 32f, 34f, 33f, 50f)
        path.quadTo(50f, 41f, 67f, 50f)
        path.cubicTo(68f, 34f, 65f, 14f - puff, 50f, 8f - puff)
        path.close()
        fill.color = panelColor()
        c.drawPath(path, fill)
        // Outline
        canopy(puff)
        line.color = WHITE
        line.strokeWidth = 3.4f
        c.drawPath(path, line)

        // The point that touches the screen
        path.reset()
        path.moveTo(TIP_X, TIP_Y)
        path.cubicTo(45f, 90f, 43f, 88f, 43f, 84f)
        path.cubicTo(43f, 75f, 57f, 75f, 57f, 84f)
        path.cubicTo(57f, 88f, 55f, 90f, TIP_X, TIP_Y)
        path.close()
        fill.color = if (awake && mood == Mood.IDLE) 0xFFDC2646.toInt() else WHITE
        c.drawPath(path, fill)
        line.color = INK
        line.strokeWidth = 2.2f
        c.drawPath(path, line)

        face(c, t, blink)
        c.restore()
    }

    private fun canopy(puff: Float) {
        path.reset()
        path.moveTo(8f - puff / 2, 52f)
        path.cubicTo(6f - puff, 22f - puff, 28f, 8f - puff, 50f, 8f - puff)
        path.cubicTo(72f, 8f - puff, 94f + puff, 22f - puff, 92f + puff / 2, 52f)
        path.quadTo(80f, 43f, 67f, 50f)
        path.quadTo(50f, 41f, 33f, 50f)
        path.quadTo(20f, 43f, 8f - puff / 2, 52f)
        path.close()
    }

    private fun face(c: Canvas, t: Float, blink: Float) {
        // Thinking: the eyes wander; otherwise they look where it is going
        val ex = if (mood == Mood.THINKING) sin(t * 2.2f) * 0.9f else lookX
        val ey = if (mood == Mood.THINKING) -0.8f else lookY
        for (side in intArrayOf(-1, 1)) {
            val x = 50f + side * 11f
            val y = 29f
            when {
                mood == Mood.DONE -> { // happy arcs
                    path.reset()
                    path.moveTo(x - 5.5f, y + 2f)
                    path.quadTo(x, y - 7f, x + 5.5f, y + 2f)
                    line.color = WHITE
                    line.strokeWidth = 3.6f
                    c.drawPath(path, line)
                }
                mood == Mood.ERROR -> { // worried, slanted lids
                    line.color = WHITE
                    line.strokeWidth = 3.6f
                    c.drawLine(x - 5f, y - side * 2f, x + 5f, y + side * 2f, line)
                }
                else -> {
                    val r = if (mood == Mood.LISTENING) 8f else 7f
                    c.save()
                    c.scale(1f, (1f - blink).coerceAtLeast(0.12f), x, y)
                    fill.color = WHITE
                    c.drawCircle(x, y, r, fill)
                    fill.color = INK
                    c.drawCircle(x + ex * 2.6f, y + ey * 2.6f, r * 0.55f, fill)
                    c.restore()
                }
            }
        }
    }
}

/** The guide as a view. It only redraws constantly while something is happening, to save battery. */
class ParachuteView(ctx: Context, private val lively: Boolean = false) : View(ctx) {

    val painter = ParachutePainter()

    var mood: Mood
        get() = painter.mood
        set(v) { painter.mood = v; painter.voice = 0f; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val ms = SystemClock.uptimeMillis()
        val t = (ms % 3_600_000L) / 1000f
        val inBlink = ms % 4200L
        val blink = if (inBlink < 180L) sin(inBlink / 180f * PI.toFloat()) else 0f
        val busy = mood == Mood.LISTENING || mood == Mood.THINKING || mood == Mood.ACTING
        val rest = painter.tilt
        if (lively || mood == Mood.THINKING) painter.tilt = rest + sin(t * 1.6f) * 4f
        painter.draw(canvas, minOf(width, height).toFloat(), t, abs(blink))
        painter.tilt = rest
        when {
            busy || lively || inBlink < 180L -> postInvalidateOnAnimation()
            mood == Mood.IDLE -> postInvalidateDelayed(4200L - inBlink)
        }
    }
}

/** The ring that spreads out where PhoneDive taps. */
class RippleView(ctx: Context) : View(ctx) {
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    var progress = 0f
        set(v) { field = v; invalidate() }

    override fun onDraw(canvas: Canvas) {
        val r = width / 2f
        val a = ((1f - progress) * 255).toInt().coerceIn(0, 255)
        ring.color = 0xFFFFFF or (a shl 24)
        ring.strokeWidth = r * 0.16f
        canvas.drawCircle(r, r, r * 0.85f * progress, ring)
        ring.color = 0xF07B16 or (a shl 24)
        ring.strokeWidth = r * 0.08f
        canvas.drawCircle(r, r, r * 0.85f * progress, ring)
    }
}
