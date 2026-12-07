package com.dongpiandi.kuaishoutv

import android.content.res.Resources
import android.util.TypedValue
import androidx.activity.ComponentActivity
import kotlin.math.roundToInt

/** Maps 1920 design points to the current screen width, as PlayTV does for TV pages. */
open class DesignPointsActivity : ComponentActivity() {
    override fun getResources(): Resources = super.getResources().also { resources ->
        val metrics = resources.displayMetrics
        if (metrics.widthPixels > 0) metrics.xdpi = metrics.widthPixels * 72f / 1920f
    }
}

internal fun Resources.designPoints(value: Float): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_PT, value, displayMetrics).roundToInt()
