package com.bilipnp.app.ui.nativeui

import android.graphics.drawable.Drawable
import java.util.Collections
import java.util.WeakHashMap

/**
 * Every glass surface of the current window, so that one scroll invalidates all of them.
 *
 * Android scrolls by moving a cached render node: a card is *not* re-drawn while the finger moves,
 * so its backdrop cut would keep showing the frame from before the movement — which looks exactly
 * like an image glued to the card. Invalidating the surfaces on the window's scroll callback is what
 * makes the material follow the page in real time.
 *
 * References are weak: a recycled page cannot keep its surfaces alive.
 */
internal object GlassSurfaces {
    private val surfaces = Collections.newSetFromMap(WeakHashMap<Drawable, Boolean>())

    fun register(drawable: Drawable) { synchronized(surfaces) { surfaces.add(drawable) } }



    /** Test/diagnostic hook: how many surfaces are currently registered. */
    fun count(): Int = synchronized(surfaces) { surfaces.size }
}
