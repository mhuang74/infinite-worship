package org.infiniteworship.android.ui

import android.content.Context
import android.util.AttributeSet
import android.view.KeyEvent
import android.widget.Button
import android.widget.FrameLayout

/**
 * Root content FrameLayout that intercepts the OpenDesign hardware shortcuts
 * (Space, R, F) before focused children can consume them. Android consumes the
 * first key after touch while leaving touch mode, so an ACTION_UP without a
 * matching handled ACTION_DOWN still triggers the shortcut. Focused buttons,
 * switches and clickable controls keep their own Space activation, matching
 * OpenDesign's `tag === 'BUTTON'` guard.
 */
class ShortcutRootLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    var onShortcutKey: ((Int) -> Unit)? = null
    private var handledDownKeyCode = 0

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.isCtrlPressed || event.isAltPressed || event.isMetaPressed) {
            return super.dispatchKeyEvent(event)
        }
        val keyCode = event.keyCode
        return when (keyCode) {
            KeyEvent.KEYCODE_SPACE -> {
                val focused = findFocus()
                if (focused is Button || focused is IwSwitch ||
                    (focused != null && focused !== this && focused.isClickable)
                ) {
                    super.dispatchKeyEvent(event)
                } else if (focused is IwSlider) {
                    true
                } else {
                    dispatchShortcut(event, keyCode)
                }
            }
            KeyEvent.KEYCODE_R,
            KeyEvent.KEYCODE_F,
            -> dispatchShortcut(event, keyCode)
            else -> super.dispatchKeyEvent(event)
        }
    }

    private fun dispatchShortcut(event: KeyEvent, keyCode: Int): Boolean {
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    handledDownKeyCode = keyCode
                    onShortcutKey?.invoke(keyCode)
                }
            }
            KeyEvent.ACTION_UP -> {
                if (handledDownKeyCode != keyCode) onShortcutKey?.invoke(keyCode)
                if (handledDownKeyCode == keyCode) handledDownKeyCode = 0
            }
        }
        return true
    }
}
