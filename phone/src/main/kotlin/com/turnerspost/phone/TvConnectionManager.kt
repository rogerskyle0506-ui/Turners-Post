package com.turnerspost.phone

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.util.Log
import com.turnerspost.shared.TvDisplayPayload
import com.turnerspost.shared.TvProtocol
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

object TvConnectionManager {

    private const val TAG = "TvConnectionManager"

    private lateinit var appContext: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val isConnectedFlag = AtomicBoolean(false)
    private val nsdResolveBusy = AtomicBoolean(false)
    private val discoveredHost = AtomicReference<String?>(null)
    private val lastActivePayload = AtomicReference<String?>(null)

    private val outboundQueue = Channel<String>(capacity = Channel.CONFLATED)

    @Volatile
    private var socket: Socket? = null
    @Volatile
    private var writer: BufferedWriter? = null

    fun init(context: Context) {
        if (::appContext.isInitialized) return
        appContext = context.applicationContext
        registerWifiCallback()
        startNsdDiscovery()
        startPersistentConnectionLoop()
    }

    fun isConnected(): Boolean = isConnectedFlag.get()
    fun currentTvIp(): String = discoveredHost.get() ?: "Searching..."

    fun showOnTv(payload: TvDisplayPayload) {
        val line = payload.toJsonLine()
        lastActivePayload.set(line)
        outboundQueue.trySend(line)
    }

    fun hideTv() {
        lastActivePayload.set(null)
        outboundQueue.trySend(TvProtocol.controlFrame(TvProtocol.TYPE_HIDE))
    }

    private fun registerWifiCallback() {
        try {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(request, object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    Log.i(TAG, "Home Wi-Fi available — refreshing Firestick auto-handshake")
                    closeQuietly()
                }
                override fun onLost(network: Network) {
                    closeQuietly()
                }
            })
        } catch (t: Throwable) {
            Log.w(TAG, "Wi-Fi callback note: ${t.message}")
        }
    }

    private fun startNsdDiscovery() {
        try {
            val nsd = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
            nsd.discoverServices(
                TvProtocol.NSD_SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                object : NsdManager.DiscoveryListener {
                    override fun onDiscoveryStarted(regType: String?) {}
                    override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                        if (!serviceInfo.serviceName.contains(TvProtocol.NSD_SERVICE_NAME, ignoreCase = true)) return
                        if (!nsdResolveBusy.compareAndSet(false, true)) return
                        runCatching {
                            @Suppress("DEPRECATION")
                            nsd.resolveService(serviceInfo, object : NsdManager.ResolveListener {
                                override fun onResolveFailed(info: NsdServiceInfo?, errorCode: Int) {
                                    nsdResolveBusy.set(false)
                                }
                                override fun onServiceResolved(info: NsdServiceInfo) {
                                    nsdResolveBusy.set(false)
                                    @Suppress("DEPRECATION")
                                    val hostAddr = info.host?.hostAddress
                                    if (hostAddr != null && isStrictlyLocalIp(hostAddr)) {
                                        discoveredHost.set(hostAddr)
                                        Log.i(TAG, "NSD resolved Firestick at $hostAddr")
                                    }
                                }
                            })
                        }.onFailure {
                            nsdResolveBusy.set(false)
                        }
                    }
                    override fun onServiceLost(serviceInfo: NsdServiceInfo?) {}
                    override fun onDiscoveryStopped(serviceType: String?) {}
                    override fun onStartDiscoveryFailed(serviceType: String?, errorCode: Int) {}
                    override fun onStopDiscoveryFailed(serviceType: String?, errorCode: Int) {}
                }
            )
        } catch (t: Throwable) {
            Log.w(TAG, "NSD discovery note: ${t.message}")
        }
    }

    private fun startPersistentConnectionLoop() {
        scope.launch {
            while (isActive) {
                try {
                    val host = discoveredHost.get() ?: probeFirestickViaUdp()
                    if (host == null || !isStrictlyLocalIp(host)) {
                        delay(1800L)
                        continue
                    }

                    connectAndRunSession(host)
                } catch (t: Throwable) {
                    Log.d(TAG, "TV link dropped (${t.message}) — re-handshaking silently...")
                } finally {
                    closeQuietly()
                }

                discoveredHost.set(null)
                delay(1000L)
            }
        }
    }

    private fun probeFirestickViaUdp(): String? {
        val wifi = appContext.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val lock = runCatching {
            wifi?.createMulticastLock("TurnersPostProbe")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        }.getOrNull()
        var udp: DatagramSocket? = null
        return try {
            udp = DatagramSocket().apply {
                broadcast = true
                soTimeout = 1200
            }
            val payload = "${TvProtocol.UDP_DISCOVER_PREFIX}${TvProtocol.SHARED_SECRET}".toByteArray()
            val broadcastAddr = computeBroadcastAddress() ?: InetAddress.getByName("255.255.255.255")
            udp.send(DatagramPacket(payload, payload.size, broadcastAddr, TvProtocol.UDP_DISCOVERY_PORT))

            val recvBuf = ByteArray(512)
            val reply = DatagramPacket(recvBuf, recvBuf.size)
            udp.receive(reply)
            val msg = String(reply.data, 0, reply.length).trim()
            val senderIp = reply.address.hostAddress
            if (msg.startsWith("${TvProtocol.UDP_HERE_PREFIX}${TvProtocol.SHARED_SECRET}") &&
                senderIp != null && isStrictlyLocalIp(senderIp)
            ) {
                discoveredHost.set(senderIp)
                Log.i(TAG, "UDP auto-handshake found Firestick at $senderIp")
                senderIp
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { udp?.close() }
            runCatching { if (lock?.isHeld == true) lock.release() }
        }
    }

    private suspend fun connectAndRunSession(host: String) = coroutineScope {
        val sock = Socket()
        sock.connect(InetSocketAddress(host, TvProtocol.TCP_CONTROL_PORT), 2000)
        sock.soTimeout = TvProtocol.SOCKET_READ_TIMEOUT_MS
        sock.tcpNoDelay = true
        socket = sock

        val out = BufferedWriter(OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8))
        val inp = BufferedReader(InputStreamReader(sock.getInputStream(), Charsets.UTF_8))
        writer = out

        val writeLock = Any()
        fun sendLine(line: String) {
            synchronized(writeLock) {
                out.write(line)
                out.newLine()
                out.flush()
            }
        }

        sendLine(TvProtocol.controlFrame(TvProtocol.TYPE_AUTH))

        val authResp = inp.readLine() ?: throw IllegalStateException("No auth response")
        if (!authResp.contains(TvProtocol.TYPE_AUTH_OK)) {
            throw SecurityException("TV handshake rejected")
        }

        isConnectedFlag.set(true)
        Log.i(TAG, "Firestick handshake locked on $host")

        lastActivePayload.get()?.let { activeFrame ->
            sendLine(activeFrame)
        }

        val heartbeatJob = launch {
            while (isActive && isConnectedFlag.get()) {
                delay(TvProtocol.HEARTBEAT_INTERVAL_MS)
                sendLine(TvProtocol.controlFrame(TvProtocol.TYPE_PING))
            }
        }

        val senderJob = launch {
            while (isActive && isConnectedFlag.get()) {
                val frame = outboundQueue.receive()
                sendLine(frame)
            }
        }

        try {
            while (isActive && isConnectedFlag.get()) {
                val line = inp.readLine() ?: break
                if (line.contains(TvProtocol.TYPE_PONG)) {
                    // Heartbeat / frame ACK healthy
                }
            }
        } finally {
            heartbeatJob.cancel()
            senderJob.cancel()
        }
    }

    private fun closeQuietly() {
        isConnectedFlag.set(false)
        runCatching { writer?.close() }
        runCatching { socket?.close() }
        writer = null
        socket = null
    }

    private fun computeBroadcastAddress(): InetAddress? {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (iface.isLoopback || !iface.isUp) continue
                for (addr in iface.interfaceAddresses) {
                    val bcast = addr.broadcast
                    if (bcast != null && addr.address is Inet4Address) {
                        return bcast
                    }
                }
            }
            null
        } catch (_: Throwable) {
            null
        }
    }

    private fun isStrictlyLocalIp(ip: String): Boolean {
        return try {
            val addr = InetAddress.getByName(ip)
            addr.isSiteLocalAddress || addr.isLinkLocalAddress
        } catch (_: Throwable) {
            false
        }
    }
}
