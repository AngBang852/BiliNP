package com.bilipnp.app.ui.webui

import com.bilipnp.app.ui.nativeui.UiNode
import org.junit.Assert.*
import org.junit.Test

class MenuSwitchTest {
    @Test fun linkOpensByRouteButWritesOnlyThroughItsEnableKey() {
        var enabled = false
        val node = UiNode.Link("预览", "row:preview", "", "preview", "ui.preview.enabled", { enabled }, { enabled = it })
        assertNull(node.switchFor(node.pageId))
        assertNull(node.switchFor(node.key))
        node.switchFor(node.enabledKey)!!(true)
        assertTrue(node.readEnabled())
        node.switchFor(node.enabledKey)!!(false)
        assertFalse(node.readEnabled())
    }
    @Test fun valueEditingAndEnablingAreIndependent() {
        var raw = "original"
        var enabled = false
        val row = UiNode.Text("样式", "style.value", enabledKey = "style.on", read = { raw },
            write = { raw = it }, readEnabled = { enabled }, writeEnabled = { enabled = it })
        assertNull(row.switchFor("style.value")); assertNull(row.switchFor("other"))
        row.switchFor("style.on")!!(true)
        assertEquals("original", row.read()); assertTrue(row.readEnabled())
    }
    @Test fun simpleSwitchUsesItsOwnKeyAndNotesAreInert() {
        var value = true
        val row = UiNode.Switch("动效", "motion", read = { value }, write = { value = it })
        row.switchFor("motion")!!(false)
        assertFalse(row.read()); assertNull(UiNode.Note("提示").switchFor("motion"))
    }
}
