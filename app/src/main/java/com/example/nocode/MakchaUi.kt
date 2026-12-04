package com.example.nocode

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 밝은 크림 바탕에 흰 카드, 초록 주색, 노란 선택 강조.
 * 신호등만은 어두운 몸체에 초록·노랑·빨강 램프로 그려 한눈에 상태가 보이게 한다.
 */
internal object Palette {
    val background = Color.rgb(248, 246, 239)
    val surface = Color.WHITE
    /** 카드 안의 칸(다른 방법 목록 등) 바탕. */
    val raised = Color.rgb(248, 246, 239)
    val border = Color.rgb(227, 227, 227)
    val primary = Color.rgb(43, 46, 36)
    val secondary = Color.rgb(122, 126, 112)
    val tertiary = Color.rgb(171, 175, 162)
    /** 주 버튼·강조 글자. */
    val accent = Color.rgb(78, 158, 110)
    /** 민트 바탕 위 글자, 진한 강조. */
    val accentDeep = Color.rgb(31, 92, 48)
    val mint = Color.rgb(233, 242, 228)
    /** 선택된 칩. */
    val yellow = Color.rgb(255, 196, 47)
    /** 신호등 몸체, 노란 칩 위 글자. */
    val forest = Color.rgb(51, 65, 60)
    val onAccent = Color.WHITE
    val safe = Color.rgb(46, 196, 106)
    val warning = Color.rgb(255, 196, 47)
    val missed = Color.rgb(240, 84, 79)

    /** [color]를 [alpha](0~255)만큼 투명하게. */
    fun alpha(color: Int, alpha: Int) = Color.argb(alpha, Color.red(color), Color.green(color), Color.blue(color))
}

/** 3단계 신호등. 색은 화면에서만 쓰므로(단위 테스트에서 Color를 부르지 않게) 필요할 때 읽는다. */
internal enum class Signal(val title: String) {
    SAFE("안전"), WARNING("위험"), MISSED("불가능");

    /** 신호등 램프 색. */
    val color: Int
        get() = when (this) {
            SAFE -> Palette.safe
            WARNING -> Palette.warning
            MISSED -> Palette.missed
        }

    /** 밝은 바탕 위 글자 색 (노란 램프 색은 흰 바탕에서 읽기 어려워 따로 둔다). */
    val ink: Int
        get() = when (this) {
            SAFE -> Color.rgb(31, 122, 64)
            WARNING -> Color.rgb(176, 112, 0)
            MISSED -> Color.rgb(205, 52, 46)
        }

    /** 카드·태그 바탕에 까는 옅은 색. */
    val soft: Int
        get() = when (this) {
            SAFE -> Color.rgb(233, 242, 228)
            WARNING -> Color.rgb(255, 245, 212)
            MISSED -> Color.rgb(253, 233, 231)
        }
}

/** 신호등의 램프 하나. 켜지면 빛 번짐과 함께 밝게, 꺼지면 어둡게 그린다. */
internal class LampView(context: Context, private val color: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var lit = false
        set(value) {
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(width, height) / 2f
        val lamp = radius * 0.62f
        if (lit) {
            paint.shader = RadialGradient(cx, cy, radius, Palette.alpha(color, 130), Palette.alpha(color, 0), Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, radius, paint)
            paint.shader = null
            paint.color = color
            canvas.drawCircle(cx, cy, lamp, paint)
            paint.color = Palette.alpha(Color.WHITE, 110)
            canvas.drawCircle(cx - lamp * 0.3f, cy - lamp * 0.3f, lamp * 0.28f, paint)
        } else {
            paint.shader = null
            paint.color = Palette.alpha(color, 56)
            canvas.drawCircle(cx, cy, lamp, paint)
        }
    }
}

internal class MakchaUi(private val context: Context) {
    private val density = context.resources.displayMetrics.density

    fun dp(value: Int) = (value * density).roundToInt()

    /** 테두리 두께 1.5dp. */
    private fun strokeWidth() = (1.5f * density).roundToInt()

    fun column() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    fun row() = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }

    /** 흰 바탕, 연한 테두리의 기본 카드. */
    fun card() = column().apply {
        background = shape(Palette.surface, 16, Palette.border)
        val padding = dp(18)
        setPadding(padding, padding, padding, padding)
    }

    fun shape(fill: Int, radius: Int, stroke: Int? = null) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(radius).toFloat()
        if (stroke != null) setStroke(strokeWidth(), stroke)
    }

    /** 위에서 아래로 [top] → [bottom] 색이 바뀌는 둥근 배경. */
    fun gradient(top: Int, bottom: Int, radius: Int, stroke: Int? = null) =
        GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(top, bottom)).apply {
            cornerRadius = dp(radius).toFloat()
            if (stroke != null) setStroke(strokeWidth(), stroke)
        }

    private fun ripple(content: Drawable, color: Int = Palette.accent) =
        RippleDrawable(ColorStateList.valueOf(Palette.alpha(color, 50)), content, null)

    fun text(value: String, size: Int, color: Int = Palette.primary, bold: Boolean = false) =
        TextView(context).apply {
            text = value
            textSize = size.toFloat()
            setTextColor(color)
            setLineSpacing(0f, 1.15f)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    /** 작은 회색 머리글 (예: "귀가 경로"). */
    fun label(value: String) = text(value, 12, Palette.secondary, true).apply { letterSpacing = 0.04f }

    /** [primary]면 초록으로 채운 버튼, 아니면 흰 바탕에 테두리만 있는 버튼. 둘 다 알약 모양. */
    fun button(label: String, primary: Boolean = false, action: () -> Unit): TextView =
        text(label, 15, if (primary) Palette.onAccent else Palette.primary, true).apply {
            background = if (primary) ripple(shape(Palette.accent, 999), Color.WHITE)
            else ripple(shape(Palette.surface, 999, Palette.border))
            minHeight = dp(48)
            gravity = Gravity.CENTER
            setPadding(dp(18), dp(10), dp(18), dp(10))
            isFocusable = true
            setOnClickListener { action() }
            asButton(this)
        }

    /** 작은 알약 버튼 (예: 기준 시각). [active]면 노란색으로 채운다. */
    fun chip(label: String, active: Boolean = false, action: () -> Unit): TextView =
        text(label, 13, if (active) Palette.forest else Palette.secondary, true).apply {
            background = ripple(if (active) shape(Palette.yellow, 999) else shape(Palette.surface, 999, Palette.border))
            gravity = Gravity.CENTER
            minHeight = dp(36)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            isFocusable = true
            setOnClickListener { action() }
            asButton(this)
        }

    /** 글자 배지 (노선 이름 등). */
    fun badge(value: String, fill: Int, color: Int = Color.WHITE, size: Int = 13) = text(value, size, color, true).apply {
        isSingleLine = true
        background = shape(fill, 8)
        setPadding(dp(8), dp(3), dp(8), dp(3))
    }

    /** 옅은 바탕의 알약 태그 (예: "지하철", "안전"). */
    fun tag(value: String, fill: Int = Palette.mint, color: Int = Palette.accentDeep) = text(value, 12, color, true).apply {
        isSingleLine = true
        background = shape(fill, 999)
        setPadding(dp(10), dp(4), dp(10), dp(4))
    }

    /**
     * 한 덩어리 토글 (예: 보통 걸음 | 빠르게 뛰기). 고른 칸은 민트로 채운다.
     * [notes]가 있는 칸은 이름 아래에 작은 글씨 한 줄을 더 적는다 (예: "2.2m/s 기준").
     */
    fun segmented(labels: List<String>, selected: Int, notes: List<String?> = emptyList(), onSelect: (Int) -> Unit) = row().apply {
        background = shape(Palette.surface, 999, Palette.border)
        setPadding(dp(4), dp(4), dp(4), dp(4))
        labels.forEachIndexed { index, label ->
            val active = index == selected
            val color = if (active) Palette.accentDeep else Palette.secondary
            val cell = text(label, 14, color, notes.getOrNull(index) == null).apply {
                notes.getOrNull(index)?.let { note ->
                    text = android.text.SpannableStringBuilder(label).apply {
                        setSpan(android.text.style.StyleSpan(Typeface.BOLD), 0, length, 0)
                        append("\n")
                        val start = length
                        append(note)
                        setSpan(android.text.style.AbsoluteSizeSpan(11, true), start, length, 0)
                        setSpan(android.text.style.ForegroundColorSpan(if (active) Palette.alpha(Palette.accentDeep, 190) else Palette.tertiary),
                            start, length, 0)
                    }
                    setLineSpacing(0f, 1.0f)
                }
                gravity = Gravity.CENTER
                minHeight = dp(42)
                background = if (active) shape(Palette.mint, 999)
                else RippleDrawable(ColorStateList.valueOf(Palette.alpha(Palette.accent, 40)), null, shape(Color.WHITE, 999))
                isSelected = active
                isFocusable = true
                setOnClickListener { onSelect(index) }
                asButton(this)
            }
            // 한 칸만 두 줄이어도 두 칸 높이를 맞춘다.
            addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
    }

    /** 신호등: 어두운 몸체에 램프 3개와 이름. [active] 램프만 켠다. */
    fun signalLights(active: Signal?) = row().apply {
        background = shape(Palette.forest, 22)
        setPadding(dp(8), dp(12), dp(8), dp(10))
        for (signal in Signal.entries) {
            val on = signal == active
            val cell = column().apply {
                gravity = Gravity.CENTER_HORIZONTAL
                addView(LampView(context, signal.color).apply { lit = on }, LinearLayout.LayoutParams(dp(54), dp(54)))
                addView(text(signal.title, 13, if (on) signal.color else Palette.alpha(Color.WHITE, 120), on).apply {
                    gravity = Gravity.CENTER
                    isSelected = on
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            addView(cell, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
    }

    /** 경로 한 구간: 왼쪽 노선 색 막대와 제목·내용. */
    fun leg(color: Int, title: String, detail: String, note: String? = null) = row().apply {
        gravity = Gravity.NO_GRAVITY
        addView(View(context).apply { background = shape(color, 3) },
            LinearLayout.LayoutParams(dp(5), ViewGroup.LayoutParams.MATCH_PARENT).apply { rightMargin = dp(12) })
        val body = column()
        body.addView(text(title, 14, Palette.primary, true))
        add(body, text(detail, 15), 3)
        note?.let { add(body, text(it, 13, Palette.secondary), 3) }
        addView(body, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    /** 구간 사이의 걷기·환승 안내 한 줄. */
    fun connector(value: String, color: Int = Palette.secondary) = row().apply {
        addView(View(context).apply { background = shape(Palette.border, 2) },
            LinearLayout.LayoutParams(dp(5), dp(18)).apply { rightMargin = dp(12) })
        addView(text(value, 13, color, color != Palette.secondary),
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
    }

    /** 가는 구분선. */
    fun divider() = View(context).apply { setBackgroundColor(Palette.border) }

    /** 설정 목록 한 줄: 왼쪽 이름, 오른쪽 현재 값과 ›. */
    fun settingRow(title: String, value: String, action: () -> Unit) = row().apply {
        background = RippleDrawable(ColorStateList.valueOf(Palette.alpha(Palette.accent, 40)), null, shape(Color.WHITE, 10))
        minimumHeight = dp(52)
        setPadding(dp(2), dp(10), dp(2), dp(10))
        addView(text(title, 15, Palette.primary, true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(text(value, 14, Palette.secondary).apply { gravity = Gravity.END },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        addView(text("›", 18, Palette.tertiary, true).apply { setPadding(dp(8), 0, 0, 0) })
        isFocusable = true
        contentDescription = "$title · $value"
        setOnClickListener { action() }
        asButton(this)
    }

    fun add(column: LinearLayout, view: View, top: Int = 0) {
        column.addView(view, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(top) })
    }

    fun equal(row: LinearLayout, view: View, left: Int = 0) {
        row.addView(view, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            .apply { leftMargin = dp(left) })
    }

    private fun asButton(view: View) {
        view.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = android.widget.Button::class.java.name
            }
        }
    }
}
