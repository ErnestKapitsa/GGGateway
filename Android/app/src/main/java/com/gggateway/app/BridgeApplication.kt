package com.gggateway.app

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.security.keystore.KeyPermanentlyInvalidatedException
import androidx.core.content.ContextCompat
import com.gggateway.gateway.Account
import com.gggateway.gateway.CloudflareTunnelClient
import com.gggateway.gateway.DiagnosticRedaction
import com.gggateway.gateway.GatewayConfig
import com.gggateway.gateway.GatewayFailure
import com.gggateway.gateway.GatewayPhase
import com.gggateway.gateway.GatewayPreferences
import com.gggateway.gateway.GatewayState
import com.gggateway.gateway.InvocationStore
import com.gggateway.gateway.LocalGateway
import com.gggateway.gateway.LogLevel
import com.gggateway.gateway.ModelQuotaStore
import com.gggateway.gateway.PlaygroundClient
import com.gggateway.gateway.RawTrafficStore
import com.gggateway.gateway.RecoveryCacheStore
import com.gggateway.gateway.RuntimeLogStore
import com.gggateway.gateway.StreamPower
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.UnrecoverableKeyException
import java.util.concurrent.atomic.AtomicBoolean

class BridgeApplication : Application() {
    // Measured on the main thread. A running foreground service does not imply a visible UI.
    internal var startedActivities = 0
    val runtime: BridgeRuntime by lazy { BridgeRuntime(this) }
}

class BridgeRuntime(val context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val updateChecker = AppUpdateChecker(context, scope)
    val issue = MutableStateFlow<String?>(null)
    val transitioning = MutableStateFlow(false)
    val serviceRequested = MutableStateFlow(false)
    internal val serviceOperations = Mutex()
    internal var serviceOwner: Any? = null
    private var serviceCommand = 0L
    private var nextServiceCommand = 0L
    val refreshing = MutableStateFlow<Set<String>>(emptySet())
    private val encrypted = ProtectedSettings(context)
    private val initial = runCatching { encrypted.loadOrCreate() }
    private val settingsUnreadable = MutableStateFlow(initial.isFailure)
    val settingsRecoveryRequired = settingsUnreadable.asStateFlow()
    private val storageProblem = MutableStateFlow(initial.exceptionOrNull()?.let(::settingsReadMessage))
    val storageFailure = storageProblem.asStateFlow()
    private val startProblem = MutableStateFlow<String?>(null)
    val startupFailure = startProblem.asStateFlow()
    private val webViewProblem = MutableStateFlow<String?>(null)
    val webViewSupportIssue = webViewProblem.asStateFlow()
    private val overlayAllowed = MutableStateFlow(Settings.canDrawOverlays(context))
    val overlayPermissionGranted = overlayAllowed.asStateFlow()

    fun refreshOverlayPermission() {
        overlayAllowed.value = Settings.canDrawOverlays(context)
    }

    val state = GatewayState(initial.getOrElse { GatewayPreferences() }) { preferences ->
        if (settingsUnreadable.value) throw GatewayFailure(500, storageProblem.value ?: "无法读取本地设置。")
        try {
            withContext(Dispatchers.IO) { encrypted.save(preferences) }
            storageProblem.value = null
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            val keyUnavailable = requiresSettingsRecovery(error)
            val message = if (keyUnavailable) settingsReadMessage(error) else "无法保存本地设置。"
            storageProblem.value = message
            if (keyUnavailable) settingsUnreadable.value = true
            throw GatewayFailure(500, message)
        }
    }
    private val config = { state.snapshot.config }
    val logs = RuntimeLogStore(context.noBackupFilesDir.resolve("runtime-logs"), config, scope)
    val invocations = InvocationStore(context.noBackupFilesDir.resolve("invocations"), config)
    val captures = RawTrafficStore(context.noBackupFilesDir.resolve("captures"), config)
    val recoveryCache = RecoveryCacheStore(context.noBackupFilesDir.resolve("recovery-cache.json"))
    val quotas = ModelQuotaStore(context.noBackupFilesDir.resolve("model-quotas.json"))
    val signers: AndroidSignerPool = AndroidSignerPool(
        context,
        state,
        logs,
        scope,
        onEditBeginning = { id -> client.cancelAccount(id) },
        onRegionPaused = { message -> pauseForRegion(message) },
        captures = captures,
    )
    private val client: PlaygroundClient = PlaygroundClient(
        state,
        signers,
        logs,
        captures,
        onRegionPaused = { message -> signers.pauseForRegion(message) },
    )
    val gateway = LocalGateway(state, client, invocations, logs, captures, RequestPower(context),
        elapsedTime = SystemClock::elapsedRealtime, recoveryCache = recoveryCache)
    val tunnel = CloudflareTunnelClient(
        localPortProvider = { gateway.boundPort },
        apiKeyProvider = { state.snapshot.config.apiKey },
        tunnelOriginToken = gateway.tunnelOriginToken,
        logs = logs,
        clientArch = "android_${android.os.Build.SUPPORTED_ABIS.firstOrNull().orEmpty().ifBlank { "arm64" }}",
    )
    val tunnelStatus = tunnel.status
    val serviceStartedAt = gateway.runningSince

    private val initialize = scope.async {
        webViewProblem.value = withContext(Dispatchers.Main.immediate) {
            signers.detectWebView()
            signers.supportIssue()
        }
        captures.load()
        recoveryCache.load()
        invocations.prune()
        runCatching { context.cacheDir.resolve("last_auth_failure_diag.json").delete() }
        if (!settingsUnreadable.value) cleanWebProfiles()
    }

    init {
        storageProblem.value?.let { logs.log("Storage", it, LogLevel.WARN) }
        logs.log("App", context.getString(R.string.gateway_initialized))
        scope.launch {
            state.state.combine(settingsUnreadable) { preferences, unavailable ->
                if (unavailable) null
                else preferences.accounts.asSequence().flatMap { it.cooldowns.values.asSequence() }.minOfOrNull { it.until }
            }.distinctUntilChanged().collectLatest { deadline ->
                if (deadline == null) return@collectLatest
                var remaining = deadline - System.currentTimeMillis()
                while (remaining > 0) {
                    delay(remaining)
                    remaining = deadline - System.currentTimeMillis()
                }
                try {
                    state.pruneExpiredCooldowns()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    logs.log("Session", "清理过期冷却记录失败（${error.javaClass.simpleName}）。", LogLevel.WARN)
                }
            }
        }
    }

    suspend fun awaitInitialization() { initialize.await() }

    fun toggle() {
        val start = !serviceRequested.value
        if (start && (settingsUnreadable.value || webViewProblem.value != null)) return
        val previousTransition = transitioning.value
        val previousCommand = serviceCommand
        val command = requestService(start)
        val intent = Intent(context, GatewayService::class.java)
            .setAction(if (start) GatewayService.START else GatewayService.STOP)
            .putExtra(GatewayService.COMMAND, command)
        try {
            if (start) ContextCompat.startForegroundService(context, intent) else context.startService(intent)
        } catch (error: Exception) {
            if (isServiceCommand(command)) {
                serviceCommand = previousCommand
                serviceRequested.value = !start
                transitioning.value = previousTransition
            }
            if (start) reportStartupFailure(error) else report(error)
        }
    }

    internal fun requestService(start: Boolean): Long {
        serviceCommand = ++nextServiceCommand
        if (start) startProblem.value = null
        serviceRequested.value = start
        transitioning.value = start
        return serviceCommand
    }

    internal fun isServiceCommand(command: Long): Boolean = serviceCommand == command

    internal fun reportStartupFailure(error: Throwable) {
        if (error is CancellationException) return
        val message = DiagnosticRedaction.sanitize(error.message ?: error.javaClass.simpleName)
        startProblem.value = message
        logs.log("HTTP", "服务启动失败 · $message", LogLevel.ERROR)
    }

    suspend fun recoverSettings(reset: Boolean) {
        awaitInitialization()
        serviceOperations.withLock {
            if (!settingsUnreadable.value) return
            if (serviceRequested.value || gateway.phase.value != GatewayPhase.STOPPED) throw GatewayFailure(409, "请先停止本地服务。")
            withContext(NonCancellable) {
                try {
                    state.reloadFromStorage {
                        withContext(Dispatchers.IO) { if (reset) encrypted.reset() else encrypted.loadOrCreate() }
                    }
                } catch (error: Exception) {
                    val message = if (reset) "无法重置本地设置。" else settingsReadMessage(error)
                    storageProblem.value = message
                    logs.log("Storage", "$message ${error.javaClass.simpleName}", LogLevel.WARN)
                    throw GatewayFailure(500, message)
                }
                storageProblem.value = null
                settingsUnreadable.value = false
                if (reset) updateChecker.resetPreferences()
                cleanWebProfiles()
            }
        }
    }

    private fun settingsReadMessage(error: Throwable) =
        if (requiresSettingsRecovery(error)) "本地设置的加密密钥不可用。" else "无法读取本地设置。"

    private fun requiresSettingsRecovery(error: Throwable): Boolean = generateSequence(error) { it.cause }.take(8).any {
        it is SettingsKeyUnavailable || it is KeyPermanentlyInvalidatedException || it is UnrecoverableKeyException
    }

    private suspend fun cleanWebProfiles() {
        try {
            signers.cleanupProfiles()
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            logs.log("Session", "网页存储清理失败（${error.javaClass.simpleName}）。", LogLevel.WARN)
        }
    }

    suspend fun saveConfig(change: (GatewayConfig) -> GatewayConfig) {
        state.update { it.copy(config = change(it.config).normalized()) }
        scope.launch { captures.prune(); invocations.prune(); logs.prune() }
    }

    fun report(error: Throwable) {
        if (error is CancellationException) return
        val message = error.message ?: error.javaClass.simpleName
        issue.value = message
        logs.log("App", message, LogLevel.WARN)
    }

    suspend fun refresh(account: Account, reload: Boolean = true) {
        if (gateway.phase.value != GatewayPhase.RUNNING || state.snapshot.regionPause != null || account.id in refreshing.value) return
        refreshing.value += account.id
        try {
            if (reload) {
                try {
                    signers.refreshPage(account)
                } catch (error: GatewayFailure) {
                    if (error is com.gggateway.gateway.AuthRequiredFailure) {
                        state.updateAccount(account.id, account.revision) {
                            if (!signers.isEditing(account.id)) it.copy(loginRequired = true) else it
                        }
                    }
                    logs.log("Session", "[${account.label}] ${error.message}", LogLevel.WARN)
                    if (error.status == 401 || error is com.gggateway.gateway.AuthRequiredFailure ||
                        error is com.gggateway.gateway.VerificationRequiredFailure || error is com.gggateway.gateway.RegionPaused
                    ) {
                        return
                    }
                }
            }
            if (state.snapshot.regionPause == null) {
                client.refresh(account.id, allowDisabled = true)
            }
        } finally { refreshing.value -= account.id }
    }

    fun refreshAfterEdit(id: String) {
        if (state.snapshot.regionPause != null) return
        if (gateway.phase.value != GatewayPhase.RUNNING) {
            scope.launch {
                if (state.snapshot.regionPause != null) return@launch
                try {
                    client.probeTier(id)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    logs.log("Upstream", "登录后检测账号等级失败：${error.message ?: error.javaClass.simpleName}", LogLevel.WARN)
                }
            }
            return
        }
        scope.launch(Dispatchers.Main.immediate) {
            if (state.snapshot.regionPause != null) return@launch
            state.account(id)?.let {
                try { refresh(it) } catch (error: Exception) { report(error) }
            }
        }
    }

    private suspend fun pauseForRegion(message: String) {
        val wasPaused = state.snapshot.regionPause != null
        state.update { it.copy(regionPause = message) }
        client.cancelAllForRegion()
        signers.pauseForRegion(message)
        if (!wasPaused) {
            logs.log("Pool", "当前出口地区不受支持，已暂停上游调用", LogLevel.WARN)
        }
    }

    suspend fun resumeUpstream() {
        state.update { it.copy(regionPause = null) }
        logs.log("Pool", "已恢复上游调用")
        if (gateway.phase.value == GatewayPhase.RUNNING) scope.launch { client.refreshAll() }
    }

    private class RequestPower(context: Context) : StreamPower {
        private val power = context.getSystemService(PowerManager::class.java)
        private val wifi = context.getSystemService(WifiManager::class.java)
        private val guard = Any()
        private var clients = 0
        private var wake: PowerManager.WakeLock? = null
        private var wireless: WifiManager.WifiLock? = null

        override fun acquire(): AutoCloseable {
            synchronized(guard) {
                clients++
                runCatching {
                    val lock = wake ?: power?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "GGGateway:Request")?.apply {
                        setReferenceCounted(false)
                    }?.also { wake = it }
                    lock?.acquire(35 * 60_000L)
                }
                if (wireless?.isHeld != true) {
                    wireless = runCatching {
                        wifi?.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "GGGateway:Request")?.apply {
                            setReferenceCounted(false)
                            acquire()
                        }
                    }.getOrNull()
                }
            }
            val done = AtomicBoolean()
            return AutoCloseable {
                if (done.compareAndSet(false, true)) synchronized(guard) {
                    if (--clients == 0) {
                        runCatching { wake?.takeIf { it.isHeld }?.release() }
                        runCatching { wireless?.takeIf { it.isHeld }?.release() }
                        wake = null
                        wireless = null
                    }
                }
            }
        }
    }
}
