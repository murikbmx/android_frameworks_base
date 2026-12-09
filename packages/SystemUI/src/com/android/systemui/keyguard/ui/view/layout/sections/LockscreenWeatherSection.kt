/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package com.android.systemui.keyguard.ui.view.layout.sections

import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.UserHandle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import androidx.constraintlayout.widget.ConstraintLayout
import androidx.constraintlayout.widget.ConstraintSet
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.android.systemui.dagger.qualifiers.Background
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.keyguard.domain.interactor.KeyguardInteractor
import com.android.systemui.keyguard.shared.model.KeyguardSection
import com.android.systemui.keyguard.ui.viewmodel.KeyguardClockViewModel
import com.android.systemui.keyguard.ui.viewmodel.KeyguardSmartspaceViewModel
import com.android.systemui.lifecycle.repeatWhenAttached
import com.android.systemui.plugins.keyguard.ui.clocks.ClockViewIds
import com.android.systemui.res.R
import com.android.systemui.shade.ShadeDisplayAware
import javax.inject.Inject
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.launch

/**
 * The weather of the Weather app (org.los.weather) on the lock screen. Next to the small clock:
 * the city, the icon with the temperature and the condition. With the large clock there is no
 * room beside it, so a single row "city icon temperature" goes on the date line, at its end.
 * Optionally a line with sunrise, sunset and the moon under the condition (small clock only).
 * Tap for the forecast.
 */
class LockscreenWeatherSection
@Inject
constructor(
    @ShadeDisplayAware private val context: Context,
    private val layoutInflater: LayoutInflater,
    @Main private val mainHandler: Handler,
    @Background private val bgHandler: Handler,
    private val keyguardInteractor: KeyguardInteractor,
    private val keyguardClockViewModel: KeyguardClockViewModel,
    private val keyguardSmartspaceViewModel: KeyguardSmartspaceViewModel,
) : KeyguardSection() {
    private var root: View? = null
    private var disposableHandle: DisposableHandle? = null
    private var hasWeather = false
    private var largeClock = false
    private var hasAstro = false

    private val observer =
        object : ContentObserver(bgHandler) {
            override fun onChange(selfChange: Boolean) = load()
        }

    override fun addViews(constraintLayout: ConstraintLayout) {
        val view = layoutInflater.inflate(R.layout.keyguard_weather_view, constraintLayout, false)
        view.findViewById<View>(R.id.keyguard_weather_content).setOnClickListener {
            val intent =
                Intent()
                    .setClassName(PACKAGE, "$PACKAGE.ForecastActivity")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            try {
                context.startActivityAsUser(intent, UserHandle.CURRENT)
            } catch (e: Exception) {
                Log.w(TAG, "can't open the forecast", e)
            }
        }
        constraintLayout.addView(view)
        root = view
    }

    override fun bindData(constraintLayout: ConstraintLayout) {
        val view = root ?: return
        disposableHandle?.dispose()
        disposableHandle =
            view.repeatWhenAttached {
                try {
                    context.contentResolver.registerContentObserver(URI, false, observer,
                        UserHandle.USER_ALL)
                } catch (e: SecurityException) {
                    Log.w(TAG, "can't observe the weather", e)
                }
                repeatOnLifecycle(Lifecycle.State.STARTED) {
                    // the data may have become too old while the screen was off
                    bgHandler.post { load() }
                    launch {
                        keyguardClockViewModel.isLargeClockVisible.collect {
                            largeClock = it
                            updateVisibility()
                        }
                    }
                    launch {
                        // fade out towards AOD, where the clock moves around
                        keyguardInteractor.dozeAmount.collect { view.alpha = 1f - it }
                    }
                }
            }
    }

    private fun load() {
        var enabled = false
        var city: String? = null
        var temp: String? = null
        var condition: String? = null
        var icon: android.graphics.Bitmap? = null
        var astro: String? = null
        var moon: android.graphics.Bitmap? = null
        try {
            context.contentResolver.query(URI, null, null, null, null)?.use { c ->
                if (c.moveToFirst() && c.getInt(c.getColumnIndexOrThrow("enabled")) == 1) {
                    enabled = true
                    if (c.getInt(c.getColumnIndexOrThrow("show_city")) == 1) {
                        city = c.getString(c.getColumnIndexOrThrow("city"))
                    }
                    temp = c.getString(c.getColumnIndexOrThrow("temp"))
                    condition = c.getString(c.getColumnIndexOrThrow("condition"))
                    c.getBlob(c.getColumnIndexOrThrow("icon"))?.let {
                        icon = BitmapFactory.decodeByteArray(it, 0, it.size)
                    }
                    // older Weather apps don't have these columns
                    val ai = c.getColumnIndex("astro")
                    if (ai >= 0) astro = c.getString(ai)
                    val mi = c.getColumnIndex("moon_icon")
                    if (mi >= 0) {
                        c.getBlob(mi)?.let { moon = BitmapFactory.decodeByteArray(it, 0, it.size) }
                    }
                }
            }
        } catch (e: Exception) {
            // no Weather app, or it's not ready
            enabled = false
        }
        mainHandler.post {
            val view = root ?: return@post
            hasWeather = enabled && temp != null
            view.findViewById<TextView>(R.id.keyguard_weather_city).apply {
                text = city
                visibility = if (city.isNullOrEmpty()) View.GONE else View.VISIBLE
            }
            view.findViewById<TextView>(R.id.keyguard_weather_temp).text = temp
            view.findViewById<TextView>(R.id.keyguard_weather_condition).apply {
                text = condition
                visibility = if (condition.isNullOrEmpty()) View.GONE else View.VISIBLE
            }
            view.findViewById<ImageView>(R.id.keyguard_weather_icon).setImageBitmap(icon)
            hasAstro = !astro.isNullOrEmpty()
            view.findViewById<TextView>(R.id.keyguard_weather_astro_text).text = astro
            view.findViewById<ImageView>(R.id.keyguard_weather_moon).apply {
                setImageBitmap(moon)
                visibility = if (moon == null) View.GONE else View.VISIBLE
            }
            view.findViewById<View>(R.id.keyguard_weather_content).contentDescription =
                listOfNotNull(city, temp, condition, astro).joinToString(", ")
            updateVisibility()
        }
    }

    /** The section's own view stays in the blueprint; only its content shows or hides. */
    private fun updateVisibility() {
        val view = root ?: return
        val content = view.findViewById<android.widget.LinearLayout>(R.id.keyguard_weather_content)
        content.orientation =
            if (largeClock) android.widget.LinearLayout.HORIZONTAL
            else android.widget.LinearLayout.VERTICAL
        content.gravity = android.view.Gravity.CENTER_VERTICAL
        val city = view.findViewById<TextView>(R.id.keyguard_weather_city)
        (city.layoutParams as android.view.ViewGroup.MarginLayoutParams).marginEnd =
            if (largeClock) context.resources.getDimensionPixelSize(R.dimen.keyguard_weather_gap)
            else 0
        // in the date line the row matches the date text; next to the clock it is bigger
        val res = context.resources
        view.findViewById<TextView>(R.id.keyguard_weather_temp).setTextSize(
            android.util.TypedValue.COMPLEX_UNIT_SP, if (largeClock) 18f else 26f)
        val iconPx = res.getDimensionPixelSize(
            if (largeClock) R.dimen.keyguard_weather_icon_row else R.dimen.keyguard_weather_icon)
        view.findViewById<View>(R.id.keyguard_weather_icon).layoutParams.apply {
            width = iconPx
            height = iconPx
        }
        view.findViewById<View>(R.id.keyguard_weather_icon).requestLayout()
        city.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (largeClock) 18f else 15f)
        view.findViewById<View>(R.id.keyguard_weather_condition).visibility =
            if (largeClock || view.findViewById<TextView>(R.id.keyguard_weather_condition)
                    .text.isNullOrEmpty()) View.GONE else View.VISIBLE
        view.findViewById<View>(R.id.keyguard_weather_astro).visibility =
            if (hasAstro && !largeClock) View.VISIBLE else View.GONE
        content.visibility = if (hasWeather) View.VISIBLE else View.GONE
    }

    override fun applyConstraints(constraintSet: ConstraintSet) {
        val margin = context.resources.getDimensionPixelSize(R.dimen.keyguard_weather_margin)
        // split shade (tablets in landscape): the clock and the date only take the left half
        val end =
            if (keyguardSmartspaceViewModel.isFullWidthShade.value) ConstraintSet.PARENT_ID
            else R.id.split_shade_guideline
        constraintSet.apply {
            constrainWidth(R.id.keyguard_weather, ConstraintSet.WRAP_CONTENT)
            constrainHeight(R.id.keyguard_weather, ConstraintSet.WRAP_CONTENT)
            setVisibility(R.id.keyguard_weather, ConstraintSet.VISIBLE)
            if (keyguardClockViewModel.isLargeClockVisible.value) {
                // at the end of the date line, above the large clock; the small clock is gone
                // here, so the start must not follow it
                clear(R.id.keyguard_weather, ConstraintSet.START)
                setHorizontalBias(R.id.keyguard_weather, 1f)
                connect(
                    R.id.keyguard_weather,
                    ConstraintSet.END,
                    end,
                    ConstraintSet.END,
                    KeyguardSmartspaceViewModel.getDateWeatherStartMargin(context),
                )
                connect(
                    R.id.keyguard_weather,
                    ConstraintSet.TOP,
                    R.id.keyguard_slice_view,
                    ConstraintSet.TOP,
                )
                connect(
                    R.id.keyguard_weather,
                    ConstraintSet.BOTTOM,
                    R.id.keyguard_slice_view,
                    ConstraintSet.BOTTOM,
                )
                return
            }
            connect(
                R.id.keyguard_weather,
                ConstraintSet.START,
                ClockViewIds.LOCKSCREEN_CLOCK_VIEW_SMALL,
                ConstraintSet.END,
                margin,
            )
            // long city names get cut at the screen edge (split shade: at the notifications)
            connect(
                R.id.keyguard_weather,
                ConstraintSet.END,
                end,
                ConstraintSet.END,
                margin,
            )
            setHorizontalBias(R.id.keyguard_weather, 0f)
            constrainedWidth(R.id.keyguard_weather, true)
            // vertically centred on the clock digits
            connect(
                R.id.keyguard_weather,
                ConstraintSet.TOP,
                ClockViewIds.LOCKSCREEN_CLOCK_VIEW_SMALL,
                ConstraintSet.TOP,
            )
            connect(
                R.id.keyguard_weather,
                ConstraintSet.BOTTOM,
                ClockViewIds.LOCKSCREEN_CLOCK_VIEW_SMALL,
                ConstraintSet.BOTTOM,
            )
        }
    }

    override fun removeViews(constraintLayout: ConstraintLayout) {
        disposableHandle?.dispose()
        disposableHandle = null
        try {
            context.contentResolver.unregisterContentObserver(observer)
        } catch (e: Exception) {}
        root?.let { constraintLayout.removeView(it) }
        root = null
    }

    private companion object {
        const val TAG = "LockscreenWeather"
        const val PACKAGE = "org.los.weather"
        val URI: Uri = Uri.parse("content://org.los.weather.provider/current")
    }
}
