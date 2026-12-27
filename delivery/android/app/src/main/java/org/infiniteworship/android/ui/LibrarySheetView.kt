package org.infiniteworship.android.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import org.infiniteworship.android.Design
import org.infiniteworship.android.R
import org.infiniteworship.android.library.LibrarySnapshot
import org.infiniteworship.android.model.Song
import org.infiniteworship.android.model.SongStatus
import org.infiniteworship.android.visual.GlyphRasterizer
import java.util.Locale
import kotlin.math.floor

/**
 * OpenDesign Library sheet body (issue #94): status/Refresh row, error banner
 * with Retry, seed-first rows with status chips, inline removal confirmation,
 * and selecting/removing states.
 */
class LibrarySheetView(context: Context) : LinearLayout(context) {

    var onRefreshRequested: (() -> Unit)? = null
    var onRetryRequested: (() -> Unit)? = null
    var onSongSelected: ((Song) -> Unit)? = null
    var onRemoveConfirmed: ((Song) -> Unit)? = null

    private var snapshot = LibrarySnapshot(
        songs = emptyList(),
        initialized = false,
        refreshing = false,
        error = null,
    )
    private var selectingSongId: String? = null
    private var removingSongId: String? = null
    private var confirmingSongId: String? = null

    private val statusMeta: TextView
    private val refreshButton: Button
    private val errorBanner: LinearLayout
    private val errorText: TextView
    private val retryButton: Button
    private val rowsContainer: LinearLayout

    init {
        orientation = VERTICAL

        val header = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusMeta = monoText(
            context,
            context.getString(R.string.iw_library_loading),
            8f,
            R.color.iw_muted_2,
            tracking = 0.10f,
        )
        header.addView(statusMeta, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        refreshButton = ghostButton(context, context.getString(R.string.iw_library_refresh)) {
            onRefreshRequested?.invoke()
        }.apply {
            contentDescription = context.getString(R.string.iw_library_refresh_aria)
        }
        applyButtonMetrics(refreshButton, 44f, 12f, 8f, 10f, 0.11f)
        header.addView(
            refreshButton,
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(context, 12f)
            },
        )
        addView(
            header,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(context, 18f)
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
            contentDescription = context.getString(R.string.iw_library_retry_aria)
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

    fun render(snapshot: LibrarySnapshot) {
        this.snapshot = snapshot
        val ids = snapshot.songs.mapTo(HashSet()) { it.songId }
        if (selectingSongId != null && selectingSongId !in ids) selectingSongId = null
        if (removingSongId != null && removingSongId !in ids) removingSongId = null
        if (confirmingSongId != null && confirmingSongId !in ids) confirmingSongId = null
        updateChrome()
        rebuildRows()
    }

    fun setSelecting(songId: String?) {
        if (selectingSongId == songId) return
        selectingSongId = songId
        if (songId != null) confirmingSongId = null
        updateChrome()
        rebuildRows()
    }

    fun setRemoving(songId: String?) {
        if (removingSongId == songId) return
        removingSongId = songId
        if (songId != null) confirmingSongId = null
        updateChrome()
        rebuildRows()
    }

    fun destroy() {
        rowsContainer.removeAllViews()
        onRefreshRequested = null
        onRetryRequested = null
        onSongSelected = null
        onRemoveConfirmed = null
    }

    private fun updateChrome() {
        statusMeta.text = when {
            !snapshot.initialized -> context.getString(R.string.iw_library_loading)
            snapshot.refreshing -> context.getString(R.string.iw_library_refreshing)
            else -> context.getString(R.string.iw_library_count, snapshot.songs.size)
        }
        val actionsBusy = selectingSongId != null || removingSongId != null
        refreshButton.isEnabled = !snapshot.refreshing && !actionsBusy
        refreshButton.alpha = if (refreshButton.isEnabled) 1f else 0.45f

        val message = snapshot.error
        if (message.isNullOrBlank()) {
            errorBanner.visibility = View.GONE
            errorText.text = ""
        } else {
            errorBanner.visibility = View.VISIBLE
            errorText.text = message
        }
        retryButton.isEnabled = !snapshot.refreshing && !actionsBusy
        retryButton.alpha = if (retryButton.isEnabled) 1f else 0.45f
    }

    private fun rebuildRows() {
        rowsContainer.removeAllViews()
        if (!snapshot.initialized) {
            addEmptyMessage(context.getString(R.string.iw_library_loading))
            return
        }
        if (snapshot.songs.isEmpty()) {
            addEmptyMessage(context.getString(R.string.iw_library_empty))
            rowsContainer.addView(
                helpText(context, context.getString(R.string.iw_library_empty_help)),
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(context, 6f)
                },
            )
            return
        }
        for (song in snapshot.songs) {
            rowsContainer.addView(
                buildRow(song),
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
            )
        }
    }

    private fun addEmptyMessage(message: String) {
        rowsContainer.addView(
            sansText(context, message, 12f, R.color.iw_muted_2, lineSpacing = 1.4f),
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(context, 6f)
            },
        )
    }

    private fun buildRow(song: Song): View {
        val isSelecting = selectingSongId == song.songId
        val isRemoving = removingSongId == song.songId
        val isConfirming = confirmingSongId == song.songId
        val actionsBusy = selectingSongId != null || removingSongId != null
        val selectable = song.status == SongStatus.READY && !actionsBusy && !isConfirming

        val container = LinearLayout(context).apply { orientation = VERTICAL }
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(context, 44f)
            setPadding(0, dp(context, 8f), 0, dp(context, 8f))
        }

        val selectArea = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(context, 44f)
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

        val metaParts = ArrayList<String>(2)
        val composer = song.composer?.takeIf { it.isNotBlank() }
        if (composer != null) {
            metaParts.add(composer)
        } else {
            song.source.takeIf { it.isNotBlank() }?.let { metaParts.add(it.uppercase(Locale.ROOT)) }
        }
        song.duration?.let { metaParts.add(formatClock(it)) }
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
        if (song.status == SongStatus.FAILED && !song.failureReason.isNullOrBlank()) {
            val reason = sansText(
                context,
                song.failureReason,
                11f,
                R.color.iw_danger,
                lineSpacing = 1.25f,
            ).apply {
                maxLines = 3
                ellipsize = TextUtils.TruncateAt.END
            }
            textBlock.addView(
                reason,
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(context, 4f)
                },
            )
        }
        selectArea.addView(
            textBlock,
            LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )

        val chipLabel = when {
            isSelecting -> context.getString(R.string.iw_library_selecting)
            isRemoving -> context.getString(R.string.iw_library_removing)
            else -> song.status.wire.uppercase(Locale.ROOT)
        }
        val chipColorRes = when (song.status) {
            SongStatus.READY -> R.color.iw_cyan
            SongStatus.PENDING, SongStatus.PROCESSING -> R.color.iw_amber
            SongStatus.FAILED -> R.color.iw_danger
        }
        val chip = TextView(context).apply {
            text = chipLabel
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 8f)
            setTextColor(context.getColor(chipColorRes))
            letterSpacing = 0.08f
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(dp(context, 7f), dp(context, 4f), dp(context, 7f), dp(context, 4f))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dpf(context, 2f)
                setColor(context.getColor(R.color.iw_chip_bg))
                setStroke(dp(context, 1f), Design.argb(0.55f, context.getColor(chipColorRes)))
            }
        }
        selectArea.addView(
            chip,
            LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(context, 10f)
            },
        )

        if (selectable) {
            selectArea.isClickable = true
            selectArea.isFocusable = true
            selectArea.contentDescription = context.getString(R.string.iw_library_select_aria, song.title)
            Design.applyFocusRing(selectArea)
            selectArea.setOnClickListener {
                if (selectingSongId == null && removingSongId == null) {
                    onSongSelected?.invoke(song)
                }
            }
        } else {
            selectArea.isClickable = false
            selectArea.isFocusable = false
            selectArea.contentDescription = null
        }
        row.addView(
            selectArea,
            LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
        )

        if (!isConfirming) {
            val remove = ghostButton(context, context.getString(R.string.iw_library_remove)) {
                if (selectingSongId == null && removingSongId == null) {
                    confirmingSongId = song.songId
                    rebuildRows()
                }
            }.apply {
                setTextColor(context.getColor(R.color.iw_danger))
                contentDescription = context.getString(R.string.iw_library_remove_aria, song.title)
                isEnabled = !actionsBusy
                alpha = if (isEnabled) 1f else 0.45f
            }
            applyButtonMetrics(remove, 44f, 10f, 8f, 9f, 0.10f)
            row.addView(
                remove,
                LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(context, 8f)
                },
            )
        }
        container.addView(
            row,
            LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
        )

        if (isConfirming) {
            val confirmRow = LinearLayout(context).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(context, 4f), 0, dp(context, 8f))
            }
            val prompt = sansText(
                context,
                context.getString(R.string.iw_library_remove_confirm),
                11f,
                R.color.iw_danger,
                lineSpacing = 1.25f,
            )
            confirmRow.addView(
                prompt,
                LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            val cancel = ghostButton(context, context.getString(R.string.iw_library_cancel)) {
                confirmingSongId = null
                rebuildRows()
            }.apply {
                contentDescription = context.getString(R.string.iw_library_cancel)
            }
            applyButtonMetrics(cancel, 44f, 10f, 8f, 9f, 0.10f)
            val confirm = ghostButton(context, context.getString(R.string.iw_library_remove)) {
                confirmingSongId = null
                removingSongId = song.songId
                updateChrome()
                rebuildRows()
                onRemoveConfirmed?.invoke(song)
            }.apply {
                setTextColor(context.getColor(R.color.iw_danger))
                contentDescription = context.getString(R.string.iw_library_remove_confirm_aria, song.title)
            }
            applyButtonMetrics(confirm, 44f, 10f, 8f, 9f, 0.10f)
            confirmRow.addView(
                cancel,
                LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(context, 8f)
                },
            )
            confirmRow.addView(
                confirm,
                LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(context, 6f)
                },
            )
            container.addView(
                confirmRow,
                LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT),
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

    private fun formatClock(seconds: Double): String {
        val total = floor(seconds.coerceAtLeast(0.0)).toInt()
        return String.format(Locale.ROOT, "%d:%02d", total / 60, total % 60)
    }
}
