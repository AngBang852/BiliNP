package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.view.View
import android.widget.FrameLayout

/** A page-sized scroll body with the title bar painted above it. Content keeps its normal
 * scrolling viewport but is allowed to draw under the translucent lower edge of the bar. */
internal class FadeHeaderScaffold(ctx: Context, private val content: View, private val header: View,
                                  private val topInset: Int = -1) : FrameLayout(ctx) {
    init {
        setBackgroundColor(UiTheme.sheet(ctx))
        isFocusableInTouchMode = true
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(header, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, android.view.Gravity.TOP))
        if (topInset > 0) {
            content.setPadding(content.paddingLeft, topInset, content.paddingRight, content.paddingBottom)
        } else {
            val applyInset = {
                if (header.height > 0 && content.paddingTop != header.height) {
                    content.setPadding(content.paddingLeft, header.height, content.paddingRight, content.paddingBottom)
                }
            }
            header.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> applyInset() }
            header.post(applyInset)
        }
    }
}
