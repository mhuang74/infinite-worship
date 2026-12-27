package org.infiniteworship.android.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.infiniteworship.android.Design
import org.infiniteworship.android.R
import org.infiniteworship.android.library.CatalogRow
import org.infiniteworship.android.library.CatalogRowState
import org.infiniteworship.android.library.CatalogSnapshot
import org.infiniteworship.android.model.CatalogSong
import org.infiniteworship.android.model.Song
import org.infiniteworship.android.visual.GlyphRasterizer
import java.util.Locale
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * OpenDesign Catalog sheet body (issue #95): status row, search, error banner
 * with Retry, Catalog rows with title/composer/album/key/BPM/duration/lyrics
 * preview, and Library-membership actions/chips.
 */
class CatalogSheetView(context: Context) : LinearLayout(context) {

    var onRetryRequested: (() -> Unit)? = null
    var onQueryChanged: ((String) -> Unit)? = null
    var onImportRequested: ((CatalogSong) -> Unit)? = null
    var onPlayRequested: ((Song) -> Unit)? = null

    private var snapshot = CatalogSnapshot()
    private var playingSongId: String? = null
    private var selectingSongId: String? = null
    private var suppressSearchChange = false
    private var sheetActive = false
    private var renderedRowCount = 0
    private var renderedQuery: String? = null
    private var observedScrollView: ScrollView? = null
    private val scrollListener = ViewTreeObserver.OnScrollChangedListener { maybeLoadMoreRows() }

    private val statusMeta: TextView
    private val searchInput: EditText
    private val errorBanner: LinearLayout
    private val errorText: TextView
    private val retryButton: Button
    private val rowsContainer: LinearLayout

    init {
        orientation = VERTICAL

        statusMeta = monoText(
            context,
            context.getString(R.string.iw_catalog_loading),
            8f,
            R.color.iw_muted_2,
            tracking = 0.10f,
        )
        addView(
            statusMeta,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(context, 18f)
            },
        )

        searchInput = EditText(context).apply {
            hint = context.getString(R.string.iw_catalog_search_hint)
            contentDescription = context.getString(R.string.iw_catalog_search_aria)
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(context.getColor(R.color.iw_ink))
            setHintTextColor(context.getColor(R.color.iw_muted_2))
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            background = context.getDrawable(R.drawable.iw_input_surface)
            gravity = Gravity.CENTER_VERTICAL
            includeFontPadding = false
            minimumHeight = dp(context, 44f)
            setPadding(dp(context, 12f), dp(context, 10f), dp(context, 12f), dp(context, 10f))
        }
        Design.applyFocusRing(searchInput)
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (suppressSearchChange) return
                val value = s?.toString().orEmpty()
                if (value != snapshot.query) onQueryChanged?.invoke(value)
            }
        })
        addView(
            searchInput,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(context, 12f)
            },
        )

        errorBanner = LinearLayout(context).apply {
            orientation = VERTICAL
            setPadding(dp(context, 12f), dp(context, 10f), dp(context, 12f), dp(context, 10f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpf(context, 2f)
                setColor(context.getColor(R.color.iw_panel_raised))
                setStroke(dp(context, 1f), Design.argb(0.55f, context.getColor(R.color.iw_danger)))
            }
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        errorText = sansText(context, "", 11f, R.color.iw_danger, lineSpacing = 1.35f)
        errorBanner.addView(
            errorText,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        retryButton = primaryButton(context, context.getString(R.string.iw_library_retry)) {
            onRetryRequested?.invoke()
        }.apply {
            contentDescription = context.getString(R.string.iw_catalog_retry_aria)
        }
        applyButtonMetrics(retryButton, 44f, 14f, 8f, 10f, 0.11f)
        val bannerActions = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.END
        }
        bannerActions.addView(
            retryButton,
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(context, 8f)
            },
        )
        errorBanner.addView(
            bannerActions,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )
        addView(
            errorBanner,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(context, 12f)
            },
        )

        rowsContainer = LinearLayout(context).apply { orientation = VERTICAL }
        addView(
            rowsContainer,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(context, 12f)
            },
        )
        render(snapshot)
    }

    fun render(snapshot: CatalogSnapshot) {
        this.snapshot = snapshot
        updateChrome()
        updateSearchText()
        rebuildRows()
    }

    fun setPlayingSongId(songId: String?) {
        if (playingSongId == songId) return
        playingSongId = songId
        rebuildRows()
    }

    fun setSelecting(songId: String?) {
        if (selectingSongId == songId) return
        selectingSongId = songId
        updateChrome()
        rebuildRows()
    }

    /** Build/release the Catalog rows only while the Catalog sheet is open. */
    fun setSheetActive(active: Boolean) {
        if (sheetActive == active) return
        sheetActive = active
        if (active) {
            rebuildRows()
            attachScrollWatcher()
        } else {
            detachScrollWatcher()
            rowsContainer.removeAllViews()
            renderedRowCount = 0
            renderedQuery = null
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (sheetActive) attachScrollWatcher()
    }

    override fun onDetachedFromWindow() {
        detachScrollWatcher()
        super.onDetachedFromWindow()
    }

    fun destroy() {
        detachScrollWatcher()
        sheetActive = false
        renderedRowCount = 0
        renderedQuery = null
        rowsContainer.removeAllViews()
        onRetryRequested = null
        onQueryChanged = null
        onImportRequested = null
        onPlayRequested = null
    }

    private fun updateSearchText() {
        val query = snapshot.query
        if (searchInput.text.toString() == query) return
        suppressSearchChange = true
        searchInput.setText(query)
        searchInput.setSelection(query.length)
        suppressSearchChange = false
    }

    private fun updateChrome() {
        statusMeta.text = when {
            !snapshot.loaded && snapshot.loading -> context.getString(R.string.iw_catalog_loading)
            !snapshot.loaded && snapshot.error == null -> context.getString(R.string.iw_catalog_loading)
            snapshot.loading -> context.getString(R.string.iw_catalog_refreshing)
            else -> context.getString(R.string.iw_catalog_count, snapshot.rows.size)
        }
        val message = snapshot.error
        if (message.isNullOrBlank()) {
            errorBanner.visibility = View.GONE
            errorText.text = ""
        } else {
            errorBanner.visibility = View.VISIBLE
            errorText.text = message
        }
        retryButton.isEnabled = !snapshot.loading
        retryButton.alpha = if (retryButton.isEnabled) 1f else 0.45f
    }

    private fun rebuildRows() {
        if (!sheetActive) {
            rowsContainer.removeAllViews()
            renderedRowCount = 0
            renderedQuery = null
            return
        }
        val queriesChanged = renderedQuery != snapshot.query
        val previousCount = renderedRowCount
        val scroll = observedScrollView
        val preservedScrollY = if (!queriesChanged && previousCount > 0) scroll?.scrollY ?: 0 else 0
        rowsContainer.removeAllViews()
        renderedRowCount = 0
        if (!snapshot.loaded && snapshot.error == null) {
            renderedQuery = snapshot.query
            addEmptyMessage(context.getString(R.string.iw_catalog_loading))
            return
        }
        if (snapshot.error != null && !snapshot.loaded) {
            renderedQuery = snapshot.query
            return
        }
        if (snapshot.loaded && snapshot.totalCount == 0) {
            renderedQuery = snapshot.query
            addEmptyMessage(context.getString(R.string.iw_catalog_empty))
            return
        }
        if (snapshot.rows.isEmpty() && snapshot.query.isNotBlank()) {
            renderedQuery = snapshot.query
            addEmptyMessage(context.getString(R.string.iw_catalog_no_match, snapshot.query.trim()))
            return
        }
        val target = if (queriesChanged || previousCount <= 0) {
            PAGE_SIZE
        } else {
            previousCount
        }.coerceAtMost(snapshot.rows.size)
        renderRows(target)
        renderedQuery = snapshot.query
        if (scroll != null) {
            if (!queriesChanged && preservedScrollY > 0) {
                scroll.post { scroll.scrollTo(0, preservedScrollY) }
            } else if (queriesChanged) {
                scroll.post { scroll.scrollTo(0, 0) }
            }
        }
        if (renderedRowCount < snapshot.rows.size) rowsContainer.post { maybeLoadMoreRows() }
    }

    private fun appendNextPage() {
        renderRows(minOf(renderedRowCount + PAGE_SIZE, snapshot.rows.size))
        if (renderedRowCount < snapshot.rows.size) rowsContainer.post { maybeLoadMoreRows() }
    }

    private fun renderRows(target: Int) {
        val rows = snapshot.rows
        if (renderedRowCount >= target) return
        val end = target.coerceAtMost(rows.size)
        for (index in renderedRowCount until end) {
            rowsContainer.addView(
                buildRow(rows[index]),
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
        renderedRowCount = end
    }

    private fun maybeLoadMoreRows() {
        if (!sheetActive || renderedRowCount >= snapshot.rows.size) return
        val scroll = observedScrollView ?: return
        val scrollLoc = IntArray(2)
        val rowsLoc = IntArray(2)
        scroll.getLocationOnScreen(scrollLoc)
        rowsContainer.getLocationOnScreen(rowsLoc)
        val bottom = rowsLoc[1] + rowsContainer.height
        if (bottom <= scrollLoc[1] + scroll.height + dp(context, 240f)) {
            appendNextPage()
        }
    }

    private fun attachScrollWatcher() {
        if (observedScrollView != null) return
        var parentView = parent
        while (parentView != null) {
            if (parentView is ScrollView) {
                observedScrollView = parentView
                parentView.viewTreeObserver.addOnScrollChangedListener(scrollListener)
                parentView.post { maybeLoadMoreRows() }
                return
            }
            parentView = parentView.parent
        }
    }

    private fun detachScrollWatcher() {
        val scroll = observedScrollView ?: return
        if (scroll.viewTreeObserver.isAlive) {
            scroll.viewTreeObserver.removeOnScrollChangedListener(scrollListener)
        }
        observedScrollView = null
    }

    private fun addEmptyMessage(message: String) {
        rowsContainer.addView(
            sansText(context, message, 12f, R.color.iw_muted_2, lineSpacing = 1.4f),
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(context, 6f)
            },
        )
    }

    private fun buildRow(row: CatalogRow): View {
        val song = row.song
        val container = LinearLayout(context).apply { orientation = VERTICAL }
        val rowView = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(context, 44f)
            setPadding(0, dp(context, 8f), 0, dp(context, 8f))
        }
        val textBlock = LinearLayout(context).apply { orientation = VERTICAL }

        val title = TextView(context).apply {
            text = song.title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTextColor(context.getColor(R.color.iw_ink))
            typeface = if (song.title.any { GlyphRasterizer.isCjk(it) }) {
                resolveCjkTypeface(context)
            } else {
                Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
        }
        textBlock.addView(
            title,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        val metaParts = ArrayList<String>(5)
        song.composer?.takeIf { it.isNotBlank() }?.let { metaParts.add(it) }
        song.albumName?.takeIf { it.isNotBlank() }?.let { metaParts.add(it) }
        song.musicalKey?.takeIf { it.isNotBlank() }?.let {
            metaParts.add(context.getString(R.string.iw_catalog_key_format, it))
        }
        song.tempoBpm?.takeIf { it.isFinite() }?.let {
            metaParts.add("${it.roundToInt()} BPM")
        }
        song.durationSeconds?.takeIf { it.isFinite() }?.let {
            metaParts.add(formatClock(it))
        }
        if (metaParts.isNotEmpty()) {
            val meta = sansText(
                context,
                metaParts.joinToString(" · "),
                11f,
                R.color.iw_muted_2,
                lineSpacing = 1.25f,
            ).apply {
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
            }
            textBlock.addView(
                meta,
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(context, 4f)
                },
            )
        }

        val preview = song.lyricsPreview?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.iw_catalog_preview_fallback)
        val previewView = sansText(
            context,
            preview,
            11f,
            R.color.iw_muted_2,
            lineSpacing = 1.3f,
        ).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        textBlock.addView(
            previewView,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(context, 4f)
            },
        )

        if (row.state == CatalogRowState.FAILED) {
            val reason = row.failureReason?.takeIf { it.isNotBlank() }
                ?: context.getString(R.string.iw_catalog_failure_fallback)
            val reasonView = sansText(
                context,
                reason,
                11f,
                R.color.iw_danger,
                lineSpacing = 1.25f,
            ).apply {
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
            }
            textBlock.addView(
                reasonView,
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(context, 4f)
                },
            )
        }

        rowView.addView(
            textBlock,
            LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )

        val actionView = buildActionView(row)
        rowView.addView(
            actionView,
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(context, 10f)
            },
        )
        container.addView(
            rowView,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        row.actionError?.takeIf { it.isNotBlank() }?.let { message ->
            val actionErrorView = sansText(
                context,
                message,
                11f,
                R.color.iw_danger,
                lineSpacing = 1.25f,
            ).apply {
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
            }
            container.addView(
                actionErrorView,
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(context, 4f)
                    bottomMargin = dp(context, 6f)
                },
            )
        }

        val divider = View(context).apply {
            setBackgroundColor(context.getColor(R.color.iw_line))
        }
        container.addView(
            divider,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(context, 1f)),
        )
        return container
    }

    private fun buildActionView(row: CatalogRow): View {
        val song = row.song
        return when (row.state) {
            CatalogRowState.NOT_IMPORTED -> {
                val addEnabled = snapshot.importingHash == null &&
                    snapshot.pendingHash == null &&
                    selectingSongId == null
                primaryButton(context, context.getString(R.string.iw_catalog_add)) {
                    if (snapshot.importingHash == null &&
                        snapshot.pendingHash == null &&
                        selectingSongId == null
                    ) {
                        onImportRequested?.invoke(song)
                    }
                }.apply {
                    contentDescription = context.getString(R.string.iw_catalog_add_aria, song.title)
                    isEnabled = addEnabled
                    alpha = if (addEnabled) 1f else 0.45f
                    applyButtonMetrics(this, 44f, 12f, 8f, 10f, 0.10f)
                }
            }
            CatalogRowState.IMPORTING -> disabledActionButton(
                context.getString(R.string.iw_catalog_importing),
            )
            CatalogRowState.ANALYZING -> disabledActionButton(
                context.getString(R.string.iw_catalog_analyzing),
            )
            CatalogRowState.READY -> {
                when {
                    playingSongId == row.songId -> disabledActionButton(
                        context.getString(R.string.iw_catalog_playing),
                    ).apply {
                        contentDescription = context.getString(R.string.iw_catalog_playing)
                    }
                    selectingSongId == row.songId -> disabledActionButton(
                        context.getString(R.string.iw_catalog_loading_song),
                    )
                    else -> {
                        val playEnabled = selectingSongId == null && row.librarySong != null
                        primaryButton(context, context.getString(R.string.iw_play)) {
                            val librarySong = row.librarySong
                            if (selectingSongId == null && librarySong != null) {
                                onPlayRequested?.invoke(librarySong)
                            }
                        }.apply {
                            contentDescription = context.getString(R.string.iw_catalog_play_aria, song.title)
                            isEnabled = playEnabled
                            alpha = if (playEnabled) 1f else 0.45f
                            applyButtonMetrics(this, 44f, 14f, 8f, 10f, 0.10f)
                        }
                    }
                }
            }
            CatalogRowState.FAILED -> statusChip(
                context.getString(R.string.iw_catalog_failed),
                R.color.iw_danger,
            )
        }
    }

    private fun disabledActionButton(label: String): Button =
        primaryButton(context, label).apply {
            isEnabled = false
            alpha = 0.45f
            applyButtonMetrics(this, 44f, 12f, 8f, 10f, 0.10f)
        }

    private fun statusChip(label: String, colorRes: Int): TextView =
        TextView(context).apply {
            text = label
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8f)
            setTextColor(context.getColor(colorRes))
            letterSpacing = 0.08f
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(dp(context, 7f), dp(context, 4f), dp(context, 7f), dp(context, 4f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpf(context, 2f)
                setColor(context.getColor(R.color.iw_chip_bg))
                setStroke(dp(context, 1f), Design.argb(0.55f, context.getColor(colorRes)))
            }
        }

    private fun formatClock(seconds: Double): String {
        val total = floor(seconds.coerceAtLeast(0.0)).toInt()
        return String.format(Locale.ROOT, "%d:%02d", total / 60, total % 60)
    }

    private companion object {
        const val PAGE_SIZE = 30
    }
}
