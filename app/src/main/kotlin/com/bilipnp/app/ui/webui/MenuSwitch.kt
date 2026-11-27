package com.bilipnp.app.ui.webui

import com.bilipnp.app.ui.nativeui.UiNode

/** Match the identifier actually emitted by the local web page; do not treat a row's value or route as a switch. */
internal fun UiNode.switchFor(id: String): ((Boolean) -> Unit)? = when (this) {
    is UiNode.Switch -> write.takeIf { key == id }
    is UiNode.Text -> writeEnabled.takeIf { enabledKey == id }
    is UiNode.Range -> writeEnabled.takeIf { enabledKey == id }
    is UiNode.Slider -> writeEnabled.takeIf { enabledKey == id }
    is UiNode.Color -> writeEnabled.takeIf { enabledKey == id }
    is UiNode.Link -> writeEnabled.takeIf { enabledKey == id }
    else -> null
}
