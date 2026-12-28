package com.turnerspost.tv

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.turnerspost.shared.FlatJson
import com.turnerspost.shared.TvDisplayPayload
import com.turnerspost.shared.TvProtocol
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicReference

class TvBridgeService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var udpSocket: DatagramSocket? = null
    private var tcpServer: ServerSocket? = null
    private var nsdManager: NsdManager? = null
    private var nsdListener: NsdManager.RegistrationListener? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private val activeClientSocket = AtomicReference<Socket?>(null)

    override fun onCreate() {
        super.onCreate()
        startAsForegroundCompat()
        acquireWifiLocks()
        registerNsd()
        startUdpDiscoveryResponder()
        startTcpServer()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Re-confirm foreground status on repeated startForegroundService calls (Fire OS 7 / Android 9 safety)
        startAsForegroundCompat()
        return START_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
        runCatching { activeClientSocket.getAndSet(null)?.close() }
        runCatching { udpSocket?.close() }
        runCatching { tcpServer?.close() }
        runCatching { nsdListener?.let { nsdManager?.unregisterService(it) } }
        releaseWifiLocks()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startAsForegroundCompat() {
        val channelId = "turners_post_tv_bridge"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.createNotificationChannel(
                NotificationChannel(channelId, "Turner's Post TV Link", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val notif = NotificationCompat.Builder(this, channelId)
            .setContentTitle("Turner's Post TV")
            .setContentText("Ready for automatic handshake with Brian's phone")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                1001,
                notif,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            )
        } else {
            startForeground(1001, notif)
        }
    }

    private fun acquireWifiLocks() {
        runCatching {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            if (wm != null) {
                @Suppress("DEPRECATION")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "TurnersPost:TvWifi").apply {
                    setReferenceCounted(false)
                    acquire()
                }
                multicastLock = wm.createMulticastLock("TurnersPost:TvMulticast").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }
        }
    }

    private fun releaseWifiLocks() {
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        runCatching { if (multicastLock?.isHeld == true) multicastLock?.release() }
        wifiLock = null
        multicastLock = null
    }

    private fun registerNsd() {
        try {
            val info = NsdServiceInfo().apply {
                serviceName = TvProtocol.NSD_SERVICE_NAME
                serviceType = TvProtocol.NSD_SERVICE_TYPE
                port = TvProtocol.TCP_CONTROL_PORT
            }
            val listener = object : NsdManager.RegistrationListener {
                override fun onServiceRegistered(serviceInfo: NsdServiceInfo?) {}
                override fun onRegistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {}
                override fun onServiceUnregistered(serviceInfo: NsdServiceInfo?) {}
                override fun onUnregistrationFailed(serviceInfo: NsdServiceInfo?, errorCode: Int) {}
            }
            nsdListener = listener
            nsdManager = (getSystemService(Context.NSD_SERVICE) as? NsdManager)?.also {
                it.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "NSD registration note: ${t.message}")
        }
    }

    private fun startUdpDiscoveryResponder() {
        scope.launch {
            while (isActive) {
                try {
                    val sock = DatagramSocket(null).apply {
                        reuseAddress = true
                        bind(InetSocketAddress(TvProtocol.UDP_DISCOVERY_PORT))
                    }
                    udpSocket = sock
                    val buf = ByteArray(512)
                    while (isActive) {
                        val packet = DatagramPacket(buf, buf.size)
                        sock.receive(packet)
                        val msg = String(packet.data, 0, packet.length).trim()
                        if (msg == "${TvProtocol.UDP_DISCOVER_PREFIX}${TvProtocol.SHARED_SECRET}") {
                            val replyBytes = "${TvProtocol.UDP_HERE_PREFIX}${TvProtocol.SHARED_SECRET}|${TvProtocol.TCP_CONTROL_PORT}".toByteArray()
                            sock.send(DatagramPacket(replyBytes, replyBytes.size, packet.address, packet.port))
                        }
                    }
                } catch (t: Throwable) {
                    Log.d(TAG, "UDP responder restart: ${t.message}")
                    delay(1500L)
                } finally {
                    runCatching { udpSocket?.close() }
                }
            }
        }
    }

    private fun startTcpServer() {
        scope.launch {
            while (isActive) {
                try {
                    val server = ServerSocket().apply {
                        reuseAddress = true
                        bind(InetSocketAddress(TvProtocol.TCP_CONTROL_PORT))
                    }
                    tcpServer = server
                    while (isActive) {
                        val client = server.accept()
                        runCatching { activeClientSocket.getAndSet(client)?.close() }
                        launch { handlePhoneClient(client) }
                    }
                } catch (t: Throwable) {
                    Log.d(TAG, "TCP server restart: ${t.message}")
                    delay(1500L)
                } finally {
                    runCatching { tcpServer?.close() }
                }
            }
        }
    }

    private suspend fun handlePhoneClient(client: Socket) {
        try {
            client.soTimeout = TvProtocol.SOCKET_READ_TIMEOUT_MS * 2
            client.tcpNoDelay = true
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
            val writer = BufferedWriter(OutputStreamWriter(client.getOutputStream(), Charsets.UTF_8))

            fun sendAck(type: String) {
                writer.write("{\"type\":\"$type\"}")
                writer.newLine()
                writer.flush()
            }

            val authLine = reader.readLine() ?: return
            val authFields = FlatJson.parse(authLine)
            if (authFields["type"] != TvProtocol.TYPE_AUTH || authFields["secret"] != TvProtocol.SHARED_SECRET) {
                Log.w(TAG, "Rejected unauthorized LAN client")
                return
            }

            sendAck(TvProtocol.TYPE_AUTH_OK)
            connectedFlow.value = true

            while (true) {
                val line = reader.readLine() ?: break
                val fields = FlatJson.parse(line)
                if (fields["secret"] != TvProtocol.SHARED_SECRET) continue

                when (fields["type"]) {
                    TvProtocol.TYPE_PING -> {
                        sendAck(TvProtocol.TYPE_PONG)
                    }
                    TvProtocol.TYPE_DISPLAY -> {
                        val payload = TvDisplayPayload.fromJsonLine(line) ?: continue
                        payloadFlow.value = payload
                        bringTeleprompterToFront()
                        sendAck(TvProtocol.TYPE_PONG)
                    }
                    TvProtocol.TYPE_HIDE -> {
                        payloadFlow.value = null
                        hideEvents.tryEmit(Unit)
                        sendAck(TvProtocol.TYPE_PONG)
                    }
                }
            }
        } catch (_: Throwable) {
            // Client disconnected — Pixel silently auto-handshakes right back
        } finally {
            activeClientSocket.compareAndSet(client, null)
            runCatching { client.close() }
            if (activeClientSocket.get() == null) {
                connectedFlow.value = false
            }
        }
    }

    private fun bringTeleprompterToFront() {
        val intent = Intent(this, TvDisplayActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
            )
        }
        runCatching { startActivity(intent) }
    }

    companion object {
        private const val TAG = "TvBridgeService"
        val connectedFlow = MutableStateFlow(false)
        val payloadFlow = MutableStateFlow<TvDisplayPayload?>(null)
        val hideEvents = MutableSharedFlow<Unit>(replay = 0, extraBufferCapacity = 4)
    }
}
