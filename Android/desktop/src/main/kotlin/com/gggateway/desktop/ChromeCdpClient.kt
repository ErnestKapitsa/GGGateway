package com.gggateway.desktop

import com.gggateway.gateway.CookieSeed
import com.gggateway.gateway.GatewayFailure
import com.gggateway.gateway.Playground
import com.gggateway.gateway.WaaShellBridge
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.Closeable
import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

object ChromeLocator {
    fun findExecutable(): File? {
        val env = System.getenv("GG_CHROME_PATH")?.trim()?.takeIf(String::isNotEmpty)
        if (env != null) {
            val file = File(env)
            if (file.isFile) return file
        }
        val localAppData = System.getenv("LOCALAPPDATA").orEmpty()
        val programFiles = System.getenv("ProgramFiles").orEmpty()
        val programFilesX86 = System.getenv("ProgramFiles(x86)").orEmpty()
        val candidates = listOf(
            "$programFiles\\Google\\Chrome\\Application\\chrome.exe",
            "$programFilesX86\\Google\\Chrome\\Application\\chrome.exe",
            "$localAppData\\Google\\Chrome\\Application\\chrome.exe",
            "$programFiles\\Microsoft\\Edge\\Application\\msedge.exe",
            "$programFilesX86\\Microsoft\\Edge\\Application\\msedge.exe",
            "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
            "/usr/bin/google-chrome",
            "/usr/bin/chromium",
            "/usr/bin/chromium-browser",
        )
        val direct = candidates.asSequence().map(::File).firstOrNull { it.isFile }
        if (direct != null) return direct
        if (System.getProperty("os.name").orEmpty().lowercase().contains("win")) {
            return findWindowsRegistryBrowser("chrome.exe") ?: findWindowsRegistryBrowser("msedge.exe")
        }
        return null
    }

    fun browserDisplayName(exe: File?): String {
        val name = exe?.name?.lowercase().orEmpty()
        return when {
            "msedge" in name || "edge" in name -> "Microsoft Edge"
            "chrome" in name -> "Google Chrome"
            "chromium" in name -> "Chromium"
            name.isNotEmpty() -> exe?.nameWithoutExtension ?: "浏览器"
            else -> "Chrome / Edge"
        }
    }

    private fun findWindowsRegistryBrowser(exeName: String): File? {
        val keys = listOf(
            "HKLM\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\App Paths\\$exeName",
            "HKCU\\SOFTWARE\\Microsoft\\Windows\\CurrentVersion\\App Paths\\$exeName",
        )
        for (key in keys) {
            val path = runCatching {
                val proc = ProcessBuilder("reg", "query", key, "/ve")
                    .redirectErrorStream(true)
                    .start()
                val out = proc.inputStream.bufferedReader().use { it.readText() }
                proc.waitFor(2, TimeUnit.SECONDS)
                out.lineSequence()
                    .firstOrNull { it.contains("REG_SZ", ignoreCase = true) }
                    ?.substringAfter("REG_SZ")
                    ?.trim()
                    ?.trim('"')
            }.getOrNull()
            if (!path.isNullOrBlank()) {
                val f = File(path)
                if (f.isFile) return f
            }
        }
        return null
    }

    fun pickFreePort(): Int = ServerSocket(0).use { it.localPort }

    fun cdpCookiesToSeeds(cookies: JsonArray): List<CookieSeed> = cookies.mapNotNull { item ->
        val name = item["name"].text?.trim()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
        val content = item["value"].text ?: return@mapNotNull null
        val domain = item["domain"].text?.trim()?.lowercase()?.takeIf(String::isNotEmpty) ?: return@mapNotNull null
        if (!isAllowedGoogleDomain(domain)) return@mapNotNull null
        val path = item["path"].text?.trim()?.takeIf { it.startsWith("/") } ?: "/"
        val expiresRaw = item["expires"].number
        val expires = expiresRaw?.takeIf { it > 0.0 }?.toLong()
        val secure = item["secure"].boolean ?: true
        val httpOnly = item["httpOnly"].boolean ?: false
        val sameSite = item["sameSite"].text?.lowercase()?.let {
            when (it) {
                "none", "no_restriction" -> "None"
                "lax" -> "Lax"
                "strict" -> "Strict"
                else -> null
            }
        }
        CookieSeed(
            name = name,
            content = content,
            domain = domain,
            path = path,
            expires = expires,
            secure = secure,
            httpOnly = httpOnly,
            sameSite = sameSite,
        )
    }.distinctBy { Triple(it.name, it.domain, it.path) }
}

class CdpSession(
    private val http: OkHttpClient,
    private val wsUrl: String,
    private val onEvent: ((String, JsonObject) -> Unit)? = null,
) : Closeable {
    private val nextId = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JsonObject>>()
    private val opened = CompletableDeferred<Unit>()
    @Volatile private var closed = false
    private val ws: WebSocket

    init {
        val request = Request.Builder().url(wsUrl).build()
        ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened.complete(Unit)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = runCatching { parseDesktopJson(text) as? JsonObject }.getOrNull() ?: return
                val id = msg["id"].integer
                if (id != null) {
                    pending.remove(id)?.complete(msg)
                } else {
                    val method = msg["method"].text ?: return
                    val params = msg["params"] as? JsonObject ?: JsonObject(emptyMap())
                    onEvent?.invoke(method, params)
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                closed = true
                opened.completeExceptionally(t)
                pending.values.forEach { it.completeExceptionally(t) }
                pending.clear()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                closed = true
                val error = IllegalStateException("CDP 连接已关闭（$code $reason）")
                pending.values.forEach { it.completeExceptionally(error) }
                pending.clear()
            }
        })
    }

    suspend fun awaitOpen(timeoutMs: Long = 10_000L) {
        withTimeout(timeoutMs) { opened.await() }
    }

    suspend fun send(method: String, params: JsonObject = JsonObject(emptyMap()), timeoutMs: Long = 20_000L): JsonObject {
        if (closed) throw GatewayFailure(502, "Chrome CDP 连接已断开。")
        val id = nextId.getAndIncrement()
        val deferred = CompletableDeferred<JsonObject>()
        pending[id] = deferred
        val payload = objectOf("id" to value(id), "method" to value(method), "params" to params).toString()
        if (!ws.send(payload)) {
            pending.remove(id)
            throw GatewayFailure(502, "发送 CDP 指令失败：$method")
        }
        val response = withTimeout(timeoutMs) { deferred.await() }
        val error = response["error"] as? JsonObject
        if (error != null) {
            throw GatewayFailure(502, "CDP $method 失败：${error["message"].text ?: error.toString()}")
        }
        return response["result"] as? JsonObject ?: JsonObject(emptyMap())
    }

    fun sendFireAndForget(method: String, params: JsonObject = JsonObject(emptyMap())) {
        if (closed) return
        val id = nextId.getAndIncrement()
        val payload = objectOf("id" to value(id), "method" to value(method), "params" to params).toString()
        ws.send(payload)
    }

    override fun close() {
        closed = true
        runCatching { ws.close(1000, "bye") }
    }
}

class HeadlessWaaShell(
    private val profileDir: File,
    private val http: OkHttpClient,
) : Closeable {
    private val lock = Mutex()
    private var process: Process? = null
    private var session: CdpSession? = null
    @Volatile var userAgent: String = DESKTOP_FALLBACK_UA
        private set

    suspend fun ensureReady() = lock.withLock {
        if (process?.isAlive == true && session != null) return@withLock
        closeInternal()
        val exe = ChromeLocator.findExecutable()
            ?: throw GatewayFailure(503, "未找到 Chrome 或 Edge，请安装 Google Chrome 或设置环境变量 GG_CHROME_PATH。")
        val port = ChromeLocator.pickFreePort()
        profileDir.mkdirs()
        val cmd = listOf(
            exe.absolutePath,
            "--headless=new",
            "--remote-debugging-port=$port",
            "--remote-allow-origins=*",
            "--user-data-dir=${profileDir.absolutePath}",
            "--no-first-run",
            "--no-default-browser-check",
            "--disable-gpu",
            "--disable-extensions",
            "--disable-background-networking",
            "about:blank",
        )
        process = withContext(Dispatchers.IO) {
            ProcessBuilder(cmd)
                .redirectErrorStream(true)
                .start()
        }

        val (browserUa, targetWs) = waitForCdpTarget(port)
        userAgent = browserUa.replace("HeadlessChrome/", "Chrome/").ifBlank { DESKTOP_FALLBACK_UA }

        lateinit var cdp: CdpSession
        cdp = CdpSession(http, targetWs) { method, params ->
            if (method == "Fetch.requestPaused") {
                handleFetchPaused(cdp, params)
            }
        }
        cdp.awaitOpen()
        cdp.send("Page.enable")
        cdp.send("Runtime.enable")
        cdp.send(
            "Network.setUserAgentOverride",
            objectOf("userAgent" to value(userAgent)),
        )
        cdp.send(
            "Fetch.enable",
            objectOf(
                "patterns" to JsonArray(
                    listOf(objectOf("urlPattern" to value("*"))),
                ),
            ),
        )
        cdp.send("Page.navigate", objectOf("url" to value("${Playground.ORIGIN}/")))
        delay(500)
        session = cdp
    }

    suspend fun evalJson(expression: String, timeoutMs: Long = 20_000L): JsonObject = lock.withLock {
        val cdp = session ?: throw GatewayFailure(502, "WAA 签名内核尚未就绪。")
        val result = cdp.send(
            "Runtime.evaluate",
            objectOf(
                "expression" to value(expression),
                "awaitPromise" to value(true),
                "returnByValue" to value(true),
            ),
            timeoutMs = timeoutMs,
        )
        val exception = result["exceptionDetails"] as? JsonObject
        if (exception != null) {
            val detail = exception["exception"]?.let { it["description"].text }
                ?: exception["text"].text
                ?: "JS 执行异常"
            throw GatewayFailure(502, "WAA 脚本执行失败：$detail")
        }
        val valueObj = result["result"]?.let { it["value"] } as? JsonObject
        valueObj ?: JsonObject(emptyMap())
    }

    private fun handleFetchPaused(cdp: CdpSession, params: JsonObject) {
        val requestId = params["requestId"].text ?: return
        val req = params["request"] as? JsonObject
        val url = req?.get("url").text.orEmpty()
        val method = req?.get("method").text ?: "GET"
        val resourceType = params["resourceType"].text ?: ""
        val isMain = resourceType.equals("Document", ignoreCase = true) && params["frameId"].text != null &&
            (url == "${Playground.ORIGIN}/" || url == Playground.ORIGIN)
        if (isMain) {
            fulfillHtml(cdp, requestId, WaaShellBridge.COMPATIBILITY_SHELL_HTML, mapOf("Cache-Control" to "no-store"))
            return
        }
        val uri = runCatching { URI(url) }.getOrNull()
        val decision = WaaShellBridge.classifyCompatibilityShellRequest(
            scheme = uri?.scheme,
            host = uri?.host,
            port = uri?.port ?: -1,
            userInfo = uri?.userInfo,
            path = uri?.path,
            method = method,
            isForMainFrame = false,
            acceptHeader = req?.get("headers")?.let { it["Accept"].text },
        )
        when (decision) {
            WaaShellBridge.CompatibilityShellDecision.PASS_LOCAL ->
                cdp.sendFireAndForget("Fetch.continueRequest", objectOf("requestId" to value(requestId)))
            WaaShellBridge.CompatibilityShellDecision.SYNTHETIC_SANDBOX_HTML ->
                fulfillHtml(cdp, requestId, WaaShellBridge.SANDBOX_FRAME_HTML, WaaShellBridge.SANDBOX_FRAME_HEADERS)
            WaaShellBridge.CompatibilityShellDecision.BLOCK_EMPTY ->
                cdp.sendFireAndForget(
                    "Fetch.fulfillRequest",
                    objectOf(
                        "requestId" to value(requestId),
                        "responseCode" to value(204),
                        "responseHeaders" to JsonArray(emptyList()),
                        "body" to value(""),
                    ),
                )
        }
    }

    private fun fulfillHtml(cdp: CdpSession, requestId: String, html: String, extraHeaders: Map<String, String>) {
        val headers = buildList {
            add(objectOf("name" to value("Content-Type"), "value" to value("text/html; charset=utf-8")))
            extraHeaders.forEach { (k, v) -> add(objectOf("name" to value(k), "value" to value(v))) }
        }
        val bodyB64 = Base64.getEncoder().encodeToString(html.toByteArray(Charsets.UTF_8))
        cdp.sendFireAndForget(
            "Fetch.fulfillRequest",
            objectOf(
                "requestId" to value(requestId),
                "responseCode" to value(200),
                "responseHeaders" to JsonArray(headers),
                "body" to value(bodyB64),
            ),
        )
    }

    private suspend fun waitForCdpTarget(port: Int): Pair<String, String> = withContext(Dispatchers.IO) {
        val deadline = System.currentTimeMillis() + 15_000L
        var lastError: Throwable? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                val versionResp = http.newCall(Request.Builder().url("http://127.0.0.1:$port/json/version").build()).execute()
                val ua = versionResp.use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")
                    val json = parseDesktopJson(resp.body?.string().orEmpty()) as? JsonObject
                    json?.get("User-Agent").text.orEmpty()
                }
                val listResp = http.newCall(Request.Builder().url("http://127.0.0.1:$port/json/list").build()).execute()
                val wsUrl = listResp.use { resp ->
                    if (!resp.isSuccessful) error("HTTP ${resp.code}")
                    val arr = parseDesktopJson(resp.body?.string().orEmpty()) as? JsonArray ?: return@use null
                    arr.firstOrNull { it["type"].text == "page" }?.get("webSocketDebuggerUrl").text
                }
                if (!wsUrl.isNullOrBlank()) return@withContext ua to wsUrl
            } catch (error: Throwable) {
                lastError = error
            }
            delay(200)
        }
        throw GatewayFailure(502, "启动后台 Chrome 签名内核超时：${lastError?.message ?: "未知错误"}")
    }

    private fun closeInternal() {
        runCatching { session?.close() }
        session = null
        runCatching { process?.destroyForcibly() }
        process = null
    }

    override fun close() {
        closeInternal()
    }
}

class InteractiveChromeLogin(
    val accountId: String,
    val port: Int,
    private val process: Process,
    private val http: OkHttpClient,
) : Closeable {
    fun isAlive(): Boolean = process.isAlive

    suspend fun extractGoogleCookies(): List<CookieSeed> = withContext(Dispatchers.IO) {
        val versionResp = http.newCall(Request.Builder().url("http://127.0.0.1:$port/json/version").build()).execute()
        val browserWs = versionResp.use { resp ->
            if (!resp.isSuccessful) throw GatewayFailure(502, "无法连接登录窗口的 Chrome 调试端口。")
            val json = parseDesktopJson(resp.body?.string().orEmpty()) as? JsonObject
            json?.get("webSocketDebuggerUrl").text
        } ?: throw GatewayFailure(502, "未获取到 Chrome WebSocket 地址。")

        CdpSession(http, browserWs).use { cdp ->
            cdp.awaitOpen()
            val result = cdp.send("Storage.getCookies")
            val cookies = result["cookies"] as? JsonArray ?: JsonArray(emptyList())
            ChromeLocator.cdpCookiesToSeeds(cookies)
        }
    }

    override fun close() {
        runCatching { process.destroy() }
    }

    companion object {
        fun launch(accountId: String, profileDir: File, http: OkHttpClient): InteractiveChromeLogin {
            val exe = ChromeLocator.findExecutable()
                ?: throw GatewayFailure(503, "未找到 Chrome 或 Edge，请先安装 Google Chrome 或设置环境变量 GG_CHROME_PATH。")
            val port = ChromeLocator.pickFreePort()
            profileDir.mkdirs()
            val cmd = listOf(
                exe.absolutePath,
                "--remote-debugging-port=$port",
                "--remote-allow-origins=*",
                "--user-data-dir=${profileDir.absolutePath}",
                "--no-first-run",
                "--no-default-browser-check",
                Playground.chatUrl(0),
            )
            val proc = ProcessBuilder(cmd).start()
            return InteractiveChromeLogin(accountId, port, proc, http)
        }
    }
}

internal object HeadlessCookieRefresher {
    suspend fun refreshCookies(
        profileDir: File,
        authUser: Int,
        http: OkHttpClient,
        settleMs: Long = 5_000L,
    ): List<CookieSeed> = withContext(Dispatchers.IO) {
        if (!profileDir.isDirectory) return@withContext emptyList()
        val exe = ChromeLocator.findExecutable()
            ?: throw GatewayFailure(503, "未找到 Chrome 或 Edge，无法执行后台静默续期。")
        val port = ChromeLocator.pickFreePort()
        val cmd = listOf(
            exe.absolutePath,
            "--headless=new",
            "--remote-debugging-port=$port",
            "--remote-allow-origins=*",
            "--user-data-dir=${profileDir.absolutePath}",
            "--no-first-run",
            "--no-default-browser-check",
            "--disable-gpu",
            "--disable-extensions",
            Playground.chatUrl(authUser),
        )
        val process = ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .start()
        try {
            val browserWs = waitForBrowserWs(port, http)
            // Wait for AI Studio page load and Google's RotateCookies cycle to complete.
            delay(settleMs)
            CdpSession(http, browserWs).use { cdp ->
                cdp.awaitOpen()
                val result = cdp.send("Storage.getCookies", timeoutMs = 15_000L)
                val cookies = result["cookies"] as? JsonArray ?: JsonArray(emptyList())
                ChromeLocator.cdpCookiesToSeeds(cookies)
            }
        } finally {
            runCatching { process.destroy() }
            val exited = runCatching { process.waitFor(2, TimeUnit.SECONDS) }.getOrDefault(false)
            if (!exited) {
                runCatching { process.destroyForcibly() }
            }
        }
    }

    private suspend fun waitForBrowserWs(port: Int, http: OkHttpClient): String {
        val deadline = System.currentTimeMillis() + 15_000L
        var lastError: Throwable? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                val resp = http.newCall(Request.Builder().url("http://127.0.0.1:$port/json/version").build()).execute()
                val wsUrl = resp.use { r ->
                    if (!r.isSuccessful) error("HTTP ${r.code}")
                    val json = parseDesktopJson(r.body?.string().orEmpty()) as? JsonObject
                    json?.get("webSocketDebuggerUrl").text
                }
                if (!wsUrl.isNullOrBlank()) return wsUrl
            } catch (error: Throwable) {
                lastError = error
            }
            delay(250)
        }
        throw GatewayFailure(502, "后台无头 Chrome 续期启动超时：${lastError?.message ?: "未知错误"}")
    }
}
