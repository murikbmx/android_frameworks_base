/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.lineage.sidebar

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import com.android.systemui.res.R

/** An app of the sidebar or of the app picker; a [themed] icon already has its final shape. */
data class SidebarApp(
    val component: ComponentName,
    val label: CharSequence,
    val icon: Drawable,
    val themed: Boolean = false,
)

/**
 * Overlay holding the sidebar panel. The window is only a narrow strip along the left edge, with
 * no scrim, so opening and closing never changes anything over the rest of the screen; a touch
 * outside it closes the panel. It is widened to full screen only while the app picker is open.
 */
@SuppressLint("ViewConstructor")
class SidebarPanelView(
    context: Context,
    private val callbacks: Callbacks,
) : FrameLayout(context) {

    interface Callbacks {
        fun onLaunch(app: SidebarApp)

        fun onAppsChanged(apps: List<ComponentName>)

        /** Asks for all launchable apps; [onLoaded] runs on the main thread. */
        fun loadAllApps(onLoaded: (List<SidebarApp>) -> Unit)

        fun onClosed()

        /** The picker needs the whole screen; the panel alone only a strip at the edge. */
        fun onFullscreenChanged(fullscreen: Boolean)
    }

    private val density = resources.displayMetrics.density
    private fun dp(v: Number) = (v.toFloat() * density).toInt()

    private val itemSize = dp(52)
    private val itemGap = dp(10)
    private val panelPadding = dp(10)
    private val panelRadius = dp(26).toFloat()
    private val menuRadius = dp(18).toFloat()

    private var apps: List<SidebarApp> = emptyList()
    private var handleCenterY = 0
    private var closing = false

    private val list =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }

    private val scroll =
        ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
            isVerticalFadingEdgeEnabled = true
            setFadingEdgeLength(dp(14))
            addView(list)
        }

    private val addButton =
        ImageView(context).apply {
            setImageDrawable(PlusDrawable(Color.WHITE, density))
            scaleType = ImageView.ScaleType.CENTER
            background =
                GradientDrawable().apply {
                    cornerRadius = dp(16).toFloat()
                    setColor(Color.argb(36, 255, 255, 255))
                }
            contentDescription = context.getString(R.string.sidebar_add_app)
            setOnClickListener { showPicker() }
        }

    private val panel =
        LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(panelPadding, panelPadding, panelPadding, panelPadding)
            background = solidBackground()
            elevation = dp(8).toFloat()
            addView(scroll, LinearLayout.LayoutParams(itemSize, 0))
            addView(
                addButton,
                LinearLayout.LayoutParams(itemSize, itemSize).apply { topMargin = itemGap },
            )
            isClickable = true
        }

    private var picker: View? = null

    // Back gesture while the picker is open (the window is focusable only then).
    private val pickerBackCallback = OnBackInvokedCallback { hidePicker() }

    init {
        // Hidden until the apps are loaded and the panel is positioned, to avoid a flash of an
        // empty, unpositioned panel.
        alpha = 0f
        setOnClickListener { close() }
        addView(panel, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            close()
            return true
        }
        return super.onTouchEvent(event)
    }

    /**
     * Blurs what is behind [target], like the app drawer, with a translucent tint on top. Needs
     * [target] attached; without cross-window blur (e.g. battery saver) the solid tint stays.
     */
    private fun blurBehind(target: View, radius: Float) {
        // Children get their attach info after the parent's onAttachedToWindow, so fall back to
        // this view's root, which is the same window for the panel.
        val root = target.viewRootImpl ?: viewRootImpl ?: return
        val wm = context.getSystemService(WindowManager::class.java) ?: return
        if (!wm.isCrossWindowBlurEnabled) return
        // A shadow would show through the translucent tint
        target.elevation = 0f
        target.background =
            root.createBackgroundBlurDrawable().apply {
                setBlurRadius(dp(36))
                setCornerRadius(radius)
                setColor(BLUR_TINT)
            }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        blurBehind(panel, panelRadius)
    }

    private fun blurAvailable() =
        context.getSystemService(WindowManager::class.java)?.isCrossWindowBlurEnabled == true

    private fun solidBackground() =
        GradientDrawable().apply {
            cornerRadius = panelRadius
            setColor(Color.argb(205, 38, 44, 47))
        }


    /** Shows the panel next to the handle whose centre is at [centerY]. */
    fun show(apps: List<SidebarApp>, centerY: Int) {
        handleCenterY = centerY
        setApps(apps)
        panel.translationX = -dp(100).toFloat()
        // Start once the panel has been laid out at its final place.
        viewTreeObserver.addOnPreDrawListener(
            object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    viewTreeObserver.removeOnPreDrawListener(this)
                    animate().alpha(1f).setDuration(180).start()
                    panel.animate()
                        .translationX(0f)
                        .setInterpolator(DecelerateInterpolator(2.2f))
                        .setDuration(280)
                        .start()
                    return true
                }
            }
        )
        invalidate()
    }

    /** Replaces the icons once the apps were loaded again, if the panel still shows the same apps. */
    fun updateIcons(newApps: List<SidebarApp>) {
        if (closing || itemMenu != null) return
        if (newApps.map { it.component } == apps.map { it.component }) setApps(newApps)
    }

    private fun setApps(newApps: List<SidebarApp>) {
        apps = newApps
        list.removeAllViews()
        apps.forEachIndexed { index, app ->
            list.addView(
                appIcon(app, index),
                LinearLayout.LayoutParams(itemSize, itemSize).apply {
                    if (index > 0) topMargin = itemGap
                },
            )
        }
        addButton.visibility = if (apps.size < SidebarSettings.MAX_APPS) VISIBLE else GONE
        val visible = apps.size.coerceAtMost(SidebarSettings.VISIBLE_APPS)
        val scrollHeight = if (visible == 0) 0 else visible * itemSize + (visible - 1) * itemGap
        (scroll.layoutParams as LinearLayout.LayoutParams).height = scrollHeight
        (addButton.layoutParams as LinearLayout.LayoutParams).topMargin =
            if (visible == 0) 0 else itemGap
        scroll.requestLayout()
        positionPanel(scrollHeight)
    }

    private fun positionPanel(scrollHeight: Int) {
        val addHeight = if (addButton.visibility == VISIBLE) itemSize + itemGap else 0
        val panelHeight = scrollHeight + addHeight + panelPadding * 2
        val screenHeight = resources.displayMetrics.heightPixels
        val margin = dp(48)
        val top =
            (handleCenterY - panelHeight / 2).coerceIn(
                margin,
                (screenHeight - margin - panelHeight).coerceAtLeast(margin),
            )
        (panel.layoutParams as LayoutParams).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = dp(10)
            topMargin = top
        }
        panel.requestLayout()
    }

    private fun appIcon(app: SidebarApp, index: Int): View =
        ImageView(context).apply {
            setImageDrawable(app.icon)
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = app.label
            if (!app.themed) {
                outlineProvider = RoundOutline(dp(16).toFloat())
                clipToOutline = true
            }
            setOnClickListener {
                callbacks.onLaunch(app)
                close()
            }
            setOnLongClickListener { anchor ->
                showItemMenu(anchor, index)
                true
            }
        }

    private var itemMenu: PopupWindow? = null

    /** Compact menu next to the icon: "Remove" and up/down arrows. */
    private fun showItemMenu(anchor: View, index: Int) {
        itemMenu?.dismiss()
        val themed = ContextThemeWrapper(context, android.R.style.Theme_DeviceDefault)
        val ripple =
            themed.obtainStyledAttributes(intArrayOf(android.R.attr.selectableItemBackground)).run {
                try {
                    getResourceId(0, 0)
                } finally {
                    recycle()
                }
            }
        lateinit var popup: PopupWindow
        fun change(action: (MutableList<SidebarApp>) -> Unit) {
            popup.dismiss()
            val updated = apps.toMutableList().also(action)
            setApps(updated)
            callbacks.onAppsChanged(updated.map { it.component })
        }
        val remove =
            TextView(themed).apply {
                text = context.getString(R.string.sidebar_remove_app)
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER
                maxLines = 1
                setPadding(0, dp(10), 0, dp(10))
                if (ripple != 0) setBackgroundResource(ripple)
                setOnClickListener { change { it.removeAt(index) } }
            }
        fun arrow(up: Boolean, enabled: Boolean) =
            ImageView(themed).apply {
                setImageDrawable(ArrowDrawable(Color.WHITE, density, up))
                scaleType = ImageView.ScaleType.CENTER
                contentDescription =
                    context.getString(
                        if (up) R.string.sidebar_move_up else R.string.sidebar_move_down
                    )
                isEnabled = enabled
                alpha = if (enabled) 1f else 0.3f
                if (ripple != 0) setBackgroundResource(ripple)
                setOnClickListener {
                    change { list ->
                        list.add(if (up) index - 1 else index + 1, list.removeAt(index))
                    }
                }
            }
        val arrows =
            LinearLayout(themed).apply {
                orientation = LinearLayout.HORIZONTAL
                addView(arrow(true, index > 0), LinearLayout.LayoutParams(0, dp(36), 1f))
                addView(
                    arrow(false, index < apps.size - 1),
                    LinearLayout.LayoutParams(0, dp(36), 1f),
                )
            }
        val content =
            LinearLayout(themed).apply {
                orientation = LinearLayout.VERTICAL
                background =
                    GradientDrawable().apply {
                        cornerRadius = menuRadius
                        setColor(Color.argb(240, 38, 44, 47))
                    }
                setPadding(dp(2), dp(4), dp(2), dp(4))
                // Same width as the panel
                val width = itemSize + panelPadding * 2 - dp(4)
                addView(remove, LinearLayout.LayoutParams(width, LayoutParams.WRAP_CONTENT))
                addView(arrows, LinearLayout.LayoutParams(width, LayoutParams.WRAP_CONTENT))
            }
        content.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED)
        popup =
            PopupWindow(content, LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, true).apply {
                elevation = if (blurAvailable()) 0f else dp(8).toFloat()
                isOutsideTouchable = true
                setOnDismissListener { if (itemMenu === this) itemMenu = null }
            }
        itemMenu = popup
        // To the right of the panel, centred on the icon
        popup.showAsDropDown(
            anchor,
            anchor.width + panelPadding + dp(8),
            -(anchor.height + content.measuredHeight) / 2,
        )
        blurBehind(content, menuRadius)
    }

    private fun showPicker() {
        if (picker != null) return
        val title =
            TextView(context).apply {
                text = context.getString(R.string.sidebar_add_app)
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
                setPadding(dp(24), dp(20), dp(8), dp(12))
            }
        val closeButton =
            ImageView(context).apply {
                setImageDrawable(CloseDrawable(Color.WHITE, density))
                scaleType = ImageView.ScaleType.CENTER
                background =
                    GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(Color.argb(36, 255, 255, 255))
                    }
                contentDescription = context.getString(android.R.string.cancel)
                setOnClickListener { hidePicker() }
            }
        val header =
            LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(title, LinearLayout.LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
                addView(
                    closeButton,
                    LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                        topMargin = dp(8)
                        marginEnd = dp(16)
                    },
                )
            }
        val grid =
            GridLayout(context).apply {
                columnCount = 4
                setPadding(dp(12), 0, dp(12), dp(16))
            }
        val card =
            LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                background = solidBackground()
                elevation = dp(12).toFloat()
                isClickable = true
                addView(header)
                addView(
                    ScrollView(context).apply {
                        isVerticalScrollBarEnabled = false
                        addView(grid)
                    },
                    LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f),
                )
            }
        val screenHeight = resources.displayMetrics.heightPixels
        addView(
            card,
            LayoutParams(LayoutParams.MATCH_PARENT, (screenHeight * 0.7f).toInt()).apply {
                gravity = Gravity.CENTER
                leftMargin = dp(16)
                rightMargin = dp(16)
            },
        )
        picker = card
        blurBehind(card, panelRadius)
        callbacks.onFullscreenChanged(true)
        findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT,
            pickerBackCallback,
        )
        panel.animate().alpha(0f).setDuration(150).start()
        card.alpha = 0f
        card.scaleX = 0.94f
        card.scaleY = 0.94f
        card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220).start()

        callbacks.loadAllApps { all ->
            val present = apps.map { it.component }.toSet()
            val cellWidth = (resources.displayMetrics.widthPixels - dp(32) - dp(24)) / 4
            all.filter { it.component !in present }
                .forEach { app ->
                    val cell =
                        LinearLayout(context).apply {
                            orientation = LinearLayout.VERTICAL
                            gravity = Gravity.CENTER_HORIZONTAL
                            setPadding(dp(4), dp(10), dp(4), dp(10))
                            addView(
                                ImageView(context).apply { setImageDrawable(app.icon) },
                                LinearLayout.LayoutParams(dp(48), dp(48)),
                            )
                            addView(
                                TextView(context).apply {
                                    text = app.label
                                    setTextColor(Color.WHITE)
                                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                                    maxLines = 1
                                    ellipsize = TextUtils.TruncateAt.END
                                    gravity = Gravity.CENTER
                                    setPadding(0, dp(6), 0, 0)
                                }
                            )
                            setOnClickListener {
                                val updated = (apps + app).take(SidebarSettings.MAX_APPS)
                                callbacks.onAppsChanged(updated.map { it.component })
                                hidePicker()
                                setApps(updated)
                            }
                        }
                    grid.addView(cell, GridLayout.LayoutParams().apply { width = cellWidth })
                }
        }
    }

    private fun hidePicker() {
        val card = picker ?: return
        picker = null
        findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(pickerBackCallback)
        removeView(card)
        callbacks.onFullscreenChanged(false)
        panel.animate().alpha(1f).setDuration(150).start()
    }

    fun close() {
        itemMenu?.dismiss()
        if (closing) return
        if (picker != null) {
            hidePicker()
            return
        }
        closing = true
        panel.animate()
            .translationX(-(panel.width + dp(20)).toFloat())
            .setInterpolator(DecelerateInterpolator())
            .setDuration(200)
            .withEndAction { callbacks.onClosed() }
            .start()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) {
            if (event.action == KeyEvent.ACTION_UP) close()
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private class RoundOutline(private val radius: Float) : ViewOutlineProvider() {
        override fun getOutline(view: View, outline: Outline) {
            outline.setRoundRect(0, 0, view.width, view.height, radius)
        }
    }

    /** A "+" drawn with two rounded strokes. */
    private class PlusDrawable(color: Int, density: Float) : Drawable() {
        private val size = (24 * density).toInt()
        private val paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                strokeWidth = 2.4f * density
                strokeCap = Paint.Cap.ROUND
            }

        override fun draw(canvas: Canvas) {
            val b = bounds
            val cx = b.exactCenterX()
            val cy = b.exactCenterY()
            val half = size * 0.3f
            canvas.drawLine(cx - half, cy, cx + half, cy, paint)
            canvas.drawLine(cx, cy - half, cx, cy + half, paint)
        }

        override fun getIntrinsicWidth() = size

        override fun getIntrinsicHeight() = size

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    private companion object {
        /** Tint over the blur, as translucent as the app drawer scrim */
        val BLUR_TINT = Color.argb(150, 30, 34, 37)
    }

    /** An up or down arrow drawn with rounded strokes. */
    private class ArrowDrawable(color: Int, density: Float, private val up: Boolean) : Drawable() {
        private val size = (20 * density).toInt()
        private val paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                strokeWidth = 2.2f * density
                strokeCap = Paint.Cap.ROUND
            }

        override fun draw(canvas: Canvas) {
            val cx = bounds.exactCenterX()
            val cy = bounds.exactCenterY()
            val half = size * 0.32f
            val tip = if (up) cy - half else cy + half
            val tail = if (up) cy + half else cy - half
            val wing = if (up) tip + half * 0.75f else tip - half * 0.75f
            canvas.drawLine(cx, tail, cx, tip, paint)
            canvas.drawLine(cx - half * 0.75f, wing, cx, tip, paint)
            canvas.drawLine(cx + half * 0.75f, wing, cx, tip, paint)
        }

        override fun getIntrinsicWidth() = size

        override fun getIntrinsicHeight() = size

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    /** A "×" drawn with two rounded strokes. */
    private class CloseDrawable(color: Int, density: Float) : Drawable() {
        private val size = (20 * density).toInt()
        private val paint =
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                strokeWidth = 2.2f * density
                strokeCap = Paint.Cap.ROUND
            }

        override fun draw(canvas: Canvas) {
            val cx = bounds.exactCenterX()
            val cy = bounds.exactCenterY()
            val half = size * 0.3f
            canvas.drawLine(cx - half, cy - half, cx + half, cy + half, paint)
            canvas.drawLine(cx - half, cy + half, cx + half, cy - half, paint)
        }

        override fun getIntrinsicWidth() = size

        override fun getIntrinsicHeight() = size

        override fun setAlpha(alpha: Int) {
            paint.alpha = alpha
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            paint.colorFilter = colorFilter
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}

