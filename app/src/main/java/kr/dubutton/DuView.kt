package kr.dubutton

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View
import android.view.ViewOutlineProvider
import androidx.core.content.res.ResourcesCompat

/**
 * 떠 있는 "듀" 버튼 그림.
 * 통화 없음: 흰 바탕 + 주황 테두리 + 주황 "듀" (누르면 듀엣 열기)
 * 마이크 켜짐: 흰 바탕 + 주황 동그라미 + 흰 "듀"
 * 마이크 꺼짐: 흰 바탕 + 회색 동그라미 + 흰 "듀" + 빨간 사선
 */
class DuView(c: Context) : View(c) {

    companion object {
        const val NO_CALL = 0
        const val ON = 1
        const val MUTED = 2
        val ORANGE = Color.parseColor("#E8762B")
        val GRAY = Color.parseColor("#9E9E9E")
        val RED = Color.parseColor("#D32F2F")
    }

    var state = NO_CALL
        set(v) { if (field != v) { field = v; invalidate() } }

    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val font: Typeface =
        runCatching { ResourcesCompat.getFont(c, R.font.songmyung_du) }.getOrNull() ?: Typeface.SERIF

    init {
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) { o.setOval(0, 0, v.width, v.height) }
        }
        clipToOutline = false
    }

    override fun onDraw(cv: Canvas) {
        val w = width.toFloat(); val r = w / 2f
        p.reset(); p.isAntiAlias = true

        // 흰 바탕 + 얇은 테두리(밝은 화면에서도 보이게)
        p.style = Paint.Style.FILL; p.color = Color.WHITE
        cv.drawCircle(r, r, r - 1, p)
        p.style = Paint.Style.STROKE; p.strokeWidth = w * 0.02f; p.color = Color.parseColor("#33000000")
        cv.drawCircle(r, r, r - w * 0.02f, p)

        val textColor: Int
        when (state) {
            NO_CALL -> {
                p.style = Paint.Style.STROKE; p.strokeWidth = w * 0.07f; p.color = ORANGE
                cv.drawCircle(r, r, r * 0.74f, p)
                textColor = ORANGE
            }
            ON -> {
                p.style = Paint.Style.FILL; p.color = ORANGE
                cv.drawCircle(r, r, r * 0.80f, p)
                textColor = Color.WHITE
            }
            else -> {
                p.style = Paint.Style.FILL; p.color = GRAY
                cv.drawCircle(r, r, r * 0.80f, p)
                textColor = Color.WHITE
            }
        }

        p.reset(); p.isAntiAlias = true
        p.typeface = font; p.textSize = w * 0.50f; p.textAlign = Paint.Align.CENTER
        p.color = textColor; p.style = Paint.Style.FILL_AND_STROKE; p.strokeWidth = w * 0.008f
        val y = r - (p.descent() + p.ascent()) / 2f
        cv.drawText("듀", r, y, p)

        if (state == MUTED) {
            p.reset(); p.isAntiAlias = true
            p.style = Paint.Style.STROKE; p.strokeCap = Paint.Cap.ROUND
            p.color = Color.WHITE; p.strokeWidth = w * 0.13f
            cv.drawLine(w * 0.24f, w * 0.24f, w * 0.76f, w * 0.76f, p)
            p.color = RED; p.strokeWidth = w * 0.08f
            cv.drawLine(w * 0.24f, w * 0.24f, w * 0.76f, w * 0.76f, p)
        }
    }
}
