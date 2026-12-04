package com.example.deadreckoning

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View

class CompassView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var heading = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    fun setHeading(deg: Float) {
        // Нормализуем в [0, 360)
        heading = (deg % 360f + 360f) % 360f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val radius = Math.min(cx, cy) - 8f
        
        if (radius <= 0) return

        canvas.save()
        // Вращаем canvas против часовой стрелки на heading, чтобы N смотрел на Истинный Север
        canvas.rotate(-heading, cx, cy)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        paint.color = Color.DKGRAY

        // Внешние и внутренние окружности
        canvas.drawCircle(cx, cy, radius, paint)
        canvas.drawCircle(cx, cy, radius * 0.85f, paint)

        // Риски (каждые 5 градусов)
        for (i in 0 until 360 step 5) {
            val angle = Math.toRadians(i.toDouble())
            val isMajor = i % 30 == 0
            val isMid = i % 10 == 0
            val tickLen = if (isMajor) 16f else if (isMid) 10f else 5f
            
            val startX = cx + (radius - tickLen) * Math.sin(angle).toFloat()
            val startY = cy - (radius - tickLen) * Math.cos(angle).toFloat()
            val endX = cx + radius * Math.sin(angle).toFloat()
            val endY = cy - radius * Math.cos(angle).toFloat()
            
            paint.strokeWidth = if (isMajor) 3f else 1.5f
            canvas.drawLine(startX, startY, endX, endY, paint)
        }

        // Основные румбы (N, E, S, W)
        textPaint.textSize = radius * 0.15f
        textPaint.color = Color.DKGRAY
        textPaint.textAlign = Paint.Align.CENTER
        textPaint.typeface = Typeface.DEFAULT_BOLD
        val textRadius = radius * 0.7f
        
        val directions = arrayOf("N", "E", "S", "W")
        for (i in 0 until 4) {
            val angle = Math.toRadians((i * 90).toDouble())
            val tx = cx + textRadius * Math.sin(angle).toFloat()
            val ty = cy - textRadius * Math.cos(angle).toFloat()
            val fm = textPaint.fontMetrics
            val offset = (fm.descent + fm.ascent) / 2
            canvas.drawText(directions[i], tx, ty - offset, textPaint)
        }

        // Промежуточные румбы (NE, SE, SW, NW)
        textPaint.textSize = radius * 0.08f
        textPaint.typeface = Typeface.DEFAULT
        val interDirs = arrayOf("NE", "SE", "SW", "NW")
        for (i in 0 until 4) {
            val angle = Math.toRadians((45.0 + i * 90).toDouble())
            val tx = cx + textRadius * Math.sin(angle).toFloat()
            val ty = cy - textRadius * Math.cos(angle).toFloat()
            val fm = textPaint.fontMetrics
            val offset = (fm.descent + fm.ascent) / 2
            canvas.drawText(interDirs[i], tx, ty - offset, textPaint)
        }

        // 8-конечная звезда
        paint.style = Paint.Style.FILL
        val starRadius = radius * 0.45f
        val innerRadius = radius * 0.15f

        for (i in 0 until 8) {
            val angle = Math.toRadians((i * 45).toDouble())
            
            val tipX = cx + starRadius * Math.sin(angle).toFloat()
            val tipY = cy - starRadius * Math.cos(angle).toFloat()
            
            val leftX = cx + innerRadius * Math.sin(angle - Math.toRadians(22.5)).toFloat()
            val leftY = cy - innerRadius * Math.cos(angle - Math.toRadians(22.5)).toFloat()
            
            val rightX = cx + innerRadius * Math.sin(angle + Math.toRadians(22.5)).toFloat()
            val rightY = cy - innerRadius * Math.cos(angle + Math.toRadians(22.5)).toFloat()
            
            path.reset()
            path.moveTo(tipX, tipY)
            path.lineTo(leftX, leftY)
            path.lineTo(cx, cy)
            path.lineTo(rightX, rightY)
            path.close()
            
            // Чередование цветов как на картинке
            paint.color = if (i % 2 == 0) Color.parseColor("#CC444444") else Color.parseColor("#CCAAAAAA")
            canvas.drawPath(path, paint)
            
            paint.style = Paint.Style.STROKE
            paint.color = Color.DKGRAY
            paint.strokeWidth = 1.5f
            canvas.drawPath(path, paint)
            paint.style = Paint.Style.FILL
        }

        canvas.restore()
    }
}
