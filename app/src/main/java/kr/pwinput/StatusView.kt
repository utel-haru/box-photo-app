package kr.pwinput

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/** 폰 ─●─ 상자 ─●─ PC. 점 색: 빨강 끊김, 노랑 연결 중, 초록 연결됨, 회색 모름. */
class StatusView(ctx: Context) : View(ctx) {
    var phone = Box.Link.OFF
    var pc = Box.Link.OFF
    private val d = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.6f * d; color = 0xFF5F6B7A.toInt() }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = 0xFF5F6B7A.toInt() }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 1.4f * d; color = 0xFFB8C0CA.toInt() }

    fun set(p: Box.Link, c: Box.Link) {
        phone = p; pc = c; invalidate()
    }

    override fun onMeasure(w: Int, h: Int) {
        setMeasuredDimension((116 * d).toInt(), (30 * d).toInt())
    }

    private fun color(l: Box.Link, known: Boolean) = when {
        !known -> 0xFFB8C0CA.toInt()
        l == Box.Link.ON -> 0xFF22A559.toInt()
        l == Box.Link.CONNECTING -> 0xFFF2B01E.toInt()
        else -> 0xFFE0453A.toInt()
    }

    override fun onDraw(c: Canvas) {
        val cy = height / 2f
        val u = d
        // 폰
        val px = 10 * u
        c.drawRoundRect(RectF(px - 6 * u, cy - 10 * u, px + 6 * u, cy + 10 * u), 2.5f * u, 2.5f * u, line)
        c.drawCircle(px, cy + 7 * u, 1.1f * u, fill)
        // 상자
        val bx = 58 * u
        c.drawRoundRect(RectF(bx - 8 * u, cy - 6 * u, bx + 8 * u, cy + 6 * u), 2f * u, 2f * u, line)
        for (i in -1..1) c.drawRect(bx + i * 4 * u - 1.2f * u, cy - 1.2f * u, bx + i * 4 * u + 1.2f * u, cy + 1.2f * u, fill)
        // PC
        val cx = 104 * u
        c.drawRoundRect(RectF(cx - 10 * u, cy - 9 * u, cx + 10 * u, cy + 4 * u), 1.5f * u, 1.5f * u, line)
        c.drawLine(cx, cy + 4 * u, cx, cy + 8 * u, line)
        c.drawLine(cx - 5 * u, cy + 9 * u, cx + 5 * u, cy + 9 * u, line)
        // 선과 점
        val a1 = 18 * u; val a2 = 48 * u
        val b1 = 68 * u; val b2 = 92 * u
        c.drawLine(a1, cy, a2, cy, dash)
        c.drawLine(b1, cy, b2, cy, dash)
        dot.color = color(phone, true)
        c.drawCircle((a1 + a2) / 2, cy, 4.2f * u, dot)
        dot.color = color(pc, phone == Box.Link.ON)
        c.drawCircle((b1 + b2) / 2, cy, 4.2f * u, dot)
    }
}
