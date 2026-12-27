package com.gggateway.desktop

import com.gggateway.gateway.Account
import com.gggateway.gateway.AccountCookieJar
import com.gggateway.gateway.AccountCookieSource
import com.gggateway.gateway.AccountSigner
import com.gggateway.gateway.AuthRequiredFailure
import com.gggateway.gateway.CookieImport
import com.gggateway.gateway.CookieSeed
import com.gggateway.gateway.GatewayFailure
import com.gggateway.gateway.GatewayState
import com.gggateway.gateway.LogLevel
import com.gggateway.gateway.Playground
import com.gggateway.gateway.RegionPaused
import com.gggateway.gateway.RuntimeLogStore
import com.gggateway.gateway.SessionMaterial
import com.gggateway.gateway.SignedRequest
import com.gggateway.gateway.VerificationRequiredFailure
import com.gggateway.gateway.WaaCookieBridge
import com.gggateway.gateway.WaaFailure
import com.gggateway.gateway.WaaInterpreterCache
import com.gggateway.gateway.WaaNetworkClient
import com.gggateway.gateway.WaaProtocol
import com.gggateway.gateway.WaaShellBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

class DesktopChromeSigner(
    private val dataDir: File,
    private val state: GatewayState,
    private val logs: RuntimeLogStore,
    private val onRegionPaused: suspend (String) -> Unit = {},
) : AccountSigner, Closeable {

    private data class CachedMeta(
        val apiKey: String,
        val email: String,
        val authUser: Int,
        val visitId: String,
        val templateHeaders: Map<String, String>,
        val fetchedAt: Long,
    )

    private data class AccountWaaState(
        val mutex: Mutex = Mutex(),
        var meta: CachedMeta? = null,
        var scriptDigest: String? = null,
        var expiresAt: Long = 0L,
        var shell: HeadlessWaaShell? = null,
    )

    internal data class PreflightResult(val ok: Boolean, val reason: String = "")

    companion object {
        private const val AUTO_RENEW_COOLDOWN_MS = 15 * 60_000L
        private val AUTH_COOKIE_NAMES = setOf("SAPISID", "__Secure-1PAPISID", "__Secure-3PAPISID")

        internal fun classifyPreflightResponse(code: Int, finalUrl: String, bodySnippet: String): PreflightResult {
            val lowerUrl = finalUrl.lowercase(Locale.ROOT)
            val lowerBody = bodySnippet.lowercase(Locale.ROOT)
            if ("/sorry/" in lowerUrl || "unusual traffic" in lowerBody || "g-recaptcha" in lowerBody) {
                return PreflightResult(false, "当前出口 IP 触发 Google 人机验证，已跳过自动续期")
            }
            if ("unsupported" in lowerUrl || "available-regions" in lowerUrl || code == 403 || code == 451) {
                return PreflightResult(false, "当前出口 IP 地区受限（HTTP $code），已跳过自动续期")
            }
            if (code in 200..399) {
                return PreflightResult(true)
            }
            return PreflightResult(false, "前置网络探测返回异常状态（HTTP $code），已跳过自动续期")
        }
    }

    private val cdpHttp = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val preflightHttp = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()
    private val waaClient = WaaNetworkClient()
    private val waaCache = WaaInterpreterCache(dataDir.resolve("waa-cache"))
    private val accounts = ConcurrentHashMap<String, AccountWaaState>()
    private val activeLogins = ConcurrentHashMap<String, InteractiveChromeLogin>()
    private val autoRenewGlobalMutex = Mutex()
    private val lastAutoRenewAt = ConcurrentHashMap<String, Long>()

    private fun accountState(id: String): AccountWaaState = accounts.computeIfAbsent(id) { AccountWaaState() }

    override fun isEditing(accountId: String): Boolean = activeLogins[accountId]?.isAlive() == true

    fun hasActiveLogin(accountId: String): Boolean = isEditing(accountId)

    override fun supportsAccount(account: Account): Boolean = true

    override suspend fun material(account: Account): SessionMaterial {
        val current = state.account(account.id) ?: account
        val cookies = current.storedCookies
        if (cookies.isEmpty()) {
            throw AuthRequiredFailure("该账号尚未登录或导入 Cookie。")
        }
        val st = accountState(current.id)
        return st.mutex.withLock {
            val meta = ensureMetadataLocked(current, st, forceReload = false)
            buildSessionMaterial(current.id, meta, st.shell?.userAgent)
        }
    }

    override suspend fun sign(account: Account, digest: String, reload: Boolean, promptSample: String): SignedRequest {
        val current = state.account(account.id) ?: account
        if (current.storedCookies.isEmpty()) {
            throw AuthRequiredFailure("该账号尚未登录或导入 Cookie。")
        }
        val st = accountState(current.id)
        return st.mutex.withLock {
            val shell = st.shell ?: HeadlessWaaShell(
                profileDir = dataDir.resolve("waa-profiles").resolve(current.profileName),
                http = cdpHttp,
            ).also { st.shell = it }
            shell.ensureReady()

            val now = System.currentTimeMillis()
            val needInit = reload || st.scriptDigest == null || now >= st.expiresAt
            val meta = ensureMetadataLocked(current, st, forceReload = reload)

            if (needInit) {
                initWaaVmLocked(current, st, shell, meta)
            }

            val proof = runCatching {
                snapshotWaaLocked(current, shell, digest, promptSample)
            }.getOrElse { firstError ->
                logs.log("WAA", "[${current.label}] WAA 签名重试初始化：${firstError.message}", LogLevel.WARN)
                initWaaVmLocked(current, st, shell, meta)
                snapshotWaaLocked(current, shell, digest, promptSample)
            }

            val session = buildSessionMaterial(current.id, st.meta ?: meta, shell.userAgent)
            SignedRequest(proof = proof, session = session)
        }
    }

    override suspend fun acceptCookies(account: Account, url: String, headers: List<String>) {
        if (headers.isEmpty()) return
        state.updateAccount(account.id, account.revision) { current ->
            val merged = AccountCookieJar.accept(current.storedCookies, url, headers)
            if (merged == current.storedCookies) current else current.copy(storedCookies = merged)
        }
    }

    fun startInteractiveLogin(accountId: String) {
        val account = state.account(accountId) ?: throw GatewayFailure(404, "未找到该账号。")
        activeLogins.remove(accountId)?.close()
        val profileDir = dataDir.resolve("chrome-login-profiles").resolve(account.profileName)
        val login = InteractiveChromeLogin.launch(accountId, profileDir, cdpHttp)
        activeLogins[accountId] = login
        logs.log("Login", "[${account.label}] 已打开本机 Chrome 登录窗口（调试端口 ${login.port}）")
    }

    suspend fun finishInteractiveLogin(accountId: String): Account {
        val account = state.account(accountId) ?: throw GatewayFailure(404, "未找到该账号。")
        val login = activeLogins[accountId] ?: throw GatewayFailure(400, "尚未打开该账号的 Chrome 登录窗口。")
        val cookies = try {
            login.extractGoogleCookies()
        } finally {
            activeLogins.remove(accountId)?.close()
        }
        val authNames = setOf("SAPISID", "__Secure-1PAPISID", "__Secure-3PAPISID")
        if (cookies.none { it.name in authNames }) {
            throw GatewayFailure(400, "未在 Chrome 窗口中检测到已登录的 Google Cookie，请先完成 AI Studio 登录后再点提取。")
        }
        return applyCookiesAndVerify(accountId, cookies)
    }

    suspend fun importCookies(accountId: String, raw: String): Account {
        val cookies = CookieImport.parse(raw)
        return applyCookiesAndVerify(accountId, cookies)
    }

    private suspend fun applyCookiesAndVerify(accountId: String, cookies: List<CookieSeed>): Account {
        val before = state.account(accountId) ?: throw GatewayFailure(404, "未找到该账号。")
        invalidateAccount(accountId)
        state.updateAccount(accountId) { current ->
            current.replaceLogin(signedIn = true, email = current.email, authUser = 0).copy(
                cookieSource = AccountCookieSource.JAR,
                storedCookies = cookies,
            )
        }
        val updated = state.account(accountId) ?: before
        runCatching {
            val st = accountState(accountId)
            st.mutex.withLock {
                val meta = ensureMetadataLocked(updated, st, forceReload = true)
                if (meta.email.isNotBlank()) {
                    state.updateAccount(accountId) { cur ->
                        cur.copy(
                            email = meta.email,
                            authUser = meta.authUser,
                            label = if (cur.label.startsWith("账号")) meta.email.substringBefore('@') else cur.label,
                        )
                    }
                }
            }
        }.onFailure { err ->
            logs.log("Login", "[${updated.label}] 已保存 Cookie，校验元数据提示：${err.message}", LogLevel.WARN)
        }
        val finalAccount = state.account(accountId) ?: updated
        logs.log("Login", "[${finalAccount.label}] 登录凭证已更新（共 ${cookies.size} 条 Cookie）")
        return finalAccount
    }

    suspend fun keepAliveAll() {
        val targets = state.snapshot.accounts.filter { it.enabled && it.signedIn && it.storedCookies.isNotEmpty() && !isEditing(it.id) }
        for (account in targets) {
            runCatching {
                val st = accountState(account.id)
                st.mutex.withLock {
                    val ua = st.shell?.userAgent ?: desktopFallbackUa()
                    val bridge = cookieBridgeFor(account.id)
                    val pageMeta = try {
                        waaClient.fetchPageMetadata(account.authUser, ua, bridge)
                    } catch (error: WaaFailure) {
                        if ((error is WaaFailure.AuthRequired || error is WaaFailure.NotSignedIn) &&
                            trySilentCookieRenewLocked(account, st, "后台保活检测到会话过期")
                        ) {
                            val refreshedAccount = state.account(account.id) ?: account
                            waaClient.fetchPageMetadata(refreshedAccount.authUser, ua, bridge)
                        } else {
                            throw error
                        }
                    }
                    val existing = st.meta
                    if (existing != null) {
                        st.meta = existing.copy(apiKey = pageMeta.apiKey, fetchedAt = System.currentTimeMillis())
                    }
                    logs.log("KeepAlive", "[${account.label}] 登录态保活刷新成功")
                }
            }.onFailure { err ->
                logs.log("KeepAlive", "[${account.label}] 保活刷新提示：${err.message}", LogLevel.WARN)
            }
        }
    }

    fun invalidateAccount(accountId: String) {
        activeLogins.remove(accountId)?.close()
        accounts.remove(accountId)?.let { st ->
            runCatching { st.shell?.close() }
        }
    }

    private suspend fun probeAiStudioReachable(ua: String): PreflightResult = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder()
                .url("${Playground.ORIGIN}/")
                .header("User-Agent", ua)
                .header("Accept-Language", "en-US,en;q=0.9")
                .build()
            preflightHttp.newCall(req).execute().use { resp ->
                val finalUrl = resp.request.url.toString()
                val bodySnippet = runCatching {
                    resp.peekBody(4096).string()
                }.getOrDefault("")
                classifyPreflightResponse(resp.code, finalUrl, bodySnippet)
            }
        }.getOrElse { err ->
            PreflightResult(false, "前置网络探测失败（${err.message ?: err.javaClass.simpleName}），已跳过自动续期")
        }
    }

    private suspend fun trySilentCookieRenewLocked(account: Account, st: AccountWaaState, reason: String): Boolean {
        val current = state.account(account.id) ?: account
        if (isEditing(current.id)) {
            logs.log("KeepAlive", "[${current.label}] 正在手动登录中，跳过自动静默续期")
            return false
        }
        val profileDir = dataDir.resolve("chrome-login-profiles").resolve(current.profileName)
        if (!profileDir.isDirectory) {
            return false
        }
        val now = System.currentTimeMillis()
        val lastAt = lastAutoRenewAt[current.id] ?: 0L
        if (now - lastAt < AUTO_RENEW_COOLDOWN_MS) {
            val remainMin = ((AUTO_RENEW_COOLDOWN_MS - (now - lastAt) + 59_999L) / 60_000L).coerceAtLeast(1L)
            logs.log("KeepAlive", "[${current.label}] 处于自动续期冷却期（剩余约 ${remainMin} 分钟），跳过重复刷新", LogLevel.WARN)
            return false
        }
        // Record attempt time up front to enforce cooldown even if renewal fails.
        lastAutoRenewAt[current.id] = now

        val ua = st.shell?.userAgent ?: desktopFallbackUa()
        val preflight = probeAiStudioReachable(ua)
        if (!preflight.ok) {
            logs.log("KeepAlive", "[${current.label}] ${preflight.reason}", LogLevel.WARN)
            return false
        }

        val refreshedCookies = autoRenewGlobalMutex.withLock {
            if (isEditing(current.id)) return@withLock emptyList()
            runCatching {
                HeadlessCookieRefresher.refreshCookies(profileDir, current.authUser, cdpHttp)
            }.onFailure { err ->
                logs.log("KeepAlive", "[${current.label}] 后台无头续期失败：${err.message}", LogLevel.WARN)
            }.getOrDefault(emptyList())
        }

        if (refreshedCookies.none { it.name in AUTH_COOKIE_NAMES }) {
            logs.log("KeepAlive", "[${current.label}] 后台静默续期未检测到核心鉴权 Cookie，保留原凭证并停止重试", LogLevel.WARN)
            return false
        }

        state.updateAccount(current.id) { acc ->
            acc.copy(
                signedIn = true,
                loginRequired = false,
                cookieSource = AccountCookieSource.JAR,
                storedCookies = refreshedCookies,
            )
        }
        st.meta = null
        st.scriptDigest = null
        st.expiresAt = 0L
        logs.log("KeepAlive", "[${current.label}] 后台静默续期成功（原因：$reason，已更新 ${refreshedCookies.size} 条 Cookie）")
        return true
    }

    private suspend fun ensureMetadataLocked(account: Account, st: AccountWaaState, forceReload: Boolean): CachedMeta {
        val cached = st.meta
        if (!forceReload && cached != null && System.currentTimeMillis() - cached.fetchedAt < 25 * 60_000L) {
            return cached
        }
        val ua = st.shell?.userAgent ?: desktopFallbackUa()
        val bridge = cookieBridgeFor(account.id)
        val pageMeta = try {
            waaClient.fetchPageMetadata(account.authUser, ua, bridge)
        } catch (error: WaaFailure) {
            if ((error is WaaFailure.AuthRequired || error is WaaFailure.NotSignedIn) &&
                trySilentCookieRenewLocked(account, st, "元数据校验失效")
            ) {
                val refreshedAccount = state.account(account.id) ?: account
                try {
                    waaClient.fetchPageMetadata(refreshedAccount.authUser, ua, bridge)
                } catch (retryError: WaaFailure) {
                    throw mapWaaFailure(refreshedAccount, retryError)
                }
            } else {
                throw mapWaaFailure(account, error)
            }
        }
        val visitId = WaaProtocol.makeVisitToken()
        val headers = mutableMapOf<String, String>()
        headers["x-aistudio-visit-id"] = visitId
        val logging = runCatching {
            waaClient.fetchLoggingContext(pageMeta.authUser ?: account.authUser, pageMeta.apiKey, visitId, ua, bridge)
        }.getOrNull()
        if (logging != null) {
            headers["x-goog-ext-519733851-bin"] = logging.extensionHeader
        }
        val fresh = CachedMeta(
            apiKey = pageMeta.apiKey,
            email = pageMeta.email,
            authUser = pageMeta.authUser ?: account.authUser,
            visitId = visitId,
            templateHeaders = headers,
            fetchedAt = System.currentTimeMillis(),
        )
        st.meta = fresh
        if (pageMeta.email.isNotBlank() && pageMeta.email != account.email) {
            state.updateAccount(account.id) { cur -> cur.copy(email = pageMeta.email, authUser = fresh.authUser) }
        }
        return fresh
    }

    private suspend fun initWaaVmLocked(
        account: Account,
        st: AccountWaaState,
        shell: HeadlessWaaShell,
        meta: CachedMeta,
    ) {
        val ua = shell.userAgent
        val bridge = cookieBridgeFor(account.id)
        var activeMeta = meta
        val logging = try {
            waaClient.fetchLoggingContext(activeMeta.authUser, activeMeta.apiKey, activeMeta.visitId, ua, bridge)
        } catch (error: WaaFailure) {
            if ((error is WaaFailure.AuthRequired || error is WaaFailure.NotSignedIn) &&
                trySilentCookieRenewLocked(account, st, "WAA 初始化鉴权失效")
            ) {
                val refreshedAccount = state.account(account.id) ?: account
                activeMeta = ensureMetadataLocked(refreshedAccount, st, forceReload = true)
                try {
                    waaClient.fetchLoggingContext(activeMeta.authUser, activeMeta.apiKey, activeMeta.visitId, ua, bridge)
                } catch (retryError: WaaFailure) {
                    throw mapWaaFailure(refreshedAccount, retryError)
                }
            } else {
                throw mapWaaFailure(account, error)
            }
        }
        val challenge = try {
            waaClient.createChallenge(activeMeta.authUser, null, ua, bridge)
        } catch (error: WaaFailure) {
            if ((error is WaaFailure.AuthRequired || error is WaaFailure.NotSignedIn) &&
                trySilentCookieRenewLocked(account, st, "WAA 挑战鉴权失效")
            ) {
                val refreshedAccount = state.account(account.id) ?: account
                try {
                    waaClient.createChallenge(refreshedAccount.authUser, null, ua, bridge)
                } catch (retryError: WaaFailure) {
                    throw mapWaaFailure(refreshedAccount, retryError)
                }
            } else {
                throw mapWaaFailure(account, error)
            }
        }
        val interpreterSource = try {
            waaClient.loadInterpreter(challenge, ua, bridge, waaCache)
        } catch (error: WaaFailure) {
            throw mapWaaFailure(account, error)
        }
        val flags = WaaProtocol.decodeBootstrapFlags(challenge.bootstrapPayload)
        val initExpr = WaaShellBridge.initVmExpression(
            scriptDigest = challenge.scriptDigest,
            interpreterSource = interpreterSource,
            entryGlobal = challenge.entryGlobal,
            bytecode = challenge.bytecode,
            flags = flags,
        )
        shell.evalJson(initExpr, timeoutMs = 20_000L)

        val pendingTerms = logging.pendingTerms
        if (pendingTerms != null) {
            val termsProof = snapshotWaaLocked(account, shell, pendingTerms.signingDigest, "")
            val acceptBody = pendingTerms.payloadJson(termsProof)
            try {
                waaClient.submitAcceptTerms(
                    authUser = activeMeta.authUser,
                    apiKey = activeMeta.apiKey,
                    visitId = activeMeta.visitId,
                    bodyJson = acceptBody,
                    userAgent = ua,
                    cookieBridge = bridge,
                    loggingExtensionHeader = logging.extensionHeader,
                )
                logs.log("WAA", "[${account.label}] 已自动确认 AI Studio 使用条款")
            } catch (error: WaaFailure) {
                throw mapWaaFailure(account, error)
            }
        }

        val nextHeaders = activeMeta.templateHeaders.toMutableMap().apply {
            put("x-goog-ext-519733851-bin", logging.extensionHeader)
        }
        st.meta = activeMeta.copy(templateHeaders = nextHeaders)
        st.scriptDigest = challenge.scriptDigest
        st.expiresAt = System.currentTimeMillis() + WaaProtocol.VM_LIFETIME_MS
        logs.log("WAA", "[${account.label}] PC 端 WAA 签名器已就绪（${challenge.scriptDigest.take(8)}）")
    }

    private suspend fun snapshotWaaLocked(
        account: Account,
        shell: HeadlessWaaShell,
        digest: String,
        promptSample: String,
    ): String {
        val result = shell.evalJson(WaaShellBridge.snapshotExpression(digest, promptSample), timeoutMs = 20_000L)
        val proof = result["proof"].text.orEmpty()
        if (!proof.startsWith('!')) {
            val detail = WaaShellBridge.classifyInvalidProof(proof)
            logs.log("WAA", "[${account.label}] WAA 签名返回无效值（$detail）", LogLevel.WARN)
            throw GatewayFailure(502, "WAA 签名结果无效（$detail）。")
        }
        return proof
    }

    private fun buildSessionMaterial(accountId: String, meta: CachedMeta, shellUa: String?): SessionMaterial {
        val cookies = state.account(accountId)?.storedCookies.orEmpty()
        return SessionMaterial(
            upstreamCookies = AccountCookieJar.header(cookies, Playground.UPSTREAM),
            studioCookies = AccountCookieJar.header(cookies, Playground.ORIGIN),
            authUser = meta.authUser,
            userAgent = shellUa?.takeIf(String::isNotBlank) ?: desktopFallbackUa(),
            apiKey = meta.apiKey,
            templateHeaders = meta.templateHeaders,
        )
    }

    private fun cookieBridgeFor(accountId: String): WaaCookieBridge = object : WaaCookieBridge {
        override suspend fun cookiesFor(url: String): String {
            val cookies = state.account(accountId)?.storedCookies.orEmpty()
            return AccountCookieJar.header(cookies, url)
        }

        override suspend fun acceptSetCookies(url: String, headers: List<String>) {
            if (headers.isEmpty()) return
            state.updateAccount(accountId) { current ->
                val merged = AccountCookieJar.accept(current.storedCookies, url, headers)
                if (merged == current.storedCookies) current else current.copy(storedCookies = merged)
            }
        }
    }

    private suspend fun mapWaaFailure(account: Account, error: WaaFailure): GatewayFailure = when (error) {
        is WaaFailure.RegionUnsupported -> {
            val msg = error.message.orEmpty().ifBlank { Playground.REGION_PAUSE_NOTICE }
            onRegionPaused(msg)
            RegionPaused(msg)
        }
        is WaaFailure.VerificationRequired -> {
            val msg = error.message.orEmpty().ifBlank { "Google 账号需要验证后才能继续使用。" }
            state.updateAccount(account.id, account.revision) { it.copy(verification = msg) }
            VerificationRequiredFailure(msg)
        }
        is WaaFailure.AuthRequired, is WaaFailure.NotSignedIn -> {
            val msg = error.message.orEmpty().ifBlank { "当前账号登录已失效，请重新登录 Google 账号。" }
            state.updateAccount(account.id, account.revision) { it.copy(loginRequired = true) }
            AuthRequiredFailure(msg)
        }
        else -> GatewayFailure(502, error.message ?: "WAA 签名异常")
    }

    private fun desktopFallbackUa(): String =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/136.0.0.0 Safari/537.36"

    override fun close() {
        activeLogins.values.forEach { runCatching { it.close() } }
        activeLogins.clear()
        accounts.values.forEach { runCatching { it.shell?.close() } }
        accounts.clear()
        cdpHttp.dispatcher.executorService.shutdown()
        cdpHttp.connectionPool.evictAll()
        preflightHttp.dispatcher.executorService.shutdown()
        preflightHttp.connectionPool.evictAll()
    }
}
