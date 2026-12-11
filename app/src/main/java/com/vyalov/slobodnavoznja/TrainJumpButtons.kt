package com.vyalov.slobodnavoznja

import android.content.Context
import android.graphics.Typeface
import android.text.TextPaint
import android.widget.Button
import android.widget.LinearLayout
import kotlin.math.ceil

internal class TrainJumpButtons(context: Context, private val buttons: List<Button>) : LinearLayout(context) {
    private val gap = (4 * resources.displayMetrics.density).toInt()
    private val rows = List(2) { LinearLayout(context) }
    private var columns = 0

    init {
        orientation = VERTICAL
        rows.forEachIndexed { index, row ->
            addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                if (index > 0) topMargin = gap
            })
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val available = MeasureSpec.getSize(widthMeasureSpec) - paddingLeft - paddingRight
        val buttonWidth = buttons.maxOf { button ->
            val bold = TextPaint(button.paint).apply { typeface = Typeface.DEFAULT_BOLD }
            maxOf(button.minimumWidth, ceil(bold.measureText(button.text.toString())).toInt() +
                button.compoundPaddingLeft + button.compoundPaddingRight)
        }
        val fits = MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.UNSPECIFIED ||
            buttonWidth * buttons.size + gap * (buttons.size - 1) <= available
        val newColumns = if (fits) buttons.size else 2
        if (newColumns != columns) {
            columns = newColumns
            rows.forEach { it.removeAllViews() }
            buttons.forEachIndexed { index, button ->
                rows[index / columns].addView(button, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (index % columns != 0) marginStart = gap
                })
            }
            rows.last().visibility = if (fits) GONE else VISIBLE
        }
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
    }
}
