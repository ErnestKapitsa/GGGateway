package com.gggateway.app

import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gggateway.gateway.Appearance
import com.gggateway.gateway.CloudflareTunnelPhase
import com.gggateway.gateway.CloudflareTunnelStatus
import com.gggateway.gateway.CloudflareTunnelToken
import com.gggateway.gateway.GatewayConfig
import com.gggateway.gateway.GatewayPhase
import com.gggateway.gateway.InvocationStatus
import com.gggateway.gateway.LocalApiKey
import com.gggateway.gateway.OverlayStyle
import com.gggateway.gateway.ReleaseUpdateCoordinator
import com.gggateway.gateway.SignerMode

private enum class SettingsTone {
    MUTED,
    POSITIVE,
    WARNING,
    DANGER,
    ACCENT,
}

private data class SettingsSummary(
    val text: String,
    val tone: SettingsTone = SettingsTone.MUTED,
    val showDot: Boolean = false,
    val monospacedDigits: Boolean = false,
)

private enum class ClearData(val label: String, val detail: String) {
    INVOCATIONS("清空调用记录", "将清空已结束的调用记录。"),
    LOGS("清空运行日志", "将清空本次和历史启动批次的运行日志。"),
    CAPTURES("清空请求和响应数据", "将清空已保存的请求与响应。"),
}

@Composable
internal fun SettingsScreen(runtime: BridgeRuntime, nav: BridgeNavigation, config: GatewayConfig) {
    val scope = rememberCoroutineScope()
    val toast = LocalToast.current
    val context = LocalContext.current
    val shortVersion = remember(context) {
        "v${context.installedPackageInfo().versionName ?: "—"}"
    }
    val storageIssue by runtime.storageFailure.collectAsStateWithLifecycle()
    val needsRecovery by runtime.settingsRecoveryRequired.collectAsStateWithLifecycle()
    val phase by runtime.gateway.phase.collectAsStateWithLifecycle()
    val requested by runtime.serviceRequested.collectAsStateWithLifecycle()
    val tunnelStatus by runtime.tunnelStatus.collectAsStateWithLifecycle()
    val support by runtime.signers.webViewSupport.collectAsStateWithLifecycle()
    val overlayGranted by runtime.overlayPermissionGranted.collectAsStateWithLifecycle()
    val batteryExempt = rememberBatteryOptimizationExempt()
    val quotaState by runtime.quotas.state.collectAsStateWithLifecycle()
    val invocationBytes by runtime.invocations.savedBytes.collectAsStateWithLifecycle()
    val logBytes by runtime.logs.savedBytes.collectAsStateWithLifecycle()
    val captureIndex by runtime.captures.summaries.collectAsStateWithLifecycle()
    val captureBytes = remember(captureIndex) { captureIndex.sumOf { it.byteSize } }
    val updateStatus by runtime.updateChecker.status.collectAsStateWithLifecycle()

    var showReset by remember { mutableStateOf(false) }
    var recovering by remember { mutableStateOf(false) }

    fun save(change: (GatewayConfig) -> GatewayConfig) {
        scope.perform(runtime) { runtime.saveConfig(change) }
    }

    fun recover(reset: Boolean) {
        recovering = true
        scope.perform(runtime) {
            try {
                runtime.recoverSettings(reset)
                toast(if (reset) "已重置本地设置" else "已恢复本地设置")
            } finally {
                recovering = false
            }
        }
    }

    val validKey = LocalApiKey.normalize(config.apiKey).takeIf { !needsRecovery && LocalApiKey.valid(it) }
    val accessSummary = remember(config, phase, tunnelStatus, needsRecovery, validKey) {
        buildAccessSummary(config, phase, tunnelStatus, needsRecovery, validKey != null)
    }
    val backgroundSummary = remember(config.floatingOverlay, config.overlayStyle, overlayGranted, batteryExempt) {
        buildBackgroundSummary(config.floatingOverlay, config.overlayStyle, overlayGranted, batteryExempt)
    }
    val signingRetrySummary = remember(support, config.signerMode, config.autoRetry, config.retryCount) {
        buildSigningRetrySummary(support, config.signerMode, config.autoRetry, config.retryCount)
    }
    val quotaSummary = SettingsSummary(runtime.quotas.sourceLabelFor(quotaState))
    val invocationSummary = remember(config.retainInvocations, invocationBytes) {
        buildRetainedDataSummary(config.retainInvocations, invocationBytes)
    }
    val logSummary = remember(config.retainLogs, logBytes) {
        buildRetainedDataSummary(config.retainLogs, logBytes)
    }
    val captureSummary = remember(config.saveCaptures, captureBytes) {
        buildCaptureSummary(config.saveCaptures, captureBytes)
    }
    val aboutSummary = remember(updateStatus, shortVersion, runtime.updateChecker.isEnabled) {
        val available = if (runtime.updateChecker.isEnabled) updateStatus as? ReleaseUpdateCoordinator.Status.Available else null
        if (available != null && !available.checkFailed && !available.skipped) {
            SettingsSummary("发现新版本 v${available.version}", tone = SettingsTone.ACCENT)
        } else {
            SettingsSummary(shortVersion, monospacedDigits = true)
        }
    }

    LazyColumn(
        Modifier.fillMaxSize().imePadding(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        storageIssue?.let { problem ->
            settingsSection("本地设置") {
                Text(problem, color = MaterialTheme.colorScheme.error)
                if (needsRecovery) {
                    val stopped = phase == GatewayPhase.STOPPED && !requested
                    if (!stopped) SettingsDescription("停止本地服务后即可恢复设置。")
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = { recover(false) }, enabled = stopped && !recovering) {
                            Text(if (recovering) "处理中" else "重试读取")
                        }
                        TextButton(
                            onClick = { showReset = true },
                            enabled = stopped && !recovering,
                            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        ) { Text("重置设置") }
                    }
                }
            }
        }

        settingsGroupSection("服务与运行") {
            SettingsNavigationRow(
                icon = BridgeIcons.Server,
                title = "服务与接入",
                summary = accessSummary,
                onClick = { nav.open(Page.SettingsAccess) },
            )
            SettingsGroupDivider(hasIcon = true)
            SettingsNavigationRow(
                icon = BridgeIcons.Moon,
                title = "后台运行",
                summary = backgroundSummary,
                onClick = { nav.open(Page.SettingsBackground) },
            )
            SettingsGroupDivider(hasIcon = true)
            SettingsNavigationRow(
                icon = BridgeIcons.Bolt,
                title = "签名与重试",
                summary = signingRetrySummary,
                onClick = { nav.open(Page.SettingsSigningRetry) },
            )
            SettingsGroupDivider(hasIcon = true)
            SettingsNavigationRow(
                icon = BridgeIcons.Chart,
                title = "模型配额",
                summary = quotaSummary,
                onClick = { nav.open(Page.QuotaSettings) },
            )
        }

        settingsGroupSection("数据") {
            SettingsNavigationRow(
                icon = BridgeIcons.ListDoc,
                title = "调用记录",
                summary = invocationSummary,
                onClick = { nav.open(Page.SettingsInvocations) },
            )
            SettingsGroupDivider(hasIcon = true)
            SettingsNavigationRow(
                icon = BridgeIcons.Terminal,
                title = "运行日志",
                summary = logSummary,
                onClick = { nav.open(Page.SettingsLogs) },
            )
            SettingsGroupDivider(hasIcon = true)
            SettingsNavigationRow(
                icon = BridgeIcons.Swap,
                title = "请求与响应",
                summary = captureSummary,
                onClick = { nav.open(Page.SettingsCaptures) },
            )
        }

        settingsGroupSection("通用") {
            SettingsMenuRow(
                icon = BridgeIcons.Palette,
                title = "外观",
                value = config.appearance,
                values = Appearance.entries,
                label = { it.label },
                onSelect = { mode -> save { it.copy(appearance = mode) } },
            )
            SettingsGroupDivider(hasIcon = true)
            SettingsNavigationRow(
                icon = BridgeIcons.InfoCircle,
                title = "关于",
                summary = aboutSummary,
                onClick = { nav.open(Page.SettingsAbout) },
            )
        }
    }

    if (showReset) {
        AlertDialog(
            onDismissRequest = { showReset = false },
            title = { Text("重置本地设置？") },
            text = { Text("重置会清除已保存的账号和本地设置，并生成新的 API Key。") },
            dismissButton = { TextButton(onClick = { showReset = false }) { Text("取消") } },
            confirmButton = {
                TextButton(onClick = { showReset = false; recover(true) }) {
                    Text("重置", color = MaterialTheme.colorScheme.error)
                }
            },
        )
    }
}

@Composable
internal fun SettingsAccessScreen(runtime: BridgeRuntime, nav: BridgeNavigation, config: GatewayConfig) {
    val scope = rememberCoroutineScope()
    val toast = LocalToast.current
    val context = LocalContext.current
    val needsRecovery by runtime.settingsRecoveryRequired.collectAsStateWithLifecycle()
    val phase by runtime.gateway.phase.collectAsStateWithLifecycle()
    val tunnelStatus by runtime.tunnelStatus.collectAsStateWithLifecycle()
    val lanIp = rememberLanAddress(config.allowLan, phase)
    val key = LocalApiKey.normalize(config.apiKey).takeIf { !needsRecovery && LocalApiKey.valid(it) }
    val tunnelRowSummary = remember(config.cloudflareTunnelEnabled, phase, tunnelStatus) {
        buildTunnelRowSummary(config.cloudflareTunnelEnabled, phase, tunnelStatus)
    }

    fun save(change: (GatewayConfig) -> GatewayConfig) {
        scope.perform(runtime) { runtime.saveConfig(change) }
    }

    LazyColumn(
        Modifier.fillMaxSize().imePadding(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        settingsSection("本地服务") {
            NumberSetting("服务端口", config.port, GatewayConfig.PORT_RANGE, step = 0) { port ->
                save { it.copy(port = port) }
            }
            HorizontalDivider()
            ToggleSetting(
                title = "允许局域网访问",
                value = config.allowLan,
                subtitle = if (config.allowLan && lanIp != null) "http://$lanIp:${config.port}" else null,
                subtitleMonospaced = true,
            ) { enabled ->
                if (enabled && key == null) {
                    save { it.copy(allowLan = true, apiKey = LocalApiKey.generate()) }
                    toast("已开启局域网访问并自动生成 API Key")
                } else {
                    save { it.copy(allowLan = enabled) }
                }
            }
            SettingsDescription("开启后，同局域网设备（含 Wi-Fi、个人热点、Tailscale 等私网 IPv4）可通过局域网地址与 API Key 接入（明文 HTTP，仅建议在可信网络使用）。")
            HorizontalDivider()
            ToggleSetting("兼容 localhost 访问", config.ipv6Loopback) { enabled ->
                save { it.copy(ipv6Loopback = enabled) }
            }
            ToggleSetting("兼容非标准请求路径", config.compatibleRoutes) { enabled ->
                save { it.copy(compatibleRoutes = enabled) }
            }
            SettingsDescription("开启后，客户端地址多填或漏填 /v1、/v1beta 时仍可正常调用。")
            ToggleSetting("流式空闲心跳", config.sseKeepalive) { enabled ->
                save { it.copy(sseKeepalive = enabled) }
            }
            SettingsDescription("模型长时间思考或停顿时定时发送保活信号，防止流式连接被代理断开。")
        }

        settingsSection("API Key", "开启局域网访问或隧道时 API Key 不能为空。") {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text("API Key")
                    Text(
                        if (needsRecovery) "暂不可用" else maskedApiKey(key),
                        fontFamily = if (!needsRecovery && key != null) FontFamily.Monospace else null,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(
                    onClick = {
                        if (key != null) {
                            copyText(context, "API Key", key, sensitive = true)
                            toast("已复制 API Key")
                        }
                    },
                    enabled = key != null,
                ) {
                    Icon(BridgeIcons.Copy, "复制 API Key")
                }
                TextButton(
                    onClick = { nav.keyDraft = key ?: config.apiKey; nav.open(Page.Key) },
                    enabled = !needsRecovery,
                ) { Text("编辑") }
            }
        }

        settingsGroupSection("隧道") {
            SettingsNavigationRow(
                icon = BridgeIcons.Globe,
                title = "Cloudflare Tunnel",
                summary = tunnelRowSummary,
                onClick = { nav.open(Page.SettingsTunnel) },
            )
        }
    }
}

@Composable
internal fun SettingsTunnelScreen(runtime: BridgeRuntime, nav: BridgeNavigation, config: GatewayConfig) {
    val scope = rememberCoroutineScope()
    val toast = LocalToast.current
    val context = LocalContext.current
    val needsRecovery by runtime.settingsRecoveryRequired.collectAsStateWithLifecycle()
    val phase by runtime.gateway.phase.collectAsStateWithLifecycle()
    val tunnelStatus by runtime.tunnelStatus.collectAsStateWithLifecycle()
    val hasValidTunnelToken = remember(config.cloudflareTunnelToken) {
        config.cloudflareTunnelToken.isNotBlank() &&
            runCatching { CloudflareTunnelToken.parse(config.cloudflareTunnelToken) }.isSuccess
    }
    val key = LocalApiKey.normalize(config.apiKey).takeIf { !needsRecovery && LocalApiKey.valid(it) }

    fun save(change: (GatewayConfig) -> GatewayConfig) {
        scope.perform(runtime) { runtime.saveConfig(change) }
    }

    LazyColumn(
        Modifier.fillMaxSize().imePadding(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        settingsSection("隧道状态", "通过自己的 Cloudflare Tunnel 提供公网 HTTPS 访问（需先设置 API Key）。") {
            ToggleSetting("启用 Cloudflare Tunnel", config.cloudflareTunnelEnabled) { enabled ->
                if (!enabled) {
                    save { it.copy(cloudflareTunnelEnabled = false) }
                } else if (!hasValidTunnelToken) {
                    toast("请先配置 Tunnel Token")
                    nav.tunnelTokenDraft = config.cloudflareTunnelToken
                    nav.open(Page.CloudflareTunnel)
                } else if (key == null) {
                    save { it.copy(cloudflareTunnelEnabled = true, apiKey = LocalApiKey.generate()) }
                    toast("已开启公网隧道并自动生成 API Key")
                } else {
                    save { it.copy(cloudflareTunnelEnabled = true) }
                }
            }
            if (config.cloudflareTunnelEnabled) {
                HorizontalDivider()
                val connSummary = if (tunnelStatus.targetConnections > 1) {
                    "（${tunnelStatus.activeConnections}/${tunnelStatus.targetConnections}）"
                } else ""
                val statusText = when {
                    phase != GatewayPhase.RUNNING -> "本地服务启动后自动连接"
                    tunnelStatus.phase == CloudflareTunnelPhase.CONNECTED && tunnelStatus.hostnames.isNotEmpty() ->
                        "已连接$connSummary · ${tunnelStatus.location} · https://${tunnelStatus.hostnames.first()}"
                    tunnelStatus.phase == CloudflareTunnelPhase.CONNECTED ->
                        "已连接$connSummary · ${tunnelStatus.location} · 请在 Cloudflare 配置公网域名"
                    tunnelStatus.phase == CloudflareTunnelPhase.FAILED ->
                        tunnelStatus.error ?: "连接失败"
                    else ->
                        tunnelStatus.error?.let { "${tunnelStatus.phase.label} · $it" } ?: "${tunnelStatus.phase.label}…"
                }
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        statusText,
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = if (phase == GatewayPhase.RUNNING && tunnelStatus.phase == CloudflareTunnelPhase.FAILED) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                    val firstHost = tunnelStatus.hostnames.firstOrNull()
                    if (phase == GatewayPhase.RUNNING && tunnelStatus.phase == CloudflareTunnelPhase.CONNECTED && firstHost != null) {
                        IconButton(onClick = {
                            copyText(context, "公网地址", "https://$firstHost")
                            toast("已复制公网地址")
                        }) { Icon(BridgeIcons.Copy, "复制公网地址") }
                    } else if (phase == GatewayPhase.RUNNING &&
                        (tunnelStatus.phase == CloudflareTunnelPhase.FAILED || tunnelStatus.phase == CloudflareTunnelPhase.RECONNECTING)
                    ) {
                        TextButton(onClick = {
                            runCatching { runtime.tunnel.start(config.cloudflareTunnelToken, config.cloudflareTunnelConnections) }
                                .onFailure(runtime::report)
                        }) { Text("重试") }
                    }
                }
            }
        }

        settingsSection("隧道凭据", "请在 Cloudflare 后台将公网域名指向 http://127.0.0.1:${config.port}。") {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Tunnel Token")
                    Text(
                        when {
                            needsRecovery -> "暂不可用"
                            hasValidTunnelToken -> maskedTunnelToken(config.cloudflareTunnelToken)
                            else -> "未配置"
                        },
                        fontFamily = if (!needsRecovery && hasValidTunnelToken) FontFamily.Monospace else null,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                TextButton(
                    onClick = {
                        nav.tunnelTokenDraft = config.cloudflareTunnelToken
                        nav.open(Page.CloudflareTunnel)
                    },
                    enabled = !needsRecovery,
                ) { Text(if (hasValidTunnelToken) "编辑" else "配置") }
            }
        }

        settingsSection("连接参数") {
            ChoiceSetting(
                title = "隧道连接数",
                value = config.cloudflareTunnelConnections.coerceIn(1, 4),
                values = listOf(1, 2, 3, 4),
                label = { count -> if (count == 1) "1 条（默认）" else "$count 条" },
            ) { selected -> save { it.copy(cloudflareTunnelConnections = selected) } }
            SettingsDescription("默认 1 条更省电，增加连接数更稳定。")
            HorizontalDivider()
            ToggleSetting("隧道首包前保活", config.tunnelPreHeaderKeepalive) { enabled ->
                save { it.copy(tunnelPreHeaderKeepalive = enabled) }
            }
            SettingsDescription("仅对隧道流式请求生效，等待首包时间较长时提前保活，防止 Cloudflare 超时断开。")
        }
    }
}

@Composable
internal fun SettingsBackgroundScreen(runtime: BridgeRuntime, config: GatewayConfig) {
    val scope = rememberCoroutineScope()
    fun save(change: (GatewayConfig) -> GatewayConfig) {
        scope.perform(runtime) { runtime.saveConfig(change) }
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        settingsSection("电池优化") {
            BatteryOptimizationSetting(runtime)
        }
        settingsSection(
            "悬浮窗保活",
            "若锁屏或切后台后仍被系统清理，建议同时在多任务界面锁定应用并开启自启动。",
        ) {
            FloatingOverlaySetting(
                runtime = runtime,
                enabled = config.floatingOverlay,
                style = config.overlayStyle,
                onEnabledChange = { enabled -> save { it.copy(floatingOverlay = enabled) } },
                onStyleChange = { style -> save { it.copy(overlayStyle = style) } },
            )
        }
    }
}

@Composable
internal fun SettingsSigningRetryScreen(runtime: BridgeRuntime, config: GatewayConfig) {
    val scope = rememberCoroutineScope()
    val support by runtime.signers.webViewSupport.collectAsStateWithLifecycle()
    val fullPage = support?.fullPage == true
    val mode = if (fullPage) config.signerMode else SignerMode.WAA_BRIDGE

    fun save(change: (GatewayConfig) -> GatewayConfig) {
        scope.perform(runtime) { runtime.saveConfig(change) }
    }

    LazyColumn(
        Modifier.fillMaxSize().imePadding(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        settingsSection("签名模式") {
            if (fullPage) {
                ChoiceSetting("签名模式", mode, SignerMode.entries, { it.label }) { selected ->
                    save { it.copy(signerMode = selected) }
                }
            } else {
                val label = when {
                    support == null -> "正在检查"
                    support?.signerIssue != null -> "不可用"
                    else -> mode.label
                }
                DetailValue("签名模式", label)
            }
            val summary = support?.let {
                if (fullPage) mode.summary else it.signerIssue ?: "当前系统 WebView 仅支持轻量 WAA 桥接模式。"
            }
            summary?.let { SettingsDescription(it) }
            if (mode == SignerMode.FULL_PAGE) {
                HorizontalDivider()
                ChoiceSetting("最大活跃网页数", config.activeWebViews, (1..4).toList(), { "$it 个" }) { count ->
                    save { it.copy(activeWebViews = count) }
                }
            }
        }

        settingsSection("断线续跑取回", "启用后，客户端断网或切后台时网关会在后台继续收完模型回复，最多保留 10 条到「取回」页以便复制正文。") {
            ToggleSetting("启用断线续跑取回", config.keepOnDisconnect) { enabled ->
                save { it.copy(keepOnDisconnect = enabled) }
            }
        }

        settingsSection("自动重试", "启用后，上游高负载或临时限流时，在输出前用同一账号重试。") {
            ToggleSetting("启用自动重试", config.autoRetry) { enabled ->
                save { it.copy(autoRetry = enabled) }
            }
            if (config.autoRetry) {
                NumberSetting("重试次数", config.retryCount, 1..5, unit = "次") { count ->
                    save { it.copy(retryCount = count) }
                }
                NumberSetting("重试间隔", config.retryIntervalMs, 0..60_000, unit = "毫秒", step = 100) { ms ->
                    save { it.copy(retryIntervalMs = ms) }
                }
            }
        }
    }
}

@Composable
internal fun SettingsInvocationsScreen(runtime: BridgeRuntime, config: GatewayConfig) {
    val scope = rememberCoroutineScope()
    val toast = LocalToast.current
    val bytes by runtime.invocations.savedBytes.collectAsStateWithLifecycle()
    val count by runtime.invocations.savedCount.collectAsStateWithLifecycle()
    val invocations = runtime.invocations.visible.collectAsStateWithLifecycle()
    val hasCompleted by remember {
        derivedStateOf { invocations.value.values.any { it.status != InvocationStatus.ACTIVE } }
    }
    var confirmClear by remember { mutableStateOf(false) }

    fun save(change: (GatewayConfig) -> GatewayConfig) {
        scope.perform(runtime) { runtime.saveConfig(change) }
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        settingsSection(
            "保存策略",
            "本周期调用按额度刷新周期统计。关闭保留后，新记录仅在本次 App 启动期间可见。超过保留时间或存储上限的旧记录会自动清理。",
        ) {
            ToggleSetting("保留调用记录", config.retainInvocations) { enabled ->
                save { it.copy(retainInvocations = enabled) }
            }
            ChoiceSetting("存储上限", config.invocationLimitMB, listOf(10, 20, 50, 100, 200, 500), { "$it MB" }) { mb ->
                save { it.copy(invocationLimitMB = mb) }
            }
            ChoiceSetting("保留时间", config.invocationDays, listOf(1, 3, 7, 14, 30, 60, 90, 180), { "$it 天" }) { days ->
                save { it.copy(invocationDays = days) }
            }
        }
        settingsSection("存储占用") {
            StorageUsageRows(count = count.toLong(), bytes = bytes, limitMB = config.invocationLimitMB)
            HorizontalDivider()
            TextButton(
                onClick = { confirmClear = true },
                enabled = bytes > 0 || hasCompleted,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text(ClearData.INVOCATIONS.label)
            }
        }
    }

    if (confirmClear) {
        ClearStorageConfirmDialog(
            target = ClearData.INVOCATIONS,
            onDismiss = { confirmClear = false },
            onConfirm = {
                confirmClear = false
                scope.perform(runtime) {
                    runtime.invocations.clearCompleted()
                    toast("已${ClearData.INVOCATIONS.label}")
                }
            },
        )
    }
}

@Composable
internal fun SettingsLogsScreen(runtime: BridgeRuntime, nav: BridgeNavigation, config: GatewayConfig) {
    val scope = rememberCoroutineScope()
    val toast = LocalToast.current
    val bytes by runtime.logs.savedBytes.collectAsStateWithLifecycle()
    val count by runtime.logs.savedCount.collectAsStateWithLifecycle()
    val logs = runtime.logs.latest.collectAsStateWithLifecycle()
    val hasLogs by remember { derivedStateOf { logs.value.isNotEmpty() } }
    var confirmClear by remember { mutableStateOf(false) }

    fun save(change: (GatewayConfig) -> GatewayConfig) {
        scope.perform(runtime) { runtime.saveConfig(change) }
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        settingsSection(
            "保存策略",
            "按 App 启动批次保存。关闭保留后，新日志仅在本次 App 启动期间可见。超过保留时间或存储上限的旧日志会自动清理。",
        ) {
            ToggleSetting("保留运行日志", config.retainLogs) { enabled ->
                save { it.copy(retainLogs = enabled) }
            }
            ChoiceSetting("存储上限", config.logLimitMB, listOf(20, 50, 100, 200, 500, 1024, config.logLimitMB).distinct().sorted(), { "$it MB" }) { mb ->
                save { it.copy(logLimitMB = mb) }
            }
            ChoiceSetting("保留时间", config.logDays, listOf(1, 7, 14, 30, 60, 90, config.logDays).distinct().sorted(), { "$it 天" }) { days ->
                save { it.copy(logDays = days) }
            }
        }
        settingsSection("存储占用") {
            StorageUsageRows(count = count, bytes = bytes, limitMB = config.logLimitMB)
            HorizontalDivider()
            TextButton(
                onClick = { confirmClear = true },
                enabled = bytes > 0 || hasLogs,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text(ClearData.LOGS.label)
            }
        }
    }

    if (confirmClear) {
        ClearStorageConfirmDialog(
            target = ClearData.LOGS,
            onDismiss = { confirmClear = false },
            onConfirm = {
                confirmClear = false
                scope.perform(runtime) {
                    runtime.logs.clear(all = true)
                    nav.selectedLogLaunchId = null
                    nav.logListRevision++
                    toast("已${ClearData.LOGS.label}")
                }
            },
        )
    }
}

@Composable
internal fun SettingsCapturesScreen(runtime: BridgeRuntime, config: GatewayConfig) {
    val scope = rememberCoroutineScope()
    val toast = LocalToast.current
    val captureIndex by runtime.captures.summaries.collectAsStateWithLifecycle()
    val bytes = remember(captureIndex) { captureIndex.sumOf { it.byteSize } }
    var confirmClear by remember { mutableStateOf(false) }

    fun save(change: (GatewayConfig) -> GatewayConfig) {
        scope.perform(runtime) { runtime.saveConfig(change) }
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        settingsSection(
            "保存策略",
            "开启后保存请求与响应报文，可在「记录 → 请求与响应」查看。超过存储或保留上限时，最旧的记录会自动清理。",
        ) {
            ToggleSetting("保存请求与响应", config.saveCaptures) { enabled ->
                save { it.copy(saveCaptures = enabled) }
            }
            ChoiceSetting("存储上限", config.captureLimitMB, listOf(5, 10, 20, 50, 100, 200, 500, 1024, config.captureLimitMB).distinct().sorted(), { "$it MB" }) { mb ->
                save { it.copy(captureLimitMB = mb) }
            }
            ChoiceSetting("保留时间", config.captureHours, listOf(1, 6, 24, 72, 168, 336, 720, config.captureHours).distinct().sorted(), ::retentionHours) { hours ->
                save { it.copy(captureHours = hours) }
            }
        }
        settingsSection("存储占用") {
            StorageUsageRows(count = captureIndex.size.toLong(), bytes = bytes, limitMB = config.captureLimitMB)
            HorizontalDivider()
            TextButton(
                onClick = { confirmClear = true },
                enabled = captureIndex.isNotEmpty(),
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
            ) {
                Text(ClearData.CAPTURES.label)
            }
        }
    }

    if (confirmClear) {
        ClearStorageConfirmDialog(
            target = ClearData.CAPTURES,
            onDismiss = { confirmClear = false },
            onConfirm = {
                confirmClear = false
                scope.perform(runtime) {
                    runtime.captures.clear()
                    toast("已${ClearData.CAPTURES.label}")
                }
            },
        )
    }
}

@Composable
internal fun SettingsAboutScreen(runtime: BridgeRuntime) {
    val context = LocalContext.current
    val about = remember(context) {
        val info = context.installedPackageInfo()
        "v${info.versionName ?: "—"} (${info.longVersionCode})"
    }

    LazyColumn(
        Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        settingsSection("应用信息") {
            DetailValue(stringResource(R.string.app_name), about, monospaced = true)
            runtime.updateChecker.repositoryUrl?.let { repoUrl ->
                HorizontalDivider()
                AboutRepositoryRow(repoUrl)
            }
        }
        if (runtime.updateChecker.isEnabled) {
            settingsSection("软件更新") {
                AboutUpdateRows(runtime.updateChecker)
            }
        }
    }
}

@Composable
private fun ClearStorageConfirmDialog(target: ClearData, onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(target.label) },
        text = { Text(target.detail) },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("清空", color = MaterialTheme.colorScheme.error)
            }
        },
    )
}

@Composable
private fun AboutRepositoryRow(repoUrl: String) {
    val uriHandler = LocalUriHandler.current
    val toast = LocalToast.current
    Row(
        Modifier.fillMaxWidth()
            .clickable { runCatching { uriHandler.openUri(repoUrl) }.onFailure { toast("无法打开页面") } }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            BridgeIcons.GitHub,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.onSurface,
        )
        Text("GitHub", Modifier.weight(1f))
        Icon(
            Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun AboutUpdateRows(checker: AppUpdateChecker) {
    val uriHandler = LocalUriHandler.current
    val toast = LocalToast.current
    val autoCheck by checker.autoCheckEnabled.collectAsStateWithLifecycle()
    val status by checker.status.collectAsStateWithLifecycle()
    val checking = status == ReleaseUpdateCoordinator.Status.Checking

    ToggleSetting("自动检查更新", autoCheck) { checker.setAutoCheckEnabled(it) }
    HorizontalDivider()

    Row(
        Modifier.fillMaxWidth()
            .clickable(enabled = !checking) { checker.check(manual = true) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            "检查更新",
            Modifier.weight(1f),
            color = if (checking) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary,
        )
        when (val current = status) {
            ReleaseUpdateCoordinator.Status.Checking -> CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            ReleaseUpdateCoordinator.Status.Current -> Text(
                "已是最新版本",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ReleaseUpdateCoordinator.Status.Failed -> Text(
                "检查失败",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            is ReleaseUpdateCoordinator.Status.Available -> Text(
                when {
                    current.checkFailed -> "检查失败"
                    current.skipped -> "已跳过 v${current.version}"
                    else -> "发现新版本 v${current.version}"
                },
                style = MaterialTheme.typography.bodySmall,
                color = if (!current.checkFailed && !current.skipped) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )
            ReleaseUpdateCoordinator.Status.Idle -> Unit
        }
    }

    val available = status as? ReleaseUpdateCoordinator.Status.Available
    if (available != null) {
        HorizontalDivider()
        Row(
            Modifier.fillMaxWidth()
                .clickable { runCatching { uriHandler.openUri(available.url) }.onFailure { toast("无法打开下载页") } }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("查看新版 v${available.version}", Modifier.weight(1f), color = MaterialTheme.colorScheme.primary)
            Icon(
                Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun buildAccessSummary(
    config: GatewayConfig,
    phase: GatewayPhase,
    tunnelStatus: CloudflareTunnelStatus,
    needsRecovery: Boolean,
    hasValidKey: Boolean,
): SettingsSummary {
    if (needsRecovery) return SettingsSummary("暂不可用", tone = SettingsTone.DANGER, showDot = true)
    if ((config.allowLan || config.cloudflareTunnelEnabled) && !hasValidKey) {
        return SettingsSummary("缺少 API Key", tone = SettingsTone.DANGER, showDot = true)
    }
    if (config.cloudflareTunnelEnabled) {
        if (phase != GatewayPhase.RUNNING) {
            return SettingsSummary("${config.port} · 隧道", monospacedDigits = true)
        }
        return when (tunnelStatus.phase) {
            CloudflareTunnelPhase.CONNECTED -> {
                val suffix = if (tunnelStatus.targetConnections > 1) {
                    " ${tunnelStatus.activeConnections}/${tunnelStatus.targetConnections}"
                } else ""
                SettingsSummary("${config.port} · 隧道$suffix", tone = SettingsTone.POSITIVE, showDot = true, monospacedDigits = true)
            }
            CloudflareTunnelPhase.CONNECTING -> SettingsSummary("隧道连接中", tone = SettingsTone.WARNING, showDot = true)
            CloudflareTunnelPhase.RECONNECTING -> SettingsSummary("隧道重连中", tone = SettingsTone.WARNING, showDot = true)
            CloudflareTunnelPhase.FAILED -> SettingsSummary("隧道失败", tone = SettingsTone.DANGER, showDot = true)
            CloudflareTunnelPhase.STOPPED -> SettingsSummary("${config.port} · 隧道", monospacedDigits = true)
        }
    }
    return SettingsSummary(
        if (config.allowLan) "${config.port} · 局域网" else "${config.port} · 仅本机",
        monospacedDigits = true,
    )
}

private fun buildTunnelRowSummary(
    enabled: Boolean,
    phase: GatewayPhase,
    tunnelStatus: CloudflareTunnelStatus,
): SettingsSummary {
    if (!enabled) return SettingsSummary("未开启")
    if (phase != GatewayPhase.RUNNING) return SettingsSummary("等待服务")
    return when (tunnelStatus.phase) {
        CloudflareTunnelPhase.CONNECTED -> {
            val suffix = if (tunnelStatus.targetConnections > 1) {
                " ${tunnelStatus.activeConnections}/${tunnelStatus.targetConnections}"
            } else ""
            SettingsSummary("已连接$suffix", tone = SettingsTone.POSITIVE, showDot = true, monospacedDigits = true)
        }
        CloudflareTunnelPhase.CONNECTING -> SettingsSummary("连接中", tone = SettingsTone.WARNING, showDot = true)
        CloudflareTunnelPhase.RECONNECTING -> SettingsSummary("重连中", tone = SettingsTone.WARNING, showDot = true)
        CloudflareTunnelPhase.FAILED -> SettingsSummary("连接失败", tone = SettingsTone.DANGER, showDot = true)
        CloudflareTunnelPhase.STOPPED -> SettingsSummary("等待服务")
    }
}

private fun buildBackgroundSummary(
    overlayEnabled: Boolean,
    overlayStyle: OverlayStyle,
    overlayGranted: Boolean,
    batteryExempt: Boolean,
): SettingsSummary {
    if (overlayEnabled && !overlayGranted) {
        return SettingsSummary("悬浮窗未授权", tone = SettingsTone.DANGER, showDot = true)
    }
    val overlayName = if (overlayStyle == OverlayStyle.ORB) "悬浮球" else "隐藏窗"
    return when {
        overlayEnabled && batteryExempt -> SettingsSummary("$overlayName · 电池无限制", tone = SettingsTone.POSITIVE, showDot = true)
        overlayEnabled -> SettingsSummary(overlayName, tone = SettingsTone.POSITIVE, showDot = true)
        batteryExempt -> SettingsSummary("电池无限制", tone = SettingsTone.POSITIVE, showDot = true)
        else -> SettingsSummary("默认")
    }
}

private fun buildSigningRetrySummary(
    support: WebViewSupport?,
    configuredMode: SignerMode,
    autoRetry: Boolean,
    retryCount: Int,
): SettingsSummary {
    if (support == null) return SettingsSummary("检查中")
    if (support.signerIssue != null) return SettingsSummary("签名不可用", tone = SettingsTone.DANGER, showDot = true)
    val effectiveMode = if (support.fullPage) configuredMode else SignerMode.WAA_BRIDGE
    val signerPart = if (effectiveMode == SignerMode.FULL_PAGE) "完整网页" else "WAA"
    val retryPart = if (autoRetry) "重试 $retryCount 次" else "不重试"
    return SettingsSummary("$signerPart · $retryPart", monospacedDigits = true)
}

private fun buildRetainedDataSummary(retained: Boolean, bytes: Long): SettingsSummary {
    val sizeText = usedMegabytes(bytes)
    return if (retained) {
        SettingsSummary(sizeText, monospacedDigits = true)
    } else if (bytes > 0L) {
        SettingsSummary("仅本次 · $sizeText", monospacedDigits = true)
    } else {
        SettingsSummary("仅本次")
    }
}

private fun buildCaptureSummary(enabled: Boolean, bytes: Long): SettingsSummary {
    val sizeText = usedMegabytes(bytes)
    return if (enabled) {
        val text = if (bytes > 0L) "已开启 · $sizeText" else "已开启"
        SettingsSummary(text, tone = SettingsTone.ACCENT, showDot = true, monospacedDigits = true)
    } else if (bytes > 0L) {
        SettingsSummary("已关闭 · $sizeText", monospacedDigits = true)
    } else {
        SettingsSummary("已关闭")
    }
}

@Composable
private fun rememberBatteryOptimizationExempt(): Boolean {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val power = remember(context) { context.getSystemService(PowerManager::class.java) }
    var exempt by remember(context) { mutableStateOf(power?.isIgnoringBatteryOptimizations(context.packageName) == true) }
    DisposableEffect(owner, power, context) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                exempt = power?.isIgnoringBatteryOptimizations(context.packageName) == true
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }
    return exempt
}

@Composable
private fun toneColor(tone: SettingsTone): Color = when (tone) {
    SettingsTone.MUTED -> MaterialTheme.colorScheme.onSurfaceVariant
    SettingsTone.POSITIVE -> positive()
    SettingsTone.WARNING -> MaterialTheme.colorScheme.tertiary
    SettingsTone.DANGER -> MaterialTheme.colorScheme.error
    SettingsTone.ACCENT -> MaterialTheme.colorScheme.primary
}

@Composable
private fun SettingsRowIcon(icon: ImageVector) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(CircleShape)
            .background(MaterialTheme.colorScheme.primaryContainer),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(18.dp),
            tint = MaterialTheme.colorScheme.primary,
        )
    }
}

@Composable
private fun SettingsSummaryText(summary: SettingsSummary) {
    val color = toneColor(summary.tone)
    val baseStyle = MaterialTheme.typography.bodySmall
    val textStyle = if (summary.monospacedDigits) {
        baseStyle.copy(fontFeatureSettings = "tnum")
    } else {
        baseStyle
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (summary.showDot) {
            Box(Modifier.size(6.dp).background(color, CircleShape))
        }
        Text(
            text = summary.text,
            style = textStyle,
            color = color,
            fontWeight = if (summary.tone == SettingsTone.MUTED) FontWeight.Normal else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SettingsNavigationRow(
    icon: ImageVector,
    title: String,
    summary: SettingsSummary,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .heightIn(min = 54.dp)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        SettingsRowIcon(icon)
        Text(
            text = title,
            style = MaterialTheme.typography.bodyLarge,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        SettingsSummaryText(summary)
        Icon(
            imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            modifier = Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
        )
    }
}

@Composable
private fun <T> SettingsMenuRow(
    icon: ImageVector,
    title: String,
    value: T,
    values: List<T>,
    label: (T) -> String,
    onSelect: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { expanded = true }
                .heightIn(min = 54.dp)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            SettingsRowIcon(icon)
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Box {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = label(value),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                    Icon(
                        imageVector = Icons.Outlined.KeyboardArrowDown,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
                DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                    for (choice in values) {
                        val selected = choice == value
                        DropdownMenuItem(
                            text = {
                                Text(
                                    label(choice),
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                )
                            },
                            trailingIcon = if (selected) {
                                {
                                    Icon(
                                        Icons.Outlined.Check,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp),
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            } else null,
                            onClick = {
                                expanded = false
                                onSelect(choice)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsGroupDivider(hasIcon: Boolean = false) {
    HorizontalDivider(
        modifier = Modifier.padding(start = if (hasIcon) 60.dp else 14.dp, end = 14.dp),
        color = MaterialTheme.colorScheme.outlineVariant,
    )
}

private fun LazyListScope.settingsGroupSection(title: String, description: String? = null, content: @Composable () -> Unit) {
    item(key = "group-$title") {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SectionTitle(title)
            GatewayCard(contentPadding = 0.dp, spacing = 0.dp, content = content)
            description?.let { SettingsDescription(it) }
        }
    }
}

private fun LazyListScope.settingsSection(title: String, description: String? = null, content: @Composable () -> Unit) {
    item(key = title) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            SectionTitle(title)
            GatewayCard(content = content)
            description?.let { SettingsDescription(it) }
        }
    }
}

@Composable
private fun SettingsDescription(text: String) {
    Text(
        text,
        Modifier.padding(horizontal = 2.dp),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
internal fun ToggleSetting(
    title: String,
    value: Boolean,
    subtitle: String? = null,
    subtitleMonospaced: Boolean = false,
    change: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title)
            if (subtitle != null) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = if (subtitleMonospaced) FontFamily.Monospace else null,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Switch(checked = value, onCheckedChange = change)
    }
}

@Composable
internal fun <T> ChoiceSetting(title: String, value: T, values: List<T>, label: (T) -> String, change: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        Text(title, Modifier.weight(1f))
        Box {
            TextButton(onClick = { expanded = true }) { Text(label(value)) }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                for (choice in values) DropdownMenuItem(text = { Text(label(choice)) }, onClick = { expanded = false; change(choice) })
            }
        }
    }
}

@Composable
private fun NumberSetting(title: String, value: Int, range: IntRange, unit: String? = null, step: Int = 1, save: (Int) -> Unit) {
    var draft by remember(value) { mutableStateOf(value.toString()) }
    var focused by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val number = draft.trim().toIntOrNull()
    val valid = number != null && number in range
    Column {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            OutlinedTextField(
                value = draft,
                onValueChange = { draft = it.take(8) },
                modifier = Modifier.weight(1f).onFocusChanged {
                    if (focused && !it.isFocused) draft = value.toString()
                    focused = it.isFocused
                },
                label = { Text(title) },
                suffix = unit?.let { { Text(it) } },
                singleLine = true,
                isError = !valid,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { if (valid) number?.let(save); focus.clearFocus() }),
            )
            if (step > 0) {
                IconButton(onClick = { save((value - step).coerceIn(range)) }, enabled = value > range.first) { Icon(BridgeIcons.Minus, "减少$title") }
                IconButton(onClick = { save((value + step).coerceIn(range)) }, enabled = value < range.last) { Icon(Icons.Outlined.Add, "增加$title") }
            }
            if (draft != value.toString()) TextButton(enabled = valid, onClick = { focus.clearFocus(); number?.let(save) }) { Text("保存") }
        }
        if (!valid) Text("请输入 ${range.first}–${range.last}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
private fun BatteryOptimizationSetting(runtime: BridgeRuntime) {
    val context = LocalContext.current
    val exempt = rememberBatteryOptimizationExempt()
    DetailValue("电池优化", if (exempt) "已忽略" else "系统默认")
    if (!exempt) {
        Text(
            "锁屏后若连接中断，可允许应用忽略电池优化。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
    HorizontalDivider()
    TextButton(
        onClick = {
            val settings = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            runCatching {
                if (exempt) context.startActivity(settings)
                else {
                    val request = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", context.packageName, null))
                    runCatching { context.startActivity(request) }.getOrElse { context.startActivity(settings) }
                }
            }.onFailure(runtime::report)
        },
        modifier = Modifier.fillMaxWidth(),
    ) { Text("设置电池优化") }
}

@Composable
private fun FloatingOverlaySetting(
    runtime: BridgeRuntime,
    enabled: Boolean,
    style: OverlayStyle,
    onEnabledChange: (Boolean) -> Unit,
    onStyleChange: (OverlayStyle) -> Unit,
) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val granted by runtime.overlayPermissionGranted.collectAsStateWithLifecycle()
    var pendingEnable by rememberSaveable { mutableStateOf(false) }

    fun openOverlayPermission() {
        val packageIntent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.fromParts("package", context.packageName, null))
        val fallbackIntent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
        runCatching {
            runCatching { context.startActivity(packageIntent) }.getOrElse { context.startActivity(fallbackIntent) }
        }.onFailure(runtime::report)
    }

    DisposableEffect(owner, context, runtime) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                runtime.refreshOverlayPermission()
                val allowed = Settings.canDrawOverlays(context)
                if (pendingEnable) {
                    pendingEnable = false
                    if (allowed) onEnabledChange(true)
                }
            }
        }
        owner.lifecycle.addObserver(observer)
        onDispose { owner.lifecycle.removeObserver(observer) }
    }

    ToggleSetting("悬浮窗保活", enabled) { want ->
        if (!want) {
            pendingEnable = false
            onEnabledChange(false)
        } else if (Settings.canDrawOverlays(context)) {
            runtime.refreshOverlayPermission()
            onEnabledChange(true)
        } else {
            pendingEnable = true
            openOverlayPermission()
        }
    }
    if (enabled) {
        ChoiceSetting("悬浮窗样式", style, OverlayStyle.entries, { it.label }, onStyleChange)
    }
    if (enabled && !granted) {
        Text(
            "未授予悬浮窗权限，服务运行时无法显示悬浮窗。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
        TextButton(onClick = { pendingEnable = true; openOverlayPermission() }, modifier = Modifier.fillMaxWidth()) {
            Text("前往授予悬浮窗权限")
        }
    } else {
        val hint = when {
            !enabled -> "服务运行时显示轻量系统悬浮窗，可降低后台被系统冻结或清理的概率。"
            style == OverlayStyle.ORB -> "服务运行时在屏幕边缘显示可拖动状态悬浮球，无操作 3 秒后自动贴边半隐藏。"
            else -> "服务运行时在屏幕右上角显示几乎不可见的隐藏窗口。"
        }
        Text(
            hint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private fun retentionHours(hours: Int): String = if (hours % 24 == 0) "${hours / 24} 天" else "$hours 小时"

@Composable
private fun StorageUsageRows(count: Long, bytes: Long, limitMB: Int) {
    DetailValue("已保存", "${number(count)} 条", monospaced = true)
    DetailValue("已占用", "${usedMegabytes(bytes)} / $limitMB MB", monospaced = true)
    StorageUsageBar(bytes = bytes, limitMB = limitMB)
}

@Composable
private fun StorageUsageBar(bytes: Long, limitMB: Int) {
    val limitBytes = (limitMB.coerceAtLeast(1)).toDouble() * 1024.0 * 1024.0
    val rawRatio = if (bytes <= 0L) 0f else (bytes.toDouble() / limitBytes).toFloat()
    val ratio = rawRatio.coerceIn(0f, 1f)
    val fillColor = when {
        rawRatio >= 0.95f -> MaterialTheme.colorScheme.error
        rawRatio >= 0.80f -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    val shape = RoundedCornerShape(3.dp)
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(6.dp)
            .clip(shape)
            .background(progressTrackColor()),
    ) {
        if (ratio > 0f) {
            Box(
                modifier = Modifier
                    .fillMaxWidth(ratio.coerceAtLeast(0.015f))
                    .fillMaxHeight()
                    .clip(shape)
                    .background(fillColor),
            )
        }
    }
}

private fun usedMegabytes(bytes: Long): String {
    if (bytes <= 0L) return "0 MB"
    val mb = maxOf(0.01, bytes.toDouble() / (1024.0 * 1024.0))
    return if (mb < 10.0) {
        String.format(java.util.Locale.ROOT, "%.2f MB", mb)
    } else {
        String.format(java.util.Locale.ROOT, "%.1f MB", mb)
    }
}

@Composable
internal fun KeyEditorToolbar(runtime: BridgeRuntime, nav: BridgeNavigation, config: GatewayConfig) {
    val toast = LocalToast.current
    val key = LocalApiKey.normalize(nav.keyDraft)
    val allowEmpty = !config.allowLan && !config.cloudflareTunnelEnabled
    val canSave = ((key.isEmpty() && allowEmpty) || LocalApiKey.valid(key)) && !nav.pageBusy
    TextButton(onClick = {
        nav.pageBusy = true
        runtime.scope.perform(runtime) {
            try {
                runtime.saveConfig { it.copy(apiKey = key) }
                nav.keyDraft = ""
                nav.pageBusy = false
                nav.back()
                toast(if (key.isEmpty()) "已清空 API Key（仅本机免密）" else "已保存 API Key")
            } finally { nav.pageBusy = false }
        }
    }, enabled = canSave) { Text("保存") }
}

@Composable
internal fun KeyEditor(nav: BridgeNavigation, config: GatewayConfig) {
    val context = LocalContext.current
    val toast = LocalToast.current
    val normalized = LocalApiKey.normalize(nav.keyDraft)
    val allowEmpty = !config.allowLan && !config.cloudflareTunnelEnabled
    val errorText = when {
        normalized.isEmpty() && !allowEmpty -> "开启局域网访问或隧道时 API Key 不能为空"
        normalized.isNotEmpty() && !LocalApiKey.valid(normalized) -> "API Key 只能使用英文字母、数字和英文符号"
        else -> null
    }
    Column(Modifier.fillMaxSize().padding(16.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            value = nav.keyDraft,
            onValueChange = { nav.keyDraft = it },
            modifier = Modifier.fillMaxWidth().weight(1f),
            label = { Text("API Key") },
            isError = errorText != null,
            enabled = !nav.pageBusy,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        )
        if (errorText != null) {
            Text(errorText, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        } else if (allowEmpty) {
            Text(
                "留空时仅允许本机回环免密钥调用；开启局域网访问或隧道时会自动生成随机 API Key。",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilledTonalButton(onClick = { nav.keyDraft = LocalApiKey.generate() }, enabled = !nav.pageBusy, modifier = Modifier.weight(1f)) {
                Text("生成随机 Key")
            }
            FilledTonalButton(
                onClick = { copyText(context, "API Key", normalized, sensitive = true); toast("已复制 API Key") },
                enabled = LocalApiKey.valid(normalized),
                modifier = Modifier.weight(1f),
            ) { Text("复制") }
        }
    }
}

private fun maskedTunnelToken(token: String): String {
    val clean = token.trim()
    if (clean.length <= 12) return "••••••••"
    return "${clean.take(6)}••••••${clean.takeLast(4)}"
}

@Composable
internal fun CloudflareTunnelToolbar(runtime: BridgeRuntime, nav: BridgeNavigation) {
    val toast = LocalToast.current
    val draft = nav.tunnelTokenDraft.trim()
    val parsed = remember(draft) {
        if (draft.isEmpty()) null else runCatching { CloudflareTunnelToken.parse(draft) }.getOrNull()
    }
    val canSave = (draft.isEmpty() || parsed != null) && !nav.pageBusy
    TextButton(
        onClick = {
            nav.pageBusy = true
            runtime.scope.perform(runtime) {
                try {
                    if (draft.isEmpty()) {
                        runtime.saveConfig { it.copy(cloudflareTunnelEnabled = false, cloudflareTunnelToken = "") }
                        toast("已清除 Tunnel Token")
                    } else {
                        val token = requireNotNull(parsed)
                        runtime.saveConfig {
                            it.copy(cloudflareTunnelToken = token.rawToken)
                        }
                        toast("已保存 Tunnel Token")
                    }
                    nav.tunnelTokenDraft = ""
                    nav.pageBusy = false
                    nav.back()
                } finally {
                    nav.pageBusy = false
                }
            }
        },
        enabled = canSave,
    ) { Text("保存") }
}

@Composable
internal fun CloudflareTunnelEditor(runtime: BridgeRuntime, nav: BridgeNavigation, config: GatewayConfig) {
    val draft = nav.tunnelTokenDraft.trim()
    val parsedResult = remember(draft) {
        if (draft.isEmpty()) null else runCatching { CloudflareTunnelToken.parse(draft) }
    }
    val parsed = parsedResult?.getOrNull()
    val parseError = parsedResult?.exceptionOrNull()?.message

    Column(Modifier.fillMaxSize().padding(16.dp).imePadding(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OutlinedTextField(
            value = nav.tunnelTokenDraft,
            onValueChange = { nav.tunnelTokenDraft = it },
            modifier = Modifier.fillMaxWidth().weight(1f),
            label = { Text("Tunnel Token 或安装命令") },
            placeholder = { Text("粘贴 eyJh... 或 cloudflared service install eyJh...") },
            isError = parseError != null,
            enabled = !nav.pageBusy,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        )
        if (parseError != null) {
            Text(parseError, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        } else if (parsed != null) {
            Text(
                "已识别隧道 ID：${parsed.tunnelId}",
                color = MaterialTheme.colorScheme.primary,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Text(
            "支持直接粘贴 Token（eyJ...）或完整 cloudflared 安装命令。请在 Cloudflare 后台将公网域名指向 http://127.0.0.1:${config.port}；使用 v2rayNG / Clash 若连不上，请开启仅用于路由（routeOnly）或跳过探测 h2.cftunnel.com。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (draft.isNotEmpty()) {
            TextButton(
                onClick = { nav.tunnelTokenDraft = "" },
                enabled = !nav.pageBusy,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                modifier = Modifier.fillMaxWidth(),
            ) { Text("清除 Token") }
        }
    }
}
