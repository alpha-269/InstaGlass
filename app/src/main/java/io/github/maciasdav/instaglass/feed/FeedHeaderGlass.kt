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
 * Scroll-driven iOS 26 progressive blur fade behind Instagram's Home Feed top
 * action bar (`main_feed_action_bar_container`). Dissolves in smoothly as you
 * scroll down and fades cleanly to 0.0 when back at the top.
 */
internal class FeedHeaderGlass private constructor(
    private val header: View,
    private val host: FrameLayout,
) {
    private val density = header.resources.displayMetrics.density
    private var themeColor = Theme.backgroundColor(header)
    private var scrollTotal = 0
    private val sources = ArrayList<View>(2)

    private val blurBand = ProgressiveBlurView(
        header.context,
        sources = ::feedSources,
        themeColor = { themeColor },
        bottomEdge = false,
        blurDp = 12f,
        tintIntensity = 0.42f,
    ).apply {
        strength = 0f
    }

    private val scrollListener = ScrollBus.Listener { view, dy ->
        safe("feed header scroll") {
            if (!WindowWatcher.enabled || !GlassParams.FEED_HEADER_GLASS || !header.isShown) {
                blurBand.strength = 0f
                return@safe
            }
            if (!Ig.isAncestor(host, view) || Ig.isAncestor(header, view)) return@safe
            themeColor = Theme.backgroundColor(header)
            scrollTotal = if (!view.canScrollVertically(-1)) 0 else (scrollTotal + dy).coerceAtLeast(0)
            val maxPx = 48f * density
            blurBand.strength = (scrollTotal / maxPx).coerceIn(0f, 1f)
            val wantH = (header.bottom + (28f * density).toInt()).coerceAtLeast((72f * density).toInt())
            if (blurBand.layoutParams.height != wantH) {
                blurBand.layoutParams.height = wantH
                blurBand.requestLayout()
            }
            val bg = header.background
            if (bg != null && !(bg is ColorDrawable && bg.color == Color.TRANSPARENT)) {
                header.setBackgroundColor(Color.TRANSPARENT)
            }
        }
    }

    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) {
            safe("feed header teardown") { uninstall() }
        }
    }

    private fun install() {
        installed[header] = this
        val idx = findInsertIndex()
        val elev = (header.elevation - 1f).coerceAtLeast(1f)
        blurBand.elevation = elev
        if (header.elevation <= elev) header.elevation = elev + 2f
        host.addView(
            blurBand,
            idx,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (header.height + (28f * density).toInt()).coerceAtLeast((72f * density).toInt()),
                Gravity.TOP,
            ),
        )
        ScrollBus.add(scrollListener)
        header.addOnAttachStateChangeListener(attachListener)
        GlassLog.i("Feed header progressive blur installed (${header.width}x${header.height})")
    }

    private fun findInsertIndex(): Int {
        var cur: View? = header
        while (cur != null && cur.parent !== host) cur = cur.parent as? View
        val idx = if (cur != null) host.indexOfChild(cur) else -1
        return if (idx >= 0) idx else host.childCount
    }

    private fun feedSources(): List<View> {
        sources.clear()
        for (i in 0 until host.childCount) {
            val child = host.getChildAt(i) ?: continue
            if (child === blurBand || child === header || Ig.isAncestor(child, header)) continue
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
        // Defer removal out of ViewGroup.dispatchDetachedFromWindow() to avoid
        // crashing sibling Compose AndroidViewHolder detach loops.
        val toRemove = blurBand
        Handler(Looper.getMainLooper()).post {
            safe("removing feed blur band") {
                (toRemove.parent as? ViewGroup)?.removeView(toRemove)
            }
        }
    }

    companion object {
        private val installed = WeakHashMap<View, FeedHeaderGlass>()

        fun scan(decor: View) {
            if (!GlassParams.FEED_HEADER_GLASS) return
            val header = Ig.find(decor, "main_feed_action_bar_container")
                ?: Ig.find(decor, "main_feed_action_bar")
                ?: return
            if (installed.containsKey(header) || !header.isShown || header.width <= 0 || header.height <= 0) return
            var cur = header.parent
            while (cur is ViewGroup) {
                val n = cur.javaClass.name
                val isCompose = n.contains("ComposeView") || n.contains("AndroidViewHolder") || n.contains("AndroidComposeView")
                if (cur is FrameLayout && !isCompose && cur.height >= header.resources.displayMetrics.heightPixels * 0.6f) {
                    FeedHeaderGlass(header, cur).install()
                    return
                }
                cur = cur.parent
            }
        }
    }
}
