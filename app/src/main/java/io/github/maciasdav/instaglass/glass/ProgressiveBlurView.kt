package io.github.maciasdav.instaglass.glass

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.view.View
import io.github.maciasdav.instaglass.core.GlassLog
import kotlin.math.ceil

/**
 * Seamless scroll-edge progressive blur band backed by live View RenderNodes
 * and Shaders.PROGRESSIVE_MASK, layered over a smooth legibility scrim so
 * headers stay crisp even over SurfaceView videos (which RenderNodes cannot
 * capture directly).
 */
@SuppressLint("ViewConstructor")
internal class ProgressiveBlurView(
    context: Context,
    private val sources: () -> List<View>,
    private val themeColor: () -> Int,
    private val bottomEdge: Boolean = false,
    private val blurDp: Float = 14f,
    private val tintIntensity: Float = 0.52f,
) : View(context) {

    private val density = context.resources.displayMetrics.density
    private val node = RenderNode("instaglass-progressive")
    private val maskShader = RuntimeShader(Shaders.PROGRESSIVE_MASK)
    private val scrimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val myLoc = IntArray(2)
    private val srcLoc = IntArray(2)

    private var failed = false
    private var effectW = -1
    private var effectH = -1
    private var effectStrength = -1f
    private var effectColor = 0
    private var scrimH = -1
    private var scrimDark = false

    /** 0..1 visibility factor (used for scroll-driven feed/inbox headers). */
    var strength: Float = 1f
        set(value) {
            val clamped = value.coerceIn(0f, 1f)
            if (kotlin.math.abs(field - clamped) < 0.01f) return
            field = clamped
            invalidate()
        }

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        isClickable = false
        isFocusable = false
        setWillNotDraw(false)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width
        val h = height
        val s = strength
        if (w <= 0 || h <= 0 || s <= 0.01f) return

        val color = themeColor()
        val dark = Theme.isDark(color)

        // Always draw a soft legibility gradient first so bright SurfaceView videos
        // behind the header never wash out white/black logos & icons.
        drawScrim(canvas, w, h, dark, s)

        if (!failed && canvas.isHardwareAccelerated) {
            val views = sources()
            if (views.isNotEmpty()) {
                try {
                    drawLive(canvas, views, w, h, color, dark, s)
                } catch (t: Throwable) {
                    failed = true
                    GlassLog.w("progressive blur failed; keeping scrim", t)
                }
            }
        }
    }

    private fun drawLive(
        canvas: Canvas,
        views: List<View>,
        w: Int,
        h: Int,
        color: Int,
        dark: Boolean,
        s: Float,
    ) {
        val scale = 0.35f
        val rw = ceil(w * scale).toInt().coerceAtLeast(1)
        val rh = ceil(h * scale).toInt().coerceAtLeast(1)
        getLocationInWindow(myLoc)
        node.setPosition(0, 0, rw, rh)
        val rc = node.beginRecording(rw, rh)
        try {
            rc.drawColor(Color.TRANSPARENT)
            rc.scale(scale, scale)
            for (view in views) {
                if (view.visibility != VISIBLE || view.width <= 0 || view.height <= 0) continue
                view.getLocationInWindow(srcLoc)
                val dx = (srcLoc[0] - myLoc[0]).toFloat()
                val dy = (srcLoc[1] - myLoc[1]).toFloat()
                val srcNode = ViewNodes.of(view)
                if (srcNode != null && srcNode.hasDisplayList()) {
                    rc.save()
                    rc.translate(dx - (view.left + view.translationX), dy - (view.top + view.translationY))
                    rc.drawRenderNode(srcNode)
                    rc.restore()
                } else {
                    rc.save()
                    rc.translate(dx, dy)
                    view.draw(rc)
                    rc.restore()
                }
            }
        } finally {
            node.endRecording()
        }

        if (rw != effectW || rh != effectH || kotlin.math.abs(s - effectStrength) > 0.04f || color != effectColor) {
            effectW = rw
            effectH = rh
            effectStrength = s
            effectColor = color
            val blurPx = (blurDp * density * scale * s).coerceIn(1f, 32f)
            val blur = RenderEffect.createBlurEffect(blurPx, blurPx, Shader.TileMode.CLAMP)
            val sat = ColorMatrix().apply { setSaturation(1.25f) }
            val vib = RenderEffect.createChainEffect(
                RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(sat)),
                blur,
            )
            val tint = if (dark) Color.rgb(16, 16, 18) else Color.rgb(250, 250, 252)
            maskShader.setFloatUniform("size", rw.toFloat(), rh.toFloat())
            maskShader.setColorUniform("tint", tint)
            maskShader.setFloatUniform("tintIntensity", tintIntensity * s)
            maskShader.setFloatUniform("flipY", if (bottomEdge) 1f else 0f)
            maskShader.setFloatUniform("strength", s)
            node.setRenderEffect(
                RenderEffect.createChainEffect(
                    RenderEffect.createRuntimeShaderEffect(maskShader, "content"),
                    vib,
                ),
            )
        }

        canvas.save()
        canvas.scale(w.toFloat() / rw, h.toFloat() / rh)
        canvas.drawRenderNode(node)
        canvas.restore()
    }

    private fun drawScrim(canvas: Canvas, w: Int, h: Int, dark: Boolean, s: Float) {
        if (h != scrimH || dark != scrimDark) {
            scrimH = h
            scrimDark = dark
            val c = if (dark) 12 else 250
            val maxA = (tintIntensity * 235f).toInt().coerceIn(85, 205)
            val midA = (maxA * 0.42f).toInt()
            val colors = if (bottomEdge) {
                intArrayOf(Color.argb(0, c, c, c), Color.argb(midA, c, c, c), Color.argb(maxA, c, c, c))
            } else {
                intArrayOf(Color.argb(maxA, c, c, c), Color.argb(midA, c, c, c), Color.argb(0, c, c, c))
            }
            val pos = if (bottomEdge) floatArrayOf(0f, 0.56f, 1f) else floatArrayOf(0f, 0.58f, 1f)
            scrimPaint.shader = LinearGradient(0f, 0f, 0f, h.toFloat(), colors, pos, Shader.TileMode.CLAMP)
        }
        scrimPaint.alpha = (s * 255).toInt().coerceIn(0, 255)
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), scrimPaint)
    }

    override fun onDetachedFromWindow() {
        try {
            node.discardDisplayList()
        } catch (_: Throwable) {
        }
        super.onDetachedFromWindow()
    }
}
