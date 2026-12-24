package com.starry.clipboardtool.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.starry.clipboardtool.AppState
import com.starry.clipboardtool.sync.SyncService
import com.starry.clipboardtool.data.Entry
import com.starry.clipboardtool.sync.ClipboardEvents
import com.starry.clipboardtool.ui.theme.ContentPasteIcon
import com.starry.clipboardtool.ui.theme.PcBadge
import com.starry.clipboardtool.ui.theme.PcBadgeDark
import com.starry.clipboardtool.ui.theme.PhoneBadge
import com.starry.clipboardtool.ui.theme.PhoneBadgeDark
import com.starry.clipboardtool.util.MediaSaver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HistoryScreen(onOpenSettings: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var refresh by remember { mutableIntStateOf(0) }
    var search by remember { mutableStateOf("") }
    var typeFilter by remember { mutableStateOf("") } // "" | text | image | file
    var sourceFilter by remember { mutableStateOf("") } // "" | local | pc
    var sourceMenuOpen by remember { mutableStateOf(false) }
    var menuTarget by remember { mutableStateOf<Entry?>(null) } // 长按菜单条目
    var textExpanded by remember { mutableStateOf(false) } // 文本条目在菜单内展开全文
    var selecting by remember { mutableStateOf(false) } // 多选模式
    var selectedIds by remember { mutableStateOf(setOf<Long>()) }
    var batchDelete by remember { mutableStateOf(false) } // 多选删除弹窗

    val toggle: (Long) -> Unit = { id ->
        selectedIds = if (id in selectedIds) selectedIds - id else selectedIds + id
    }
    val exitSelection: () -> Unit = {
        selecting = false
        selectedIds = emptySet()
        batchDelete = false
        refresh++
    }

    DisposableEffect(Unit) {
        // 限频刷新：同步消息可能成批到达（一次回放几十条），每条都 refresh++ 会让列表高频重建卡顿。
        // 去抖合并：末次消息后 250ms 内只刷一次（期间再来的消息重置计时）。
        var refreshJob: kotlinx.coroutines.Job? = null
        AppState.syncService?.onHistoryChanged = {
            refreshJob?.cancel()
            refreshJob = scope.launch {
                kotlinx.coroutines.delay(250)
                refresh++
            }
        }
        onDispose {
            AppState.syncService?.onHistoryChanged = {}
            refreshJob?.cancel()
        }
    }

    var entries by remember { mutableStateOf<List<Entry>>(emptyList()) }
    LaunchedEffect(refresh, search, typeFilter, sourceFilter) {
        val s = search.ifBlank { null }
        val t = typeFilter.ifEmpty { null }
        val src = sourceFilter.ifEmpty { null }
        entries = withContext(Dispatchers.IO) {
            AppState.store.query(s, t, src)
        }
    }

    Scaffold(snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Column(modifier = Modifier.fillMaxSize().padding(padding)) {
            Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (selecting) {
                    Text("已选 ${selectedIds.size} 条", style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f))
                    TextButton(onClick = {
                        selectedIds = if (selectedIds.size == entries.size) emptySet()
                        else entries.map { it.id }.toSet()
                    }) { Text("全选") }
                    TextButton(onClick = {
                        selecting = false
                        selectedIds = emptySet()
                    }) { Text("取消") }
                } else {
                    Text("剪贴板历史", style = MaterialTheme.typography.titleLarge,
                        modifier = Modifier.weight(1f))
                    Box {
                        val label = when (sourceFilter) {
                            "local" -> "手机"
                            "pc" -> "电脑"
                            else -> "全部来源"
                        }
                        TextButton(onClick = { sourceMenuOpen = true }) {
                            Text(label)
                            Icon(Icons.Filled.ArrowDropDown, contentDescription = "切换来源筛选")
                        }
                        DropdownMenu(expanded = sourceMenuOpen,
                            onDismissRequest = { sourceMenuOpen = false }) {
                            listOf("全部来源" to "", "手机" to "local", "电脑" to "pc").forEach { (l, v) ->
                                DropdownMenuItem(text = { Text(l) },
                                    onClick = { sourceFilter = v; sourceMenuOpen = false })
                            }
                        }
                    }
                    TextButton(onClick = { selecting = true }) { Text("选择") }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Filled.Settings, contentDescription = "设置")
                    }
                }
            }
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                placeholder = { Text("搜索历史（文本/文件内容）") },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                trailingIcon = {
                    if (search.isNotEmpty())
                        IconButton(onClick = { search = "" }) {
                            Icon(Icons.Filled.Close, contentDescription = "清除搜索")
                        }
                },
                singleLine = true,
                shape = RoundedCornerShape(12.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp))
            Row(modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                listOf("全部" to "", "文本" to "text", "图片" to "image", "文件" to "file").forEach { (label, t) ->
                    FilterChip(
                        selected = typeFilter == t,
                        onClick = { typeFilter = t },
                        label = { Text(label) },
                        modifier = Modifier.padding(end = 8.dp))
                }
            }
            Spacer(Modifier.height(8.dp))
            // 分组结果用 remember(entries) 缓存：仅当列表数据变化时重算（否则每次重组都全量 groupBy+排序，576 条时卡顿）
            val grouped = remember(entries) {
                val pinnedItems = entries.filter { it.pinned }
                (
                    if (pinnedItems.isNotEmpty())
                        listOf("📌 置顶" to pinnedItems.map { it to true })
                    else emptyList()
                    ) + entries.filter { !it.pinned }
                    .groupBy { groupLabel(it.createdAt) }
                    .entries
                    .sortedByDescending { (_, list) -> list.maxOf { it.createdAt } }
                    .map { (label, list) -> label to list.map { it to false } }
            }
            LazyColumn(modifier = Modifier.weight(1f).fillMaxWidth()) {
                // 分组顺序修复：groupBy 按 entries 首次出现建 key，置顶旧条目排第一会先建其
                // 「昨天」key，把「今天」header 压到下面。非置顶条目按组内最新时间倒序，
                // 置顶条目独立成组恒居首（header「📌 置顶」），与普通分组共用同一渲染路径，
                // 保留多选勾选与长按菜单能力。
                grouped.forEach { (label, pairList) ->
                    item(key = "h_${label}") {
                        if (label.startsWith("📌")) {
                            // 置顶分组标题：label 本身是 "📌 置顶"（grouped 构建时拼接），直接显示
                            Text(label, style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
                        } else {
                            Text(label, style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
                        }
                    }
                    items(pairList, key = { (e, isPin) -> if (isPin) "pin_${e.id}" else e.id.toString() }) { (entry, isPin) ->
                        if (selecting) {
                            val checked = entry.id in selectedIds
                            EntryCard(entry, pinFlag = isPin,
                                trailing = {
                                    Box(
                                        Modifier.size(22.dp)
                                            .border(1.5.dp,
                                                if (checked) MaterialTheme.colorScheme.primary else Color(0xFFB0B0B0),
                                                CircleShape)
                                            .clickable { toggle(entry.id) },
                                        contentAlignment = Alignment.Center) {
                                        if (checked)
                                            Icon(Icons.Filled.Check, contentDescription = null,
                                                tint = MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.size(16.dp))
                                    }
                                },
                                onClick = { toggle(entry.id) },
                                onLongClick = { toggle(entry.id) })
                        } else {
                            Box {
                                EntryCard(entry, pinFlag = isPin, onClick = {
                                    ClipboardEvents.writeClip(context, entry, AppState.store)
                                    scope.launch { snackbar.showSnackbar("已写入剪贴板") }
                                }, onLongClick = {
                                    menuTarget = entry
                                    textExpanded = false
                                })
                                val target = menuTarget
                                if (target?.id == entry.id) {
                                    DropdownMenu(
                                        expanded = true,
                                        onDismissRequest = { menuTarget = null }) {
                                        EntryMenuContent(context, scope, snackbar, target) {
                                            menuTarget = null
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                if (entries.isEmpty()) {
                    item {
                        Column(modifier = Modifier.fillMaxWidth().padding(top = 64.dp),
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(ContentPasteIcon, contentDescription = null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(48.dp))
                            Spacer(Modifier.height(12.dp))
                            Text("暂无历史", style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.height(4.dp))
                            Text("复制任意内容后将出现在这里",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            // 多选模式底部操作栏
            if (selecting) {
                Row(modifier = Modifier.fillMaxWidth().padding(16.dp),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically) {
                    TextButton(
                        onClick = { batchDelete = true },
                        enabled = selectedIds.isNotEmpty()) { Text("删除") }
                }
            }
        }
    }

    // 多选批量删除对话框
    if (batchDelete) {
        val selected = entries.filter { it.id in selectedIds }
        AlertDialog(
            onDismissRequest = { batchDelete = false },
            title = { Text("删除 ${selected.size} 条记录") },
            text = {
                Text("本地删除：仅移除本机记录。\n彻底删除：图片/文件按内容同步删除服务器与其他设备上的相同内容。")
            },
            confirmButton = {
                Row {
                    TextButton(onClick = {
                        selected.forEach { AppState.syncService?.deleteEntry(it, fully = true) }
                        exitSelection()
                    }) { Text("彻底删除") }
                    TextButton(onClick = {
                        selected.forEach { AppState.syncService?.deleteEntry(it, fully = false) }
                        exitSelection()
                    }) { Text("本地删除") }
                    TextButton(onClick = { batchDelete = false }) { Text("取消") }
                }
            })
    }
}

/** 卡片式条目：圆角 surface 容器 + 彩色来源徽章 + 📌 置顶徽章 + 相对时间。 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun EntryCard(entry: Entry, onClick: () -> Unit, onLongClick: () -> Unit,
                      trailing: (@Composable () -> Unit)? = null,
                      pinFlag: Boolean = false) {
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 3.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainer) {
        Row(
            modifier = Modifier.fillMaxWidth()
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            when (entry.type) {
                "image" -> ThumbImage(thumbBytes = entry.thumb, size = 48.dp, corner = 10.dp, entryId = entry.id)
                "file" -> {
                    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                        Text("📄", style = MaterialTheme.typography.headlineSmall)
                    }
                }
                else -> {}
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                // 图片/文件条目只显示文件名（完整路径在 Content，预览/打开时用）
                val display = if (entry.type == "image" || entry.type == "file")
                    entry.content.substringAfterLast('/')
                else
                    entry.content
                Text(display, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SourceBadge(entry.source)
                    if (pinFlag) {
                        Spacer(Modifier.width(8.dp))
                        PinBadge()
                    }
                    if (entry.syncState == SyncService.SYNC_STATE_OVERSIZE) {
                        Spacer(Modifier.width(8.dp))
                        Text(">25MB 仅本地", color = Color(0xFFB42318), fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                    } else if (entry.syncState == SyncService.SYNC_STATE_SYNCING) {
                        Spacer(Modifier.width(8.dp))
                        Text("同步中…", color = MaterialTheme.colorScheme.primary, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(if (pinFlag) groupLabel(entry.createdAt) else relativeTime(entry.createdAt),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall)
                }
            }
            trailing?.invoke()
        }
    }
}

/** 置顶徽章：淡主色底 + 📌 图标 + 文字。 */
@Composable
private fun PinBadge() {
    Surface(shape = RoundedCornerShape(6.dp),
        color = MaterialTheme.colorScheme.primaryContainer) {
        Row(modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text("\uD83D\uDCCC ", color = MaterialTheme.colorScheme.onPrimaryContainer,
                fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
            Text("置顶", color = MaterialTheme.colorScheme.onPrimaryContainer,
                fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

/** 来源徽章：电脑=Windows 蓝、手机=绿（暗色模式用浅色变体）。 */
@Composable
private fun SourceBadge(source: String) {
    val dark = isSystemInDarkTheme()
    val (bg, fg) = when (source) {
        "pc" -> if (dark) PcBadgeDark to Color(0xFF002B4E) else PcBadge to Color.White
        else -> if (dark) PhoneBadgeDark to Color(0xFF0A3D10) else PhoneBadge to Color.White
    }
    Surface(shape = RoundedCornerShape(6.dp), color = bg) {
        Text(if (source == "pc") "电脑" else "手机",
            color = fg, fontSize = 10.sp, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
    }
}

/** 相对时间：今天显示 HH:mm，昨天显示"昨天"，更早显示 M月d日。 */
private fun relativeTime(ts: Long): String {
    val now = System.currentTimeMillis() / 1000
    val day = 86400L
    return when {
        now - ts < day -> SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(ts * 1000))
        now - ts < 2 * day -> "昨天"
        else -> SimpleDateFormat("M月d日", Locale.CHINA).format(Date(ts * 1000))
    }
}

private fun groupLabel(ts: Long): String {
    val now = System.currentTimeMillis() / 1000
    val day = 86400L
    val date = SimpleDateFormat("M月d日", Locale.CHINA).format(Date(ts * 1000))
    return when {
        now - ts < day -> "今天"
        now - ts < 2 * day -> "昨天"
        else -> date
    }
}

/** 长按菜单内容：预览（图片/文件系统打开、文本内嵌展开）→ 保存到下载 → 彻底/本地删除 → 取消。 */
@Composable
private fun EntryMenuContent(context: android.content.Context,
                             scope: kotlinx.coroutines.CoroutineScope,
                             snackbar: SnackbarHostState,
                             entry: Entry,
                             onDismiss: () -> Unit) {
    // 预览区：不可交互的自定义区块（不用 enabled=false 菜单项，避免 Material3 灰色半透明）
    when (entry.type) {
        "image" -> {
            Box(Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                contentAlignment = Alignment.Center) {
                ThumbImage(thumbBytes = entry.thumb, size = 96.dp, corner = 10.dp, entryId = entry.id)
            }
        }
        "text" -> {
            // 文本条目：菜单内嵌展开全文（预览区，灰化会看不清内容所以用正常色）
            Text(entry.content,
                maxLines = 8,
                overflow = TextOverflow.Ellipsis,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp))
        }
    }
    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
    if (AppState.syncService?.isActive == true &&
        (entry.syncState == SyncService.SYNC_STATE_OVERSIZE || entry.type != "text")) {
        val syncing = entry.syncState == SyncService.SYNC_STATE_SYNCING
        DropdownMenuItem(
            enabled = !syncing,
            text = { Text(if (syncing) "正在同步…" else "同步到服务器") },
            onClick = {
                onDismiss()
                AppState.syncService?.forceSyncEntry(entry) { msg ->
                    scope.launch { snackbar.showSnackbar(msg) }
                }
            })
    }
    DropdownMenuItem(
        text = { Text(if (entry.pinned) "取消置顶" else "置顶") },
        onClick = {
            AppState.syncService?.setPinned(entry, !entry.pinned)
            onDismiss()
        })
    if (entry.type != "text") {
        DropdownMenuItem(
            text = { Text("预览") },
            onClick = {
                onDismiss()
                MediaPreview.open(context, entry)?.let { msg ->
                    scope.launch { snackbar.showSnackbar(msg) }
                }
            })
    }
    if (entry.type == "image" || entry.type == "file") {
        DropdownMenuItem(
            text = { Text("保存到下载目录") },
            onClick = {
                onDismiss()
                scope.launch {
                    val err = withContext(Dispatchers.IO) {
                        MediaSaver.saveToDownloads(context, entry)
                    }
                    snackbar.showSnackbar(err ?: "已保存到下载目录：${if (entry.type == "image") "剪贴板_${entry.id}.png" else entry.content.substringAfterLast('/')}")
                }
            })
    }
    if (entry.type != "file") {
        DropdownMenuItem(
            text = { Text("彻底删除") },
            onClick = {
                AppState.syncService?.deleteEntry(entry, fully = true)
                onDismiss()
            })
    }
    DropdownMenuItem(
        text = { Text("本地删除") },
        onClick = {
            AppState.syncService?.deleteEntry(entry, fully = false)
            onDismiss()
        })
    DropdownMenuItem(
        text = { Text("取消") },
        onClick = { onDismiss() })
}

/** 缩略图：后台解码 + 内存 LRU 缓存（滚动不重复解码，滑动流畅）。
 * key = thumb 字节的哈希（相同缩略图共用缓存，LazyColumn 回收后再滑回不卡）。
 * thumbBytes 缺失时按需从原图生成并回填数据库（旧版本入库的分享图 thumb=null 永远显示「图」占位，
 * 2026-09-14 用户实测踩中；启动自愈 repairTransparentImages 是同一兜底的批量版，这里覆盖单条即时场景）。 */
@Composable
private fun ThumbImage(thumbBytes: ByteArray?, size: androidx.compose.ui.unit.Dp, corner: androidx.compose.ui.unit.Dp,
                       entryId: Long = -1L) {
    var bytes by remember(thumbBytes, entryId) { mutableStateOf(thumbBytes) }
    if (bytes == null && entryId >= 0) {
        // 自愈：后台按原图补缩略图（makeThumb 采样解码大图安全），成功即写库+重组显示
        LaunchedEffect(entryId) {
            val made = withContext(Dispatchers.IO) {
                runCatching {
                    val store = AppState.store
                    val img = store.imageBytes(entryId) ?: return@runCatching null
                    val t = store.makeThumb(img) ?: return@runCatching null
                    store.backfillThumbById(entryId, t)
                    t
                }.getOrNull()
            }
            if (made != null) bytes = made
        }
    }
    val thumbBytes = bytes ?: run {
        Box(Modifier.size(size), contentAlignment = Alignment.Center) { Text("图") }
        return
    }
    val key = remember(entryId, thumbBytes) {
        if (entryId >= 0) "id_${entryId}_${thumbBytes.size}" else ThumbCache.keyOf(thumbBytes)
    }
    var bmp by remember(key) { mutableStateOf<android.graphics.Bitmap?>(ThumbCache.get(key)) }
    LaunchedEffect(key) {
        if (bmp == null) {
            bmp = withContext(Dispatchers.IO) { ThumbCache.decode(thumbBytes, key) }
        }
    }
    val image = bmp?.asImageBitmap()
    if (image != null) {
        Image(image, contentDescription = null,
            modifier = Modifier.size(size).clip(RoundedCornerShape(corner)))
    } else {
        Box(Modifier.size(size), contentAlignment = Alignment.Center) { Text("图") }
    }
}

/** 缩略图解码缓存：LRU，上限 120 项（列表滚动视口约 10-20 条，留足滚动余量；防内存无限增长）。 */
private object ThumbCache {
    private const val MAX = 120
    private val cache = object : LinkedHashMap<String, android.graphics.Bitmap>(MAX, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, android.graphics.Bitmap>?) =
            size > MAX
    }

    fun keyOf(bytes: ByteArray): String {
        var h = 1125899906842597L
        var i = 0
        val n = bytes.size
        // 取字节做 64 位 FNV 哈希（比 sha 快，碰撞可忽略）
        while (i < n) {
            h = (h xor bytes[i].toLong() and 0xffL) * 1099511628211L
            i++
        }
        return java.lang.Long.toHexString(h)
    }

    fun get(key: String): android.graphics.Bitmap? = synchronized(this) { cache[key] }

    fun decode(bytes: ByteArray, key: String): android.graphics.Bitmap? {
        // 采样解码：缩略图最大 200px，列表显示 48dp（~144px @3x），200px 足够；inSampleSize 防大 thumb 全尺寸
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 256 && bounds.outHeight / (sample * 2) >= 256) sample *= 2
        val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
        val b = android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
        synchronized(this) { cache[key] = b }
        return b
    }
}

/** 调用系统应用打开图片/文件条目（FileProvider 暴露，ACTION_VIEW）。成功返回 null。 */
object MediaPreview {
    fun open(context: android.content.Context, entry: Entry): String? {
        val f = java.io.File(entry.content)
        if (!f.exists()) return "原文件已不存在，无法预览"
        return try {
            val uri = androidx.core.content.FileProvider.getUriForFile(
                context, "${context.packageName}.fileprovider", f)
            val mime = if (entry.type == "image")
                "image/*"
            else
                context.contentResolver.getType(uri) ?: "application/octet-stream"
            val intent = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
                setDataAndType(uri, mime)
                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            context.startActivity(intent)
            null
        } catch (e: Exception) {
            "没有可用的应用打开此文件（${e.message}）"
        }
    }
}
