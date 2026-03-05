package com.example.xmppserver.util

import android.content.Context
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast

/**
 * Converts density-independent pixels to pixels.
 */
fun Context.dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

/**
 * Returns [LinearLayout.LayoutParams] for full width and wrap content height with optional top margin.
 */
fun Context.fullWidthWrapParams(topMarginDp: Int = 0): LinearLayout.LayoutParams {
    return LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply {
        topMargin = dp(topMarginDp)
    }
}

/**
 * Shows a short toast message.
 */
fun Context.toast(message: String) {
    Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
