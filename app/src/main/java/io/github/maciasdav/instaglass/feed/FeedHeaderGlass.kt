package io.github.maciasdav.instaglass.feed

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import io.github.maciasdav.instaglass.bar.ScrollBus
import io.github.maciasdav.instaglass.bar.WindowWatcher
import io.github.maciasdav.instaglass.core.GlassLog
import io.github.maciasdav.instaglass.core.Ig
import io.github.maciasdav.instaglass.core.safe
import io.github.maciasdav.instaglass.glass.ProgressiveBlurView
import io.github.maciasdav.instaglass.glass.Theme
import io.github.maciasdav.instaglass.settings.GlassParams
import java.util.WeakHashMap

/**
 * Scroll-driven iOS 26 progressive blur + legibility fade behind Instagram's
 * Home Feed top action bar (`main_feed_action_bar_container`) and DM Inbox
 * action bar (`direct_inbox_action_bar`).
 *
 * CRITICAL z-order detail: raises the direct child of [host] containing
 * [header] (not just [header] itself) above [blurBand], otherwise sibling
 * elevation causes [blurBand] to draw OVER the logo & icons and wash them out.
 */
internal class FeedHeaderGlass private constructor(
    private val header: View,
    private val host: FrameLayout,
    private val headerHostChild: View,
    private val label: String,
    private val tintIntensity: Float,
) {
    private val density = header.resources.displayMetrics.density
    private var themeColor = Theme.backgroundColor(header)
    private var scrollTotal = 0
    private val sources = ArrayList<View>(4)
    private val locH = IntArray(2)
    private val locRoot = IntArray(2)

    private val blurBand = ProgressiveBlurView(
        header.context,
        sources = ::feedSources,
        themeColor = { themeColor },
        bottomEdge = false,
        blurDp = 14f,
        tintIntensity = tintIntensity,
    ).apply {
        strength = 0f
    }

    private val scrollListener = ScrollBus.Listener { view, dy ->
        safe("$label header scroll") {
            if (!WindowWatcher.enabled || !GlassParams.FEED_HEADER_GLASS || !header.isShown) {
                blurBand.strength = 0f
                return@safe
            }
            if (!Ig.isAncestor(host, view) || Ig.isAncestor(headerHostChild, view)) return@safe
            themeColor = Theme.backgroundColor(header)
            scrollTotal = if (!view.canScrollVertically(-1)) 0 else (scrollTotal + dy).coerceAtLeast(0)
            val maxPx = 42f * density
            val s = (scrollTotal / maxPx).coerceIn(0f, 1f)
            blurBand.strength = s

            // Size band cleanly from top of host down slightly past header bottom.
            header.getLocationInWindow(locH)
            host.getLocationInWindow(locRoot)
            val bottomInHost = (locH[1] + header.height) - locRoot[1]
            val wantH = (bottomInHost + (26f * density).toInt()).coerceAtLeast((76f * density).toInt())
            if (blurBand.layoutParams.height != wantH) {
                blurBand.layoutParams.height = wantH
                blurBand.requestLayout()
            }
            if (s > 0.02f) {
                val bg = header.background
                if (bg != null && !(bg is ColorDrawable && bg.color == Color.TRANSPARENT)) {
                    header.setBackgroundColor(Color.TRANSPARENT)
                }
            }
        }
    }

    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) {
            safe("$label header teardown") { uninstall() }
        }
    }

    private fun install() {
        installed[header] = this
        // Elevate the DIRECT child of host holding header above blurBand so icons/logo
        // stay razor-sharp on top of the progressive fade!
        val idx = host.indexOfChild(headerHostChild).coerceAtLeast(0)
        val baseElev = headerHostChild.elevation.coerceAtLeast(0f)
        blurBand.elevation = baseElev + 1f
        headerHostChild.elevation = baseElev + 6f
        header.elevation = (header.elevation).coerceAtLeast(6f)

        header.getLocationInWindow(locH)
        host.getLocationInWindow(locRoot)
        val bottomInHost = (locH[1] + header.height) - locRoot[1]
        val initH = (bottomInHost + (26f * density).toInt()).coerceAtLeast((76f * density).toInt())

        host.addView(
            blurBand,
            idx,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, initH, Gravity.TOP),
        )
        ScrollBus.add(scrollListener)
        header.addOnAttachStateChangeListener(attachListener)
        GlassLog.i("$label header progressive blur installed (${header.width}x${header.height}, childElev=${headerHostChild.elevation})")
    }

    private fun feedSources(): List<View> {
        sources.clear()
        for (i in 0 until host.childCount) {
            val child = host.getChildAt(i) ?: continue
            if (child === blurBand || child === headerHostChild || Ig.isAncestor(child, header)) continue
            if (child.visibility == View.VISIBLE && child.width > 0 && child.height > header.height) {
                sources += child
            }
        }
        return sources
    }

    private fun uninstall() {
        if (installed.remove(header) !== this) return
        ScrollBus.remove(scrollListener)
        header.removeOnAttachStateChangeListener(attachListener)
        val toRemove = blurBand
        Handler(Looper.getMainLooper()).post {
            safe("removing $label blur band") {
                (toRemove.parent as? ViewGroup)?.removeView(toRemove)
            }
        }
    }

    companion object {
        private val installed = WeakHashMap<View, FeedHeaderGlass>()

        fun scan(decor: View) {
            if (!GlassParams.FEED_HEADER_GLASS) return
            attachIfFound(decor, "main_feed_action_bar_container", "feed", 0.68f)
                || attachIfFound(decor, "main_feed_action_bar", "feed", 0.68f)
            attachIfFound(decor, "direct_inbox_action_bar", "inbox", 0.56f)
        }

        private fun attachIfFound(decor: View, idName: String, label: String, tint: Float): Boolean {
            val header = Ig.find(decor, idName) ?: return false
            if (installed.containsKey(header) || !header.isShown || header.width <= 0 || header.height <= 0) return true
            var cur = header.parent
            while (cur is ViewGroup) {
                val n = cur.javaClass.name
                val isCompose = n.contains("ComposeView") || n.contains("AndroidViewHolder") || n.contains("AndroidComposeView")
                if (cur is FrameLayout && !isCompose && cur.height >= header.resources.displayMetrics.heightPixels * 0.6f) {
                    var directChild: View = header
                    while (directChild.parent !== cur && directChild.parent is View) {
                        directChild = directChild.parent as View
                    }
                    FeedHeaderGlass(header, cur, directChild, label, tint).install()
                    return true
                }
                cur = cur.parent
            }
            return false
        }
    }
}
