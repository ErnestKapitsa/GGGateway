package com.gggateway.desktop

import com.gggateway.gateway.GatewayPhase
import com.gggateway.gateway.GatewayState
import com.gggateway.gateway.LocalGateway
import com.gggateway.gateway.LogLevel
import com.gggateway.gateway.RuntimeLogStore
import kotlinx.serialization.json.JsonArray
import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketException
import java.util.concurrent.atomic.AtomicBoolean

class LanDiscoveryResponder(
    private val uiPort: Int,
    private val state: GatewayState,
    private val gateway: LocalGateway,
    private val logs: RuntimeLogStore,
    private val discoveryPort: Int = DISCOVERY_PORT,
) : Closeable {
    companion object {
        const val DISCOVERY_PORT = 18082
        const val PROBE_MAGIC = "GGGATEWAY_DISCOVER_V1"
        const val RESPONSE_MAGIC = "GGGATEWAY_PC_V1"
    }

    private val running = AtomicBoolean(false)
    @Volatile private var socket: DatagramSocket? = null
    private var worker: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        val sock = runCatching {
            DatagramSocket(discoveryPort, InetAddress.getByName("0.0.0.0")).apply {
                broadcast = true
            }
        }.getOrElse { err ->
            running.set(false)
            logs.log("Discovery", "UDP 局域网发现端口 $discoveryPort 监听失败：${err.message}", LogLevel.WARN)
            return
        }
        socket = sock
        worker = Thread({
            val buf = ByteArray(512)
            while (running.get() && !sock.isClosed) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    sock.receive(packet)
                    val msg = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim()
                    if (!msg.startsWith(PROBE_MAGIC)) continue
                    if (!state.snapshot.config.allowLan) continue

                    val replyBytes = buildResponsePayload().toByteArray(Charsets.UTF_8)
                    val reply = DatagramPacket(replyBytes, replyBytes.size, packet.address, packet.port)
                    sock.send(reply)
                } catch (_: SocketException) {
                    if (!running.get()) break
                } catch (err: Throwable) {
                    if (running.get()) {
                        logs.log("Discovery", "处理局域网发现请求异常：${err.message}", LogLevel.WARN)
                    }
                }
            }
        }, "gggateway-lan-discovery").apply {
            isDaemon = true
            start()
        }
        logs.log("Discovery", "局域网遥控发现服务已启动（UDP $discoveryPort）")
    }

    private fun buildResponsePayload(): String {
        val cfg = state.snapshot.config
        val apiPort = gateway.boundPort ?: cfg.port
        val hostName = runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("Windows PC")
        val endpoints = NetworkAddressClassifier.detectAll()
        val lanIps = endpoints.filter { it.group == "lan" }.mapNotNull { value(it.ip) }
        val hotspotIps = endpoints.filter { it.group == "hotspot" }.mapNotNull { value(it.ip) }
        val phase = gateway.phase.value
        val phaseLabel = when (phase) {
            GatewayPhase.RUNNING -> "运行中"
            GatewayPhase.STARTING -> "启动中"
            GatewayPhase.STOPPED -> "已停止"
        }
        return objectOf(
            "magic" to value(RESPONSE_MAGIC),
            "hostName" to value(hostName),
            "uiPort" to value(uiPort),
            "apiPort" to value(apiPort),
            "phase" to value(phase.name),
            "phaseLabel" to value(phaseLabel),
            "lanIps" to JsonArray(lanIps),
            "hotspotIps" to JsonArray(hotspotIps),
        ).toString()
    }

    override fun close() {
        running.set(false)
        runCatching { socket?.close() }
        socket = null
        worker = null
    }
}
