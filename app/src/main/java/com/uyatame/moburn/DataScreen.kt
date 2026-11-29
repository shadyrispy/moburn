package com.uyatame.moburn

import com.uyatame.moburn.R as AppR
import com.uyatame.ucrt.R
import com.uyatame.ucrt.S

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import com.uyatame.ucrt.burn.DataDiscState
import com.uyatame.ucrt.burn.DataFilesystem
import com.uyatame.ucrt.iso.IsoDir
import com.uyatame.ucrt.iso.IsoFile

const val TAB_DATA = 7

/**
 * 数据光盘的专用界面。与音乐 CD 界面分开，把盘片状态、要写入的内容、
 * 写入选项和进度作为一个连续的整体来处理。
 */
@Composable
fun DataScreen(vm: DataViewModel) {
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        vm.addDataFiles(it)
    }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) vm.addDataFolder(uri)
    }
    var pendingCopyPaths by remember { mutableStateOf<Set<String>>(emptySet()) }
    val pickDestination = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null && pendingCopyPaths.isNotEmpty()) vm.copyDiscSelected(pendingCopyPaths, uri)
        pendingCopyPaths = emptySet()
    }

    val context = LocalContext.current
    var notificationPermissionAsked by remember { mutableStateOf(false) }
    val requestNotificationPermission =
        rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    // Android 13+ 的前台服务进度通知需要运行时授权。
    // 先在进入界面时请求；拒绝后写入仍可继续，但进度通知可能不显示。
    LaunchedEffect(Unit) {
        if (
            Build.VERSION.SDK_INT >= 33 &&
            !notificationPermissionAsked &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionAsked = true
            requestNotificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    var showPick by remember { mutableStateOf(false) }
    var showBrowser by remember { mutableStateOf(false) }
    var showErase by remember { mutableStateOf(false) }
    var showEject by remember { mutableStateOf(false) }
    var showRepair by remember { mutableStateOf(false) }
    var showOptions by remember { mutableStateOf(false) }
    var showAbout by remember { mutableStateOf(false) }
    var verify by remember { mutableStateOf(true) }
    var finalize by remember { mutableStateOf(false) }
    var testWrite by remember { mutableStateOf(false) }
    var filesystem by remember { mutableStateOf(DataFilesystem.UDF_BRIDGE) }
    val density = LocalDensity.current
    var bottomBarPx by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) { vm.refreshDataDiscState() }
    LaunchedEffect(vm.discEvent) { vm.refreshDataDiscState() }

    if (vm.dataBurnBusy) {
        DataBurnProgress(vm)
        return
    }
    if (vm.dataEraseBusy) {
        EraseProgress(vm)
        return
    }
    if (vm.dataRepairBusy) {
        RepairProgress(vm)
        return
    }

    val state = vm.dataDiscState
    val canWrite = vm.dataBurnHasItems && vm.dataBurnCount > 0 &&
        state != null && state.supported && state.writable &&
        (state.status == 0 || state.appendable)
    // 只有盘上已有内容时才锁定 ISO9660。空白可覆写盘（DVD-RW RO/DVD+RW/
    // DVD-RAM/BD-RE）仍可选择 UDF 等格式。
    val hasExistingData = state != null && state.status != 0
    val effectiveFilesystem =
        if (state?.appendable == true || (state?.overwrite == true && hasExistingData)) {
            DataFilesystem.ISO9660
        } else {
            filesystem
        }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Column(
            Modifier.fillMaxSize()
                .padding(start = 22.dp, top = 10.dp, end = 22.dp, bottom = with(density) { bottomBarPx.toDp() }),
        ) {
            DataHeader(
                probing = vm.dataDiscProbing,
                canEject = state != null && !vm.dataDiscProbing && !vm.dataRepairBusy && !vm.discCopyBusy && !vm.discReadLoading,
                onRefresh = { vm.scan(); vm.refreshDataDiscState() },
                onEject = { showEject = true },
                onAbout = { showAbout = true },
            )
            Spacer(Modifier.height(16.dp))

            DiscHero(
                state = state,
                error = vm.dataDiscError,
                onBrowse = {
                    vm.loadDiscTree()
                    showBrowser = true
                },
                onErase = { showErase = true },
                onRepair = { showRepair = true },
            )

            Spacer(Modifier.height(14.dp))

            if (!vm.dataBurnHasItems) {
                EmptyState(
                    modifier = Modifier.weight(1f),
                    onFiles = { showPick = true },
                    onFolder = { pickFolder.launch(null) },
                )
            } else {
                QueueHeader(vm, onAdd = { showPick = true })
                Spacer(Modifier.height(8.dp))
                // 随文件增多而变高，碰到下方写入栏时改为在列表内部滚动。
                QueueList(
                    vm,
                    Modifier.weight(1f, fill = false),
                )
                Spacer(Modifier.height(10.dp))
            }

            if (vm.dataBurnScanning) {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text(S(R.string.data_disc_scanning), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }

        BottomDock(
            state = state,
            canWrite = canWrite,
            verify = verify,
            finalize = finalize,
            testWrite = testWrite,
            filesystem = effectiveFilesystem,
            onOptions = { showOptions = true },
            onWrite = {
                val ow = state?.overwrite == true
                vm.startDataBurn(
                    finalize = if (ow) false else finalize,
                    testWrite = if (ow) false else testWrite,
                    verify = verify,
                    filesystem = effectiveFilesystem,
                )
            },
            modifier = Modifier.align(Alignment.BottomCenter).onSizeChanged { bottomBarPx = it.height },
        )

        // 不改变写入面板的高度，在其上方显示标准的矩形弹出框。
        if (vm.dataBurnMessage.isNotEmpty() && vm.dataBurnResult == null) {
            ErrorPopup(
                message = vm.dataBurnMessage,
                bottomOffset = with(density) { bottomBarPx.toDp() } + 12.dp,
                onDismiss = { vm.dismissDataBurnResult() },
            )
        }
    }

    if (showPick) {
        AddContentDialog(
            onDismiss = { showPick = false },
            onFiles = { showPick = false; pickFiles.launch(arrayOf("*/*")) },
            onFolder = { showPick = false; pickFolder.launch(null) },
        )
    }
    if (showOptions) {
        WriteOptionsDialog(
            verify = verify,
            finalize = finalize,
            testWrite = testWrite,
            filesystem = effectiveFilesystem,
            overwrite = state?.overwrite == true && hasExistingData,
            grow = state?.overwrite == true,
            appendable = state?.appendable == true,
            onVerify = { verify = it },
            onFilesystem = {
                filesystem = it
                if (it != DataFilesystem.ISO9660) testWrite = false
            },
            onFinalize = { finalize = it },
            onTest = {
                testWrite = it
                if (it) {
                    verify = false
                    finalize = false
                }
            },
            onDismiss = { showOptions = false },
        )
    }
    if (showAbout) {
        AboutDialog(onDismiss = { showAbout = false })
    }
    if (showErase) {
        EraseDialog(
            profile = state?.profile ?: 0,
            onDismiss = { showErase = false },
            onErase = { quick ->
                showErase = false
                vm.eraseDisc(quick)
            },
        )
    }
    if (showEject) {
        EjectDialog(
            onDismiss = { showEject = false },
            onEject = {
                showEject = false
                vm.ejectDisc()
            },
        )
    }
    if (showRepair) {
        RepairDialog(
            onDismiss = { showRepair = false },
            onRepair = {
                showRepair = false
                vm.repairDisc()
            },
        )
    }
    vm.dataBurnResult?.let { r ->
        DataBurnResultDialog(r) { vm.dismissDataBurnResult() }
    }
    if (showBrowser) {
        DiscBrowserDialog(
            vm = vm,
            onDismiss = { showBrowser = false },
            onCopyToDownloads = { paths -> vm.copyDiscSelectedToDownloads(paths) },
            onChooseFolder = { paths ->
                pendingCopyPaths = paths
                pickDestination.launch(downloadsTreeUri())
            },
        )
    }
}

@Composable
private fun DataHeader(
    probing: Boolean,
    canEject: Boolean,
    onRefresh: () -> Unit,
    onEject: () -> Unit,
    onAbout: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                S(R.string.data_disc_kicker),
                style = MaterialTheme.typography.labelSmall,
                letterSpacing = 1.8.sp,
                fontWeight = FontWeight.Medium,
                color = colors.primary,
            )
            Text(
                S(R.string.data_disc),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.5).sp,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(
                modifier = Modifier.size(42.dp),
                shape = CircleShape,
                color = colors.surfaceContainerHigh,
                border = androidx.compose.foundation.BorderStroke(1.dp, colors.outlineVariant),
            ) {
                IconButton(onClick = onAbout) {
                    Icon(
                        Icons.Filled.Info,
                        S(AppR.string.about_title),
                        Modifier.size(19.dp),
                        tint = colors.onSurfaceVariant,
                    )
                }
            }
            Surface(
                modifier = Modifier.size(42.dp),
                shape = CircleShape,
                color = if (canEject) colors.surfaceContainerHigh else colors.surfaceContainerLow,
                border = androidx.compose.foundation.BorderStroke(1.dp, colors.outlineVariant),
            ) {
                IconButton(onClick = onEject, enabled = canEject) {
                    Icon(
                        AppIcons.Eject,
                        S(R.string.data_disc_eject),
                        Modifier.size(19.dp),
                        tint = if (canEject) colors.onSurfaceVariant else colors.onSurfaceVariant.copy(alpha = 0.35f),
                    )
                }
            }
            Surface(
                modifier = Modifier.size(42.dp),
                shape = CircleShape,
                color = colors.surfaceContainerHigh,
                border = androidx.compose.foundation.BorderStroke(1.dp, colors.outlineVariant),
            ) {
                if (probing) {
                    Box(contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    }
                } else {
                    IconButton(onClick = onRefresh) {
                        Icon(
                            Icons.Filled.Refresh,
                            S(R.string.data_disc_refresh),
                            Modifier.size(19.dp),
                            tint = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DiscHero(
    state: DataDiscState?,
    error: String,
    onBrowse: () -> Unit,
    onErase: () -> Unit,
    onRepair: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(24.dp)
    val canRepair = state != null && state.status == 1 && !state.overwrite && !state.resumable &&
        (state.lastSessionState == 1 || state.lastSessionState == 2 ||
            (state.lastSessionState == 0 && state.filesystem.isEmpty()))
    val ratio = state?.let {
        if (it.capacitySectors > 0) it.usedSectors.toFloat() / it.capacitySectors else 0f
    }?.coerceIn(0f, 1f) ?: 0f
    Column(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(
                Brush.linearGradient(
                    listOf(colors.primary.copy(alpha = 0.10f), colors.surfaceContainerLow, colors.surface),
                    start = Offset.Zero,
                    end = Offset(900f, 900f),
                ),
            )
            .border(1.dp, colors.outline.copy(alpha = 0.55f), shape)
            .padding(18.dp),
    ) {
        // 状态汇总在光驱名一行里，容量靠圆盘右侧摆放以压缩纵向空间。
        Row(verticalAlignment = Alignment.CenterVertically) {
            DiscRing(ratio, active = state != null)
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        driveDisplayName(
                            state?.driveName?.takeIf { it.isNotBlank() }
                                ?: state?.profileName
                                ?: S(R.string.data_disc_drive_missing),
                        ),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (state != null) {
                        Spacer(Modifier.width(8.dp))
                        StatusPill(state)
                    }
                }
                if (state != null) {
                    val info = buildString {
                        append(
                            if ((state.udfOnly || state.hfsOnly) && state.filesystem.isNotEmpty()) state.filesystem
                            else state.profileName,
                        )
                        if (state.sessions > 0) {
                            append(" · ")
                            append(S(R.string.data_disc_sessions, state.sessions))
                        }
                    }
                    Text(
                        info,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth().padding(top = 3.dp),
                    )
                    Spacer(Modifier.height(8.dp))
                    CapacityBar(ratio)
                    Spacer(Modifier.height(5.dp))
                    val capBytes = state.capacitySectors.coerceAtLeast(0) * 2048L
                    val usedBytes = state.usedSectors.coerceIn(0, state.capacitySectors) * 2048L
                    Row(Modifier.fillMaxWidth()) {
                        Text(
                            S(R.string.data_disc_used, sizeText(usedBytes)),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.weight(1f))
                        Text(
                            S(R.string.data_disc_remaining, sizeText(capBytes - usedBytes)),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                } else {
                    Text(
                        error.ifEmpty { S(R.string.data_disc_connect) },
                        style = MaterialTheme.typography.bodySmall,
                        color = if (error.isNotEmpty()) colors.error else colors.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
        }
        if (state != null && (state.readable || state.canErase || canRepair)) {
            Spacer(Modifier.height(10.dp))
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                if (state.readable) {
                    HeroAction(AppIcons.Disc, S(R.string.data_read_button), onBrowse)
                }
                if (canRepair) {
                    HeroAction(Icons.Filled.CheckCircle, S(R.string.data_disc_repair), onRepair)
                }
                if (state.canErase) {
                    HeroAction(Icons.Filled.Delete, S(R.string.data_erase_button), onErase, tint = colors.error)
                }
            }
        }
    }
}

@Composable
private fun DiscRing(progress: Float, active: Boolean) {
    val p by animateFloatAsState(progress.coerceIn(0f, 1f), label = "discProgress")
    val colors = MaterialTheme.colorScheme
    Canvas(Modifier.size(76.dp)) {
        val stroke = 5.dp.toPx()
        val inset = stroke / 2f
        drawCircle(
            color = colors.outlineVariant,
            radius = (size.minDimension - stroke) / 2f,
            style = Stroke(stroke),
        )
        drawCircle(
            color = colors.outline.copy(alpha = 0.55f),
            radius = size.minDimension * 0.33f,
            style = Stroke(1.dp.toPx()),
        )
        drawCircle(
            color = colors.outline.copy(alpha = 0.35f),
            radius = size.minDimension * 0.22f,
            style = Stroke(1.dp.toPx()),
        )
        if (active && p > 0f) {
            drawArc(
                color = colors.primary,
                startAngle = -90f,
                sweepAngle = 360f * p,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = Size(size.width - stroke, size.height - stroke),
                style = Stroke(stroke, cap = StrokeCap.Round),
            )
        }
        drawCircle(
            color = if (active) colors.primary.copy(alpha = 0.9f) else colors.outline,
            radius = 3.dp.toPx(),
        )
    }
}

@Composable
private fun CapacityBar(progress: Float) {
    val p by animateFloatAsState(progress.coerceIn(0f, 1f), label = "capacityProgress")
    Box(
        Modifier.fillMaxWidth().height(6.dp).clip(CircleShape)
            .background(MaterialTheme.colorScheme.outlineVariant),
    ) {
        if (p > 0f) {
            Box(
                Modifier.fillMaxWidth(p).fillMaxHeight().clip(CircleShape)
                    .background(
                        Brush.horizontalGradient(
                            listOf(
                                MaterialTheme.colorScheme.primary.copy(alpha = 0.65f),
                                MaterialTheme.colorScheme.primary,
                            ),
                        ),
                    ),
            )
        }
    }
}

@Composable
private fun HeroAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String,
    onClick: () -> Unit,
    tint: Color = MaterialTheme.colorScheme.primary,
) {
    Row(
        Modifier.clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .background(MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.78f))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(16.dp), tint = tint)
        Spacer(Modifier.width(6.dp))
        Text(
            text,
            style = MaterialTheme.typography.labelMedium,
            color = tint,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun StatusPill(state: DataDiscState) {
    val colors = MaterialTheme.colorScheme
    val (label, color) = when {
        state.udfOnly -> S(R.string.data_disc_status_udf) to colors.tertiary
        state.hfsOnly -> S(R.string.data_disc_status_hfs) to colors.tertiary
        !state.supported -> S(R.string.data_disc_status_unsupported) to colors.error
        state.status == 0 -> S(R.string.data_disc_status_blank) to colors.primary
        state.overwrite -> S(R.string.data_disc_status_appendable) to colors.secondary
        // 只是残留了空的预留轨道时，可以直接追加写入。
        state.resumable -> S(R.string.data_disc_status_appendable) to colors.primary
        // 该光驱会把已关闭的可追加会话报告为 lastSessionState=0。
        // 只要文件系统还能读，就不当作未完成处理。
        state.status == 1 &&
            (state.lastSessionState == 1 || state.lastSessionState == 2 ||
                (state.lastSessionState == 0 && state.filesystem.isEmpty())) ->
            S(R.string.data_disc_status_incomplete) to colors.error
        state.status == 1 -> S(R.string.data_disc_status_appendable) to colors.primary
        else -> S(R.string.data_disc_status_closed) to colors.onSurfaceVariant
    }
    Surface(color = color.copy(alpha = 0.14f), shape = CircleShape) {
        Row(
            Modifier.padding(horizontal = 9.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(Modifier.size(6.dp).clip(CircleShape).background(color))
            Spacer(Modifier.width(6.dp))
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = color,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
private fun EmptyState(
    modifier: Modifier,
    onFiles: () -> Unit,
    onFolder: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(92.dp).clip(CircleShape).background(
                Brush.radialGradient(
                    listOf(colors.primary.copy(alpha = 0.18f), colors.primary.copy(alpha = 0.02f)),
                ),
            ),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.size(48.dp)) {
                drawCircle(colors.surfaceContainerHighest, radius = size.minDimension / 2f)
                drawCircle(
                    colors.primary.copy(alpha = 0.35f),
                    radius = size.minDimension / 2f - 0.5.dp.toPx(),
                    style = Stroke(1.dp.toPx()),
                )
                drawCircle(
                    colors.outline,
                    radius = size.minDimension * 0.33f,
                    style = Stroke(1.dp.toPx()),
                )
                drawCircle(
                    colors.outline.copy(alpha = 0.6f),
                    radius = size.minDimension * 0.22f,
                    style = Stroke(1.dp.toPx()),
                )
                drawCircle(colors.primary.copy(alpha = 0.8f), radius = 3.dp.toPx())
            }
        }
        Text(
            S(R.string.data_disc_empty_title),
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(top = 18.dp),
        )
        Text(
            S(R.string.data_disc_empty_body),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(top = 8.dp).widthIn(max = 300.dp),
        )
        Row(Modifier.padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = onFiles, modifier = Modifier.height(48.dp), shape = RoundedCornerShape(14.dp)) {
                Icon(AppIcons.File, null, Modifier.size(17.dp))
                Spacer(Modifier.width(6.dp))
                Text(S(R.string.data_disc_add_files), style = MaterialTheme.typography.labelLarge)
            }
            OutlinedButton(
                onClick = onFolder,
                modifier = Modifier.height(48.dp),
                shape = RoundedCornerShape(14.dp),
                border = androidx.compose.foundation.BorderStroke(1.dp, colors.outline),
            ) {
                Icon(AppIcons.Folder, null, Modifier.size(17.dp), tint = colors.onSurfaceVariant)
                Spacer(Modifier.width(6.dp))
                Text(S(R.string.data_disc_add_folder), style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun QueueHeader(vm: DataViewModel, onAdd: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(
                S(R.string.data_disc_queue),
                style = MaterialTheme.typography.labelSmall,
                letterSpacing = 1.4.sp,
                color = colors.onSurfaceVariant,
            )
            Text(
                S(R.string.data_disc_selected, vm.dataBurnCount, sizeText(vm.dataBurnBytes)),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Row(
            Modifier.clip(CircleShape).clickable(onClick = onAdd)
                .background(colors.primary.copy(alpha = 0.12f))
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Filled.Add, null, Modifier.size(16.dp), tint = colors.primary)
            Spacer(Modifier.width(4.dp))
            Text(
                S(R.string.data_disc_continue_add),
                style = MaterialTheme.typography.labelMedium,
                color = colors.primary,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

@Composable
private fun QueueList(vm: DataViewModel, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = colors.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, colors.outlineVariant),
    ) {
        LazyColumn(Modifier.fillMaxWidth()) {
            @Suppress("UNUSED_VARIABLE")
            val revision = vm.dataBurnRevision
            val items = vm.dataBurnRoot.children.toList()
            itemsIndexed(items, key = { _, node -> node.name }) { i, node ->
                if (i > 0) {
                    HorizontalDivider(
                        Modifier.padding(start = 62.dp),
                        color = colors.outlineVariant.copy(alpha = 0.7f),
                    )
                }
                val isDir = node is IsoDir
                val bytes = if (isDir) DataDiscFiles.totalBytes(node) else (node as IsoFile).size
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 11.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        Modifier.size(38.dp).clip(RoundedCornerShape(11.dp)).background(
                            if (isDir) colors.secondaryContainer.copy(alpha = 0.55f)
                            else colors.primary.copy(alpha = 0.12f),
                        ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (isDir) AppIcons.Folder else AppIcons.File,
                            null,
                            Modifier.size(19.dp),
                            tint = if (isDir) colors.secondary else colors.primary,
                        )
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            node.name,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            sizeText(bytes),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp),
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(
                        onClick = { vm.removeDataItem(node.name) },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            Icons.Filled.Close,
                            S(R.string.data_disc_remove),
                            Modifier.size(18.dp),
                            tint = colors.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DiscBrowserDialog(
    vm: DataViewModel,
    onDismiss: () -> Unit,
    onCopyToDownloads: (Set<String>) -> Unit,
    onChooseFolder: (Set<String>) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    LaunchedEffect(vm.discEntries) { selected = emptySet() }
    val files = vm.discEntries.filter { !it.isDir }
    val chosen = files.filter { it.path in selected }
    Dialog(
        onDismissRequest = { if (!vm.discCopyBusy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxSize(), color = colors.background) {
            Column(
                Modifier.fillMaxSize().padding(
                    start = 22.dp,
                    end = 22.dp,
                    top = 18.dp + barInset(),
                    bottom = 18.dp + barInset(),
                ),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            S(R.string.data_read_title),
                            style = MaterialTheme.typography.headlineSmall,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = (-0.4).sp,
                        )
                        Text(
                            S(R.string.data_read_total, files.size, sizeText(files.sumOf { it.size })),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (vm.discReadWarning.isNotEmpty()) {
                            Text(
                                vm.discReadWarning,
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.error,
                                modifier = Modifier.padding(top = 2.dp),
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    IconButton(onClick = onDismiss, enabled = !vm.discCopyBusy) {
                        Icon(Icons.Filled.Close, S(R.string.data_read_close), tint = colors.onSurfaceVariant)
                    }
                }
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (chosen.isNotEmpty()) {
                        Surface(color = colors.primary.copy(alpha = 0.12f), shape = CircleShape) {
                            Text(
                                S(R.string.data_read_selected, chosen.size, sizeText(chosen.sumOf { it.size })),
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.primary,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    if (files.isNotEmpty() && !vm.discCopyBusy) {
                        val all = files.all { it.path in selected }
                        TextButton(onClick = {
                            selected = if (all) emptySet() else files.map { it.path }.toSet()
                        }) {
                            Text(S(if (all) R.string.data_read_select_none else R.string.data_read_select_all))
                        }
                    }
                }
                when {
                    vm.discReadLoading -> {
                        Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp)
                                Text(
                                    S(R.string.data_read_loading),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 10.dp),
                                )
                            }
                        }
                    }
                    vm.discReadError.isNotEmpty() -> {
                        Text(
                            vm.discReadError,
                            color = colors.error,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 3,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    vm.discEntries.isEmpty() -> {
                        Text(S(R.string.data_read_empty), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                    else -> {
                        Surface(
                            Modifier.fillMaxWidth().weight(1f).padding(top = 8.dp),
                            shape = RoundedCornerShape(20.dp),
                            color = colors.surface,
                            border = androidx.compose.foundation.BorderStroke(1.dp, colors.outlineVariant),
                        ) {
                            LazyColumn(Modifier.fillMaxSize()) {
                                items(vm.discEntries) { e ->
                                    val descendants = if (e.isDir) {
                                        files.filter { it.path.startsWith(e.path + "/") }
                                    } else {
                                        emptyList()
                                    }
                                    val selectable = !e.isDir || descendants.isNotEmpty()
                                    val checked = if (e.isDir) {
                                        descendants.isNotEmpty() && descendants.all { it.path in selected }
                                    } else {
                                        e.path in selected
                                    }
                                    val toggle: (Boolean) -> Unit = { on ->
                                        val paths = if (e.isDir) descendants.map { it.path }.toSet() else setOf(e.path)
                                        selected = if (on) selected + paths else selected - paths
                                    }
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .clickable(enabled = selectable && !vm.discCopyBusy) { toggle(!checked) }
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        if (selectable) {
                                            Checkbox(
                                                checked = checked,
                                                onCheckedChange = toggle,
                                                enabled = !vm.discCopyBusy,
                                                modifier = Modifier.size(40.dp),
                                            )
                                        } else {
                                            Spacer(Modifier.width(40.dp))
                                        }
                                        Box(
                                            Modifier.size(32.dp).clip(RoundedCornerShape(9.dp)).background(
                                                if (e.isDir) colors.secondaryContainer.copy(alpha = 0.55f)
                                                else colors.primary.copy(alpha = 0.12f),
                                            ),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Icon(
                                                if (e.isDir) AppIcons.Folder else AppIcons.File,
                                                null,
                                                tint = if (e.isDir) colors.secondary else colors.primary,
                                                modifier = Modifier.size(17.dp),
                                            )
                                        }
                                        Spacer(Modifier.width(10.dp))
                                        Text(
                                            e.path,
                                            style = MaterialTheme.typography.bodyMedium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                        if (!e.isDir) {
                                            Text(
                                                sizeText(e.size),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = colors.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    HorizontalDivider(
                                        Modifier.padding(start = 58.dp),
                                        color = colors.outlineVariant.copy(alpha = 0.7f),
                                    )
                                }
                            }
                        }
                    }
                }
                if (vm.discCopyBusy) {
                    LinearProgressIndicator(
                        { vm.discCopyProgress },
                        Modifier.fillMaxWidth().padding(top = 12.dp).height(6.dp).clip(CircleShape),
                    )
                    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(S(R.string.data_read_copying), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, modifier = Modifier.weight(1f))
                        Text("${(vm.discCopyProgress * 100).toInt()}%", style = MaterialTheme.typography.labelSmall, color = colors.primary)
                    }
                    Button(
                        onClick = { vm.cancelDiscCopy() },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.errorContainer,
                            contentColor = colors.onErrorContainer,
                        ),
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(48.dp),
                        shape = RoundedCornerShape(14.dp),
                    ) { Text(S(R.string.data_disc_stop)) }
                } else {
                    if (vm.discCopyMessage.isNotEmpty()) {
                        Text(
                            vm.discCopyMessage,
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Button(
                        onClick = { onCopyToDownloads(selected) },
                        enabled = chosen.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth().padding(top = 10.dp).height(50.dp),
                        shape = RoundedCornerShape(15.dp),
                    ) {
                        Icon(AppIcons.File, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(S(R.string.data_read_copy_downloads), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                    }
                    TextButton(
                        onClick = { onChooseFolder(selected) },
                        enabled = chosen.isNotEmpty(),
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text(S(R.string.data_read_choose_folder)) }
                }
            }
        }
    }
}

@Composable
private fun ErrorPopup(message: String, bottomOffset: Dp, onDismiss: () -> Unit) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            Modifier.fillMaxSize().padding(start = 20.dp, end = 20.dp, bottom = bottomOffset),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Surface(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                color = MaterialTheme.colorScheme.errorContainer,
                shadowElevation = 18.dp,
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Filled.Close, S(R.string.data_disc_cancel), tint = MaterialTheme.colorScheme.onErrorContainer)
                    }
                }
            }
        }
    }
}

@Composable
private fun BottomDock(
    state: DataDiscState?,
    canWrite: Boolean,
    verify: Boolean,
    finalize: Boolean,
    testWrite: Boolean,
    filesystem: DataFilesystem,
    onOptions: () -> Unit,
    onWrite: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val overwrite = state?.overwrite == true && state.status != 0
    val append = state?.appendable == true
    val label = when {
        state?.udfOnly == true -> S(R.string.data_disc_status_udf)
        state?.hfsOnly == true -> S(R.string.data_disc_status_hfs)
        testWrite -> S(R.string.data_disc_test_write_short)
        append -> S(R.string.data_disc_write_append)
        else -> S(R.string.data_disc_write)
    }
    val onOff = { b: Boolean -> if (b) S(R.string.data_disc_on) else S(R.string.data_disc_off) }
    val formatText = formatLabel(filesystem)
    val options = if (overwrite) {
        formatText + " · " + S(R.string.data_disc_verify) + " " + onOff(verify) + " · " + S(R.string.data_disc_grow_short)
    } else {
        formatText + " · " + S(R.string.data_disc_verify) + " " + onOff(verify) + " · " +
            S(R.string.data_disc_finalize) + " " + onOff(finalize) +
            if (testWrite) " · " + S(R.string.data_disc_test_write_short) else ""
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        color = colors.surfaceContainerLow,
        shadowElevation = 18.dp,
        border = androidx.compose.foundation.BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 12.dp + barInset())) {
            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(12.dp))
                    .clickable(onClick = onOptions)
                    .padding(horizontal = 2.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier.size(34.dp).clip(RoundedCornerShape(10.dp))
                        .background(colors.primary.copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (testWrite) Icons.Filled.Lock else Icons.Filled.CheckCircle,
                        null,
                        tint = colors.primary,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Spacer(Modifier.width(10.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        S(R.string.data_disc_options),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        options,
                        style = MaterialTheme.typography.labelSmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(top = 1.dp),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Icon(
                    Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
            Button(
                onClick = onWrite,
                enabled = canWrite,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp).height(50.dp),
                shape = RoundedCornerShape(15.dp),
            ) {
                Icon(AppIcons.Disc, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    label,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun DataBurnProgress(vm: DataViewModel) {
    val colors = MaterialTheme.colorScheme
    var confirmStop by remember { mutableStateOf(false) }
    BackHandler(enabled = true) {}
    val p = vm.ripOverall.coerceIn(0f, 1f)
    Column(
        Modifier.fillMaxSize().background(colors.background)
            .padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 20.dp + barInset()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Text(
                S(R.string.data_disc_kicker),
                style = MaterialTheme.typography.labelSmall,
                letterSpacing = 1.8.sp,
                color = colors.primary,
                fontWeight = FontWeight.Medium,
            )
            Text(
                S(R.string.data_disc_progress_title),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.4).sp,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Spacer(Modifier.weight(1f))
        Box(contentAlignment = Alignment.Center) {
            CircularProgressIndicator(
                progress = { p },
                modifier = Modifier.size(168.dp),
                strokeWidth = 7.dp,
                color = colors.primary,
                trackColor = colors.outlineVariant,
            )
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(
                    "${(p * 100).toInt()}%",
                    style = MaterialTheme.typography.displaySmall,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-1).sp,
                )
                Text(
                    S(R.string.data_disc_selected, vm.dataBurnCount, sizeText(vm.dataBurnBytes)),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(22.dp))
        Text(
            S(R.string.data_disc_progress_keep),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Row(Modifier.fillMaxWidth().padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            StageCell(S(R.string.data_disc_stage_prepare), p >= 0.02f, p < 0.05f, Modifier.weight(1f))
            StageCell(S(R.string.data_disc_stage_write), p >= 0.05f, p in 0.05f..0.9f, Modifier.weight(1f))
            StageCell(S(R.string.data_disc_stage_verify), p >= 0.9f, p >= 0.9f, Modifier.weight(1f))
            StageCell(S(R.string.data_disc_stage_close), p >= 1f, false, Modifier.weight(1f))
        }
        Spacer(Modifier.weight(1f))
        OutlinedButton(
            onClick = { confirmStop = true },
            border = androidx.compose.foundation.BorderStroke(1.dp, colors.error.copy(alpha = 0.5f)),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.error),
            modifier = Modifier.fillMaxWidth().height(48.dp),
            shape = RoundedCornerShape(14.dp),
        ) {
            Icon(Icons.Filled.Close, null, Modifier.size(18.dp))
            Spacer(Modifier.width(7.dp))
            Text(S(R.string.data_disc_stop))
        }
    }
    if (confirmStop) {
        CenteredDialog(onDismiss = { confirmStop = false }) {
            Text(
                S(R.string.data_disc_stop),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            Text(
                S(R.string.data_disc_stop_confirm),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
            Row(
                Modifier.fillMaxWidth().padding(top = 18.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
            ) {
                TextButton({ confirmStop = false }) { Text(S(R.string.data_disc_cancel)) }
                Button(
                    onClick = {
                        confirmStop = false
                        vm.cancelDataBurn()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = colors.error, contentColor = colors.onError),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier.height(46.dp),
                ) { Text(S(R.string.data_disc_stop)) }
            }
        }
    }
}

@Composable
private fun StageCell(label: String, done: Boolean, current: Boolean, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.fillMaxWidth().height(3.dp).clip(CircleShape)
                .background(
                    when {
                        current -> MaterialTheme.colorScheme.primary
                        done -> MaterialTheme.colorScheme.tertiary
                        else -> MaterialTheme.colorScheme.surfaceVariant
                    },
                ),
        )
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = if (current) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 7.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun AppSheet(
    title: String,
    subtitle: String? = null,
    onDismiss: () -> Unit,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.5f)).clickable(onClick = onDismiss))
            Surface(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
                color = colors.surfaceContainerLow,
                border = androidx.compose.foundation.BorderStroke(1.dp, colors.outlineVariant),
                shadowElevation = 24.dp,
            ) {
                Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 24.dp + barInset())) {
                    Box(
                        Modifier.width(36.dp).height(4.dp).clip(CircleShape)
                            .background(colors.outlineVariant)
                            .align(Alignment.CenterHorizontally),
                    )
                    Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                title,
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = (-0.4).sp,
                            )
                            if (subtitle != null) {
                                Text(
                                    subtitle,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = colors.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 3.dp),
                                )
                            }
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Filled.Close, S(R.string.data_disc_cancel), tint = colors.onSurfaceVariant)
                        }
                    }
                    Spacer(Modifier.height(14.dp))
                    content()
                }
            }
        }
    }
}

@Composable
private fun PickOption(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    description: String,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Surface(
        Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = colors.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, colors.outlineVariant),
    ) {
        Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(44.dp).clip(RoundedCornerShape(13.dp)).background(colors.primary.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, null, Modifier.size(22.dp), tint = colors.primary)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Text(
                    description,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun AddContentDialog(onDismiss: () -> Unit, onFiles: () -> Unit, onFolder: () -> Unit) {
    AppSheet(
        title = S(R.string.data_disc_pick_title),
        subtitle = S(R.string.data_disc_pick_desc),
        onDismiss = onDismiss,
    ) {
        PickOption(
            icon = AppIcons.File,
            title = S(R.string.data_disc_pick_files),
            description = S(R.string.data_disc_pick_files_desc),
            onClick = onFiles,
        )
        Spacer(Modifier.height(10.dp))
        PickOption(
            icon = AppIcons.Folder,
            title = S(R.string.data_disc_add_folder),
            description = S(R.string.data_disc_pick_folder_desc),
            onClick = onFolder,
        )
        Text(
            S(R.string.data_disc_pick_system_note),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth().padding(top = 12.dp),
        )
    }
}

@Composable
private fun WriteOptionsDialog(
    verify: Boolean,
    finalize: Boolean,
    testWrite: Boolean,
    filesystem: DataFilesystem,
    overwrite: Boolean,
    grow: Boolean,
    appendable: Boolean,
    onVerify: (Boolean) -> Unit,
    onFilesystem: (DataFilesystem) -> Unit,
    onFinalize: (Boolean) -> Unit,
    onTest: (Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    AppSheet(
        title = S(R.string.data_disc_options),
        subtitle = if (grow) S(R.string.data_disc_grow_note) else S(R.string.data_disc_append_note),
        onDismiss = onDismiss,
    ) {
        Text(
            S(R.string.data_disc_format),
            style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 6.dp),
        )
        val formats = listOf(
            DataFilesystem.ISO9660,
            DataFilesystem.UDF_BRIDGE,
            DataFilesystem.UDF_1_02,
            DataFilesystem.UDF_2_01,
            DataFilesystem.UDF_2_50,
            DataFilesystem.UDF_2_60,
            DataFilesystem.UDF_VAT,
        )
        formats.chunked(3).forEach { row ->
            Row(
                Modifier.fillMaxWidth().padding(bottom = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                row.forEach { fs ->
                    FilterChip(
                        selected = filesystem == fs,
                        onClick = { onFilesystem(fs) },
                        enabled = if (fs == DataFilesystem.ISO9660) !overwrite else !overwrite && !appendable,
                        label = { Text(formatLabel(fs), style = MaterialTheme.typography.labelSmall) },
                    )
                }
            }
        }
        Surface(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(18.dp),
            color = colors.surface,
            border = androidx.compose.foundation.BorderStroke(1.dp, colors.outlineVariant),
        ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
                OptionSwitch(S(R.string.data_disc_verify), verify, !testWrite, onVerify)
                if (!grow) {
                    HorizontalDivider(color = colors.outlineVariant)
                    OptionSwitch(S(R.string.data_disc_finalize), finalize, !testWrite, onFinalize)
                    HorizontalDivider(color = colors.outlineVariant)
                    OptionSwitch(S(R.string.data_disc_test_write), testWrite, true, onTest)
                }
            }
        }
        Button(
            onClick = onDismiss,
            modifier = Modifier.fillMaxWidth().padding(top = 16.dp).height(50.dp),
            shape = RoundedCornerShape(15.dp),
        ) {
            Text(S(R.string.data_disc_result_done), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun formatLabel(fs: DataFilesystem): String = when (fs) {
    DataFilesystem.ISO9660 -> S(R.string.data_disc_format_iso)
    DataFilesystem.UDF_BRIDGE -> S(R.string.data_disc_format_udfbridge)
    DataFilesystem.UDF_1_02 -> S(R.string.data_disc_format_udf102)
    DataFilesystem.UDF_2_01 -> S(R.string.data_disc_format_udf201)
    DataFilesystem.UDF_2_50 -> S(R.string.data_disc_format_udf250)
    DataFilesystem.UDF_2_60 -> S(R.string.data_disc_format_udf260)
    DataFilesystem.UDF_VAT -> S(R.string.data_disc_format_udfvat)
}

@Composable
private fun OptionSwitch(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange, enabled = enabled)
    }
}

@Composable
private fun EraseProgress(vm: DataViewModel) {
    val colors = MaterialTheme.colorScheme
    BackHandler(enabled = true) {}
    Column(
        Modifier.fillMaxSize().background(colors.background)
            .padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 20.dp + barInset()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Text(
                S(R.string.data_disc_kicker),
                style = MaterialTheme.typography.labelSmall,
                letterSpacing = 1.8.sp,
                color = colors.primary,
                fontWeight = FontWeight.Medium,
            )
            Text(
                S(R.string.data_disc_erasing),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.4).sp,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Spacer(Modifier.weight(1f))
        CircularProgressIndicator(
            modifier = Modifier.size(168.dp),
            strokeWidth = 7.dp,
            color = colors.primary,
            trackColor = colors.outlineVariant,
        )
        Spacer(Modifier.height(22.dp))
        Text(
            S(R.string.data_disc_erase_keep),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.weight(1f))
    }
}

@Composable
private fun CenteredDialog(
    onDismiss: () -> Unit,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.5f)).clickable(onClick = onDismiss))
            Surface(
                Modifier.fillMaxWidth().padding(24.dp),
                shape = RoundedCornerShape(24.dp),
                color = colors.surfaceContainerLow,
                border = androidx.compose.foundation.BorderStroke(1.dp, colors.outlineVariant),
                shadowElevation = 24.dp,
            ) {
                Column(Modifier.padding(20.dp), content = content)
            }
        }
    }
}

@Composable
private fun RepairDialog(onDismiss: () -> Unit, onRepair: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    CenteredDialog(onDismiss = onDismiss) {
        Box(
            Modifier.size(46.dp).clip(CircleShape).background(colors.primary.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.CheckCircle, null, Modifier.size(23.dp), tint = colors.primary)
        }
        Text(
            S(R.string.data_disc_repair_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(top = 14.dp),
        )
        Text(
            S(R.string.data_disc_repair_confirm),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
        Row(
            Modifier.fillMaxWidth().padding(top = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            TextButton(onClick = onDismiss) { Text(S(R.string.data_disc_cancel)) }
            Button(
                onClick = onRepair,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.height(46.dp),
            ) { Text(S(R.string.data_disc_repair)) }
        }
    }
}

@Composable
private fun RepairProgress(vm: DataViewModel) {
    val colors = MaterialTheme.colorScheme
    BackHandler(enabled = true) {}
    Column(
        Modifier.fillMaxSize().background(colors.background)
            .padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 20.dp + barInset()),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.fillMaxWidth()) {
            Text(
                S(R.string.data_disc_kicker),
                style = MaterialTheme.typography.labelSmall,
                letterSpacing = 1.8.sp,
                color = colors.primary,
                fontWeight = FontWeight.Medium,
            )
            Text(
                S(R.string.data_disc_repairing),
                style = MaterialTheme.typography.headlineSmall,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.4).sp,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
        Spacer(Modifier.weight(1f))
        CircularProgressIndicator(Modifier.size(56.dp), strokeWidth = 5.dp, color = colors.primary)
        Spacer(Modifier.height(20.dp))
        Text(
            S(R.string.data_disc_repair_keep),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.weight(1f))
    }
}

@Composable
private fun EjectDialog(onDismiss: () -> Unit, onEject: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    CenteredDialog(onDismiss = onDismiss) {
        Box(
            Modifier.size(46.dp).clip(CircleShape).background(colors.primary.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(AppIcons.Eject, null, Modifier.size(23.dp), tint = colors.primary)
        }
        Text(
            S(R.string.data_disc_eject_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(top = 14.dp),
        )
        Text(
            S(R.string.data_disc_eject_confirm),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
        Row(
            Modifier.fillMaxWidth().padding(top = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            TextButton(onClick = onDismiss) { Text(S(R.string.data_disc_cancel)) }
            Button(
                onClick = onEject,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.height(46.dp),
            ) { Text(S(R.string.data_disc_eject)) }
        }
    }
}

@Composable
private fun EraseDialog(profile: Int, onDismiss: () -> Unit, onErase: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val forcedFull = profile == 0x0014
    var full by remember { mutableStateOf(forcedFull) }
    CenteredDialog(onDismiss = onDismiss) {
        Box(
            Modifier.size(46.dp).clip(CircleShape).background(colors.errorContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Filled.Delete, null, Modifier.size(22.dp), tint = colors.error)
        }
        Text(
            S(R.string.data_disc_erase_title),
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(top = 14.dp),
        )
        Text(
            S(R.string.data_disc_erase_warning),
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant,
            modifier = Modifier.padding(top = 8.dp),
        )
        if (forcedFull) {
            Text(
                S(R.string.data_disc_erase_full_required),
                style = MaterialTheme.typography.bodySmall,
                color = colors.error,
                modifier = Modifier.padding(top = 12.dp),
            )
        } else {
            Surface(
                Modifier.fillMaxWidth().padding(top = 14.dp),
                shape = RoundedCornerShape(16.dp),
                color = colors.surface,
                border = androidx.compose.foundation.BorderStroke(1.dp, colors.outlineVariant),
            ) {
                Column(Modifier.padding(horizontal = 14.dp, vertical = 4.dp)) {
                    OptionSwitch(S(R.string.data_disc_erase_full), full, true) { full = it }
                }
            }
        }
        Text(
            S(if (forcedFull) R.string.data_disc_erase_full_hint else R.string.data_disc_erase_hint),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant,
            modifier = Modifier.padding(top = 10.dp),
        )
        Row(
            Modifier.fillMaxWidth().padding(top = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            TextButton(onClick = onDismiss) { Text(S(R.string.data_disc_cancel)) }
            Button(
                onClick = { onErase(!full) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = colors.error,
                    contentColor = colors.onError,
                ),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.height(46.dp),
            ) {
                Text(S(if (full) R.string.data_disc_erase_full_action else R.string.data_disc_erase_quick_action))
            }
        }
    }
}

@Composable
private fun DataBurnResultDialog(result: DataViewModel.DataBurnResultInfo, onDismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val accent = if (result.succeeded) colors.secondary else colors.error
    CenteredDialog(onDismiss = onDismiss) {
        Box(
            Modifier.size(46.dp).clip(CircleShape).background(accent.copy(alpha = 0.14f)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (result.succeeded) Icons.Filled.CheckCircle else Icons.Filled.Close,
                null,
                Modifier.size(24.dp),
                tint = accent,
            )
        }
        Text(
            result.message,
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(top = 14.dp),
            maxLines = 3,
            overflow = TextOverflow.Ellipsis,
        )
        Row(
            Modifier.fillMaxWidth().padding(top = 16.dp).height(68.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ResultStat(S(R.string.data_disc_result_files), result.files.toString(), Modifier.weight(1f))
            ResultStat(S(R.string.data_disc_result_size), sizeText(result.bytes), Modifier.weight(1f))
            ResultStat(S(R.string.data_disc_result_sessions), result.sessions.toString(), Modifier.weight(1f))
        }
        if (result.warnings.isNotEmpty()) {
            Text(
                S(R.string.data_disc_result_warnings, result.warnings.take(3).joinToString("; ")),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier.padding(top = 10.dp),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(
            Modifier.fillMaxWidth().padding(top = 18.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            if (result.succeeded) {
                TextButton(onClick = onDismiss) { Text(S(R.string.data_disc_result_append), maxLines = 1, softWrap = false) }
            } else {
                TextButton(onClick = onDismiss) { Text(S(R.string.data_disc_result_exit), maxLines = 1, softWrap = false) }
            }
            Button(
                onClick = onDismiss,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.height(46.dp),
            ) {
                Text(S(if (result.succeeded) R.string.data_disc_result_done else R.string.data_disc_result_retry), maxLines = 1, softWrap = false)
            }
        }
    }
}

@Composable
private fun ResultStat(label: String, value: String, modifier: Modifier = Modifier) {
    Surface(
        modifier.height(68.dp),
        color = MaterialTheme.colorScheme.surface,
        shape = RoundedCornerShape(14.dp),
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            Modifier.fillMaxSize().padding(horizontal = 10.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                label,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                value,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
        }
    }
}

private fun sizeText(bytes: Long): String = when {
    bytes >= 1L shl 40 -> "%.1f TB".format(bytes / 1099511627776.0)
    bytes >= 1L shl 30 -> "%.1f GB".format(bytes / 1073741824.0)
    bytes >= 1L shl 20 -> "%.1f MB".format(bytes / 1048576.0)
    bytes >= 1L shl 10 -> "%.1f KB".format(bytes / 1024.0)
    else -> "$bytes B"
}

/** 复制目标的初始位置（Download）。可打开的设备上省去选择文件夹的麻烦 */
private fun downloadsTreeUri(): Uri? =
    if (Build.VERSION.SDK_INT >= 26) {
        DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download")
    } else {
        null
    }

/** 从「USB2.0 External ThinkPad ...」这类长名称里只显示出机型名 */
private fun driveDisplayName(name: String): String {
    val marker = "External "
    val i = name.indexOf(marker)
    return if (i >= 0 && i + marker.length < name.length) name.substring(i + marker.length) else name
}

@Composable
private fun AboutDialog(onDismiss: () -> Unit) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val third = remember {
        runCatching { context.assets.open("licenses/THIRD_PARTY_NOTICES.txt").bufferedReader().use { it.readText() } }
            .getOrDefault("")
    }
    Dialog(onDismissRequest = onDismiss) {
        Surface(
            Modifier.fillMaxWidth().heightIn(max = 620.dp),
            shape = RoundedCornerShape(24.dp),
            color = colors.surface,
            border = androidx.compose.foundation.BorderStroke(1.dp, colors.outlineVariant),
            shadowElevation = 18.dp,
        ) {
            Column(Modifier.padding(20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            S(AppR.string.about_title),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            S(AppR.string.about_version, BuildConfig.VERSION_NAME),
                            style = MaterialTheme.typography.labelSmall,
                            color = colors.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Filled.Close, S(AppR.string.about_close), tint = colors.onSurfaceVariant)
                    }
                }
                HorizontalDivider(
                    Modifier.padding(top = 12.dp, bottom = 12.dp),
                    color = colors.outlineVariant,
                )
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                ) {
                    Text(
                        S(AppR.string.about_gpl),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                    Text(
                        S(AppR.string.about_privacy_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                    Text(
                        S(AppR.string.about_third_party),
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(top = 10.dp),
                    )
                    Text(
                        third,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                Button(
                    onClick = onDismiss,
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp).height(48.dp),
                    shape = RoundedCornerShape(14.dp),
                ) {
                    Text(
                        S(AppR.string.about_close),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

