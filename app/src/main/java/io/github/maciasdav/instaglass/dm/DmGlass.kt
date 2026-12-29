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
 * Instagram Direct (DM) & Inbox iOS 26/27 Liquid Glass chrome:
 *
 *  - Handles BOTH Instagram's classic horizontal header (avatar beside name)
 *    AND Instagram 461+'s centered stacked header (avatar above name pill!).
 *  - Elevates the DIRECT child of [host] containing [header] above [overlay]
 *    so progressive blur & glass pills ALWAYS sit cleanly behind icons/text.
 *  - Uses exact button bounds (never draws over the top-left filter/sliders icon
 *    or clips vertically past the top of the window).
 *  - Applies CapsuleDrawable directly to the DM composer capsule (clearing any
 *    opaque inner wrapper background) AND to the DM Inbox search bar pill.
 *  - Defers overlay removal out of ViewGroup.dispatchDetachedFromWindow() to
 *    avoid Compose AndroidViewHolder detach crashes.
 */
internal class DmGlass private constructor(
    private val header: ViewGroup,
    private val host: FrameLayout,
    private val headerHostChild: View,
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
    private var loggedHierarchy = false
    private var touchGuardBlocked = false

    private val overlay = FrameLayout(header.context).apply {
        isClickable = false
        isFocusable = false
        clipChildren = true
        clipToPadding = false
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private val progTop = ProgressiveBlurView(
        header.context,
        sources = ::backdropSources,
        themeColor = { themeColor },
        bottomEdge = false,
        blurDp = 14f,
        tintIntensity = 0.56f,
    )

    private val backPill = createPillView()
    private val contactPill = createPillView()
    private val actionsPill = createPillView()

    private val backDrawable = createGlassDrawable(backPill)
    private val contactDrawable = createGlassDrawable(contactPill)
    private val actionsDrawable = createGlassDrawable(actionsPill)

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

    private fun createGlassDrawable(target: View) = CapsuleDrawable(
        bar = target,
        sources = ::backdropSources,
        themeColor = { themeColor },
        transform = null,
        shape = { out -> fillBounds(target, out) },
        sameParent = false,
        tintMultiplier = DM_TINT_MULT,
    )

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

        // Raise the DIRECT child of host containing header above overlay so
        // progTop and pills never cover the avatar, title, or icons!
        val idx = host.indexOfChild(headerHostChild).coerceAtLeast(0)
        val baseElev = headerHostChild.elevation.coerceAtLeast(0f)
        overlay.elevation = baseElev + 1f
        headerHostChild.elevation = baseElev + 6f
        header.elevation = header.elevation.coerceAtLeast(6f)

        host.addView(
            overlay,
            idx,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
        )
        host.clipChildren = false
        header.clipChildren = false
        attachTouchGuard()
        observer = header.viewTreeObserver.also { it.addOnPreDrawListener(preDraw) }
        header.addOnAttachStateChangeListener(attachListener)
        GlassLog.i("DM glass v1.2.0 installed on ${header.width}x${header.height} (childElev=${headerHostChild.elevation})")
    }

    private fun uninstall() {
        if (installed.remove(header) !== this) return
        observer?.takeIf { it.isAlive }?.removeOnPreDrawListener(preDraw)
        header.removeOnAttachStateChangeListener(attachListener)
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

        val ml = messageListRef?.get()?.takeIf { it.isAttachedToWindow }
            ?: (Ig.find(host, "message_list_refresh_container") ?: Ig.find(host, "message_list"))
                ?.also { messageListRef = WeakReference(it) }

        if (!loggedHierarchy && header.width > 0 && header.height > 0) {
            loggedHierarchy = true
            logHeaderSummary()
        }

        if (GlassParams.DM_HEADER_GLASS && header.isShown && header.width > 0 && header.height > 0) {
            overlay.visibility = View.VISIBLE
            keepTransparent(header)
            (header.parent as? View)?.let { p ->
                if (p !== host && p.height in 1..dpx(150f)) keepTransparent(p)
            }
            syncHeaderPills()
            if (GlassParams.DM_PROGRESSIVE_BLUR) {
                progTop.visibility = View.VISIBLE
                progTop.strength = 1f
                if (computeBoundsInHost(header, rect)) {
                    val wantH = (rect.bottom + dpx(44f)).coerceAtLeast(dpx(108f))
                    val lp = progTop.layoutParams
                    if (lp.height != wantH) {
                        lp.height = wantH
                        progTop.layoutParams = lp
                    }
                }
            } else {
                progTop.visibility = View.GONE
            }
            if (backPill.visibility == View.VISIBLE) backDrawable.updateBackdrop()
            if (contactPill.visibility == View.VISIBLE) contactDrawable.updateBackdrop()
            if (actionsPill.visibility == View.VISIBLE) actionsDrawable.updateBackdrop()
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

    private fun logHeaderSummary() {
        val sb = StringBuilder("DM hdr=${header.width}x${header.height} ")
        for (name in listOf(
            "header_left_button", "header_avatar_view", "header_avatar",
            "header_title", "header_subtitle", "header_title_subtitle_container",
            "header_right_buttons", "row_thread_composer_container",
            "row_thread_composer_textarea_container", "composer_container",
        )) {
            val v = Ig.find(host, name) ?: continue
            if (computeBoundsInHost(v, rect2)) {
                sb.append("$name=[${rect2.left},${rect2.top}-${rect2.right},${rect2.bottom} bg=${v.background?.javaClass?.simpleName}] ")
            }
        }
        GlassLog.i(sb.toString())
    }

    private fun syncHeaderPills() {
        if (!computeBoundsInHost(header, rect)) return

        // 1. Back circular pill (<): match header_left_button's ACTUAL size & center,
        //    strictly skipping anything overlapping x<20px edge or invisible.
        val backBtn = Ig.find(header, "header_left_button")
        var backRight = rect.left + dpx(8f)
        if (backBtn != null && backBtn.visibility == View.VISIBLE && computeBoundsInHost(backBtn, rect2) && rect2.left >= dpx(4f)) {
            val s = dpx(44f).coerceAtMost(maxOf(dpx(36f), rect2.height()))
            val bx = (rect2.centerX() - s / 2).coerceAtLeast(dpx(4f))
            val by = (rect2.centerY() - s / 2).coerceAtLeast(rect.top)
            backPill.visibility = View.VISIBLE
            setBounds(backPill, bx, by, s, s)
            clearOpaqueBackground(backBtn)
            backRight = bx + s
        } else {
            backPill.visibility = View.GONE
        }

        // 2. Right actions pill (true union of visible children inside header_right_buttons)
        var actionLeft = rect.right - dpx(10f)
        val rightContainer = Ig.find(header, "header_right_buttons") as? ViewGroup
        val hasRight = rightContainer != null && rightContainer.visibility == View.VISIBLE &&
            (computeVisibleChildrenUnion(rightContainer, rect2) ||
                (rightContainer.width > 8 && computeBoundsInHost(rightContainer, rect2)))
        if (hasRight) {
            val padEdge = dpx(4f)
            val ah = dpx(44f).coerceAtMost(maxOf(dpx(36f), rect2.height()))
            val aw = (rect2.width() + dpx(12f)).coerceIn(ah, (host.width - dpx(12f)).coerceAtLeast(ah))
            var ax = (rect2.exactCenterX() - aw * 0.5f).toInt()
            val ay = (rect2.centerY() - ah / 2).coerceAtLeast(rect.top)
            if (ax > rect2.left - padEdge) ax = rect2.left - padEdge
            if (ax + aw < rect2.right + padEdge) {
                val maxR = host.width - dpx(6f)
                val shift = (rect2.right + padEdge) - (ax + aw)
                if (ax + aw + shift <= maxR) ax += shift
            }
            ax = ax.coerceIn(rect.left, (host.width - aw - dpx(6f)).coerceAtLeast(rect.left))
            actionsPill.visibility = View.VISIBLE
            setBounds(actionsPill, ax, ay, aw, ah)
            clearOpaqueBackground(rightContainer)
            for (i in 0 until (rightContainer?.childCount ?: 0)) {
                clearOpaqueBackground(rightContainer?.getChildAt(i))
            }
            actionLeft = ax - dpx(8f)
        } else {
            actionsPill.visibility = View.GONE
        }

        // 3. Contact capsule: detect Instagram 461+'s centered STACKED avatar-above-pill
        //    vs classic horizontal avatar-beside-name!
        val avatar = Ig.find(header, "header_avatar_view") ?: Ig.find(header, "header_avatar")
        val titleTv = Ig.find(header, "header_title") as? TextView
        val subtitleTv = Ig.find(header, "header_subtitle") as? TextView
        val titleHolder = Ig.find(header, "header_title_subtitle_container")

        if (titleTv != null && computeBoundsInHost(titleTv, rectName)) {
            val hasAvatar = avatar != null && avatar.visibility == View.VISIBLE && computeBoundsInHost(avatar, rect2)
            val stacked = hasAvatar && rect2.bottom <= rectName.top + dpx(10f)

            if (stacked && titleHolder != null && computeBoundsInHost(titleHolder, rectSib)) {
                // Centered stacked layout (avatar floats cleanly above title pill, like IG 461 DISHEN >!)
                val w = (rectSib.width() + dpx(24f)).coerceIn(dpx(96f), (actionLeft - backRight - dpx(12f)).coerceAtLeast(dpx(96f)))
                val h = (rectSib.height() + dpx(10f)).coerceIn(dpx(36f), dpx(56f))
                val lx = (rectSib.exactCenterX() - w * 0.5f).toInt().coerceIn(backRight + dpx(6f), (actionLeft - w).coerceAtLeast(backRight + dpx(6f)))
                val ly = (rectSib.centerY() - h / 2).coerceAtLeast(rect.top)
                contactPill.visibility = View.VISIBLE
                setBounds(contactPill, lx, ly, w, h)
                clearOpaqueBackground(titleHolder)
            } else if (hasAvatar) {
                // Classic horizontal layout (avatar beside name inside one capsule)
                val pillH = dpx(44f).coerceAtMost(maxOf(dpx(36f), rect.height() - dpx(4f)))
                val pillTop = (rect.centerY() - pillH / 2).coerceAtLeast(rect.top)
                val left = maxOf(backRight + dpx(8f), rect2.left - dpx(5f))
                val trailingPad = dpx(14f)
                val minW = dpx(92f)
                val maxRight = maxOf(left + minW, actionLeft)
                val maxTextPx = (maxRight - rectName.left - trailingPad).coerceAtLeast(dpx(44f))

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

                var contentRight = rectName.left + ceil(measureLineWidth(titleTv)).toInt() + trailingPad
                if (subtitleTv != null && subtitleTv.visibility == View.VISIBLE && computeBoundsInHost(subtitleTv, rectSib)) {
                    contentRight = maxOf(contentRight, rectSib.left + ceil(measureLineWidth(subtitleTv)).toInt() + trailingPad)
                }
                val right = contentRight.coerceIn(left + minW, maxRight)
                val w = right - left
                if (w > dpx(24f) && left < actionLeft) {
                    contactPill.visibility = View.VISIBLE
                    setBounds(contactPill, left, pillTop, w, pillH)
                    clearOpaqueBackground(titleHolder)
                } else {
                    contactPill.visibility = View.GONE
                }
            } else {
                contactPill.visibility = View.GONE
            }
        } else {
            contactPill.visibility = View.GONE
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachTouchGuard() {
        val target = Ig.find(header, "header_title_subtitle_container") ?: return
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
        val candidate = Ig.find(container, "row_thread_composer_textarea_container")
            ?: Ig.find(container, "composer_content_container")
            ?: container

        keepTransparent(Ig.find(host, "composer_divider"))
        keepTransparent(Ig.find(host, "row_thread_composer_bottom_container"))
        if (candidate !== container) clearOpaqueBackground(container)

        // Pick the visible pill-shaped container (if Instagram paints its opaque gray
        // pill on an inner child of candidate, clear that child so our glass shows!).
        val pillTarget = if (candidate.width > 0 && candidate.height > 0) candidate else container
        if (pillTarget is ViewGroup) {
            for (i in 0 until pillTarget.childCount) {
                val c = pillTarget.getChildAt(i) ?: continue
                if (c !is TextView && c.width >= pillTarget.width * 0.85f && c.height in dpx(32f)..dpx(68f)) {
                    clearOpaqueBackground(c)
                }
            }
        }

        if (composerAttachedRef?.get() !== pillTarget) {
            composerAttachedRef = WeakReference(pillTarget)
            val drawable = CapsuleDrawable(
                bar = pillTarget,
                sources = ::backdropSources,
                themeColor = { themeColor },
                transform = null,
                shape = { out -> fillBounds(pillTarget, out) },
                sameParent = false,
                tintMultiplier = DM_COMPOSER_TINT_MULT,
            )
            composerDrawable = drawable
            pillTarget.background = drawable
            GlassLog.i("DM composer glass attached (${pillTarget.width}x${pillTarget.height}, id=${Ig.nameOf(pillTarget)})")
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

    private fun clearOpaqueBackground(view: View?) {
        if (view == null) return
        val bg = view.background ?: return
        if (bg is ColorDrawable && bg.color == Color.TRANSPARENT) return
        if (bg is CapsuleDrawable) return
        view.setBackgroundColor(Color.TRANSPARENT)
    }

    private fun keepTransparent(view: View?) = clearOpaqueBackground(view)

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
        private const val DM_TINT_MULT = 0.55f
        private const val DM_COMPOSER_TINT_MULT = 0.48f
        private val installed = WeakHashMap<View, DmGlass>()
        private val inboxSearchStyled = WeakHashMap<View, CapsuleDrawable>()

        fun scan(decor: View) {
            if (GlassParams.DM_HEADER_GLASS || GlassParams.DM_COMPOSER_GLASS || GlassParams.DM_BUBBLES) {
                val header = Ig.find(decor, "direct_thread_header") as? ViewGroup
                if (header != null && !installed.containsKey(header) && header.isShown && header.width > 0) {
                    findSharedOverlayFrame(header)?.let { (host, directChild) ->
                        DmGlass(header, host, directChild).install()
                    }
                }
            }
            // DM Inbox ("chat page") search bar glass pill + scrim cleanup
            if (GlassParams.FEED_HEADER_GLASS || GlassParams.DM_HEADER_GLASS) {
                styleInboxSearch(decor)
            }
        }

        private fun styleInboxSearch(decor: View) {
            Ig.find(decor, "direct_inbox_floating_nav_scrim")?.let { scrim ->
                if (scrim.visibility == View.VISIBLE) scrim.visibility = View.GONE
            }
            val search = Ig.find(decor, "direct_search_bar_container") ?: return
            if (!search.isShown || search.width <= 0 || search.height <= 0) return
            val existing = inboxSearchStyled[search]
            if (existing != null) {
                if (search.background !== existing) search.background = existing
                existing.updateBackdrop()
                return
            }
            val host = search.rootView ?: return
            val drawable = CapsuleDrawable(
                bar = search,
                sources = {
                    val inboxList = Ig.find(host, "inbox_refreshable_thread_list_recyclerview")
                        ?: Ig.find(host, "message_list")
                    if (inboxList != null && inboxList.isAttachedToWindow && inboxList.visibility == View.VISIBLE) listOf(inboxList)
                    else emptyList()
                },
                themeColor = { Theme.backgroundColor(search) },
                transform = null,
                shape = { out ->
                    if (search.width <= 0 || search.height <= 0) false
                    else { out.set(0f, 0f, search.width.toFloat(), search.height.toFloat()); true }
                },
                sameParent = false,
                tintMultiplier = 0.55f,
            )
            inboxSearchStyled[search] = drawable
            search.background = drawable
            drawable.updateBackdrop()
            GlassLog.i("DM inbox search glass pill attached (${search.width}x${search.height})")
        }

        private fun isComposeNode(view: View): Boolean {
            val n = view.javaClass.name
            return n.contains("ComposeView") || n.contains("AndroidViewHolder") || n.contains("AndroidComposeView")
        }

        private fun findSharedOverlayFrame(start: View): Pair<FrameLayout, View>? {
            var best: Pair<FrameLayout, View>? = null
            var cur: View? = start
            var parent = start.parent
            while (parent is ViewGroup) {
                if (parent is FrameLayout && !isComposeNode(parent) &&
                    parent.width >= start.resources.displayMetrics.widthPixels * 0.9f
                ) {
                    val pair = parent to (cur ?: start)
                    best = pair
                    if (Ig.find(parent, "message_list") != null || Ig.find(parent, "row_thread_composer_container") != null) {
                        return pair
                    }
                }
                cur = parent
                parent = parent.parent
            }
            return best
        }
    }
}
