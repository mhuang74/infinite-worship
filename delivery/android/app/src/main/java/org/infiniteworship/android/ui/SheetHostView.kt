package org.infiniteworship.android.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.infiniteworship.android.R
import org.infiniteworship.android.model.PlaybackSettings

/** HUD sheet entry points; bodies are placeholders until #94/#95/#96. */
enum class SheetKind(val titleRes: Int, val placeholderRes: Int) {
    LIBRARY(R.string.iw_action_library, R.string.iw_sheet_placeholder_library),
    CATALOG(R.string.iw_action_catalog, R.string.iw_sheet_placeholder_catalog),
    SETTINGS(R.string.iw_action_settings, R.string.iw_sheet_placeholder_settings),
}

/** One right-side sheet frame: shared OpenDesign header + scrollable body. */
class SheetFrameView(context: Context, val kind: SheetKind) : LinearLayout(context) {
    val closeButton: Button
    val bodyLayout: LinearLayout

    init {
        orientation = VERTICAL
        background = ColorDrawable(context.getColor(R.color.iw_panel))

        val title = context.getString(kind.titleRes)
        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.TOP
            setPadding(dp(context, 18f), dp(context, 18f), dp(context, 18f), dp(context, 16f))
            background = context.getDrawable(R.drawable.iw_panel_header_surface)
        }
        val titles = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        titles.addView(
            monoText(context, context.getString(R.string.iw_brand_eyebrow), 8f, R.color.iw_amber, tracking = 0.20f),
        )
        titles.addView(
            monoText(context, title, 15f, R.color.iw_ink, tracking = 0.06f),
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(context, 5f) },
        )
        header.addView(
            titles,
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )
        val close = ghostButton(context, context.getString(R.string.iw_panel_close)).apply {
            contentDescription = context.getString(R.string.iw_sheet_close_aria, title)
        }
        closeButton = close
        applyButtonMetrics(closeButton, 38f, 12f, 8f, 10f, 0.11f)
        header.addView(
            closeButton,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(context, 12f) },
        )
        addView(header, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val scroll = ScrollView(context).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = true
        }
        val body = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(context, 18f), 0, dp(context, 18f), dp(context, 18f))
            clipToPadding = false
        }
        bodyLayout = body
        if (kind != SheetKind.SETTINGS) {
            val placeholder = helpText(context, context.getString(kind.placeholderRes))
            body.addView(
                placeholder,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(context, 18f) },
            )
        }
        scroll.addView(
            body,
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    fun applyLayout(layout: ShellLayout) {
        applyButtonMetrics(
            closeButton,
            if (layout.touchTargets) 44f else 38f,
            12f,
            8f,
            10f,
            0.11f,
        )
    }

    fun focusClose() {
        closeButton.requestFocus()
    }
}

/** Holds Library/Catalog/Settings frames; only the open one is visible. */
class SheetHostView(context: Context) : FrameLayout(context) {
    var onCloseRequested: (() -> Unit)? = null
    var onSettingsChanged: ((PlaybackSettings) -> Unit)? = null
    var onWorshipPinChange: (() -> Unit)? = null

    private val frames: Map<SheetKind, SheetFrameView> = SheetKind.values().associateWith { kind ->
        SheetFrameView(context, kind).also { frame -> frame.visibility = View.GONE }
    }
    private val settingsView: SettingsSheetView = SettingsSheetView(context).apply {
        onSettingsChanged = { settings -> this@SheetHostView.onSettingsChanged?.invoke(settings) }
        onWorshipPinChange = { this@SheetHostView.onWorshipPinChange?.invoke() }
    }
    private var current: SheetKind? = null

    init {
        for (frame in frames.values) {
            addView(frame, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
            frame.closeButton.setOnClickListener { onCloseRequested?.invoke() }
        }
        frames.getValue(SheetKind.SETTINGS).bodyLayout.addView(
            settingsView,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            ),
        )
    }

    fun open(kind: SheetKind) {
        for ((frameKind, frame) in frames) {
            frame.visibility = if (frameKind == kind) View.VISIBLE else View.GONE
        }
        current = kind
    }

    fun close() {
        for (frame in frames.values) frame.visibility = View.GONE
        current = null
    }

    fun isOpen(): Boolean = current != null

    fun currentKind(): SheetKind? = current

    fun bodyFor(kind: SheetKind): LinearLayout = frames.getValue(kind).bodyLayout

    fun setPlaybackSettings(settings: PlaybackSettings) {
        settingsView.setSettings(settings)
    }

    fun showSettingsError(message: String?) {
        settingsView.showError(message)
    }

    fun setHasWorshipPin(hasPin: Boolean) {
        settingsView.setHasWorshipPin(hasPin)
    }

    fun applyLayout(layout: ShellLayout) {
        frames.values.forEach { it.applyLayout(layout) }
        settingsView.applyLayout(layout)
    }

    fun focusClose() {
        current?.let { frames[it]?.focusClose() }
    }
}
