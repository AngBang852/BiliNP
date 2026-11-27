package com.bilipnp.app.ui.nativeui

import android.graphics.Matrix

/**
 * Window-space mapping for the glass backdrop.
 *
 * A real backdrop filter is a window onto what is behind it: the pixel shown at screen position
 * `p` is the backdrop pixel at `p`. The mapping therefore lives in **window coordinates** —
 *
 *     bitmap = (surfaceWindowPosition + localPixel - sceneWindowPosition) * bitmapSize / sceneSize
 *
 * — never in the surface's own coordinates. Getting this wrong is what makes a card look like the
 * wallpaper is pasted on it and travels with it while the page scrolls.
 *
 * The scalar helpers are pure so the mapping can be unit tested without Android graphics.
 */
internal object GlassMapping {
    /** Backdrop bitmap pixels per scene pixel in one axis. */
    fun factor(sceneSize: Int, bitmapSize: Int): Float =
        if (sceneSize <= 0) 1f else bitmapSize.toFloat() / sceneSize

    /** One scene coordinate (relative to the scene origin) in backdrop bitmap pixels. */
    fun toBitmap(sceneCoord: Int, sceneOrigin: Int, sceneSize: Int, bitmapSize: Int): Float =
        if (sceneSize <= 0) 0f else (sceneCoord - sceneOrigin).toFloat() * bitmapSize / sceneSize

    /**
     * Matrix mapping the surface's own drawing coordinates to the backdrop bitmap, so that the
     * backdrop stays pinned to the window while the surface itself scrolls.
     */
    fun matrix(
        ownerX: Int, ownerY: Int,
        sceneX: Int, sceneY: Int,
        sceneWidth: Int, sceneHeight: Int,
        bitmapWidth: Int, bitmapHeight: Int,
        out: Matrix,
    ): Matrix {
        out.setScale(factor(sceneWidth, bitmapWidth), factor(sceneHeight, bitmapHeight))
        out.postTranslate(
            toBitmap(ownerX, sceneX, sceneWidth, bitmapWidth),
            toBitmap(ownerY, sceneY, sceneHeight, bitmapHeight),
        )
        return out
    }
}