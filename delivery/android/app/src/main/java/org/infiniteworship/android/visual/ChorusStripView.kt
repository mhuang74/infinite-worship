package org.infiniteworship.android.visual

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import org.infiniteworship.android.Design
import org.infiniteworship.android.trace.ChorusTrace
import org.infiniteworship.android.trace.ChorusTraceToken
import org.infiniteworship.android.trace.ChorusTraceTokenKind

/**
 * Chorus character strip + caption (v3 §3 / OpenDesign .chorus-strip and
 * .stage-caption). Rebuilt only when the chorus changes; active/passed state
 * updates existing buttons in place and scrolls the active character visible.
 */
class ChorusStripView(context: Context) : HorizontalScrollView(context) {

    private val density = resources.displayMetrics.density
    private val stripContent = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(6f), dp(4f), dp(6f), dp(4f))
    }
    private val captionLabel = TextView(context).apply {
        typeface = Typeface.MONOSPACE
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 8f)
        setTextColor(Color.parseColor("#718896"))
        letterSpacing = 0.22f
        gravity = Gravity.CENTER
        text = "NOW TRACING"
    }
    private val captionChar = TextView(context).apply {
        typeface = Typeface.MONOSPACE
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTextColor(Color.parseColor("#B4C7D3"))
        letterSpacing = 0.22f
        gravity = Gravity.CENTER
        ellipsize = TextUtils.TruncateAt.END
        maxLines = 1
        text = "—"
    }
    private val captionHost = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        addView(captionLabel)
        addView(captionChar)
    }

    private var tokenViews = ArrayList<TextView>()
    private var trace: ChorusTrace? = null
    private var activeIndex = 0
    private var collecting = false
    private var currentTitle = ""
    private val cjkTypeface: Typeface =
        Design.resolveCjkTypeface("齊")?.typeface ?: Typeface.create("serif", Typeface.NORMAL)
    private val touch = (resources.configuration.smallestScreenWidthDp <= 1024) ||
        resources.configuration.screenWidthDp <= 1024

    var onCharacterClick: ((Int) -> Unit)? = null

    init {
        isHorizontalScrollBarEnabled = false
        isFillViewport = false
        overScrollMode = OVER_SCROLL_NEVER
        clipToPadding = false
        background = GradientDrawable().apply {
            setColor(Color.parseColor("#B805080D"))
            setStroke(dp(1f).coerceAtLeast(1), Color.parseColor("#2976B3C9"))
            cornerRadius = dpf(2f)
        }
        addView(stripContent, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))
        // Expose the caption elements for the stage host.
        captionHost.tag = "caption"
    }

    /** View containing the caption label and current character. */
    fun captionView(): View = captionHost

    fun setTitle(text: String) {
        currentTitle = text
        updateCaption()
    }

    fun setTrace(newTrace: ChorusTrace?) {
        trace = newTrace
        stripContent.removeAllViews()
        tokenViews.clear()
        activeIndex = 0
        collecting = false
        currentTitle = ""
        val tokens: List<ChorusTraceToken> = newTrace?.tokens.orEmpty()
        if (tokens.isEmpty()) {
            val empty = TextView(context).apply {
                typeface = Typeface.MONOSPACE
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                setTextColor(Color.parseColor("#718896"))
                letterSpacing = 0.12f
                text = "NO CHORUS LOADED"
                setPadding(dp(8f), dp(6f), dp(8f), dp(6f))
            }
            stripContent.addView(empty)
            updateCaption()
            return
        }
        for (token in tokens) {
            when (token.kind) {
                ChorusTraceTokenKind.CHAR -> {
                    val button = TextView(context).apply {
                        typeface = cjkTypeface
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, if (touch) 20f else 17f)
                        gravity = Gravity.CENTER
                        text = token.text
                        isClickable = true
                        isFocusable = true
                        setPadding(dp(5f), 0, dp(5f), 0)
                        minWidth = dp(if (touch) 44f else 30f)
                        minimumHeight = dp(if (touch) 44f else 32f)
                        contentDescription =
                            "Trace character ${token.charIndex + 1} of ${newTrace!!.chars.size}: ${token.text}"
                        setOnClickListener { onCharacterClick?.invoke(token.charIndex) }
                    }
                    tokenViews.add(button)
                    stripContent.addView(
                        button,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            dp(if (touch) 44f else 32f),
                        ),
                    )
                }
                ChorusTraceTokenKind.PUNCT -> {
                    val sep = TextView(context).apply {
                        typeface = cjkTypeface
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                        setTextColor(Color.parseColor("#718896"))
                        alpha = 0.6f
                        text = token.text
                        gravity = Gravity.CENTER
                        setPadding(dp(2f), 0, dp(2f), 0)
                        minWidth = dp(12f)
                        contentDescription = null
                    }
                    stripContent.addView(
                        sep,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            dp(32f),
                        ).apply { marginStart = dp(4f) },
                    )
                }
                ChorusTraceTokenKind.SPACE -> {
                    val spacer = View(context)
                    stripContent.addView(
                        spacer,
                        LinearLayout.LayoutParams(dp(8f), dp(32f)).apply {
                            marginStart = dp(4f)
                        },
                    )
                }
            }
        }
        updateActiveViews()
        updateCaption()
    }

    fun setActiveIndex(index: Int) {
        activeIndex = index.coerceAtLeast(0)
        updateActiveViews()
        updateCaption()
    }

    /** Show `STILL COLLECTING…` while the character build is in flight. */
    fun setCollecting(value: Boolean) {
        if (collecting == value) return
        collecting = value
        updateCaption()
    }

    private fun updateActiveViews() {
        for (i in tokenViews.indices) {
            val view = tokenViews[i]
            val active = i == activeIndex
            val passed = i < activeIndex
            val stroke = when {
                active -> Color.parseColor("#45E6FF")
                else -> Color.TRANSPARENT
            }
            val bg = if (active) Color.parseColor("#2945E6FF") else Color.TRANSPARENT
            view.background = GradientDrawable().apply {
                setColor(bg)
                setStroke(dp(1f).coerceAtLeast(1), stroke)
                cornerRadius = dpf(2f)
            }
            view.setTextColor(
                when {
                    active -> Color.parseColor("#F2FDFF")
                    passed -> Color.parseColor("#0F7D92")
                    else -> Color.parseColor("#7F97A6")
                },
            )
            view.isSelected = active
            if (active) {
                view.post {
                    val left = view.left
                    val right = view.left + view.width
                    val viewLeft = scrollX
                    val viewRight = viewLeft + width
                    if (left < viewLeft + dp(8f)) {
                        smoothScrollTo((left - dp(24f)).coerceAtLeast(0), 0)
                    } else if (right > viewRight - dp(8f)) {
                        smoothScrollTo(right - width + dp(24f), 0)
                    }
                }
            }
        }
    }

    private fun updateCaption() {
        val total = trace?.chars?.size ?: 0
        activeIndex = if (total > 0) activeIndex.coerceIn(0, total - 1) else 0
        val position = if (total > 0) activeIndex + 1 else 0
        captionLabel.text = if (total > 0) {
            "NOW TRACING · ${pad2(position)} / ${pad2(total)}"
        } else {
            "NOW TRACING"
        }
        val current = when {
            collecting -> "STILL COLLECTING…"
            total == 0 -> "AWAITING PATH"
            currentTitle.isNotEmpty() -> currentTitle
            else -> String(Character.toChars(trace!!.chars[activeIndex]))
        }
        captionChar.text = current
        updateCjkTypeface(current)
    }

    private fun updateCjkTypeface(text: String) {
        val isCjk = text.codePoints().anyMatch { cp ->
            cp in 0x3400..0x4DBF || cp in 0x4E00..0x9FFF || cp in 0xF900..0xFAFF
        }
        captionChar.typeface = if (isCjk) {
            cjkTypeface
        } else {
            Typeface.MONOSPACE
        }
        captionChar.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isCjk) 18f else 13f)
        captionChar.letterSpacing = if (isCjk) 0.08f else 0.22f
    }

    private fun pad2(value: Int): String = if (value < 10) "0$value" else value.toString()

    private fun dp(value: Float): Int = (value * density + 0.5f).toInt()

    private fun dpf(value: Float): Float = value * density
}
