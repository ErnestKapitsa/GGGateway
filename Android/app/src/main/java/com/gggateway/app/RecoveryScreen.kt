package com.gggateway.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gggateway.gateway.GatewayConfig
import com.gggateway.gateway.RecoveryCacheEntry
import com.gggateway.gateway.RecoveryCacheStatus

@Composable
internal fun RecoveryToolbar(runtime: BridgeRuntime) {
    val entries by runtime.recoveryCache.entries.collectAsStateWithLifecycle()
    val toast = LocalToast.current
    var confirmClear by rememberSaveable { mutableStateOf(false) }
    val hasUnlocked = remember(entries) { entries.any { !it.status.isActive && !it.locked } }

    IconButton(onClick = { confirmClear = true }, enabled = hasUnlocked) {
        Icon(Icons.Outlined.Delete, "清空未锁定缓存")
    }
    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空未锁定缓存？") },
            text = { Text("仅清理未锁定的已完成记录，已锁定的记录会继续保留。") },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    confirmClear = false
                    runtime.recoveryCache.clearUnlocked()
                    toast("已清空未锁定缓存")
                }) { Text("清空", color = MaterialTheme.colorScheme.error) }
            },
        )
    }
}

@Composable
internal fun RecoveryScreen(runtime: BridgeRuntime, nav: BridgeNavigation, config: GatewayConfig) {
    val entries by runtime.recoveryCache.entries.collectAsStateWithLifecycle()
    val pendingReplayId by runtime.recoveryCache.pendingReplayId.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "recovery_header") {
            GatewayCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        modifier = Modifier.weight(1f).padding(end = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            "断线续跑取回",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            "酒馆断网或切后台时继续在后台收完回复，最多保留 ${runtime.recoveryCache.maxSlots} 条。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = config.keepOnDisconnect,
                        onCheckedChange = { enabled ->
                            scope.perform(runtime) {
                                runtime.saveConfig { it.copy(keepOnDisconnect = enabled) }
                            }
                        },
                    )
                }
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        modifier = Modifier.weight(1f).padding(end = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            "工具正文直出",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            "自动解包 soliumbra_reply 等工具调用里的正文与思考，直接发给酒馆并写入取回。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = config.unwrapReplyToolCalls,
                        onCheckedChange = { enabled ->
                            scope.perform(runtime) {
                                runtime.saveConfig { it.copy(unwrapReplyToolCalls = enabled) }
                            }
                        },
                    )
                }
            }
        }

        if (entries.isEmpty()) {
            item(key = "recovery_empty") {
                EmptyContent(
                    if (config.keepOnDisconnect) "暂无取回缓存，发起对话后会自动保留最近 ${runtime.recoveryCache.maxSlots} 条回复。"
                    else "断线续跑取回已关闭，开启后会自动缓存最近 ${runtime.recoveryCache.maxSlots} 条回复。",
                )
            }
        } else {
            items(entries, key = { it.id }) { entry ->
                val isArmed = pendingReplayId == entry.id
                RecoveryEntryCard(
                    entry = entry,
                    isArmedForReplay = isArmed,
                    onOpen = { nav.open(Page.RecoveryDetail(entry.id)) },
                    onCopyContent = {
                        if (entry.hasContent) {
                            copyText(context, "正文", entry.content)
                            toast("已复制正文（${number(entry.contentLength)} 字）")
                        } else {
                            toast("暂无可复制的正文")
                        }
                    },
                    onToggleReplay = {
                        val armed = runtime.recoveryCache.togglePendingReplay(entry.id)
                        toast(
                            if (armed) {
                                val target = entry.model.takeIf(String::isNotBlank)?.let { "请求 $it 时" } ?: ""
                                "已设为下次${target} 0 额度返回，回酒馆点发送/重新生成即可"
                            } else "已取消下次返回",
                        )
                    },
                    onToggleLock = {
                        runtime.recoveryCache.toggleLock(entry.id)
                        toast(if (entry.locked) "已取消锁定" else "已锁定该条缓存")
                    },
                )
            }
        }
    }
}

@Composable
private fun RecoveryEntryCard(
    entry: RecoveryCacheEntry,
    isArmedForReplay: Boolean,
    onOpen: () -> Unit,
    onCopyContent: () -> Unit,
    onToggleReplay: () -> Unit,
    onToggleLock: () -> Unit,
) {
    val statusColor = recoveryStatusColor(entry)
    val statusLabel = recoveryStatusLabel(entry)
    val preview = remember(entry.content, entry.reasoning, entry.errorMessage) {
        when {
            entry.hasContent -> entry.content.trim().replace(Regex("\\s+"), " ").take(180)
            entry.hasReasoning -> "（思考中）" + entry.reasoning.trim().replace(Regex("\\s+"), " ").take(140)
            !entry.errorMessage.isNullOrBlank() -> entry.errorMessage.orEmpty()
            else -> "等待模型输出..."
        }
    }

    Surface(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen),
        shape = MaterialTheme.shapes.large,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (entry.status.isActive) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(13.dp),
                            strokeWidth = 2.dp,
                            color = statusColor,
                        )
                    }
                    Badge(statusLabel, statusColor)
                    if (isArmedForReplay) {
                        Badge("待下次返回", MaterialTheme.colorScheme.tertiary)
                    }
                    if (entry.locked) {
                        Badge("已锁定", MaterialTheme.colorScheme.primary)
                    }
                    Text(
                        entry.model.ifBlank { "未知模型" },
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    compactRowTime(entry.updatedAt),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Text(
                preview,
                style = MaterialTheme.typography.bodySmall,
                color = if (entry.hasContent) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                val stats = buildString {
                    append("正文 ${number(entry.contentLength)} 字")
                    if (entry.hasReasoning) append(" · 思考 ${number(entry.reasoningLength)} 字")
                    if (entry.accountLabel.isNotBlank()) append(" · ${entry.accountLabel}")
                }
                Text(
                    stats,
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    IconButton(
                        onClick = onToggleLock,
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            Icons.Outlined.Lock,
                            contentDescription = if (entry.locked) "取消锁定" else "锁定缓存",
                            modifier = Modifier.size(16.dp),
                            tint = if (entry.locked) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(
                        onClick = onToggleReplay,
                        enabled = !entry.status.isActive && (entry.hasContent || entry.hasReasoning),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(
                            if (isArmedForReplay) "取消待发" else "下次返回",
                            style = MaterialTheme.typography.labelMedium,
                        )
                    }
                    FilledTonalButton(
                        onClick = onCopyContent,
                        enabled = entry.hasContent,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                    ) {
                        Icon(BridgeIcons.Copy, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(5.dp))
                        Text("复制正文", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
        }
    }
}

@Composable
internal fun RecoveryDetailScreen(runtime: BridgeRuntime, nav: BridgeNavigation, id: String) {
    val entries by runtime.recoveryCache.entries.collectAsStateWithLifecycle()
    val pendingReplayId by runtime.recoveryCache.pendingReplayId.collectAsStateWithLifecycle()
    val entry = remember(entries, id) { entries.firstOrNull { it.id == id } }
    val isArmedForReplay = pendingReplayId == id
    val context = LocalContext.current
    val toast = LocalToast.current
    var showReasoning by rememberSaveable(id) { mutableStateOf(false) }
    var confirmDelete by rememberSaveable(id) { mutableStateOf(false) }

    if (entry == null) {
        EmptyContent("该缓存记录已不存在或已被清理。")
        return
    }

    val statusColor = recoveryStatusColor(entry)
    val statusLabel = recoveryStatusLabel(entry)

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        GatewayCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (entry.status.isActive) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(15.dp),
                        strokeWidth = 2.dp,
                        color = statusColor,
                    )
                }
                Badge(statusLabel, statusColor)
                if (isArmedForReplay) Badge("待下次返回", MaterialTheme.colorScheme.tertiary)
                if (entry.locked) Badge("已锁定", MaterialTheme.colorScheme.primary)
            }
            DetailValue("模型", entry.model.ifBlank { "未知模型" }, monospaced = true)
            if (entry.accountLabel.isNotBlank()) DetailValue("账号", entry.accountLabel)
            DetailValue("更新时间", fullDateTime(entry.updatedAt), monospaced = true)
            DetailValue("正文字数", "${number(entry.contentLength)} 字")
            if (entry.hasReasoning) DetailValue("思考字数", "${number(entry.reasoningLength)} 字")
            entry.errorMessage?.takeIf(String::isNotBlank)?.let { DetailValue("异常信息", it) }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilledTonalButton(
                onClick = {
                    copyText(context, "正文", entry.content)
                    toast("已复制正文（${number(entry.contentLength)} 字）")
                },
                enabled = entry.hasContent,
                modifier = Modifier.weight(1f),
            ) {
                Icon(BridgeIcons.Copy, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("复制正文")
            }
            OutlinedButton(
                onClick = {
                    val armed = runtime.recoveryCache.togglePendingReplay(entry.id)
                    toast(
                        if (armed) {
                            val target = entry.model.takeIf(String::isNotBlank)?.let { "请求 $it 时" } ?: ""
                            "已设为下次${target} 0 额度返回，回酒馆点发送/重新生成即可"
                        } else "已取消下次返回",
                    )
                },
                enabled = !entry.status.isActive && (entry.hasContent || entry.hasReasoning),
            ) {
                Text(if (isArmedForReplay) "取消待发" else "下次返回")
            }
            OutlinedButton(
                onClick = {
                    runtime.recoveryCache.toggleLock(entry.id)
                    toast(if (entry.locked) "已取消锁定" else "已锁定")
                },
            ) {
                Icon(Icons.Outlined.Lock, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(if (entry.locked) "解锁" else "锁定")
            }
            if (!entry.status.isActive) {
                OutlinedButton(onClick = { confirmDelete = true }) {
                    Icon(Icons.Outlined.Delete, contentDescription = "删除", modifier = Modifier.size(16.dp))
                }
            }
        }

        if (entry.hasReasoning) {
            GatewayCard {
                Row(
                    modifier = Modifier.fillMaxWidth().clickable { showReasoning = !showReasoning },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        "思考过程（${number(entry.reasoningLength)} 字）",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                        color = thinkingColor(),
                    )
                    Icon(
                        if (showReasoning) Icons.Outlined.KeyboardArrowUp else Icons.Outlined.KeyboardArrowDown,
                        contentDescription = if (showReasoning) "收起思考" else "展开思考",
                    )
                }
                if (showReasoning) {
                    HorizontalDivider()
                    SelectionContainer {
                        Text(
                            entry.reasoning,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(
                        onClick = {
                            copyText(context, "思考过程", entry.reasoning)
                            toast("已复制思考过程")
                        },
                    ) {
                        Icon(BridgeIcons.Copy, contentDescription = null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("复制思考过程")
                    }
                }
            }
        }

        SectionTitle("正文内容")
        GatewayCard {
            if (entry.hasContent) {
                SelectionContainer {
                    Text(
                        entry.content,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            } else {
                Text(
                    if (entry.status.isActive) "模型仍在生成中，请稍候..." else "该条记录没有正文内容。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }

    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("删除该条缓存？") },
            dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = false
                    runtime.recoveryCache.delete(entry.id)
                    toast("已删除缓存")
                    nav.back()
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
        )
    }
}

@Composable
private fun recoveryStatusColor(entry: RecoveryCacheEntry): Color = when (entry.status) {
    RecoveryCacheStatus.GENERATING -> MaterialTheme.colorScheme.primary
    RecoveryCacheStatus.CONTINUING -> thinkingColor()
    RecoveryCacheStatus.COMPLETED -> positive()
    RecoveryCacheStatus.PARTIAL -> thinkingColor()
    RecoveryCacheStatus.FAILED -> MaterialTheme.colorScheme.error
}

private fun recoveryStatusLabel(entry: RecoveryCacheEntry): String = when {
    entry.status == RecoveryCacheStatus.COMPLETED && entry.disconnected -> "断线已取回"
    else -> entry.status.label
}
