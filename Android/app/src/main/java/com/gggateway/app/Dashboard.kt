package com.gggateway.app

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.os.SystemClock
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.SubcomposeLayout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import com.gggateway.gateway.Account
import com.gggateway.gateway.AccountTier
import com.gggateway.gateway.Catalog
import com.gggateway.gateway.CloudflareTunnelPhase
import com.gggateway.gateway.GatewayPhase
import com.gggateway.gateway.GatewayPreferences
import com.gggateway.gateway.InvocationRecord
import com.gggateway.gateway.InvocationStatus
import com.gggateway.gateway.LocalApiKey
import com.gggateway.gateway.ModelFamily
import com.gggateway.gateway.QuotaDay
import com.gggateway.gateway.preferredLanIPv4
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.util.Locale

private const val OVERVIEW_HEADER = "overview-header"
private val metricTextSize = TextAutoSize.StepBased(minFontSize = 13.sp, maxFontSize = 20.sp)

private enum class OverviewStatus(val label: String) {
    STOPPED("未运行"), STARTING("启动中"), RUNNING("运行中"), PAUSED("调用已暂停");

    @Composable
    fun tone() = when (this) {
        STOPPED -> MaterialTheme.colorScheme.onSurfaceVariant
        STARTING -> pendingAccountColor()
        RUNNING -> positive()
        PAUSED -> MaterialTheme.colorScheme.error
    }
}

@Composable
internal fun Dashboard(runtime: BridgeRuntime, nav: BridgeNavigation, phase: GatewayPhase, requested: Boolean, transitioning: Boolean,
    preferences: GatewayPreferences, unsupportedAccountIds: Set<String>, toggle: () -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val toast = LocalToast.current
    val quota = quotaTime()
    val today = history(runtime, QuotaDay.start(quota).toEpochMilli())
    val recent = recentCalls(runtime)
    val running = requested && phase == GatewayPhase.RUNNING
    val starting = requested && (transitioning || phase != GatewayPhase.RUNNING)
    val serviceStatus = when {
        running && preferences.regionPause != null -> OverviewStatus.PAUSED
        running -> OverviewStatus.RUNNING
        starting -> OverviewStatus.STARTING
        else -> OverviewStatus.STOPPED
    }
    val port = runtime.gateway.boundPort ?: preferences.config.port
    val host = "http://127.0.0.1:$port"
    val lanIp = rememberLanAddress(preferences.config.allowLan, phase)
    val version = remember(context) { context.installedPackageInfo().versionName }
    val startedAt by runtime.serviceStartedAt.collectAsStateWithLifecycle()
    val startupFailure by runtime.startupFailure.collectAsStateWithLifecycle()
    val storageFailure by runtime.storageFailure.collectAsStateWithLifecycle()
    val tunnelStatus by runtime.tunnelStatus.collectAsStateWithLifecycle()
    val overlayGranted by runtime.overlayPermissionGranted.collectAsStateWithLifecycle()
    val needsRecovery by runtime.settingsRecoveryRequired.collectAsStateWithLifecycle()
    val webViewIssue by runtime.webViewSupportIssue.collectAsStateWithLifecycle()
    val key = LocalApiKey.normalize(preferences.config.apiKey).takeIf { !needsRecovery && LocalApiKey.valid(it) }
    val accounts = preferences.accounts
    val deadlines = remember(accounts) { accounts.flatMap { account -> account.cooldowns.values.map { it.until } } }
    val now = deadlineClock(deadlines)
    val available = preferences.availableAccountCount(now, unsupportedAccountIds)
    val attention = remember(accounts, unsupportedAccountIds) {
        accounts.filter { it.needsAttention(it.id in unsupportedAccountIds) }
    }

    val list = rememberLazyListState()
    val topInset = WindowInsets.safeDrawing.only(WindowInsetsSides.Top).asPaddingValues().calculateTopPadding()
    val density = LocalDensity.current
    val collapseAt = with(density) { 12.dp.roundToPx() }
    val expandAt = with(density) { 24.dp.roundToPx() }
    var collapsed by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(list, collapseAt, expandAt) {
        snapshotFlow {
            val layout = list.layoutInfo
            if (layout.visibleItemsInfo.isEmpty()) null
            else layout.visibleItemsInfo.firstOrNull { it.key == OVERVIEW_HEADER }?.let { header ->
                header.offset + header.size - layout.viewportStartOffset
            } ?: Int.MIN_VALUE
        }.collect { bottom ->
            if (bottom != null) collapsed = bottom < (if (collapsed) expandAt else collapseAt)
        }
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(state = list, modifier = Modifier.padding(top = topInset).fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)) {
            item(key = OVERVIEW_HEADER) {
                OverviewHeader(serviceStatus, startedAt, version, collapsed)
            }
            item(key = "pc_remote_entry") {
                Surface(
                    onClick = { nav.pcRemoteMode = true },
                    shape = RoundedCornerShape(14.dp),
                    color = androidx.compose.ui.graphics.Color(0xFF0F766E).copy(alpha = 0.12f),
                    border = BorderStroke(1.dp, androidx.compose.ui.graphics.Color(0xFF0F766E).copy(alpha = 0.45f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "PC 遥控模式",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = androidx.compose.ui.graphics.Color(0xFF0F766E),
                            )
                            Text(
                                text = "自动发现局域网电脑并隐藏本机界面",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Text(
                            text = "进入 →",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = androidx.compose.ui.graphics.Color(0xFF0F766E),
                        )
                    }
                }
            }
            storageFailure?.let { notice ->
                item {
                    DashboardNotice("本地存储不可用", notice, MaterialTheme.colorScheme.error) {
                        TextButton(onClick = { nav.select(MainTab.SETTINGS) }, contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp)) { Text("前往设置") }
                    }
                }
            }
            webViewIssue?.let { notice ->
                item { DashboardNotice("WebView 能力缺失", notice, MaterialTheme.colorScheme.error) }
            }
            startupFailure?.let { notice ->
                item { DashboardNotice("服务启动失败", notice, MaterialTheme.colorScheme.error) }
            }
            preferences.regionPause?.takeIf { running }?.let { notice ->
                item {
                    DashboardNotice("上游调用已暂停", notice, MaterialTheme.colorScheme.error, icon = BridgeIcons.PauseCircle) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledTonalButton(onClick = { scope.perform(runtime) { runtime.resumeUpstream() } }) { Text("恢复调用") }
                            TextButton(onClick = nav::logs) { Text("查看日志") }
                        }
                    }
                }
            }
            if (running && attention.isNotEmpty()) {
                item {
                    val detail = attention.take(4).joinToString(" · ") {
                        val status = accountDisplayStatus(it, now, it.id in unsupportedAccountIds)
                        "${it.label} ${status.title}"
                    }
                    DashboardNotice("${attention.size} 个账号需要处理", detail, pendingAccountColor(), icon = Icons.Outlined.Warning) {
                        TextButton(onClick = { nav.select(MainTab.ACCOUNTS) }, contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp)) { Text("去处理") }
                    }
                }
            }
            if (preferences.config.floatingOverlay && !overlayGranted) {
                item {
                    DashboardNotice(
                        "后台保活异常",
                        "未授予悬浮窗权限，悬浮窗保活未生效。",
                        pendingAccountColor(),
                        icon = Icons.Outlined.Warning,
                    ) {
                        TextButton(
                            onClick = { nav.open(Page.SettingsBackground) },
                            contentPadding = PaddingValues(horizontal = 0.dp, vertical = 4.dp),
                        ) { Text("前往设置") }
                    }
                }
            }
            item {
                GatewayCard {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Column(
                            Modifier.weight(1f).clip(MaterialTheme.shapes.small).clickable(onClickLabel = "复制 Base URL") {
                                copyText(context, "Base URL", host)
                                toast("已复制 Base URL")
                            }.padding(vertical = 3.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                val secondary = MaterialTheme.colorScheme.onSurfaceVariant
                                Icon(BridgeIcons.Copy, null, Modifier.size(13.dp), tint = secondary)
                                Text("Base URL", style = MaterialTheme.typography.labelMedium, color = secondary)
                            }
                            val secondary = MaterialTheme.colorScheme.onSurfaceVariant
                            val accent = MaterialTheme.colorScheme.primary
                            val address = buildAnnotatedString {
                                withStyle(SpanStyle(color = secondary)) { append("http://") }
                                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append("127.0.0.1") }
                                withStyle(SpanStyle(color = accent, fontWeight = FontWeight.Bold)) { append(":$port") }
                            }
                            Text(address, maxLines = 1,
                                style = MaterialTheme.typography.titleLarge.copy(fontFeatureSettings = "tnum"),
                                autoSize = TextAutoSize.StepBased(minFontSize = 12.sp, maxFontSize = 20.sp))
                        }
                        val canStop = running || starting
                        GatewayServiceToggleButton(
                            running = running,
                            starting = starting,
                            enabled = canStop || (!needsRecovery && webViewIssue == null),
                            onClick = toggle,
                        )
                    }
                    if (preferences.config.allowLan) {
                        HorizontalDivider()
                        val lanUrl = lanIp?.let { "http://$it:$port" }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("局域网地址", style = MaterialTheme.typography.labelLarge)
                            Text(
                                lanUrl ?: "暂无可用局域网地址",
                                modifier = Modifier.weight(1f),
                                fontFamily = if (lanUrl != null) FontFamily.Monospace else null,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.End,
                                maxLines = 1,
                                overflow = TextOverflow.MiddleEllipsis,
                            )
                            if (lanUrl != null) {
                                IconButton(onClick = {
                                    copyText(context, "局域网地址", lanUrl)
                                    toast("已复制局域网地址")
                                }) { Icon(BridgeIcons.Copy, "复制局域网地址") }
                            }
                        }
                    }
                    if (preferences.config.cloudflareTunnelEnabled) {
                        HorizontalDivider()
                        val publicUrl = tunnelStatus.hostnames.firstOrNull()
                            ?.takeIf { running && tunnelStatus.phase == CloudflareTunnelPhase.CONNECTED }
                            ?.let { "https://$it" }
                        val tunnelLabel = when {
                            !running -> "服务启动后自动连接"
                            publicUrl != null -> publicUrl
                            tunnelStatus.phase == CloudflareTunnelPhase.CONNECTED ->
                                "已连接（未配置域名）"
                            tunnelStatus.phase == CloudflareTunnelPhase.FAILED ->
                                "连接失败"
                            else -> "${tunnelStatus.phase.label}…"
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("公网地址", style = MaterialTheme.typography.labelLarge)
                            Text(
                                tunnelLabel,
                                modifier = Modifier.weight(1f),
                                fontFamily = if (publicUrl != null) FontFamily.Monospace else null,
                                color = if (running && tunnelStatus.phase == CloudflareTunnelPhase.FAILED) MaterialTheme.colorScheme.error
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                style = MaterialTheme.typography.bodyMedium,
                                textAlign = TextAlign.End,
                                maxLines = 1,
                                overflow = TextOverflow.MiddleEllipsis,
                            )
                            if (publicUrl != null) {
                                IconButton(onClick = {
                                    copyText(context, "公网地址", publicUrl)
                                    toast("已复制公网地址")
                                }) { Icon(BridgeIcons.Copy, "复制公网地址") }
                            }
                        }
                    }
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("API Key", style = MaterialTheme.typography.labelLarge)
                        Text(
                            if (needsRecovery) "暂不可用" else maskedApiKey(key),
                            modifier = Modifier.weight(1f),
                            fontFamily = if (!needsRecovery && key != null) FontFamily.Monospace else null,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodyMedium,
                            textAlign = TextAlign.End,
                            maxLines = 1,
                            overflow = TextOverflow.MiddleEllipsis,
                        )
                        IconButton(enabled = key != null, onClick = {
                            if (key != null) {
                                copyText(context, "API Key", key, sensitive = true)
                                toast("已复制 API Key")
                            }
                        }) { Icon(BridgeIcons.Copy, "复制 API Key") }
                    }
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OverviewMetric("可用账号", Modifier.weight(1f)) {
                            OverviewMetricValue("$available/${accounts.size}")
                        }
                        VerticalDivider(Modifier.height(38.dp))
                        OverviewMetric("本周期调用 ›", Modifier.weight(1f).clip(MaterialTheme.shapes.small).clickable { nav.calls() }) {
                            OverviewMetricValue(number(today.size), MaterialTheme.colorScheme.primary)
                        }
                    }
                    QuotaDayCaption(quota, showsCountdown = true)
                }
            }
            item {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    maxItemsInEachRow = if (LocalDensity.current.fontScale >= 1.5f) 1 else 2) {
                    DashboardShortcut("添加账号", Icons.Outlined.Add, Modifier.weight(1f),
                        enabled = !needsRecovery) { nav.open(Page.Add) }
                    DashboardShortcut("模型目录", BridgeIcons.Processor, Modifier.weight(1f)) { nav.open(Page.Models) }
                }
            }
            item {
                val refreshing by runtime.refreshing.collectAsStateWithLifecycle()
                val signerStatuses by runtime.signers.pageStatuses.collectAsStateWithLifecycle()
                val pageStatuses = if (running) signerStatuses else emptyMap()
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        SectionTitle("账号池")
                        DashboardSectionLink("管理") { nav.select(MainTab.ACCOUNTS) }
                    }
                    GatewayCard(contentPadding = 12.dp, spacing = 8.dp) {
                        if (accounts.isEmpty()) {
                            Text("暂无账号", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        } else {
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically) {
                                Text("$available / ${accounts.size} 可用",
                                    style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum"),
                                    color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold)
                                Text(preferences.config.routing.label, style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            PoolHealth(accounts, now, unsupportedAccountIds, showsLegend = false, pageStatuses = pageStatuses)
                            accounts.take(4).forEachIndexed { index, account ->
                                key(account.id) {
                                    HorizontalDivider()
                                    val status = accountDisplayStatus(account, now, account.id in unsupportedAccountIds, pageStatuses[account.id])
                                    AccountActionsMenu(runtime, nav, account, running, refreshing = account.id in refreshing,
                                        includePrimaryActions = true, trigger = { open ->
                                            DashboardAccountRow(account, index + 1, status, open)
                                        })
                                }
                            }
                            if (accounts.size > 4) {
                                TextButton(onClick = { nav.select(MainTab.ACCOUNTS) }, modifier = Modifier.fillMaxWidth()) {
                                    Text("查看全部 ${accounts.size} 个账号")
                                }
                            }
                        }
                    }
                }
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        SectionTitle("最近调用")
                        DashboardSectionLink("全部记录") { nav.calls() }
                    }
                    if (recent.isEmpty()) {
                        GatewayCard {
                            Text("暂无调用记录", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else {
                        GatewayCard(contentPadding = 0.dp, spacing = 0.dp) {
                            recent.forEachIndexed { index, record ->
                                key(record.id) {
                                    if (index > 0) HorizontalDivider(Modifier.padding(horizontal = 12.dp))
                                    InvocationRow(record, { nav.open(Page.Invocation(record.id)) }, compact = true)
                                }
                            }
                        }
                    }
                }
            }
        }
        AnimatedVisibility(visible = collapsed, modifier = Modifier.align(Alignment.TopCenter),
            enter = fadeIn(tween(200)), exit = fadeOut(tween(200))) {
            OverviewCompactBar(serviceStatus, startedAt, topInset)
        }
    }
}

@Composable
private fun OverviewHeader(status: OverviewStatus, startedAt: Long?,
    version: String?, collapsed: Boolean) {
    val semantics = if (collapsed) Modifier.clearAndSetSemantics {} else Modifier
    val hasVersion = !version.isNullOrBlank()
    SubcomposeLayout(Modifier.fillMaxWidth().padding(horizontal = 2.dp).then(semantics)) { constraints ->
        val maxW = constraints.maxWidth
        val gap = 8.dp.roundToPx()
        val rowGap = 4.dp.roundToPx()
        val loose = constraints.copy(minWidth = 0, maxWidth = androidx.compose.ui.unit.Constraints.Infinity, minHeight = 0)
        val bounded = constraints.copy(minWidth = 0, minHeight = 0)

        val statusPlaceable = subcompose("status") {
            OverviewStatusIndicator(status, startedAt, compact = false, pulse = !collapsed)
        }.first().measure(loose)

        val inlinePlaceable = if (hasVersion) {
            subcompose("brandInline") {
                OverviewBrandTitle(version = version)
            }.first().measure(loose)
        } else null

        if (inlinePlaceable != null && inlinePlaceable.width + gap + statusPlaceable.width <= maxW) {
            val h = maxOf(inlinePlaceable.height, statusPlaceable.height)
            layout(maxW, h) {
                inlinePlaceable.placeRelative(0, (h - inlinePlaceable.height) / 2)
                statusPlaceable.placeRelative(maxW - statusPlaceable.width, (h - statusPlaceable.height) / 2)
            }
        } else {
            val brandOnlyUnbounded = subcompose("brandOnly") {
                OverviewBrandTitle(version = null)
            }.first().measure(loose)
            val versionPlaceable = if (hasVersion) {
                subcompose("versionRow") {
                    Text(
                        text = "v$version",
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = FontWeight.Medium,
                            fontFeatureSettings = "tnum",
                        ),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }.first().measure(bounded)
            } else null

            if (brandOnlyUnbounded.width + gap + statusPlaceable.width <= maxW) {
                val topH = maxOf(brandOnlyUnbounded.height, statusPlaceable.height)
                val totalH = if (versionPlaceable != null) topH + rowGap + versionPlaceable.height else topH
                layout(maxW, totalH) {
                    brandOnlyUnbounded.placeRelative(0, (topH - brandOnlyUnbounded.height) / 2)
                    statusPlaceable.placeRelative(maxW - statusPlaceable.width, (topH - statusPlaceable.height) / 2)
                    versionPlaceable?.placeRelative(0, topH + rowGap)
                }
            } else {
                val brandConstrained = subcompose("brandClamped") {
                    OverviewBrandTitle(version = null)
                }.first().measure(bounded)
                val bottomH = maxOf(versionPlaceable?.height ?: 0, statusPlaceable.height)
                val totalH = brandConstrained.height + rowGap + bottomH
                layout(maxW, totalH) {
                    brandConstrained.placeRelative(0, 0)
                    versionPlaceable?.placeRelative(0, brandConstrained.height + rowGap + (bottomH - versionPlaceable.height) / 2)
                    statusPlaceable.placeRelative(maxW - statusPlaceable.width, brandConstrained.height + rowGap + (bottomH - statusPlaceable.height) / 2)
                }
            }
        }
    }
}

@Composable
private fun OverviewCompactBar(status: OverviewStatus, startedAt: Long?, topInset: Dp) {
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).padding(top = topInset)) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            val leadingTitle = LocalDensity.current.fontScale >= 1.2f || maxWidth < 340.dp
            Row(Modifier.fillMaxWidth().heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
                if (leadingTitle) {
                    OverviewBrandTitle(Modifier.weight(1f).padding(end = 8.dp), compact = true)
                    OverviewStatusIndicator(status, startedAt, compact = true)
                } else {
                    Box(Modifier.weight(1f))
                    OverviewBrandTitle(compact = true)
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                        OverviewStatusIndicator(status, startedAt, compact = true)
                    }
                }
            }
        }
        HorizontalDivider(thickness = 0.5.dp)
    }
}

@Composable
private fun OverviewBrandTitle(
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    version: String? = null,
) {
    val density = LocalDensity.current
    val textSp = if (compact) 17.sp else 32.sp
    val markSizeDp = with(density) { (textSp * 1.05f).toDp() }
    val overlapDp = with(density) { (textSp * 0.075f).toDp() }
    val baselineShiftPx = with(density) { (textSp * 0.035f).toPx() }
    val label = if (!compact && !version.isNullOrBlank()) "GG Gateway 版本 $version" else "GG Gateway"
    Row(
        modifier = modifier.semantics(mergeDescendants = true) { contentDescription = label },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        GatewayBrandMark(
            modifier = Modifier
                .size(markSizeDp)
                .alignBy { measured -> (measured.measuredHeight - baselineShiftPx).toInt() },
        )
        Text(
            text = "ateway",
            modifier = Modifier
                .alignBy(FirstBaseline)
                .offset(x = -overlapDp),
            color = MaterialTheme.colorScheme.onSurface,
            style = TextStyle(
                fontSize = textSp,
                fontWeight = if (compact) FontWeight.Medium else FontWeight.Normal,
                letterSpacing = if (compact) (-0.2).sp else (-0.7).sp,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!compact && !version.isNullOrBlank()) {
            Spacer(Modifier.width((7.dp - overlapDp).coerceAtLeast(3.dp)))
            Text(
                text = "v$version",
                modifier = Modifier.alignBy(FirstBaseline),
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = FontWeight.Medium,
                    fontFeatureSettings = "tnum",
                ),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun OverviewStatusIndicator(status: OverviewStatus, startedAt: Long?, compact: Boolean, pulse: Boolean = false) {
    val tone = status.tone()
    val dotAlpha = if (status == OverviewStatus.RUNNING && pulse) {
        rememberInfiniteTransition(label = "运行状态").animateFloat(initialValue = 1f, targetValue = 0.35f,
            animationSpec = infiniteRepeatable(tween(750), RepeatMode.Reverse), label = "运行指示灯")
    } else null
    Row(verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 6.dp)) {
        Box(Modifier.size(7.dp).graphicsLayer { alpha = dotAlpha?.value ?: 1f }.background(tone, CircleShape))
        if (status == OverviewStatus.RUNNING && startedAt != null) {
            OverviewUptime(startedAt, if (compact) MaterialTheme.colorScheme.onSurfaceVariant else tone, compact)
        } else {
            Text(status.label, color = tone, style = MaterialTheme.typography.labelMedium, maxLines = 1,
                fontWeight = if (compact) FontWeight.Medium else FontWeight.SemiBold)
        }
    }
}

@Composable
private fun OverviewUptime(startedAt: Long, color: Color, compact: Boolean) {
    val owner = LocalLifecycleOwner.current
    val elapsed by produceState(SystemClock.elapsedRealtime() - startedAt, owner, startedAt) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val ms = (SystemClock.elapsedRealtime() - startedAt).coerceAtLeast(0)
                value = ms
                delay(1_000 - ms % 1_000)
            }
        }
    }
    val clock = countdown((elapsed.coerceAtLeast(0) / 1_000) * 1_000)
    Text(clock, Modifier.clearAndSetSemantics { contentDescription = "运行中，已运行 $clock" },
        color = color, style = MaterialTheme.typography.labelMedium.copy(fontFeatureSettings = "tnum"), maxLines = 1,
        fontWeight = if (compact) FontWeight.Medium else FontWeight.SemiBold)
}

@Composable
private fun OverviewMetric(label: String, modifier: Modifier, value: @Composable () -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        value()
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun OverviewMetricValue(value: String, color: Color = MaterialTheme.colorScheme.onSurface) {
    Text(value, maxLines = 1, overflow = TextOverflow.Ellipsis, autoSize = metricTextSize, color = color,
        style = MaterialTheme.typography.titleMedium.copy(fontFeatureSettings = "tnum"), fontWeight = FontWeight.Bold)
}

@Composable
private fun DashboardNotice(title: String, message: String, tone: Color, icon: ImageVector = BridgeIcons.AlertCircle,
    actions: (@Composable () -> Unit)? = null) {
    Surface(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, color = tone.copy(alpha = 0.09f),
        border = BorderStroke(1.dp, tone.copy(alpha = 0.22f))) {
        Row(Modifier.padding(13.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, null, tint = tone, modifier = Modifier.size(19.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(title, color = tone, fontWeight = FontWeight.SemiBold, style = MaterialTheme.typography.titleSmall)
                if (message.isNotBlank()) Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
                actions?.invoke()
            }
        }
    }
}

@Composable
private fun DashboardShortcut(title: String, icon: ImageVector, modifier: Modifier, enabled: Boolean = true,
    open: () -> Unit) {
    GatewayCard(modifier.clip(MaterialTheme.shapes.large).clickable(enabled = enabled, onClick = open), contentPadding = 10.dp) {
        Row(Modifier.fillMaxWidth().heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val colors = MaterialTheme.colorScheme
            OverviewIcon(icon, enabled = enabled)
            Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                color = if (enabled) colors.onSurface else colors.onSurfaceVariant)
            Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(16.dp), tint = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun OverviewIcon(icon: ImageVector, enabled: Boolean = true) {
    val colors = MaterialTheme.colorScheme
    Box(Modifier.size(32.dp).background(if (enabled) colors.primaryContainer else colors.surfaceContainerLow, RoundedCornerShape(9.dp)),
        contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(18.dp), tint = if (enabled) colors.primary else colors.onSurfaceVariant)
    }
}

@Composable
private fun DashboardSectionLink(text: String, open: () -> Unit) {
    TextButton(onClick = open) {
        Text(text, style = MaterialTheme.typography.labelLarge)
        Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, null, Modifier.size(16.dp))
    }
}

@Composable
private fun DashboardAccountRow(account: Account, position: Int, status: AccountDisplayStatus, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(onClickLabel = "打开账号操作", onClick = open),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        AccountIdentity(account, position, status, Modifier.weight(1f))
        DotStatusText(status.title, status.tone())
        Icon(Icons.Outlined.MoreVert, null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
internal fun rememberLanAddress(enabled: Boolean, phase: GatewayPhase): String? {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val address by produceState<String?>(null, enabled, phase, owner, context) {
        if (!enabled) {
            value = null
            return@produceState
        }
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            value = withContext(Dispatchers.IO) { preferredLanIPv4() }
            val cm = context.getSystemService(ConnectivityManager::class.java)
            if (cm == null) {
                while (true) {
                    delay(10_000)
                    value = withContext(Dispatchers.IO) { preferredLanIPv4() }
                }
            }
            val signals = Channel<Unit>(Channel.CONFLATED)
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { signals.trySend(Unit) }
                override fun onLost(network: Network) { signals.trySend(Unit) }
                override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) { signals.trySend(Unit) }
            }
            val registered = runCatching { cm.registerDefaultNetworkCallback(callback) }.isSuccess
            if (!registered) {
                while (true) {
                    delay(10_000)
                    value = withContext(Dispatchers.IO) { preferredLanIPv4() }
                }
            }
            try {
                for (signal in signals) {
                    value = withContext(Dispatchers.IO) { preferredLanIPv4() }
                }
            } finally {
                runCatching { cm.unregisterNetworkCallback(callback) }
                signals.close()
            }
        }
    }
    return address
}

@Composable
internal fun quotaTime(): Instant {
    val owner = LocalLifecycleOwner.current
    val time by produceState(Instant.now(), owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val now = Instant.now()
                value = now
                val zone = ZoneId.systemDefault()
                val midnight = now.atZone(zone).toLocalDate().plusDays(1).atStartOfDay(zone).toInstant()
                val next = minOf(QuotaDay.next(now), midnight)
                delay((next.toEpochMilli() - now.toEpochMilli()).coerceAtLeast(1) + 50)
            }
        }
    }
    return time
}

@Composable
internal fun deadlineClock(deadlines: List<Long>): Long {
    val owner = LocalLifecycleOwner.current
    val time by produceState(System.currentTimeMillis(), owner, deadlines) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val now = System.currentTimeMillis()
                value = now
                val next = deadlines.asSequence().filter { it > now }.minOrNull() ?: break
                delay(next - now + 50)
            }
        }
    }
    return time
}

@Composable
internal fun QuotaDayCaption(now: Instant, showsCountdown: Boolean = false) {
    val refresh = QuotaDay.localRefresh(now)
    val tone = MaterialTheme.colorScheme.onSurfaceVariant
    val style = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")
    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(BridgeIcons.Clock, contentDescription = null, modifier = Modifier.size(14.dp), tint = tone)
        if (showsCountdown) {
            CountdownText(QuotaDay.next(now).toEpochMilli(), style, prefix = "距额度刷新 ", suffix = " · $refresh", color = tone)
        } else {
            Text("额度刷新时间 $refresh", style = style, color = tone)
        }
    }
}

@Composable
internal fun CountdownText(until: Long, style: TextStyle, prefix: String = "", suffix: String = "", color: Color = Color.Unspecified) {
    val owner = LocalLifecycleOwner.current
    val now by produceState(System.currentTimeMillis(), until, owner) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val current = System.currentTimeMillis()
                value = current
                val left = until - current
                if (left <= 0) break
                delay((left - 1) % 1000 + 1)
            }
        }
    }
    Text("$prefix${countdown(until - now)}$suffix", style = style, color = color)
}

internal fun countdown(ms: Long): String {
    val seconds = (ms.coerceAtLeast(0) + 999) / 1000
    return String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
}

@Composable
internal fun historyRange(
    runtime: BridgeRuntime,
    since: Long,
    untilExclusive: Long = Long.MAX_VALUE,
    accountId: String? = null,
): List<InvocationRecord> {
    val revision by runtime.invocations.revision.collectAsStateWithLifecycle()
    val live by runtime.invocations.visible.collectAsStateWithLifecycle()
    val saved by produceState(emptyList<InvocationRecord>(), revision, since, untilExclusive, accountId) {
        value = runtime.invocations.queryRange(since, untilExclusive, accountId)
    }
    return remember(live, saved, since, untilExclusive, accountId) {
        if (untilExclusive <= since) emptyList()
        else (live.values + saved).asSequence().filter {
            it.matchesScope(since = since, untilExclusive = untilExclusive, targetAccountId = accountId)
        }.distinctBy { it.id }.sortedByDescending { it.startedAt }.toList()
    }
}

@Composable
internal fun history(runtime: BridgeRuntime, since: Long, accountId: String? = null): List<InvocationRecord> =
    historyRange(runtime = runtime, since = since, untilExclusive = Long.MAX_VALUE, accountId = accountId)

@Composable
private fun recentCalls(runtime: BridgeRuntime): List<InvocationRecord> {
    val revision by runtime.invocations.revision.collectAsStateWithLifecycle()
    val live by runtime.invocations.visible.collectAsStateWithLifecycle()
    val saved by produceState(emptyList<InvocationRecord>(), revision) { value = runtime.invocations.recent() }
    return remember(live, saved) {
        (live.values.asSequence() + saved).distinctBy { it.id }.sortedByDescending { it.startedAt }.take(5).toList()
    }
}

@Composable
internal fun PoolHealth(
    accounts: List<Account>,
    now: Long,
    unsupportedAccountIds: Set<String>,
    showsLegend: Boolean = true,
    pageStatuses: Map<String, String> = emptyMap(),
) {
    if (accounts.isEmpty()) return
    val statuses = remember(accounts, now, unsupportedAccountIds, pageStatuses) {
        accounts.map { accountDisplayStatus(it, now, it.id in unsupportedAccountIds, pageStatuses[it.id]) }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val gap = minOf(3.dp, maxWidth / (statuses.size * 3f))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
            for (status in statuses) {
                Box(Modifier.weight(1f).height(6.dp).background(status.tone(), CircleShape))
            }
        }
    }
    if (!showsLegend) return
    val counts = remember(statuses) { statuses.groupingBy { PoolStatus.from(it) }.eachCount() }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(9.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (status in PoolStatus.entries) {
            DotStatusText("${status.label} ${counts[status] ?: 0}", status.displayStatus.tone())
        }
    }
}

private enum class PoolStatus(val label: String, val displayStatus: AccountDisplayStatus) {
    AVAILABLE("可用", AccountDisplayStatus.SIGNED_IN),
    COOLING("冷却", AccountDisplayStatus.COOLDOWN),
    PENDING("待处理", AccountDisplayStatus.VERIFICATION),
    DISABLED("停用", AccountDisplayStatus.DISABLED);

    companion object {
        fun from(status: AccountDisplayStatus) = when (status) {
            AccountDisplayStatus.COOLDOWN -> COOLING
            AccountDisplayStatus.VERIFICATION, AccountDisplayStatus.AUTHENTICATION, AccountDisplayStatus.LOGGED_OUT -> PENDING
            AccountDisplayStatus.DISABLED -> DISABLED
            else -> AVAILABLE
        }
    }
}

internal fun GatewayPreferences.availableAccountCount(now: Long, unsupportedAccountIds: Set<String>): Int =
    if (regionPause != null) 0 else accounts.count {
        it.id !in unsupportedAccountIds && it.available && it.cooldown("", now) == null
    }

private fun tierRequirement(tier: AccountTier, requiresPaidPlan: Boolean = false) = when {
    tier == AccountTier.UNKNOWN -> "等级要求未知"
    requiresPaidPlan -> "需付费 ${tier.label}"
    else -> "需 ${tier.label}"
}

@Composable
internal fun CatalogToolbar(accounts: List<Account>, phase: GatewayPhase) {
    val context = LocalContext.current
    val toast = LocalToast.current
    val entries = remember(accounts) { Catalog.merge(accounts).entries }
    if (phase == GatewayPhase.RUNNING && entries.isNotEmpty()) IconButton(onClick = {
        copyText(context, "模型 ID", entries.joinToString("\n") { it.model.id })
        toast("已复制 ${entries.size} 个模型 ID")
    }) { Icon(BridgeIcons.Copy, "复制全部模型 ID") }
}

@Composable
internal fun ModelDirectory(runtime: BridgeRuntime, nav: BridgeNavigation, accounts: List<Account>, phase: GatewayPhase, toggle: () -> Unit) {
    if (phase != GatewayPhase.RUNNING) {
        val needsRecovery by runtime.settingsRecoveryRequired.collectAsStateWithLifecycle()
        val webViewIssue by runtime.webViewSupportIssue.collectAsStateWithLifecycle()
        Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally) {
            if (phase == GatewayPhase.STARTING) {
                CircularProgressIndicator()
                Text("正在加载模型", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Icon(BridgeIcons.Processor, contentDescription = null, modifier = Modifier.size(36.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("服务未运行", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text("启动服务后会加载各账号的模型目录。", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                FilledTonalButton(
                    onClick = toggle,
                    enabled = !needsRecovery && webViewIssue == null,
                    modifier = Modifier.padding(top = 4.dp).widthIn(min = 188.dp).heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.primary,
                    ),
                ) {
                    Icon(Icons.Outlined.PlayArrow, contentDescription = null, modifier = Modifier.size(18.dp))
                    Text("启动服务", Modifier.padding(start = 6.dp), fontWeight = FontWeight.SemiBold)
                }
            }
        }
        return
    }
    val catalog = remember(accounts) { Catalog.merge(accounts) }
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(ModelFamily.ALL) }
    val toast = LocalToast.current
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val search = query.trim()
    val filtered = remember(catalog, filter, search) {
        catalog.entries.filter { filter.includes(it.model) && (it.model.id.contains(search, true) || it.model.displayName.contains(search, true)) }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        OutlinedTextField(value = query, onValueChange = { query = it }, placeholder = { Text("搜索模型名称或 ID") },
            leadingIcon = { Icon(Icons.Outlined.Search, null) },
            trailingIcon = if (query.isNotEmpty()) {
                { IconButton(onClick = { query = "" }) { Icon(Icons.Outlined.Close, "清空搜索") } }
            } else null,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
            singleLine = true, modifier = Modifier.fillMaxWidth())
        FlowRow(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ModelFamily.entries.forEach { family ->
                val text = if (family == ModelFamily.ALL) "${family.label} ${catalog.entries.size}" else family.label
                FilterChip(selected = filter == family, onClick = { filter = family }, label = { Text(text) })
            }
        }
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 16.dp)) {
            if (catalog.usesDefaults) item {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val secondary = MaterialTheme.colorScheme.onSurfaceVariant
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Info, contentDescription = null, modifier = Modifier.size(15.dp), tint = secondary)
                        Text("当前使用内置模型列表", color = secondary, style = MaterialTheme.typography.bodySmall)
                    }
                    Text("获取到账号模型目录后会自动更新。", color = secondary, style = MaterialTheme.typography.labelSmall)
                }
            }
            if (filtered.isEmpty()) item { EmptyContent("没有匹配的模型") }
            items(filtered, key = { it.model.id }) { entry ->
                GatewayCard(Modifier.clip(MaterialTheme.shapes.large).clickable { nav.open(Page.Model(entry.model.id)) }) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            val secondary = MaterialTheme.colorScheme.onSurfaceVariant
                            val limitStyle = MaterialTheme.typography.bodySmall.copy(fontFeatureSettings = "tnum")
                            ModelTitle(entry.model.displayName, entry.requiresTier, entry.model.effectiveRequiresPaidPlan, MaterialTheme.typography.bodyLarge)
                            Text(entry.model.id, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                                color = secondary)
                            entry.model.inputLimit?.let { Text("输入 ${number(it)}", style = limitStyle, color = secondary) }
                            val outputLimit = entry.model.outputLimit
                            val totalOutput = entry.model.totalOutput
                            val output = when {
                                outputLimit != null && totalOutput != null && totalOutput > outputLimit ->
                                    "单次输出 ${number(outputLimit)} · 总输出 ${number(totalOutput)}"
                                else -> (totalOutput ?: outputLimit)?.let { "输出 ${number(it)}" }
                            }
                            output?.let { Text(it, style = limitStyle, color = secondary) }
                        }
                        IconButton(onClick = { copyText(context, "模型 ID", entry.model.id); toast("已复制模型 ID") }) { Icon(BridgeIcons.Copy, "复制模型 ID") }
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelTitle(name: String, tier: AccountTier?, requiresPaidPlan: Boolean, style: TextStyle) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.weight(1f, fill = false), style = style, fontWeight = FontWeight.SemiBold,
            maxLines = 2, overflow = TextOverflow.Ellipsis)
        tier?.let { Badge(tierRequirement(it, requiresPaidPlan), tierColor(it)) }
    }
}

@Composable
internal fun ModelDetail(accounts: List<Account>, id: String) {
    val context = LocalContext.current
    val toast = LocalToast.current
    val entry = remember(accounts, id) { Catalog.merge(accounts).entries.firstOrNull { it.model.id == id } }
    if (entry == null) { EmptyContent("模型已不可用"); return }
    val model = entry.model
    LazyColumn(contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            GatewayCard {
                ModelTitle(model.displayName, entry.requiresTier, model.effectiveRequiresPaidPlan, MaterialTheme.typography.titleLarge)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text("模型 ID", style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(model.id, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                    }
                    IconButton(onClick = { copyText(context, "模型 ID", model.id); toast("已复制模型 ID") }) {
                        Icon(BridgeIcons.Copy, "复制模型 ID")
                    }
                }
                model.version?.let { DetailValue("版本", it) }
                model.description?.trim()?.takeIf { it.isNotEmpty() && !it.equals(model.displayName.trim(), ignoreCase = true) }
                    ?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                if (entry.accountIds.isNotEmpty()) {
                    val usable = accounts.filter { it.id in entry.accountIds && it.available && it.cooldown(model.name) == null }
                    DetailValue("可调度账号", usable.joinToString(" · ") { it.label }.ifEmpty { "暂无" })
                }
            }
        }
        if (model.inputLimit != null || model.totalOutput != null) item {
            GatewayCard {
                model.inputLimit?.let { DetailValue("输入上限", "${number(it)} tokens") }
                val singleOutput = model.outputLimit
                val totalOutput = model.totalOutput
                if (singleOutput != null && totalOutput != null && totalOutput > singleOutput) {
                    DetailValue("单次输出上限", "${number(singleOutput)} tokens")
                    DetailValue("总输出上限", "${number(totalOutput)} tokens")
                } else {
                    (totalOutput ?: singleOutput)?.let { DetailValue("输出上限", "${number(it)} tokens") }
                }
            }
        }
        val thinkingVariants = model.supportedThinkingVariants()
        if (thinkingVariants.isNotEmpty()) item {
            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                SectionTitle("思考档位")
                GatewayCard {
                    Text("调用时使用下方模型 ID 选择档位。", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    thinkingVariants.forEachIndexed { index, (suffix, label) ->
                        if (index > 0) HorizontalDivider()
                        val variant = model.id + suffix
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(variant, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
                                Text(label,
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            IconButton(onClick = { copyText(context, "模型 ID", variant); toast("已复制模型 ID") }) {
                                Icon(BridgeIcons.Copy, "复制 $variant")
                            }
                        }
                    }
                }
            }
        }
    }
}
