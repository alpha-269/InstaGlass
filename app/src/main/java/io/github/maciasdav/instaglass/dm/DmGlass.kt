package io.github.maciasdav.instaglass.dm

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ReplacementSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.TextView
import io.github.maciasdav.instaglass.bar.WindowWatcher
import io.github.maciasdav.instaglass.core.GlassLog
import io.github.maciasdav.instaglass.core.Ig
import io.github.maciasdav.instaglass.core.safe
import io.github.maciasdav.instaglass.glass.CapsuleDrawable
import io.github.maciasdav.instaglass.glass.ProgressiveBlurView
import io.github.maciasdav.instaglass.glass.Theme
import io.github.maciasdav.instaglass.settings.GlassParams
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.ceil

/**
 * Instagram Direct (DM) iOS 26/27 Liquid Glass chrome:
 *
 *  - Floating Liquid Glass pills behind `direct_thread_header` matching
 *    IGDirectThreadHeaderPillRowView: circular `<` back pill, compact contact
 *    capsule (avatar + title + blue tick + subtitle strictly clamped), and
 *    right call/video/action icons pill (union bounds of visible children).
 *  - Ghost-tap guard in empty header space outside the contact capsule.
 *  - Seamless top ProgressiveBlurView dissolving messages smoothly behind the pills.
 *  - Floating glass capsule on `row_thread_composer_textarea_container` (follows
 *    IME natively while sampling `message_list` via live View.mRenderNode).
 *  - Subtle 20dp corner rounding on text message bubbles (preserves IG themes).
 */
internal class DmGlass private constructor(
    private val header: ViewGroup,
    private val host: FrameLayout,
) {
    private val density = header.resources.displayMetrics.density
    private fun dp(v: Float) = v * density
    private fun dpx(v: Float) = (v * density).toInt()

    private val rect = Rect()
    private val rect2 = Rect()
    private val rectName = Rect()
    private val rectSib = Rect()
    private val headerLoc = IntArray(2)
    private val pillLoc = IntArray(2)
    private val srcList = ArrayList<View>(2)

    private var themeColor = Theme.backgroundColor(header)
    private var messageListRef: WeakReference<View>? = null
    private var composerAttachedRef: WeakReference<View>? = null
    private var composerDrawable: CapsuleDrawable? = null
    private var lastBubbleSig = 0
    private var touchGuardBlocked = false

    private val overlay = FrameLayout(header.context).apply {
        isClickable = false
        isFocusable = false
        clipChildren = false
        clipToPadding = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val progTop = ProgressiveBlurView(
        header.context,
        sources = ::backdropSources,
        themeColor = { themeColor },
        bottomEdge = false,
        blurDp = 12f,
        tintIntensity = 0.34f,
    )

    private val backPill = createPillView()
    private val contactPill = createPillView()
    private val actionsPill = createPillView()

    private val backDrawable = CapsuleDrawable(
        bar = backPill,
        sources = ::backdropSources,
        themeColor = { themeColor },
        transform = null,
        shape = { out -> fillBounds(backPill, out) },
        sameParent = false,
        tintMultiplier = DM_TINT_MULT,
    )

    private val contactDrawable = CapsuleDrawable(
        bar = contactPill,
        sources = ::backdropSources,
        themeColor = { themeColor },
        transform = null,
        shape = { out -> fillBounds(contactPill, out) },
        sameParent = false,
        tintMultiplier = DM_TINT_MULT,
    )

    private val actionsDrawable = CapsuleDrawable(
        bar = actionsPill,
        sources = ::backdropSources,
        themeColor = { themeColor },
        transform = null,
        shape = { out -> fillBounds(actionsPill, out) },
        sameParent = false,
        tintMultiplier = DM_TINT_MULT,
    )

    private var observer: ViewTreeObserver? = null

    private val preDraw = ViewTreeObserver.OnPreDrawListener {
        safe("dm glass frame") { onPreDraw() }
        true
    }

    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) {
            safe("dm glass teardown") { uninstall() }
        }
    }

    private fun createPillView() = View(header.context).apply {
        isClickable = false
        isFocusable = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        visibility = View.GONE
    }

    private fun fillBounds(v: View, out: RectF): Boolean {
        if (v.width <= 0 || v.height <= 0) return false
        out.set(0f, 0f, v.width.toFloat(), v.height.toFloat())
        return true
    }

    private fun backdropSources(): List<View> {
        srcList.clear()
        val ml = messageListRef?.get()?.takeIf { it.isAttachedToWindow && it.visibility == View.VISIBLE }
        if (ml != null) srcList += ml
        return srcList
    }

    private fun install() {
        installed[header] = this
        backPill.background = backDrawable
        contactPill.background = contactDrawable
        actionsPill.background = actionsDrawable

        overlay.addView(progTop, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dpx(110f), Gravity.TOP))
        overlay.addView(backPill, FrameLayout.LayoutParams(dpx(44f), dpx(44f), Gravity.TOP or Gravity.START))
        overlay.addView(contactPill, FrameLayout.LayoutParams(dpx(120f), dpx(44f), Gravity.TOP or Gravity.START))
        overlay.addView(actionsPill, FrameLayout.LayoutParams(dpx(44f), dpx(44f), Gravity.TOP or Gravity.START))

        // Insert behind the header's own interactive icons while sitting above messages.
        val insertIndex = findOverlayInsertIndex()
        val elev = (header.elevation - 1f).coerceAtLeast(1f)
        overlay.elevation = elev
        if (header.elevation <= elev) {
            header.elevation = elev + 4f
        }
        host.addView(
            overlay,
            insertIndex,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        host.clipChildren = false
        header.clipChildren = false
        attachTouchGuard()
        observer = header.viewTreeObserver.also { it.addOnPreDrawListener(preDraw) }
        header.addOnAttachStateChangeListener(attachListener)
        GlassLog.i("DM glass installed on ${header.width}x${header.height} (host=${Ig.nameOf(host)})")
    }

    private fun findOverlayInsertIndex(): Int {
        var cur: View? = header
        while (cur != null && cur.parent !== host) {
            cur = cur.parent as? View
        }
        val idx = if (cur != null) host.indexOfChild(cur) else -1
        return if (idx >= 0) idx else host.childCount
    }

    private fun uninstall() {
        if (installed.remove(header) !== this) return
        observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(preDraw)
        header.removeOnAttachStateChangeListener(attachListener)
        // Must NOT removeView() synchronously inside ViewGroup.dispatchDetachedFromWindow():
        // shifting sibling indices corrupts Compose AndroidViewHolder detach order.
        val toRemove = overlay
        Handler(Looper.getMainLooper()).post {
            safe("removing dm glass overlay") {
                (toRemove.parent as? ViewGroup)?.removeView(toRemove)
            }
        }
        GlassLog.i("DM glass removed")
    }

    private fun onPreDraw() {
        if (!WindowWatcher.enabled) {
            uninstall()
            return
        }
        themeColor = Theme.backgroundColor(header)

        // Locate message_list (or refresh container) dynamically inside the same window.
        val ml = messageListRef?.get()?.takeIf { it.isAttachedToWindow }
            ?: (Ig.find(host, "message_list_refresh_container") ?: Ig.find(host, "message_list"))
                ?.also { messageListRef = WeakReference(it) }

        if (GlassParams.DM_HEADER_GLASS && header.isShown && header.width > 0 && header.height > 0) {
            overlay.visibility = View.VISIBLE
            keepTransparent(header)
            (header.parent as? View)?.let { p ->
                if (p !== host && p.height in 1..dpx(130f)) keepTransparent(p)
            }
            syncHeaderPills()
            if (GlassParams.DM_PROGRESSIVE_BLUR) {
                progTop.visibility = View.VISIBLE
                progTop.strength = 1f
                if (computeBoundsInHost(header, rect)) {
                    val wantH = (rect.bottom + dpx(44f)).coerceAtLeast(dpx(96f))
                    val lp = progTop.layoutParams
                    if (lp.height != wantH) {
                        lp.height = wantH
                        progTop.layoutParams = lp
                    }
                }
            } else {
                progTop.visibility = View.GONE
            }
            backDrawable.updateBackdrop()
            contactDrawable.updateBackdrop()
            actionsDrawable.updateBackdrop()
        } else {
            overlay.visibility = View.GONE
        }

        if (GlassParams.DM_COMPOSER_GLASS) {
            syncComposer()
        }

        if (GlassParams.DM_BUBBLES) {
            val listGroup = (Ig.find(host, "message_list") as? ViewGroup)
                ?.takeIf { it.isAttachedToWindow }
            if (listGroup != null) {
                attachBubblePolisher(listGroup)
            }
        }
    }

    private fun syncHeaderPills() {
        if (!computeBoundsInHost(header, rect)) return
        val pillH = dpx(44f).coerceAtMost((rect.height() - dpx(4f)).coerceAtLeast(dpx(36f)))
        val pillTop = (rect.centerY() - pillH / 2).coerceAtLeast(0)

        // 1. Back circular pill (<)
        val backBtn = Ig.find(header, "header_left_button")
        var backRight = rect.left + dpx(8f)
        if (backBtn != null && backBtn.visibility == View.VISIBLE && computeBoundsInHost(backBtn, rect2)) {
            val bx = (rect2.centerX() - pillH / 2).coerceAtLeast(dpx(10f))
            backPill.visibility = View.VISIBLE
            setBounds(backPill, bx, pillTop, pillH, pillH)
            backRight = bx + pillH
        } else {
            backPill.visibility = View.GONE
        }

        // 2. Right actions pill (true union of visible children so icons never overflow)
        var actionLeft = rect.right - dpx(10f)
        val rightContainer = Ig.find(header, "header_right_buttons") as? ViewGroup
        val hasRight = rightContainer != null && rightContainer.visibility == View.VISIBLE &&
            (computeVisibleChildrenUnion(rightContainer, rect2) ||
                (rightContainer.width > 8 && computeBoundsInHost(rightContainer, rect2)))
        if (hasRight) {
            val padEdge = dpx(4f)
            val aw = (rect2.width() + dpx(12f)).coerceIn(pillH, (host.width - dpx(12f)).coerceAtLeast(pillH))
            var ax = (rect2.exactCenterX() - aw * 0.5f).toInt()
            if (ax > rect2.left - padEdge) ax = rect2.left - padEdge
            if (ax + aw < rect2.right + padEdge) {
                val maxR = host.width - dpx(6f)
                val shift = (rect2.right + padEdge) - (ax + aw)
                if (ax + aw + shift <= maxR) ax += shift
            }
            ax = ax.coerceIn(rect.left, (host.width - aw - dpx(6f)).coerceAtLeast(rect.left))
            actionsPill.visibility = View.VISIBLE
            setBounds(actionsPill, ax, pillTop, aw, pillH)
            actionLeft = ax - dpx(8f)
        } else {
            actionsPill.visibility = View.GONE
        }

        // 3. Contact capsule hugging avatar + name (+ blue tick / spans) + subtitle
        val avatar = Ig.find(header, "header_avatar_view") ?: Ig.find(header, "header_avatar")
        val titleTv = Ig.find(header, "header_title") as? TextView
        val subtitleTv = Ig.find(header, "header_subtitle") as? TextView
        if (avatar != null && titleTv != null && computeBoundsInHost(avatar, rect2)) {
            val left = maxOf(backRight + dpx(8f), rect2.left - dpx(5f))
            val trailingPad = dpx(14f)
            val minW = dpx(92f)
            val maxRight = maxOf(left + minW, actionLeft)
            val nameLeft = if (computeBoundsInHost(titleTv, rectName)) rectName.left else rect2.right + dpx(8f)
            val maxTextPx = (maxRight - nameLeft - trailingPad).coerceAtLeast(dpx(44f))

            if (titleTv.maxWidth != maxTextPx) {
                titleTv.isSingleLine = true
                titleTv.ellipsize = TextUtils.TruncateAt.END
                titleTv.maxWidth = maxTextPx
            }
            if (subtitleTv != null && subtitleTv.maxWidth != maxTextPx) {
                subtitleTv.isSingleLine = true
                subtitleTv.ellipsize = TextUtils.TruncateAt.END
                subtitleTv.maxWidth = maxTextPx
            }

            var contentRight = nameLeft + ceil(measureLineWidth(titleTv)).toInt() + trailingPad
            val rowParent = titleTv.parent as? ViewGroup
            if (rowParent != null && rowParent !== header) {
                for (i in 0 until rowParent.childCount) {
                    val sib = rowParent.getChildAt(i) ?: continue
                    if (sib === titleTv || sib === subtitleTv || sib.visibility != View.VISIBLE || sib.width <= 0) continue
                    if (computeBoundsInHost(sib, rectSib)) {
                        contentRight = maxOf(contentRight, rectSib.right + trailingPad)
                    }
                }
            }
            if (subtitleTv != null && subtitleTv.visibility == View.VISIBLE) {
                val subLeft = if (computeBoundsInHost(subtitleTv, rectSib)) rectSib.left else nameLeft
                contentRight = maxOf(contentRight, subLeft + ceil(measureLineWidth(subtitleTv)).toInt() + trailingPad)
            }

            val right = contentRight.coerceIn(left + minW, maxRight)
            val w = right - left
            if (w > dpx(24f) && left < actionLeft) {
                contactPill.visibility = View.VISIBLE
                setBounds(contactPill, left, pillTop, w, pillH)
            } else {
                contactPill.visibility = View.GONE
            }
        } else {
            contactPill.visibility = View.GONE
        }
    }

    /** Prevents taps in empty header space outside the compact contact capsule from opening the profile. */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachTouchGuard() {
        val target = Ig.find(header, "header_title_subtitle_container") ?: header
        target.setOnTouchListener { _, ev ->
            if (!GlassParams.DM_HEADER_GLASS || contactPill.visibility != View.VISIBLE || contactPill.width <= 0) {
                touchGuardBlocked = false
                return@setOnTouchListener false
            }
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    contactPill.getLocationOnScreen(pillLoc)
                    touchGuardBlocked = ev.rawX < pillLoc[0] || ev.rawX > pillLoc[0] + contactPill.width
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val was = touchGuardBlocked
                    touchGuardBlocked = false
                    return@setOnTouchListener was
                }
            }
            touchGuardBlocked
        }
    }

    private fun syncComposer() {
        val container = Ig.find(host, "row_thread_composer_container")
            ?: Ig.find(host, "composer_container")
            ?: return
        val pillTarget = Ig.find(container, "row_thread_composer_textarea_container")
            ?: Ig.find(container, "composer_content_container")
            ?: container

        keepTransparent(Ig.find(host, "composer_divider"))
        if (pillTarget !== container) {
            keepTransparent(container)
        }
        keepTransparent(Ig.find(host, "row_thread_composer_bottom_container"))

        if (composerAttachedRef?.get() !== pillTarget) {
            composerAttachedRef = WeakReference(pillTarget)
            val drawable = CapsuleDrawable(
                bar = pillTarget,
                sources = ::backdropSources,
                themeColor = { themeColor },
                transform = null,
                shape = { out -> fillBounds(pillTarget, out) },
                sameParent = false,
                tintMultiplier = DM_TINT_MULT,
            )
            composerDrawable = drawable
            pillTarget.background = drawable
        } else if (pillTarget.background !== composerDrawable && composerDrawable != null) {
            pillTarget.background = composerDrawable
        }
        composerDrawable?.updateBackdrop()
    }

    private fun attachBubblePolisher(list: ViewGroup) {
        val count = list.childCount
        if (count <= 0) return
        val sig = count * 31 + System.identityHashCode(list.getChildAt(0)) * 17 +
            System.identityHashCode(list.getChildAt(count - 1))
        if (sig == lastBubbleSig) return
        lastBubbleSig = sig
        val radius = dp(20f)
        for (i in 0 until count) {
            polishBubbleRow(list.getChildAt(i), radius)
        }
    }

    private fun polishBubbleRow(row: View?, radiusPx: Float) {
        if (row == null) return
        val bubble = Ig.find(row, "direct_text_message_text_view")
            ?: Ig.find(row, "direct_text_message_text_parent")
            ?: return
        val bg = bubble.background
        if (bg is GradientDrawable) {
            // Preserve Instagram's DM theme color/gradient — only refine corner radius!
            bg.mutate()
            bg.cornerRadius = radiusPx
        }
    }

    private fun computeBoundsInHost(view: View, out: Rect): Boolean {
        if (view.width <= 0 || view.height <= 0) return false
        return try {
            view.getLocationInWindow(pillLoc)
            host.getLocationInWindow(headerLoc)
            val l = pillLoc[0] - headerLoc[0]
            val t = pillLoc[1] - headerLoc[1]
            out.set(l, t, l + view.width, t + view.height)
            out.width() > 0 && out.height() > 0
        } catch (_: Throwable) {
            false
        }
    }

    private fun computeVisibleChildrenUnion(group: ViewGroup, out: Rect): Boolean {
        var any = false
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i) ?: continue
            if (child.visibility != View.VISIBLE || child.width <= 0 || child.height <= 0) continue
            if (!computeBoundsInHost(child, rectSib)) continue
            if (!any) {
                out.set(rectSib)
                any = true
            } else {
                out.union(rectSib)
            }
        }
        return any
    }

    private fun measureLineWidth(tv: TextView): Float {
        val textW = try {
            val layout = tv.layout
            if (layout != null && layout.lineCount > 0) {
                layout.getLineWidth(0)
            } else {
                val cs = tv.text
                if (cs.isNullOrEmpty()) 0f
                else if (cs is Spanned) {
                    var w = Layout.getDesiredWidth(cs, tv.paint)
                    if (w <= 0f) {
                        val spans = cs.getSpans(0, cs.length, ReplacementSpan::class.java)
                        for (sp in spans) {
                            w += sp.getSize(tv.paint, cs, cs.getSpanStart(sp), cs.getSpanEnd(sp), null)
                        }
                    }
                    w
                } else {
                    tv.paint.measureText(cs, 0, cs.length)
                }
            }
        } catch (_: Throwable) {
            0f
        }
        val pad = tv.compoundPaddingLeft + tv.compoundPaddingRight
        var drawW = 0
        for (d in tv.compoundDrawablesRelative) {
            if (d != null) {
                val dw = if (d.bounds.width() > 0) d.bounds.width() else d.intrinsicWidth
                if (dw > 0) drawW += dw + tv.compoundDrawablePadding
            }
        }
        return textW + maxOf(pad, drawW)
    }

    private fun keepTransparent(view: View?) {
        if (view == null) return
        val bg = view.background
        if (bg == null || bg is ColorDrawable && bg.color == Color.TRANSPARENT) return
        view.setBackgroundColor(Color.TRANSPARENT)
    }

    private fun setBounds(v: View, left: Int, top: Int, w: Int, h: Int) {
        val lp = v.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lp.leftMargin != left || lp.topMargin != top || lp.width != w || lp.height != h) {
            lp.gravity = Gravity.TOP or Gravity.START
            lp.leftMargin = left
            lp.topMargin = top
            lp.width = w
            lp.height = h
            v.layoutParams = lp
        }
    }

    companion object {
        private const val DM_TINT_MULT = 0.72f
        private val installed = WeakHashMap<View, DmGlass>()

        fun scan(decor: View) {
            if (!GlassParams.DM_HEADER_GLASS && !GlassParams.DM_COMPOSER_GLASS && !GlassParams.DM_BUBBLES) return
            val header = Ig.find(decor, "direct_thread_header") as? ViewGroup ?: return
            if (installed.containsKey(header) || !header.isShown || header.width <= 0) return
            val host = findSharedOverlayFrame(header) ?: return
            DmGlass(header, host).install()
        }

        private fun isComposeNode(view: View): Boolean {
            val n = view.javaClass.name
            return n.contains("ComposeView") || n.contains("AndroidViewHolder") || n.contains("AndroidComposeView")
        }

        private fun findSharedOverlayFrame(start: View): FrameLayout? {
            var best: FrameLayout? = null
            var cur = start.parent
            while (cur is ViewGroup) {
                if (cur is FrameLayout && !isComposeNode(cur) &&
                    cur.width >= start.resources.displayMetrics.widthPixels * 0.9f
                ) {
                    best = cur
                    if (Ig.find(cur, "message_list") != null || Ig.find(cur, "row_thread_composer_container") != null) {
                        return cur
                    }
                }
                cur = cur.parent
            }
            return best
        }
    }
}
