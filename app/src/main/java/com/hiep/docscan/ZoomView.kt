package com.hiep.docscan

import android.content.Context
import android.graphics.*
import android.view.*

/** Xem ảnh: chụm 2 ngón để phóng to, kéo để di chuyển, chạm đúp để về vừa màn hình */
class ZoomView(c: Context, private val image: Bitmap) : View(c) {
    private val m = Matrix()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private var zoom = 1f

    private fun fit() {
        m.setRectToRect(RectF(0f, 0f, image.width.toFloat(), image.height.toFloat()),
            RectF(0f, 0f, width.toFloat(), height.toFloat()), Matrix.ScaleToFit.CENTER)
        zoom = 1f; invalidate()
    }

    private val pinch = ScaleGestureDetector(c, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val z = (zoom * d.scaleFactor).coerceIn(1f, 8f)
            m.postScale(z / zoom, z / zoom, d.focusX, d.focusY); zoom = z; invalidate()
            return true
        }
    })
    private val drag = GestureDetector(c, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onScroll(a: MotionEvent?, b: MotionEvent, dx: Float, dy: Float): Boolean {
            m.postTranslate(-dx, -dy); invalidate(); return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean { fit(); return true }
    })

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) = fit()
    override fun onDraw(c: Canvas) { c.drawBitmap(image, m, paint) }
    override fun onTouchEvent(e: MotionEvent): Boolean {
        pinch.onTouchEvent(e); drag.onTouchEvent(e); return true
    }
}
