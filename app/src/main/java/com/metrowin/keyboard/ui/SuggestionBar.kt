package com.metrowin.keyboard.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.customview.widget.ExploreByTouchHelper
import com.metrowin.keyboard.R
import com.metrowin.keyboard.theme.ColorMath
import com.metrowin.keyboard.theme.KeyboardColors

/** What the toolbox offers. The same list feeds the quick button setting. */
enum class Tool(val code: String, val icon: Icon) {
    CLIPBOARD("clipboard", Icon.CLIPBOARD), TRANSLATE("translate", Icon.TRANSLATE), GIF("gif", Icon.GIF), EMOJI("emoji", Icon.EMOJI),
    MIC("mic", Icon.MIC), EDIT("edit", Icon.EDIT), HELP("help", Icon.HELP), SETTINGS("settings", Icon.SETTINGS);

    companion object { fun from(code: String?) = entries.firstOrNull { it.code == code } ?: CLIPBOARD }
}

/** One of the three places of the bar. [best] is the word that space will insert; [literal] is exactly what was typed. */
data class Slot(
    val text: String, val best: Boolean = false, val literal: Boolean = false, val phrase: Boolean = false, val emoji: Boolean = false,
    /** Takes back the last automatic correction. */ val undo: Boolean = false,
    /** A code that was just copied (a one-time password), offered as a key. */ val otp: Boolean = false,
    /** A word already in the text that [text] replaces (the suggestions for a word the cursor is on). */ val replaces: String? = null,
    /** The live translation of the sentence being typed. */ val translated: Boolean = false,
    /** A name from the contacts, offered after an @. */ val contact: Boolean = false,
)

/**
 * The strip above the keys, laid out like an app bar: the three dots on the left open the toolbox, the middle holds three
 * suggestions (or the tools, when the toolbox is open), and on the right a quick button goes straight to one tool (the clipboard
 * by default), with a dot when something new was copied. Also shows a short status text (a GIF search, "listening"). With more than
 * three slots (emoji found by ":dog") the middle is a row that slides sideways.
 */
class SuggestionBar(context: Context) : View(context) {
    interface Listener {
        fun onSlot(slot: Slot)
        fun onTool(tool: Tool)
        /** A suggestion was held: add the typed word to the dictionary, or forget a learned one. */
        fun onSlotLong(slot: Slot) {}
        /** The status text (listening...) was tapped. */
        fun onStatusTap() {}
    }

    var listener: Listener? = null
    private var colors: KeyboardColors? = null
    private var slots: List<Slot?> = listOf(null, null, null)
    private var toolsOpen = false
    private var menuButton = true             // the three dots; left out when SpaceTask is the menu
    private var status: String? = null
    private var voiceActive = false
    private var quick = Tool.CLIPBOARD
    private var badge = false
    private var pressedIndex = NONE
    private var scroll = 0f
    private var scrollAtDown = 0f
    private var downY = 0f
    private var heldFired = false
    private var collapsed = false
    private var heightDp = 46f
    private val hold = Runnable { held() }
    private var downX = 0f
    private var dragging = false
    private val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val icon = Paint(Paint.ANTI_ALIAS_FLAG)
    // The tool the quick button already offers is not repeated in the toolbox.
    private val tools get() = Tool.entries.filter { it != quick }

    fun setColors(c: KeyboardColors) { if (colors == c) return; colors = c; invalidate() }
    fun setSlots(s: List<Slot?>) { if (s != slots) scroll = 0f; slots = s; if (!toolsOpen) invalidate() }
    internal fun slotsForTest() = slots
    internal fun statusForTest() = status
    fun setStatus(text: String?) { status = text; invalidate() }
    fun setVoiceActive(on: Boolean) { voiceActive = on; invalidate() }
    fun setQuickTool(t: Tool) { if (quick != t) { quick = t; invalidate() } }
    fun setBadge(on: Boolean) { if (badge != on) { badge = on; invalidate() } }
    /** Whether the three dots (the toolbox) are there; without them the suggestions have the room. */
    fun setMenuButton(on: Boolean) { if (menuButton != on) { menuButton = on; if (!on) toolsOpen = false; invalidate() } }
    fun setBarHeight(dp: Float) { if (heightDp != dp) { heightDp = dp; requestLayout() } }
    fun isCollapsed() = collapsed
    private fun collapse(on: Boolean) { if (collapsed != on) { collapsed = on; if (on) toolsOpen = false; requestLayout(); invalidate() } }
    fun toggleTools() { if (!menuButton) return; toolsOpen = !toolsOpen; invalidate() }
    fun closeTools() { if (toolsOpen) { toolsOpen = false; invalidate() } }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), dp(if (collapsed) 16f else heightDp).toInt())

    private fun buttonWidth() = height * 1.1f
    private fun leftWidth() = if (menuButton) buttonWidth() else 0f

    override fun onDraw(canvas: Canvas) {
        val c = colors ?: return
        canvas.drawColor(c.bar)
        val h = height.toFloat()
        if (collapsed) {
            fill.color = ColorMath.withAlpha(c.text, 0x70)
            canvas.drawRoundRect(width / 2f - dp(22f), h / 2f - dp(2f), width / 2f + dp(22f), h / 2f + dp(2f), dp(2f), dp(2f), fill)
            return
        }
        val bw = buttonWidth()
        if (menuButton) {
            if (pressedIndex == LEFT) highlight(canvas, c, 0f, bw)
            icon.color = if (toolsOpen) c.accent else c.subtle
            Icons.draw(canvas, Icon.ELLIPSIS, bw / 2f, h / 2f, h * 0.42f, icon)
        }

        // The quick button, drawn where the Windows Phone app bar keeps its main action.
        val qx = width - bw
        if (pressedIndex == QUICK) highlight(canvas, c, qx, width.toFloat())
        icon.color = c.text
        Icons.draw(canvas, quick.icon, qx + bw / 2f, h / 2f, h * 0.42f, icon)
        if (badge) { fill.color = c.accent; canvas.drawCircle(qx + bw / 2f + h * 0.2f, h / 2f - h * 0.2f, h * 0.075f, fill) }

        val x0 = leftWidth()
        val w = width - x0 - bw
        val text = status
        if (text != null) {
            drawText(canvas, text, x0 + w / 2f, h / 2f, w - PAD, c.text, false, false)
            if (voiceActive) { icon.color = c.accent; Icons.draw(canvas, Icon.MIC, qx + bw / 2f, h / 2f, h * 0.42f, icon) }
            return
        }
        if (toolsOpen) {
            val cell = w / tools.size
            tools.forEachIndexed { i, t ->
                if (pressedIndex == i) highlight(canvas, c, x0 + cell * i, x0 + cell * (i + 1))
                icon.color = if (t == Tool.MIC && voiceActive) c.accent else c.text
                Icons.draw(canvas, t.icon, x0 + cell * i + cell / 2f, h / 2f, h * 0.4f, icon)
            }
            return
        }
        if (scrolling()) { drawRow(canvas, c, x0, w); return }
        val e = edges(w)
        for (i in 0 until 3) {
            val s = slots.getOrNull(i) ?: continue
            if (pressedIndex == i) highlight(canvas, c, x0 + e[i], x0 + e[i + 1])
            // The word space will insert is in the accent colour, unless that colour would not read on this bar.
            val readable = ColorMath.luminance(c.accent).let { kotlin.math.abs(it - ColorMath.luminance(c.bar)) > 0.12 }
            drawText(canvas, shown(s), x0 + (e[i] + e[i + 1]) / 2f, h / 2f, e[i + 1] - e[i] - PAD, if (s.best && readable) c.accent else c.text, s.best, s.phrase)
        }
    }

    private fun scrolling() = slots.size > 3 && !toolsOpen && status == null

    private fun rowCell(w: Float) = w / 5f
    private fun maxScroll(w: Float) = maxOf(0f, slots.size * rowCell(w) - w)

    /** The slots as a row of equal cells, five in view, that slides sideways. */
    private fun drawRow(canvas: Canvas, c: KeyboardColors, x0: Float, w: Float) {
        val cell = rowCell(w)
        canvas.save()
        canvas.clipRect(x0, 0f, x0 + w, height.toFloat())
        paint.color = c.text
        paint.typeface = Fonts.regular(context)
        paint.textSkewX = 0f
        paint.textSize = height * 0.52f
        val m = paint.fontMetrics
        slots.forEachIndexed { i, s ->
            val left = x0 + i * cell - scroll
            if (s == null || left + cell < x0 || left > x0 + w) return@forEachIndexed
            if (pressedIndex == i) highlight(canvas, c, left, left + cell)
            canvas.drawText(s.text, left + cell / 2f, height / 2f - (m.ascent + m.descent) / 2f, paint)
        }
        canvas.restore()
    }

    private fun shown(s: Slot) = when { s.undo -> "↶ ${s.text}"; s.otp -> "🔑 ${s.text}"; s.translated -> "→ ${s.text}"; s.literal -> "“${s.text}”"; s.phrase -> s.text + " …"; else -> s.text }

    private fun style(bold: Boolean, italic: Boolean) {
        paint.textSize = height * 0.38f
        paint.typeface = if (bold) Fonts.semibold(context) else if (italic) Fonts.light(context) else Fonts.regular(context)
        paint.textSkewX = if (italic) -0.18f else 0f
    }

    /**
     * Left edges of the three cells, plus the right end, over a width of [w]. Equal thirds while every text fits in one; otherwise the
     * room is shared in proportion to the texts, so that a long word is not cut.
     */
    private fun edges(w: Float): FloatArray {
        val want = FloatArray(3) { i ->
            slots.getOrNull(i)?.let { style(it.best, it.phrase); paint.measureText(shown(it)) + PAD } ?: 0f
        }
        val e = FloatArray(4)
        if (want.all { it <= w / 3f }) { for (i in 1..3) e[i] = w / 3f * i; return e }
        val share = FloatArray(3) { if (slots.getOrNull(it) == null) 0f else maxOf(want[it], w / 6f) }
        val k = w / share.sum()
        for (i in 0 until 3) e[i + 1] = e[i] + share[i] * k
        return e
    }

    private fun highlight(canvas: Canvas, c: KeyboardColors, left: Float, right: Float) {
        fill.color = ColorMath.withAlpha(c.text, 0x22)
        canvas.drawRect(left, 0f, right, height.toFloat(), fill)
    }

    private fun drawText(canvas: Canvas, text: String, cx: Float, cy: Float, maxW: Float, color: Int, bold: Boolean, italic: Boolean) {
        paint.color = color
        style(bold, italic)
        // A text that is too wide is made smaller; only below a size that still reads is it cut.
        val full = paint.measureText(text)
        if (full > maxW) paint.textSize = maxOf(paint.textSize * maxW / full, height * 0.38f * MIN_SCALE)
        val shown = TextUtils.ellipsize(text, TextPaint(paint), maxW, TextUtils.TruncateAt.END).toString()
        val m = paint.fontMetrics
        canvas.drawText(shown, cx, cy - (m.ascent + m.descent) / 2f, paint)
        paint.textSkewX = 0f
    }

    private fun indexAt(x: Float): Int {
        val bw = buttonWidth()
        val lw = leftWidth()
        if (menuButton && x < bw) return LEFT
        if (x > width - bw) return QUICK
        val w = width - lw - bw
        if (scrolling()) return ((x - lw + scroll) / rowCell(w)).toInt().coerceIn(0, slots.size - 1)
        if (toolsOpen && status == null) return ((x - lw) / (w / tools.size)).toInt().coerceIn(0, tools.size - 1)
        val e = edges(w)
        return (0..2).firstOrNull { x - lw < e[it + 1] } ?: 2
    }

    private fun held() {
        if (pressedIndex < 0 || dragging || toolsOpen || status != null) return
        val s = slots.getOrNull(pressedIndex) ?: return
        heldFired = true
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        listener?.onSlotLong(s)
    }

    private fun activate(i: Int) {
        when {
            i == LEFT -> toggleTools()
            i == QUICK -> listener?.onTool(quick)
            status != null -> listener?.onStatusTap()
            toolsOpen -> listener?.onTool(tools[i])
            else -> slots.getOrNull(i)?.let { listener?.onSlot(it) }
        }
        a11y.invalidateRoot()
    }

    // TalkBack: the three dots, the quick button and what is in the middle are virtual views with a spoken name.
    private val a11y = object : ExploreByTouchHelper(this) {
        override fun getVirtualViewAt(x: Float, y: Float): Int = if (collapsed) HOST_ID else spokenId(indexAt(x))
        override fun getVisibleVirtualViews(ids: MutableList<Int>) {
            if (collapsed) return
            if (menuButton) ids.add(spokenId(LEFT))
            val middle = when { status != null -> 1; toolsOpen -> tools.size; scrolling() -> slots.size; else -> 3 }
            for (i in 0 until middle) if (status != null || toolsOpen || slots.getOrNull(i) != null) ids.add(i)
            ids.add(spokenId(QUICK))
        }
        override fun onPopulateNodeForVirtualView(id: Int, node: AccessibilityNodeInfoCompat) {
            val i = barIndex(id)
            node.contentDescription = when {
                i == LEFT -> context.getString(R.string.acc_tools)
                i == QUICK -> toolName(quick)
                status != null -> status
                toolsOpen -> tools.getOrNull(i)?.let { toolName(it) } ?: ""
                else -> slots.getOrNull(i)?.let { shown(it) } ?: ""
            }
            val bw = buttonWidth().toInt()
            val w = width - leftWidth() - bw
            val cell = when { status != null -> w; toolsOpen -> w / tools.size; scrolling() -> rowCell(w); else -> w / 3f }
            val left = when (i) { LEFT -> 0; QUICK -> width - bw; else -> (leftWidth() + cell * i - if (scrolling()) scroll else 0f).toInt() }
            val right = if (i == LEFT || i == QUICK) left + bw else left + cell.toInt()
            node.setBoundsInParent(android.graphics.Rect(left, 0, right.coerceAtLeast(left + 1), height.coerceAtLeast(1)))
            node.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK)
        }
        override fun onPerformActionForVirtualView(id: Int, action: Int, args: android.os.Bundle?): Boolean {
            if (action != AccessibilityNodeInfoCompat.ACTION_CLICK) return false
            activate(barIndex(id)); return true
        }
    }

    private fun spokenId(i: Int) = when (i) { LEFT -> 1000; QUICK -> 1001; else -> i }
    private fun barIndex(id: Int) = when (id) { 1000 -> LEFT; 1001 -> QUICK; else -> id }
    private fun toolName(t: Tool) = context.resources.getStringArray(R.array.acc_tool_names)[t.ordinal]

    init { androidx.core.view.ViewCompat.setAccessibilityDelegate(this, a11y) }
    override fun dispatchHoverEvent(event: MotionEvent): Boolean = a11y.dispatchHoverEvent(event) || super.dispatchHoverEvent(event)

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pressedIndex = if (collapsed) NONE else indexAt(e.x); downX = e.x; downY = e.y; scrollAtDown = scroll; dragging = false; heldFired = false
                removeCallbacks(hold); if (pressedIndex >= 0) postDelayed(hold, 450)
                invalidate()
            }
            MotionEvent.ACTION_MOVE -> {
                val dy = e.y - downY
                // A slide down folds the bar to a thin handle, a slide up brings it back.
                if (!dragging && kotlin.math.abs(dy) > slop * 3 && kotlin.math.abs(dy) > kotlin.math.abs(e.x - downX)) {
                    removeCallbacks(hold); pressedIndex = NONE; dragging = true
                    collapse(dy > 0); return true
                }
                if (collapsed) return true
                if (scrolling() && (dragging || (pressedIndex >= 0 && kotlin.math.abs(e.x - downX) > slop))) {
                    removeCallbacks(hold)
                    dragging = true; pressedIndex = NONE
                    scroll = (scrollAtDown - (e.x - downX)).coerceIn(0f, maxScroll(width - leftWidth() - buttonWidth()))
                    invalidate()
                } else if (indexAt(e.x) != pressedIndex) { removeCallbacks(hold); pressedIndex = NONE; invalidate() }
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(hold)
                if (collapsed) { if (!dragging) collapse(false); dragging = false; return true }
                val i = indexAt(e.x)
                if (!dragging && !heldFired && i == pressedIndex) activate(i)
                pressedIndex = NONE; invalidate()
            }
            MotionEvent.ACTION_CANCEL -> { removeCallbacks(hold); pressedIndex = NONE; invalidate() }
        }
        return true
    }
    private val PAD get() = dp(12f)

    private companion object { const val NONE = -9; const val LEFT = -1; const val QUICK = -2; const val MIN_SCALE = 0.55f }
}
