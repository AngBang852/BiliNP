package com.bilipnp.app.ui.nativemenu

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.Spring
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.bilipnp.app.feature.roam.SubtitleStylePolicy
import com.bilipnp.app.ui.nativeui.ColorWheelDialog
import com.bilipnp.app.ui.nativeui.UiNode
import com.bilipnp.app.ui.nativeui.UiPrefs
import org.json.JSONObject
import java.net.URL
import java.util.Locale

@Composable
internal fun NativeMenuApp(
    state: MenuUiState,
    status: Map<String, String>,
    onTab: (MenuTab) -> Unit,
    onNav: (String, String) -> Unit,
    onChanged: () -> Unit,
    onLogKind: (String) -> Unit,
    onLogDate: (String) -> Unit,
    onBack: () -> Unit,
    onRestart: () -> Unit,
    onClose: () -> Unit,
) {
    val repo = LocalContext.current.let { remember { MenuRepository(it) } }
    val colors = LocalNativeColors.current
    LaunchedEffect(state.tab, state.location, state.version) {
        when (state.tab) {
            MenuTab.FEATURE -> state.nodes = repo.nodes(state.location.pageId ?: "root")
            MenuTab.SETTINGS -> state.nodes = repo.nodes("settings")
            else -> Unit
        }
    }
    LaunchedEffect(state.tab, state.logKind, state.logDate, state.version) {
        if (state.tab == MenuTab.LOG) state.logData = repo.logEntries(state.logKind, state.logDate)
    }
    Box(Modifier.fillMaxSize()) {
        NativeBackdrop()
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            MenuHeader(state, onBack, onRestart, onClose)
            when (state.tab) {
                MenuTab.HOME -> HomePage(status)
                MenuTab.FEATURE, MenuTab.SETTINGS -> NodeList(state, onNav, onChanged)
                MenuTab.LOG -> LogPage(state, onLogKind, onLogDate)
            }
        }
        GlassDock(state.tab, onTab, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun NativeBackdrop() {
    val colors = LocalNativeColors.current
    val ctx = LocalContext.current
    val url = remember(ctx) { MenuRepository(ctx).wallpaper() }
    val bitmap by produceState<Bitmap?>(initialValue = null, url) {
        if (url != null) value = decodeBitmapUrl(url)
    }
    Box(Modifier.fillMaxSize().background(colors.background))
    bitmap?.let {
        Image(bitmap = it.asImageBitmap(), contentDescription = null,
            modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
    Box(
        Modifier.fillMaxSize().background(
            Brush.verticalGradient(
                listOf(Color(0x990D1020), Color(0xE60D1020), Color(0xF50D1020)),
            ),
        ),
    )
}

@Composable
private fun MenuHeader(
    state: MenuUiState,
    onBack: () -> Unit,
    onRestart: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = LocalNativeColors.current
    val title = when (state.tab) {
        MenuTab.HOME -> "哔哩NP"
        MenuTab.FEATURE -> state.location.title
        MenuTab.LOG -> "日志"
        MenuTab.SETTINGS -> "外观设置"
    }
    Row(
        Modifier.fillMaxWidth().padding(start = 12.dp, top = 12.dp, end = 8.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (state.tab == MenuTab.FEATURE && state.history.size > 1) {
            TextButton(onClick = onBack, contentPadding = PaddingValues(horizontal = 8.dp)) {
                Text("‹ 返回", color = colors.accent, fontSize = 16.sp)
            }
        } else {
            Spacer(Modifier.width(8.dp))
        }
        Column(Modifier.weight(1f).padding(start = 8.dp)) {
            Text(title, color = colors.text, fontSize = 25.sp, fontWeight = FontWeight.Bold)
            if (state.tab == MenuTab.HOME) {
                Text("让每一次打开，都更合心意", color = colors.secondary, fontSize = 12.sp)
            }
        }
        TextButton(onClick = onRestart) { Text("重启", color = colors.accent, fontSize = 13.sp) }
        TextButton(onClick = onClose) { Text("退出", color = colors.accent, fontSize = 13.sp) }
    }
}

@Composable
private fun HomePage(status: Map<String, String>) {
    val colors = LocalNativeColors.current
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, top = 8.dp, end = 16.dp, bottom = 118.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Surface(color = colors.cardStrong, shape = RoundedCornerShape(20.dp) ) {
                Column(Modifier.padding(20.dp)) {
                    Text("原生菜单", color = colors.accent, fontSize = 26.sp, fontWeight = FontWeight.Bold)
                    Text("Compose · 无网页 · 独立节点渲染", color = colors.secondary, fontSize = 13.sp)
                    Spacer(Modifier.height(16.dp))
                    Text("功能、历史配置和日志继续沿用现有数据源。", color = colors.text, fontSize = 14.sp)
                }
            }
        }
        item {
            Surface(
                color = colors.card,
                shape = RoundedCornerShape(18.dp),
                border = androidx.compose.foundation.BorderStroke(.5.dp, colors.divider.copy(alpha = .55f)),
            ) {
                Column {
                    status.entries.forEachIndexed { index, entry ->
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp)) {
                            Text(entry.key, color = colors.secondary, fontSize = 13.sp)
                            Spacer(Modifier.weight(1f))
                            Text(entry.value, color = colors.text, fontSize = 13.sp, textAlign = TextAlign.End)
                        }
                        if (index < status.size - 1) {
                            HorizontalDivider(
                                color = colors.divider.copy(alpha = .45f), thickness = .5.dp,
                                modifier = Modifier.padding(horizontal = 16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

private data class NodeGroup(val title: String?, val nodes: List<UiNode>)

@Composable
private fun NodeList(state: MenuUiState, onNav: (String, String) -> Unit, onChanged: () -> Unit) {
    var query by remember(state.location.pageId) { mutableStateOf("") }
    val sourceNodes = remember(state.nodes, query) {
        if (query.isBlank()) state.nodes
        else state.nodes.filter { it.title.contains(query, ignoreCase = true) }
    }
    val groups = remember(sourceNodes) {
        val result = ArrayList<NodeGroup>()
        var title: String? = null
        var rows = ArrayList<UiNode>()
        fun flush() {
            if (rows.isNotEmpty()) {
                result.add(NodeGroup(title, rows.toList()))
                rows = ArrayList()
            }
        }
        sourceNodes.forEach { node ->
            when (node) {
                is UiNode.Section -> { flush(); title = node.title }
                is UiNode.Note -> { flush(); result.add(NodeGroup(null, listOf(node))) }
                else -> rows.add(node)
            }
        }
        flush()
        result
    }
    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, top = 4.dp, end = 16.dp, bottom = 118.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (state.tab == MenuTab.FEATURE && state.history.size == 1) {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
                    placeholder = { Text("搜索设置项…", color = LocalNativeColors.current.secondary) },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp),
                )
            }
        }
        if (state.tab == MenuTab.FEATURE && state.history.size > 1) {
            item {
                Surface(
                    color = LocalNativeColors.current.card,
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.fillMaxWidth().clickable { onNav("feature:back", "返回上一级") },
                ) {
                    Text("‹ 返回上一级", color = LocalNativeColors.current.accent,
                        fontSize = 14.sp, modifier = Modifier.padding(14.dp))
                }
            }
        }
        itemsIndexed(groups, key = { i, group -> "${state.location.pageId}:${group.title}:$i" }) { _, group ->
            if (group.title != null) {
                Text(
                    group.title, color = LocalNativeColors.current.secondary,
                    fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(start = 6.dp, top = 8.dp, bottom = 0.dp),
                )
            }
            Surface(
                color = LocalNativeColors.current.card,
                shape = RoundedCornerShape(18.dp),
                border = androidx.compose.foundation.BorderStroke(
                    .5.dp, LocalNativeColors.current.divider.copy(alpha = .55f),
                ),
            ) {
                Column {
                    group.nodes.forEachIndexed { index, node ->
                        NodeCard(node, onNav, onChanged)
                        if (index < group.nodes.lastIndex) {
                            HorizontalDivider(
                                color = LocalNativeColors.current.divider.copy(alpha = .45f),
                                thickness = .5.dp,
                                modifier = Modifier.padding(horizontal = 14.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NodeCard(node: UiNode, onNav: (String, String) -> Unit, onChanged: () -> Unit) {
    Column {
        when (node) {
            is UiNode.Switch -> RowShell(node.title, node.summary, onClick = {
                node.write(!node.read()); onChanged()
            }) { NativeSwitch(node.read(), { node.write(it); onChanged() }) }
            is UiNode.Link -> RowShell(node.title, node.summary, onClick = { onNav(node.pageId, node.title) }) {
                NativeSwitch(node.readEnabled(), { node.writeEnabled(it); onChanged() })
            }
            is UiNode.Nav -> RowShell(node.title, node.summary, onClick = { onNav(node.pageId, node.title) }) { Chevron() }
            is UiNode.Action -> RowShell(node.title, node.summary, danger = node.danger, onClick = { node.run(); onChanged() }) { Chevron() }
            is UiNode.Cycle -> RowShell(node.title, node.summary, onClick = { node.write(node.nextValue()); onChanged() }) {
                ValueChip(node.currentLabel())
            }
            is UiNode.Text -> TextNode(node, onChanged)
            is UiNode.Range -> RangeNode(node, onChanged)
            is UiNode.Slider -> SliderNode(node, onChanged)
            is UiNode.Color -> ColorNode(node, onChanged)
            is UiNode.Radio -> RadioNode(node, onChanged)
            is UiNode.CheckList -> RowShell(node.title, node.summary, onClick = { onNav(node.pageId, node.title) }) { Chevron() }
            is UiNode.Buttons -> ButtonsNode(node.title, node.summary, node.items, onChanged)
            is UiNode.Thumb -> ThumbNode(node, onChanged)
            is UiNode.MenuButtons -> MenuButtonsNode(node, onChanged)
            is UiNode.SearchBox -> SearchBoxNode(node, onChanged)
            is UiNode.SubtitlePreview -> SubtitlePreviewNode(node)
            is UiNode.Info -> RowShell(node.title, node.summary) { }
            else -> RowShell(node.title, "") { }
        }
    }
}

@Composable
private fun RowShell(
    title: String,
    summary: String,
    danger: Boolean = false,
    onClick: (() -> Unit)? = null,
    trailing: @Composable () -> Unit,
) {
    val colors = LocalNativeColors.current
    Row(
        Modifier.fillMaxWidth().let { base ->
            if (onClick != null) base.clickable { onClick() } else base
        }.padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = if (danger) Color(0xFFFF6B81) else colors.text, fontSize = 15.sp)
            if (summary.isNotBlank()) {
                Text(summary, color = colors.secondary, fontSize = 12.sp, modifier = Modifier.padding(top = 3.dp))
            }
        }
        trailing()
    }
}

@Composable
private fun NativeSwitch(checked: Boolean, onChange: (Boolean) -> Unit) {
    Switch(checked = checked, onCheckedChange = onChange)
}

@Composable
private fun Chevron() {
    Text("›", color = LocalNativeColors.current.secondary, fontSize = 25.sp)
}

@Composable
private fun ValueChip(value: String) {
    val colors = LocalNativeColors.current
    Surface(color = colors.cardStrong, shape = RoundedCornerShape(999.dp)) {
        Text(value, color = colors.accent, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp))
    }
}

@Composable
private fun TextNode(node: UiNode.Text, onChanged: () -> Unit) {
    val colors = LocalNativeColors.current
    var value by remember(node.key) { mutableStateOf(node.read()) }
    Column(Modifier.padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(node.title, color = colors.text, fontSize = 15.sp)
                if (node.summary.isNotBlank()) Text(node.summary, color = colors.secondary, fontSize = 12.sp)
            }
            if (node.enabledKey != null) NativeSwitch(node.readEnabled(), { node.writeEnabled(it); onChanged() })
        }
        OutlinedTextField(
            value = value,
            onValueChange = { value = it },
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp).onFocusChanged {
                if (!it.isFocused && value != node.read()) { node.write(value); onChanged() }
            },
            minLines = node.lines.coerceAtLeast(1),
            maxLines = (node.lines + 2).coerceAtLeast(3),
            placeholder = { Text(node.hint, color = colors.secondary) },
            textStyle = LocalTextStyle.current.copy(color = colors.text, fontSize = 13.sp),
        )
    }
}

@Composable
private fun RangeNode(node: UiNode.Range, onChanged: () -> Unit) {
    val colors = LocalNativeColors.current
    var min by remember(node.key) { mutableStateOf(node.readMin()) }
    var max by remember(node.key) { mutableStateOf(node.readMax()) }
    fun save() {
        if (min != node.readMin() || max != node.readMax()) { node.write(min, max); onChanged() }
    }
    Column(Modifier.padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(node.title, color = colors.text, fontSize = 15.sp)
                if (node.summary.isNotBlank()) Text(node.summary, color = colors.secondary, fontSize = 12.sp)
            }
            NativeSwitch(node.readEnabled(), { node.writeEnabled(it); onChanged() })
        }
        Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                value = min, onValueChange = { min = it },
                modifier = Modifier.weight(1f).onFocusChanged { if (!it.isFocused) save() },
                placeholder = { Text("下限") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            Text(" ～ ", color = colors.secondary)
            OutlinedTextField(
                value = max, onValueChange = { max = it },
                modifier = Modifier.weight(1f).onFocusChanged { if (!it.isFocused) save() },
                placeholder = { Text("上限") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            )
            if (node.unit.isNotBlank()) Text(node.unit, color = colors.secondary, modifier = Modifier.padding(start = 6.dp))
        }
    }
}

@Composable
private fun SliderNode(node: UiNode.Slider, onChanged: () -> Unit) {
    val colors = LocalNativeColors.current
    var value by remember(node.key) { mutableStateOf(node.read()) }
    Column(Modifier.padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(node.title, color = colors.text, fontSize = 15.sp)
                if (node.summary.isNotBlank()) Text(node.summary, color = colors.secondary, fontSize = 12.sp)
            }
            Text(node.display(value), color = colors.accent, fontSize = 13.sp)
            if (node.enabledKey != null) NativeSwitch(node.readEnabled(), { node.writeEnabled(it); onChanged() })
        }
        Slider(
            value = value.toFloat(),
            onValueChange = { value = it.toInt() },
            onValueChangeFinished = { node.write(value); onChanged() },
            valueRange = node.min.toFloat()..node.max.toFloat(),
            steps = ((node.max - node.min) / node.step - 1).coerceAtLeast(0),
        )
    }
}

@Composable
private fun ColorNode(node: UiNode.Color, onChanged: () -> Unit) {
    val colors = LocalNativeColors.current
    val ctx = LocalContext.current
    Column(Modifier.padding(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(node.title, color = colors.text, fontSize = 15.sp)
                if (node.summary.isNotBlank()) Text(node.summary, color = colors.secondary, fontSize = 12.sp)
            }
            if (node.enabledKey != null) NativeSwitch(node.readEnabled(), { node.writeEnabled(it); onChanged() })
        }
        Row(Modifier.padding(top = 10.dp), horizontalArrangement = Arrangement.spacedBy(9.dp)) {
            node.palette.forEach { hex ->
                val color = runCatching { Color(SubtitleStylePolicy.parseColor(hex) ?: 0) }.getOrDefault(Color.Transparent)
                Box(
                    Modifier.size(30.dp).clip(CircleShape).background(color)
                        .border(if (node.read().equals(hex, true)) 2.dp else 1.dp,
                            if (node.read().equals(hex, true)) colors.accent else colors.divider, CircleShape)
                        .clickable { node.write(hex); onChanged() },
                )
            }
            TextButton(onClick = {
                ColorWheelDialog.show(ctx, node.read()) { hex -> node.write(hex); onChanged() }
            }) { Text("色盘", color = colors.accent) }
        }
    }
}

@Composable
private fun RadioNode(node: UiNode.Radio, onChanged: () -> Unit) {
    val colors = LocalNativeColors.current
    Column(Modifier.padding(horizontal = 14.dp, vertical = 8.dp)) {
        Text(node.title, color = colors.text, fontSize = 15.sp, modifier = Modifier.padding(bottom = 4.dp))
        if (node.summary.isNotBlank()) Text(node.summary, color = colors.secondary, fontSize = 12.sp)
        if (node.dropdown) {
            var expanded by remember { mutableStateOf(false) }
            Box {
                TextButton(onClick = { expanded = true }) {
                    Text(node.options.firstOrNull { it.first == node.read() }?.second ?: node.read(), color = colors.accent)
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    node.options.forEach { (value, label) ->
                        DropdownMenuItem(text = { Text(label) }, onClick = { node.write(value); expanded = false; onChanged() })
                    }
                }
            }
        } else {
            node.options.forEach { (value, label) ->
                Row(Modifier.fillMaxWidth().clickable { node.write(value); onChanged() }, verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = node.read() == value, onClick = { node.write(value); onChanged() })
                    Text(label, color = colors.text, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    node.optionAction?.invoke(value)?.let { action ->
                        TextButton(onClick = { action.run(); onChanged() }) {
                            Text(action.label, color = if (action.danger) Color(0xFFFF6B81) else colors.accent, fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ButtonsNode(title: String, summary: String, items: List<UiNode.Buttons.Item>, onChanged: () -> Unit) {
    val colors = LocalNativeColors.current
    Column(Modifier.padding(14.dp)) {
        if (title.isNotBlank()) Text(title, color = colors.text, fontSize = 15.sp)
        if (summary.isNotBlank()) Text(summary, color = colors.secondary, fontSize = 12.sp)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items.forEach { item ->
                TextButton(onClick = { item.run(); onChanged() }) {
                    Text(item.label, color = if (item.danger) Color(0xFFFF6B81) else colors.accent, fontSize = 13.sp)
                }
            }
        }
    }
}

@Composable
private fun ThumbNode(node: UiNode.Thumb, onChanged: () -> Unit) {
    val colors = LocalNativeColors.current
    Column(Modifier.padding(14.dp)) {
        ThumbImage(node.url, node.wide)
        Text(node.title, color = colors.text, fontSize = 15.sp, modifier = Modifier.padding(top = 8.dp))
        if (node.summary.isNotBlank()) Text(node.summary, color = colors.secondary, fontSize = 12.sp)
        if (node.items.isNotEmpty()) ButtonsNode("", "", node.items, onChanged)
    }
}

private fun decodeBitmapUrl(url: String): Bitmap? = runCatching {
    val bytes = if (url.startsWith("data:")) {
        android.util.Base64.decode(url.substringAfter(','), android.util.Base64.DEFAULT)
    } else {
        val conn = URL(url).openConnection().apply {
            connectTimeout = 4500
            readTimeout = 4500
            setRequestProperty("User-Agent", "Mozilla/5.0")
            setRequestProperty("Referer", "https://www.bilibili.com/")
        }
        conn.getInputStream().use { it.readBytes() }
    }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
}.getOrNull()

@Composable
private fun ThumbImage(url: String, wide: Boolean) {
    val bitmap by produceState<Bitmap?>(initialValue = null, url) {
        value = decodeBitmapUrl(url)
    }
    val colors = LocalNativeColors.current
    Box(
        Modifier.fillMaxWidth().height(if (wide) 110.dp else 180.dp)
            .clip(RoundedCornerShape(12.dp)).background(colors.cardStrong),
        contentAlignment = Alignment.Center,
    ) {
        val current = bitmap
        if (current != null) {
            Image(
                bitmap = current.asImageBitmap(), contentDescription = null,
                modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
            )
        } else {
            Text("图片加载中", color = LocalNativeColors.current.secondary, fontSize = 12.sp)
        }
    }
}

@Composable
private fun MenuButtonsNode(node: UiNode.MenuButtons, onChanged: () -> Unit) {
    val colors = LocalNativeColors.current
    Column(Modifier.padding(14.dp)) {
        Text(node.title, color = colors.text, fontSize = 15.sp)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            node.items.forEach { item ->
                var expanded by remember { mutableStateOf(false) }
                Box {
                    TextButton(onClick = { expanded = true }) { Text(item.current, color = colors.accent) }
                    DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                        item.options.forEach { (value, label) ->
                            DropdownMenuItem(text = { Text(label) }, onClick = {
                                item.onPick(value); expanded = false; onChanged()
                            })
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchBoxNode(node: UiNode.SearchBox, onChanged: () -> Unit) {
    val colors = LocalNativeColors.current
    var value by remember(node.key) { mutableStateOf(node.read()) }
    Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = value,
            onValueChange = { value = it; node.write(it) },
            modifier = Modifier.weight(1f),
            placeholder = { Text(node.hint, color = colors.secondary) },
            singleLine = true,
        )
        TextButton(onClick = { node.onSearch(); onChanged() }) { Text("搜索", color = colors.accent) }
    }
}

@Composable
private fun SubtitlePreviewNode(node: UiNode.SubtitlePreview) {
    val colors = LocalNativeColors.current
    val spec = node.read()
    Surface(color = Color(0xFF121212), shape = RoundedCornerShape(12.dp)) {
        Text(
            node.sample.ifBlank { "字幕预览效果 Subtitle Preview" },
            color = spec.fillColorArgb?.let { Color(it) } ?: Color.White,
            fontSize = if (spec.fontSizeSp > 0) spec.fontSizeSp.sp else 20.sp,
            fontWeight = if (spec.bold) FontWeight.Bold else FontWeight.Normal,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(18.dp),
            style = LocalTextStyle.current.copy(
                shadow = if (spec.shadow) Shadow(color = Color.Black, blurRadius = spec.shadowRadius) else null,
            ),
        )
    }
}

@Composable
private fun LogPage(state: MenuUiState, onKind: (String) -> Unit, onDate: (String) -> Unit) {
    val colors = LocalNativeColors.current
    val data = state.logData
    val dates = data.optJSONArray("dates")?.let { arr -> List(arr.length()) { arr.optString(it) } } ?: emptyList()
    val entries = data.optJSONArray("entries") ?: org.json.JSONArray()
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { onKind("run") }) {
                Text("运行日志", color = if (state.logKind == "run") colors.accent else colors.secondary)
            }
            TextButton(onClick = { onKind("crash") }) {
                Text("崩溃日志", color = if (state.logKind == "crash") colors.accent else colors.secondary)
            }
            Spacer(Modifier.weight(1f))
            var expanded by remember { mutableStateOf(false) }
            Box {
                TextButton(onClick = { expanded = true }) {
                    Text(state.logDate.ifBlank { "日期" }, color = colors.accent)
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    dates.forEach { date ->
                        DropdownMenuItem(text = { Text(date) }, onClick = { onDate(date); expanded = false })
                    }
                }
            }
        }
        Text(data.optString("hint"), color = colors.secondary, fontSize = 12.sp,
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 2.dp))
        LazyColumn(
            Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 16.dp, top = 6.dp, end = 16.dp, bottom = 118.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            itemsIndexed(List(entries.length()) { entries.optJSONObject(it) ?: JSONObject() }, key = { i, _ -> i }) { _, entry ->
                val level = entry.optString("level", "I")
                val levelColor = when (level.uppercase(Locale.US)) {
                    "E", "A", "F" -> Color(0xFFFF6B81)
                    "W" -> Color(0xFFFFC857)
                    else -> colors.accent
                }
                Surface(color = colors.card, shape = RoundedCornerShape(13.dp)) {
                    Column(Modifier.padding(12.dp)) {
                        Row {
                            Text(level.ifBlank { "L" }, color = levelColor, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            Text(" ${entry.optString("tag")}", color = colors.secondary, fontSize = 11.sp)
                            Spacer(Modifier.weight(1f))
                            Text(entry.optString("time"), color = colors.secondary, fontSize = 11.sp)
                        }
                        Text(entry.optString("message"), color = colors.text, fontSize = 12.sp,
                            modifier = Modifier.padding(top = 5.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun DockBlurImage() {
    val ctx = LocalContext.current
    val url = remember(ctx) { MenuRepository(ctx).wallpaper() }
    val bitmap by produceState<Bitmap?>(initialValue = null, url) {
        if (url != null) value = decodeBitmapUrl(url)
    }
    val current = bitmap ?: return
    AndroidView(
        factory = { context ->
            android.widget.ImageView(context).apply {
                setImageBitmap(current)
                scaleType = android.widget.ImageView.ScaleType.CENTER_CROP
                alpha = .72f
                if (android.os.Build.VERSION.SDK_INT >= 31) {
                    setRenderEffect(
                        android.graphics.RenderEffect.createBlurEffect(
                            24f, 24f, android.graphics.Shader.TileMode.CLAMP,
                        ),
                    )
                }
            }
        },
        modifier = Modifier.fillMaxWidth().height(56.dp).clip(RoundedCornerShape(32.dp)),
    )
}

@Composable
private fun GlassDock(selected: MenuTab, onSelect: (MenuTab) -> Unit, modifier: Modifier = Modifier) {
    val colors = LocalNativeColors.current
    val tabs = MenuTab.entries
    Box(
        modifier = modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 18.dp)
            .clip(RoundedCornerShape(32.dp))
            .background(colors.dock)
            .border(1.dp, Brush.verticalGradient(
                listOf(Color.White.copy(alpha = .34f), colors.accent.copy(alpha = .24f)),
            ), RoundedCornerShape(32.dp))
            .padding(5.dp),
    ) {
        DockBlurImage()
        BoxWithConstraints(Modifier.fillMaxWidth().height(56.dp)) {
            val itemWidth = maxWidth / tabs.size
            val selectedIndex = tabs.indexOf(selected).coerceIn(0, tabs.lastIndex)
            val offset by animateDpAsState(
                targetValue = itemWidth * selectedIndex,
                animationSpec = spring(
                    dampingRatio = Spring.DampingRatioMediumBouncy,
                    stiffness = Spring.StiffnessMediumLow,
                ),
                label = "dockPill",
            )
            Box(
                Modifier.offset(x = offset).width(itemWidth).fillMaxHeight()
                    .clip(RoundedCornerShape(26.dp)).background(colors.pill)
                    .border(1.dp, Color.White.copy(alpha = .18f), RoundedCornerShape(26.dp)),
            )
            Box(
                Modifier.fillMaxSize().clip(RoundedCornerShape(26.dp))
                    .background(Brush.verticalGradient(
                        listOf(Color.White.copy(alpha = .12f), Color.Transparent),
                    )),
            )
            Row(Modifier.fillMaxSize()) {
                tabs.forEach { tab ->
                    val active = tab == selected
                    Column(
                        Modifier.width(itemWidth).fillMaxHeight().clip(RoundedCornerShape(26.dp))
                            .clickable { onSelect(tab) },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Text(
                            tab.label,
                            color = if (active) colors.text else colors.secondary,
                            fontSize = if (active) 14.sp else 13.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        }
    }
}
