@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.mibandhub.app.ui.device

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Wallpaper
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mibandhub.app.data.XiaoBuiltInWatchFace
import com.mibandhub.app.data.XiaoBuiltInWatchFaces
import com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceInfo
import com.mibandhub.app.proto.xiaomi.XiaomiWatchfaceInstallPhase
import com.mibandhub.app.proto.xiaomi.XiaomiWatchfacePreviewStore
import com.mibandhub.app.ui.components.ConfirmHost
import com.mibandhub.app.ui.components.FilterChipRow
import com.mibandhub.app.ui.components.KeyValueRow
import com.mibandhub.app.ui.components.NoticeBanner
import com.mibandhub.app.ui.components.SectionCard
import com.mibandhub.app.ui.components.rememberConfirm
import com.mibandhub.app.ui.theme.Mint
import com.mibandhub.app.ui.theme.NotifyAmber
import com.mibandhub.app.ui.theme.PulseRed
import com.mibandhub.app.ui.theme.StepBlue

/**
 * 小米手环 8 Pro 专属表盘页（与手环 5 的华米表盘页各自独立，互不替换）。
 *
 * 8 Pro 的表盘是另一种容器（`5A A5` 头 + 数字 id + 内嵌预览图），协议是
 * Gadgetbridge 的 XiaomiWatchfaceService：列表 / 切换 / 删除走 Command type=4，
 * 安装是先 installStart、再 DataUpload（type=22）在数据通道分片上传。
 */
@Composable
fun XiaomiWatchFaceScreen(vm: DeviceViewModel) {
    val watchfaces by vm.xiaoWatchfaces.collectAsStateWithLifecycle()
    val connected by vm.connected.collectAsStateWithLifecycle()
    val status by vm.settingsStatus.collectAsStateWithLifecycle()
    val picked by vm.pickedWatchface.collectAsStateWithLifecycle()
    val fileError by vm.watchfaceFileError.collectAsStateWithLifecycle()
    val installState by vm.xiaoWatchfaceInstall.collectAsStateWithLifecycle()
    val previewRevision by vm.xiaoWatchfacePreviewRevision.collectAsStateWithLifecycle()
    val builtInFaces by vm.xiaoBuiltInFaces.collectAsStateWithLifecycle()
    val confirm = rememberConfirm()
    val context = LocalContext.current
    // 点中的手环表盘（null = 没弹菜单）
    var menuTarget by remember { mutableStateOf<XiaomiWatchfaceInfo?>(null) }

    // 手环列表的所有预览一次性读进来（null = 还在读）：读完才知道哪些走大行、
    // 哪些收进一行三个的小格子。没读完前先按旧行渲染，避免列表闪一下。
    var previewMap by remember { mutableStateOf<Map<String, android.graphics.Bitmap?>?>(null) }
    LaunchedEffect(watchfaces, previewRevision) {
        previewMap = if (watchfaces.isEmpty()) {
            emptyMap()
        } else {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                watchfaces.associate { info -> info.id to XiaomiWatchfacePreviewStore.load(context, info.id) }
            }
        }
    }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
        onResult = { uri -> uri?.let(vm::pickXiaoWatchfaceFile) },
    )

    LaunchedEffect(Unit) {
        vm.clearSettingsStatus()
        vm.refreshXiaoWatchfaces()
    }

    val busy = installState.phase == XiaomiWatchfaceInstallPhase.PREPARING ||
        installState.phase == XiaomiWatchfaceInstallPhase.UPLOADING ||
        installState.phase == XiaomiWatchfaceInstallPhase.APPLYING

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp),
    ) {
        Spacer(Modifier.height(14.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("表盘", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.weight(1f))
            IconButton(onClick = { vm.refreshXiaoWatchfaces() }, enabled = connected && !busy) {
                Icon(Icons.Rounded.Refresh, contentDescription = "刷新表盘列表")
            }
        }
        Spacer(Modifier.height(10.dp))

        NoticeBanner(
            title = "小米手环 8 Pro 表盘",
            tone = Mint,
            detail = "从手环读取表盘列表，可切换当前表盘、删除自定义表盘；也可以选一个小米表盘 .bin 文件安装并切换。",
            hint = "上传走加密数据通道分片发送，手环校验通过后才会切换；失败不会影响当前表盘。",
        )

        if (!connected) {
            Spacer(Modifier.height(12.dp))
            NoticeBanner(
                title = "手环未连接",
                tone = NotifyAmber,
                detail = "表盘列表和安装都需要手环在线。",
                hint = "回到设备页点「连接手环」后再进来。",
            )
        }

        val currentStatus = status
        if (currentStatus != null) {
            Spacer(Modifier.height(12.dp))
            Text(
                currentStatus,
                style = MaterialTheme.typography.labelMedium,
                color = Mint,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .background(Mint.copy(alpha = 0.10f))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            )
        }

        Spacer(Modifier.height(12.dp))

        // ---- 手环上的表盘：统一三列网格，点表盘弹菜单（设为当前 / 删除）----
        SectionCard(title = "手环上的表盘", accent = StepBlue) {
            if (watchfaces.isEmpty()) {
                Text(
                    if (connected) "正在读取手环上的表盘列表…" else "连接手环后会读取表盘列表。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                Text(
                    "当前表盘：${watchfaces.firstOrNull { it.active }?.name ?: "未知"} · 共 ${watchfaces.size} 张。点任意表盘点一下弹出操作菜单。",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                val loaded = previewMap
                watchfaces.chunked(3).forEach { rowItems ->
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rowItems.forEach { info ->
                            WatchfaceTile(
                                modifier = Modifier.weight(1f),
                                info = info,
                                preview = loaded?.get(info.id),
                                onClick = { menuTarget = info },
                            )
                        }
                        repeat(3 - rowItems.size) { Spacer(Modifier.weight(1f)) }
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // ---- 内置表盘（随 APK 打包，与手环 5 的内置表盘完全独立）----
        val categories = remember(builtInFaces) {
            builtInFaces.mapNotNull { it.category }.distinct()
        }
        var selectedCategory by remember(builtInFaces) { mutableStateOf<String?>(null) }
        var detailFace by remember { mutableStateOf<XiaoBuiltInWatchFace?>(null) }
        SectionCard(
            title = "内置表盘 · ${builtInFaces.size} 张",
            accent = StepBlue,
        ) {
            Text(
                "随应用打包的小米手环 8 Pro 表盘（5A A5 容器，与手环 5 的华米表盘不通用）。" +
                    "点预览看来源与授权，再点「安装到手环」走上传流程。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (categories.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                FilterChipRow(
                    options = listOf("全部") + categories.map { builtInCategoryLabel(it) },
                    selectedIndex = selectedCategory?.let { categories.indexOf(it) + 1 } ?: 0,
                    accent = StepBlue,
                    onSelect = { index ->
                        selectedCategory = if (index == 0) null else categories[index - 1]
                    },
                )
            }
            Spacer(Modifier.height(10.dp))
            val shownFaces = builtInFaces.filter {
                selectedCategory == null || it.category == selectedCategory
            }
            Text(
                "共 ${shownFaces.size} 张",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(6.dp))
            shownFaces.chunked(3).forEach { rowFaces ->
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    rowFaces.forEach { face ->
                        BuiltInFaceTile(
                            modifier = Modifier.weight(1f),
                            face = face,
                            onClick = { detailFace = face },
                        )
                    }
                    repeat(3 - rowFaces.size) { Spacer(Modifier.weight(1f)) }
                }
                Spacer(Modifier.height(8.dp))
            }
        }

        // ---- 表盘详情弹窗：大图 + 来源/授权 + 安装 ----
        detailFace?.let { face ->
            AlertDialog(
                onDismissRequest = { detailFace = null },
                title = { Text(face.name) },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        FacePreview(
                            face = face,
                            modifier = Modifier
                                .fillMaxWidth()
                                .aspectRatio(0.7f)
                                .clip(RoundedCornerShape(16.dp)),
                        )
                        Spacer(Modifier.height(10.dp))
                        Text(
                            listOfNotNull(
                                face.author,
                                face.category?.let { builtInCategoryLabel(it) },
                                formatXiaoSize(face.sizeBytes),
                            ).joinToString(" · "),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (face.license.isNotBlank()) {
                            Spacer(Modifier.height(4.dp))
                            Text(
                                "授权：${face.license}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        face.note?.let { note ->
                            Spacer(Modifier.height(6.dp))
                            Text(
                                note,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            face.source,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                confirmButton = {
                    Button(
                        onClick = {
                            vm.installBuiltInXiaoWatchface(face)
                            detailFace = null
                        },
                        enabled = connected && !busy,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Mint,
                            contentColor = MaterialTheme.colorScheme.background,
                        ),
                    ) {
                        Text("安装到手环")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { detailFace = null }) { Text("关闭") }
                },
            )
        }

        Spacer(Modifier.height(12.dp))

        // ---- 安装表盘 ----
        SectionCard(title = "安装小米表盘", accent = Mint) {
            Text(
                "选择一个小米表盘 .bin 文件（文件头 5A A5）。选完会先校验 id 与名称并显示预览，" +
                    "确认后再上传到手环并切换。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                onClick = { picker.launch(arrayOf("*/*")) },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Icon(Icons.Rounded.Wallpaper, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(if (picked == null) "选择表盘文件（.bin）" else "换一个表盘文件")
            }

            val error = fileError
            if (error != null) {
                Spacer(Modifier.height(10.dp))
                NoticeBanner(
                    title = "这个文件不是可用的小米表盘",
                    tone = PulseRed,
                    detail = error,
                    hint = "小米手环 8 Pro 表盘是 5A A5 开头的 .bin；华米 UIHH 表盘和手环 5 的表盘不通用。",
                )
            }

            val file = picked
            if (file != null) {
                Spacer(Modifier.height(12.dp))
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val preview = remember(file) { file.preview?.asImageBitmap() }
                    if (preview != null) {
                        Image(
                            bitmap = preview,
                            contentDescription = "表盘预览",
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(width = 84.dp, height = 104.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .border(BorderStroke(1.dp, StepBlue.copy(alpha = 0.4f)), RoundedCornerShape(14.dp)),
                        )
                    } else {
                        Box(
                            Modifier
                                .size(width = 84.dp, height = 104.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(
                                    Brush.linearGradient(
                                        listOf(StepBlue.copy(alpha = 0.35f), Mint.copy(alpha = 0.25f)),
                                    ),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                file.name.take(2),
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            file.name,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(4.dp))
                        KeyValueRow("大小", formatXiaoSize(file.sizeBytes))
                        if (file.preview == null) {
                            Text(
                                "无内嵌预览图（不影响安装）",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = { vm.installPickedXiaoWatchface() },
                    enabled = connected && !busy,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Mint,
                        contentColor = MaterialTheme.colorScheme.background,
                    ),
                ) {
                    Text(if (busy) "正在安装…" else "安装并切换到手环")
                }
            }
        }

        // ---- 安装进度 / 结果 ----
        if (installState.phase != XiaomiWatchfaceInstallPhase.IDLE) {
            Spacer(Modifier.height(12.dp))
            SectionCard(title = "安装进度", accent = Mint) {
                when (installState.phase) {
                    XiaomiWatchfaceInstallPhase.PREPARING,
                    XiaomiWatchfaceInstallPhase.UPLOADING,
                    XiaomiWatchfaceInstallPhase.APPLYING,
                    -> {
                        if (installState.name.isNotBlank()) {
                            Text(
                                installState.name,
                                style = MaterialTheme.typography.titleMedium,
                            )
                            Spacer(Modifier.height(6.dp))
                        }
                        Text(
                            installState.message,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(10.dp))
                        val fraction = (installState.percent / 100f).coerceIn(0f, 1f)
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .clip(RoundedCornerShape(3.dp))
                                .background(MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
                        ) {
                            Box(
                                Modifier
                                    .fillMaxWidth(fraction)
                                    .height(6.dp)
                                    .background(Mint),
                            )
                        }
                        Spacer(Modifier.height(6.dp))
                        Text(
                            "${installState.percent}%",
                            style = MaterialTheme.typography.labelMedium,
                            color = Mint,
                        )
                    }

                    XiaomiWatchfaceInstallPhase.DONE -> {
                        NoticeBanner(
                            title = "表盘安装完成",
                            tone = Mint,
                            detail = installState.message.ifBlank { "新表盘已安装并切换" },
                        )
                    }

                    XiaomiWatchfaceInstallPhase.FAILED -> {
                        NoticeBanner(
                            title = "表盘安装失败",
                            tone = PulseRed,
                            detail = installState.message.ifBlank { "未知原因" },
                            hint = "手环上的当前表盘没有变化，可以检查文件后重试。",
                        )
                    }

                    XiaomiWatchfaceInstallPhase.IDLE -> Unit
                }
            }
        }

        Spacer(Modifier.height(24.dp))
    }

    // ---- 表盘操作菜单：独立对话框（实底 + 边框），不会和下面的文字混在一起 ----
    menuTarget?.let { info ->
        AlertDialog(
            onDismissRequest = { menuTarget = null },
            containerColor = MaterialTheme.colorScheme.surface,
            tonalElevation = 6.dp,
            modifier = Modifier
                .clip(RoundedCornerShape(20.dp))
                .border(
                    BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.6f)),
                    RoundedCornerShape(20.dp),
                ),
            title = { Text(info.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Column {
                    Text(
                        if (info.active) "当前正在使用的表盘" else if (info.canDelete) "自定义表盘" else "内置表盘",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(10.dp))
                    if (!info.active) {
                        Button(
                            onClick = {
                                menuTarget = null
                                vm.setXiaoWatchface(info)
                            },
                            enabled = connected && !busy,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text("设为当前")
                        }
                    }
                    if (info.canDelete && !info.active) {
                        if (!info.active) Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = {
                                menuTarget = null
                                confirm.ask(
                                    title = "删除表盘「${info.name}」？",
                                    message = "会从手环上删掉这个表盘；当前正在使用的表盘不能删。",
                                    confirmLabel = "删除",
                                    accent = PulseRed,
                                ) { vm.deleteXiaoWatchface(info) }
                            },
                            enabled = connected && !busy,
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(12.dp),
                        ) {
                            Text("删除", color = PulseRed)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { menuTarget = null }) { Text("关闭") }
            },
        )
    }

    ConfirmHost(confirm)
}

@Composable
private fun FacePreview(
    face: XiaoBuiltInWatchFace,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    var preview by remember(face.file) { mutableStateOf<android.graphics.Bitmap?>(null) }
    LaunchedEffect(face.file) {
        preview = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            XiaoBuiltInWatchFaces.readPreview(context, face)
        }
    }
    Box(
        modifier
            .clip(RoundedCornerShape(10.dp))
            .background(
                Brush.linearGradient(
                    listOf(StepBlue.copy(alpha = 0.26f), MaterialTheme.colorScheme.surface),
                ),
            ),
        contentAlignment = Alignment.Center,
    ) {
        val bitmap = preview
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = "内置表盘预览：${face.name}",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(10.dp)),
            )
        } else {
            Text(
                face.name.take(4),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
            )
        }
    }
}

@Composable
private fun BuiltInFaceTile(
    face: XiaoBuiltInWatchFace,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            .clickable(onClick = onClick)
            .padding(6.dp),
    ) {
        FacePreview(
            face = face,
            modifier = Modifier
                .fillMaxWidth()
                .aspectRatio(0.7f),
        )
        Spacer(Modifier.height(5.dp))
        Text(
            face.name,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            face.category?.let { builtInCategoryLabel(it) } ?: "内置",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

@Composable
private fun WatchfaceTile(
    info: XiaomiWatchfaceInfo,
    preview: android.graphics.Bitmap?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(
                if (info.active) Mint.copy(alpha = 0.10f)
                else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
            )
            .border(
                BorderStroke(
                    1.dp,
                    if (info.active) Mint.copy(alpha = 0.5f)
                    else MaterialTheme.colorScheme.outline.copy(alpha = 0.25f),
                ),
                RoundedCornerShape(12.dp),
            )
            .clickable(onClick = onClick)
            .padding(6.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .aspectRatio(0.7f)
                .clip(RoundedCornerShape(10.dp))
                .background(
                    Brush.linearGradient(
                        listOf(
                            if (info.active) Mint.copy(alpha = 0.45f) else StepBlue.copy(alpha = 0.28f),
                            MaterialTheme.colorScheme.surface,
                        ),
                    ),
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (preview != null) {
                Image(
                    bitmap = preview.asImageBitmap(),
                    contentDescription = "表盘预览：${info.name}",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        "10:08",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        info.name.take(4),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        Spacer(Modifier.height(5.dp))
        Text(
            info.name,
            style = MaterialTheme.typography.labelMedium,
            color = if (info.active) Mint else MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            if (info.active) "当前" else if (info.canDelete) "自定义" else "内置",
            style = MaterialTheme.typography.labelSmall,
            color = if (info.active) Mint else MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

private fun formatXiaoSize(bytes: Int): String = when {
    bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024f / 1024f)
    bytes >= 1024 -> "%.1f KB".format(bytes / 1024f)
    else -> "$bytes B"
}

/** 内置表盘风格分类的中文名（manifest 里是英文，界面显示中文）。 */
private fun builtInCategoryLabel(raw: String): String = when (raw) {
    "Scenic" -> "风景"
    "Analog" -> "指针"
    "Modern" -> "现代"
    "Fitness" -> "运动"
    "Retro" -> "复古"
    else -> raw
}
