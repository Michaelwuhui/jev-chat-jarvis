package com.jev.probe.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

internal class AssistantViews(private val ctx: Context) {
    fun dp(value: Int) = (value * ctx.resources.displayMetrics.density).roundToInt()
    fun column() = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    fun row() = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
    fun background(color: String = "#F3F5F9", radius: Int = 10) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat(); setColor(Color.parseColor(color))
    }
    fun text(value: String, size: Float = 13f, color: String = "#374151") = TextView(ctx).apply {
        text = value; textSize = size; setTextColor(Color.parseColor(color))
        setPadding(0, dp(5), 0, dp(5))
    }
    fun button(label: String, primary: Boolean = false, action: () -> Unit) = TextView(ctx).apply {
        text = label; textSize = 13f; gravity = Gravity.CENTER
        setTextColor(Color.parseColor(if (primary) "#FFFFFF" else "#2762D5"))
        background = background(if (primary) "#3A7AFE" else "#EAF1FF")
        minHeight = dp(44); setPadding(dp(8), dp(10), dp(8), dp(10))
        isFocusable = true; setOnClickListener { action() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(5); bottomMargin = dp(3)
        }
    }
    fun input(hintText: String) = EditText(ctx).apply {
        hint = hintText; textSize = 15f; setTextColor(Color.parseColor("#111827")); setHintTextColor(Color.parseColor("#6B7280"))
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        gravity = Gravity.TOP or Gravity.START
        minLines = 3; maxLines = 5
        background = background("#F3F5F9")
        setPadding(dp(10), dp(10), dp(10), dp(10))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    }
    fun addEven(row: LinearLayout, view: View) {
        row.addView(view, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            marginEnd = dp(3); topMargin = dp(3); bottomMargin = dp(3)
        })
    }
}
