package com.gggateway.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL

internal data class DiscoveredPc(
    val hostName: String,
    val baseUrl: String,
    val ip: String,
    val uiPort: Int,
    val apiPort: Int,
    val phaseLabel: String,
)

private object PcRemotePrefs {
    private const val PREFS_NAME = "gggateway_pc_remote"
    private const val KEY_LAST_URL = "last_url"
    private const val KEY_LAST_NAME = "last_name"

    fun loadLast(context: Context): Pair<String, String>? {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val url = prefs.getString(KEY_LAST_URL, null)?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val name = prefs.getString(KEY_LAST_NAME, null)?.trim().orEmpty().ifBlank { "上次连接的电脑" }
        return url to name
    }

    fun saveLast(context: Context, baseUrl: String, hostName: String) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_LAST_URL, baseUrl.trimEnd('/'))
            .putString(KEY_LAST_NAME, hostName.ifBlank { "Windows PC" })
            .apply()
    }
}

private object PcDiscoveryClient {
    private const val DISCOVERY_PORT = 18082
    private const val PROBE_MAGIC = "GGGATEWAY_DISCOVER_V1"
    private const val RESPONSE_MAGIC = "GGGATEWAY_PC_V1"
    private val json = Json { ignoreUnknownKeys = true }

    fun normalizeBaseUrl(rawInput: String): String {
        val trimmed = rawInput.trim().trimEnd('/')
        if (trimmed.isEmpty()) return ""
        val withScheme = if (trimmed.startsWith("http://", ignoreCase = true) ||
            trimmed.startsWith("https://", ignoreCase = true)
        ) {
            trimmed
        } else {
            "http://$trimmed"
        }
        val uri = runCatching { URL(withScheme) }.getOrNull() ?: return withScheme
        val hasExplicitPort = uri.port != -1
        val isHttps = uri.protocol.equals("https", ignoreCase = true)
        return if (!hasExplicitPort && !isHttps && !trimmed.contains(':')) {
            "http://${uri.host}:18081"
        } else {
            "${uri.protocol}://${uri.authority}"
        }
    }

    suspend fun discoverLanPcs(timeoutMs: Long = 1_500L): List<DiscoveredPc> = withContext(Dispatchers.IO) {
        val found = LinkedHashMap<String, DiscoveredPc>()
        val probeBytes = PROBE_MAGIC.toByteArray(Charsets.UTF_8)
        runCatching {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 300
                val targets = collectBroadcastTargets()
                for (target in targets) {
                    runCatching {
                        socket.send(DatagramPacket(probeBytes, probeBytes.size, target, DISCOVERY_PORT))
                    }
                }
                val deadline = System.currentTimeMillis() + timeoutMs
                val buf = ByteArray(2048)
                while (System.currentTimeMillis() < deadline) {
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        socket.receive(packet)
                        val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim()
                        val obj = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: continue
                        if (obj["magic"]?.jsonPrimitive?.contentOrNull != RESPONSE_MAGIC) continue
                        val senderIp = packet.address.hostAddress.orEmpty()
                        val uiPort = obj["uiPort"]?.jsonPrimitive?.intOrNull ?: 18081
                        val apiPort = obj["apiPort"]?.jsonPrimitive?.intOrNull ?: 18080
                        val hostName = obj["hostName"]?.jsonPrimitive?.contentOrNull?.ifBlank { "Windows PC" } ?: "Windows PC"
                        val phaseLabel = obj["phaseLabel"]?.jsonPrimitive?.contentOrNull ?: ""
                        val advertisedIp = (obj["lanIps"] as? JsonArray)
                            ?.firstOrNull()?.let { (it as? JsonPrimitive)?.contentOrNull }
                            ?: (obj["hotspotIps"] as? JsonArray)
                                ?.firstOrNull()?.let { (it as? JsonPrimitive)?.contentOrNull }
                        val ip = senderIp.ifBlank { advertisedIp.orEmpty() }
                        if (ip.isBlank()) continue
                        val baseUrl = "http://$ip:$uiPort"
                        found[baseUrl] = DiscoveredPc(
                            hostName = hostName,
                            baseUrl = baseUrl,
                            ip = ip,
                            uiPort = uiPort,
                            apiPort = apiPort,
                            phaseLabel = phaseLabel,
                        )
                    } catch (_: SocketTimeoutException) {
                        // Continue waiting until overall deadline.
                    }
                }
            }
        }
        found.values.toList()
    }

    suspend fun probePc(rawUrl: String): DiscoveredPc? = withContext(Dispatchers.IO) {
        val baseUrl = normalizeBaseUrl(rawUrl)
        if (baseUrl.isBlank()) return@withContext null
        runCatching {
            val conn = (URL("$baseUrl/api/status").openConnection() as HttpURLConnection).apply {
                connectTimeout = 2500
                readTimeout = 2500
                requestMethod = "GET"
            }
            conn.useDisconnect {
                if (conn.responseCode !in 200..299) return@withContext null
                val body = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                val obj = json.parseToJsonElement(body) as? JsonObject ?: return@withContext null
                val hostName = obj["hostName"]?.jsonPrimitive?.contentOrNull?.ifBlank { null }
                    ?: runCatching { URL(baseUrl).host }.getOrDefault("Windows PC")
                val uiPort = obj["uiPort"]?.jsonPrimitive?.intOrNull ?: runCatching { URL(baseUrl).port }.getOrDefault(18081)
                val apiPort = obj["apiPort"]?.jsonPrimitive?.intOrNull ?: 18080
                val phaseLabel = obj["phaseLabel"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val ip = runCatching { URL(baseUrl).host }.getOrDefault(baseUrl)
                DiscoveredPc(
                    hostName = hostName,
                    baseUrl = baseUrl,
                    ip = ip,
                    uiPort = if (uiPort > 0) uiPort else 18081,
                    apiPort = apiPort,
                    phaseLabel = phaseLabel,
                )
            }
        }.getOrNull()
    }

    private inline fun <T> HttpURLConnection.useDisconnect(block: () -> T): T = try {
        block()
    } finally {
        runCatching { disconnect() }
    }

    private fun collectBroadcastTargets(): List<InetAddress> {
        val targets = LinkedHashSet<InetAddress>()
        runCatching { targets.add(InetAddress.getByName("255.255.255.255")) }
        runCatching {
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty()
                .filter { it.isUp && !it.isLoopback }
                .forEach { iface ->
                    iface.interfaceAddresses.forEach { ia ->
                        if (ia.address is Inet4Address) {
                            ia.broadcast?.let { targets.add(it) }
                        }
                    }
                }
        }
        return targets.toList()
    }
}

private class RemoteJsBridge(
    private val context: Context,
    private val onToast: (String) -> Unit,
) {
    @JavascriptInterface
    fun copyText(text: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("GGGateway PC", text))
        onToast("已复制到手机剪贴板")
    }
}

private val RemoteBarBg = Color(0xFF0F766E)
private val RemoteBarBgDark = Color(0xFF115E59)
private val RemoteCanvasBg = Color(0xFF0F1117)

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun PcRemoteOverlayScreen(
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    val toast = LocalToast.current
    val scope = rememberCoroutineScope()
    val view = LocalView.current

    var scanning by remember { mutableStateOf(true) }
    var discovered by remember { mutableStateOf<List<DiscoveredPc>>(emptyList()) }
    var activePc by remember { mutableStateOf<DiscoveredPc?>(null) }
    var showPicker by remember { mutableStateOf(false) }
    var manualInput by remember { mutableStateOf(PcRemotePrefs.loadLast(context)?.first.orEmpty()) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var webError by remember { mutableStateOf<String?>(null) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    // Force light icons on the dark-teal remote control status bar.
    SideEffect {
        val window = (context as? Activity)?.window ?: return@SideEffect
        WindowCompat.getInsetsController(window, view).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    fun selectPc(pc: DiscoveredPc) {
        PcRemotePrefs.saveLast(context, pc.baseUrl, pc.hostName)
        manualInput = pc.baseUrl
        activePc = pc
        showPicker = false
        webError = null
        errorMsg = null
    }

    fun runScan(autoConnect: Boolean) {
        scope.launch {
            scanning = true
            errorMsg = null
            val list = PcDiscoveryClient.discoverLanPcs()
            discovered = list
            if (autoConnect && activePc == null) {
                if (list.size == 1) {
                    selectPc(list.first())
                } else if (list.isEmpty()) {
                    val last = PcRemotePrefs.loadLast(context)
                    if (last != null) {
                        val probed = PcDiscoveryClient.probePc(last.first)
                        if (probed != null) {
                            selectPc(probed)
                        }
                    }
                }
            }
            scanning = false
        }
    }

    LaunchedEffect(Unit) {
        runScan(autoConnect = true)
    }

    BackHandler {
        val wv = webViewRef
        when {
            showPicker && activePc != null -> showPicker = false
            wv != null && wv.canGoBack() -> wv.goBack()
            else -> onExit()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(RemoteCanvasBg)
            .navigationBarsPadding(),
    ) {
        // Distinctive teal remote-control top bar.
        Surface(
            color = RemoteBarBg,
            contentColor = Color.White,
            shadowElevation = 4.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = activePc?.let { "PC 遥控中 · ${it.hostName}" } ?: "PC 遥控模式",
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = activePc?.let { "${it.ip}:${it.uiPort}" }
                            ?: if (scanning) "正在自动搜索局域网内的 PC..." else "选择或输入电脑控制台地址",
                        color = Color.White.copy(alpha = 0.85f),
                        fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (activePc != null && !showPicker) {
                    IconButton(onClick = {
                        webError = null
                        webViewRef?.reload()
                    }) {
                        Icon(Icons.Outlined.Refresh, contentDescription = "刷新", tint = Color.White)
                    }
                }
                IconButton(onClick = {
                    showPicker = true
                    runScan(autoConnect = false)
                }) {
                    Icon(Icons.Outlined.Search, contentDescription = "搜索或切换设备", tint = Color.White)
                }
                Surface(
                    onClick = onExit,
                    shape = RoundedCornerShape(999.dp),
                    color = RemoteBarBgDark,
                    border = BorderStroke(1.dp, Color.White.copy(alpha = 0.35f)),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(Icons.Outlined.Close, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                        Text("退出遥控", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }

        val currentPc = activePc
        if (currentPc != null && !showPicker) {
            Box(modifier = Modifier.fillMaxSize()) {
                val remoteUrl = remember(currentPc.baseUrl) { "${currentPc.baseUrl}/?remote=1" }
                DisposableEffect(Unit) {
                    onDispose {
                        webViewRef?.destroy()
                        webViewRef = null
                    }
                }
                AndroidView(
                    modifier = Modifier.fillMaxSize(),
                    factory = { ctx ->
                        WebView(ctx).apply {
                            setBackgroundColor(android.graphics.Color.parseColor("#0F1117"))
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.useWideViewPort = true
                            settings.loadWithOverviewMode = true
                            addJavascriptInterface(RemoteJsBridge(ctx) { msg ->
                                scope.launch(Dispatchers.Main) { toast(msg) }
                            }, "GGAndroidRemote")
                            webChromeClient = WebChromeClient()
                            webViewClient = object : WebViewClient() {
                                override fun onReceivedError(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                    error: WebResourceError?,
                                ) {
                                    if (request?.isForMainFrame == true) {
                                        webError = "无法连接到 ${currentPc.baseUrl}（${error?.description ?: "网络错误"}）"
                                    }
                                }
                            }
                            setDownloadListener { url, _, _, _, _ ->
                                runCatching {
                                    ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                                }.onFailure {
                                    toast("无法打开导出链接")
                                }
                            }
                            webViewRef = this
                            loadUrl(remoteUrl)
                        }
                    },
                    update = { wv ->
                        if (wv.url?.startsWith(currentPc.baseUrl) != true) {
                            wv.loadUrl(remoteUrl)
                        }
                    },
                )
                webError?.let { err ->
                    Surface(
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp),
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xFF1A1E29),
                        border = BorderStroke(1.dp, Color(0xFF2B3142)),
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text("连接中断", color = Color(0xFFF87171), fontWeight = FontWeight.Bold, fontSize = 16.sp)
                            Text(err, color = Color(0xFFE5E9F0), fontSize = 13.sp)
                            Text(
                                "请确认电脑已启动 GGGateway、已开启「允许局域网访问」，且手机代理已开启「绕过局域网」。",
                                color = Color(0xFF9AA4B2),
                                fontSize = 12.sp,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(
                                    onClick = {
                                        webError = null
                                        webViewRef?.loadUrl(remoteUrl)
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = RemoteBarBg),
                                ) { Text("重试") }
                                OutlinedButton(onClick = {
                                    showPicker = true
                                    runScan(autoConnect = false)
                                }) { Text("重新搜索", color = Color.White) }
                            }
                        }
                    }
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                item {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = Color(0xFF171B24),
                        border = BorderStroke(1.dp, Color(0xFF273043)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (scanning) {
                                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp, color = Color(0xFF2DD4BF))
                                }
                                Text(
                                    text = if (scanning) "正在扫描局域网内的 PC 端..." else "已发现 ${discovered.size} 台电脑",
                                    color = Color.White,
                                    fontWeight = FontWeight.SemiBold,
                                    fontSize = 15.sp,
                                )
                                Spacer(Modifier.weight(1f))
                                OutlinedButton(
                                    onClick = { runScan(autoConnect = false) },
                                    enabled = !scanning,
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                                ) {
                                    Text("重新扫描", color = Color(0xFF2DD4BF), fontSize = 12.sp)
                                }
                            }
                            Text(
                                "需先在电脑端开启「允许局域网访问」，并放行 Windows 防火墙（TCP 18080/18081、UDP 18082）。",
                                color = Color(0xFF9AA4B2),
                                fontSize = 12.sp,
                            )
                        }
                    }
                }

                items(discovered, key = { it.baseUrl }) { pc ->
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = Color(0xFF1A2230),
                        border = BorderStroke(1.dp, Color(0xFF2DD4BF).copy(alpha = 0.45f)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { selectPc(pc) },
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(pc.hostName, color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                                Text(pc.baseUrl, color = Color(0xFF5EEAD4), fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                                if (pc.phaseLabel.isNotBlank()) {
                                    Text("网关状态：${pc.phaseLabel} · API 端口 ${pc.apiPort}", color = Color(0xFF9AA4B2), fontSize = 12.sp)
                                }
                            }
                            Button(
                                onClick = { selectPc(pc) },
                                colors = ButtonDefaults.buttonColors(containerColor = RemoteBarBg),
                            ) { Text("连接") }
                        }
                    }
                }

                item {
                    Surface(
                        shape = RoundedCornerShape(14.dp),
                        color = Color(0xFF171B24),
                        border = BorderStroke(1.dp, Color(0xFF273043)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Text("手动输入地址（局域网 IP / .local / CF 域名）", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            OutlinedTextField(
                                value = manualInput,
                                onValueChange = { manualInput = it },
                                placeholder = { Text("例如 192.168.0.101:18081", color = Color(0xFF6B7280)) },
                                textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontFamily = FontFamily.Monospace),
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            errorMsg?.let { msg ->
                                Text(msg, color = Color(0xFFF87171), fontSize = 12.sp)
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(
                                    onClick = {
                                        val input = manualInput.trim()
                                        if (input.isEmpty()) {
                                            errorMsg = "请先输入电脑的 IP 或地址"
                                            return@Button
                                        }
                                        scope.launch {
                                            errorMsg = null
                                            val probed = PcDiscoveryClient.probePc(input)
                                            if (probed != null) {
                                                selectPc(probed)
                                            } else {
                                                errorMsg = "未检测到 GGGateway 控制台，请检查地址、防火墙和手机代理的「绕过局域网」设置"
                                            }
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = RemoteBarBg),
                                ) { Text("连接此地址") }
                                if (activePc != null) {
                                    OutlinedButton(onClick = { showPicker = false }) {
                                        Text("返回当前遥控", color = Color.White)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
