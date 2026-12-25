package com.metrowin.keyboard.ui

import android.content.Context
import android.text.Layout
import android.view.View
import android.widget.TextView

fun Context.dp(v: Float) = v * resources.displayMetrics.density
fun View.dp(v: Float) = context.dp(v)
fun View.dp(v: Int) = context.dp(v.toFloat())
/** The height of a row that holds text: taller when the phone's text is set large, so that nothing is cut. */
fun View.tall(v: Float) = dp(v) * resources.configuration.fontScale.coerceIn(1f, 1.5f)

/**
 * For text of any length (a copied page, a translation): the default "high quality" line breaking takes seconds on one long
 * paragraph and, on the main thread, freezes the whole keyboard. Simple breaking is instant.
 */
fun TextView.quickBreaks() { breakStrategy = Layout.BREAK_STRATEGY_SIMPLE; hyphenationFrequency = Layout.HYPHENATION_FREQUENCY_NONE }

/** A scrolling text or list that does not fit says so: its bottom fades and the scroll bar stays. */
fun android.widget.ScrollView.showsMore() {
    isScrollbarFadingEnabled = false
    isVerticalFadingEdgeEnabled = true
    setFadingEdgeLength(dp(28f).toInt())
}

/** Comes in with a short fade, rising by [fromY] pixels. Always ends fully shown, whatever state it was left in. */
fun View.appear(fromY: Float = 0f, from: Float = 0f, ms: Long = 150) {
    animate().cancel()
    alpha = from; translationY = fromY
    animate().alpha(1f).translationY(0f).setDuration(ms).start()
}
