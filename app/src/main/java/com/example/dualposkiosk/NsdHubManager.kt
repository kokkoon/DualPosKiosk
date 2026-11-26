package com.example.dualposkiosk

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.net.InetAddress

/**
 * Manages zero-configuration local network discovery (mDNS / DNS-SD via Android NsdManager).
 * - Hub Device: Registers "_dualposhub._tcp" service on port 8080.
 * - Client Devices: Discovers "_dualposhub._tcp" to find the Master Hub IP automatically.
 */
class NsdHubManager(private val context: Context) {

    private val TAG = "NsdHubManager"
    private val SERVICE_TYPE = "_dualposhub._tcp."
    private val SERVICE_NAME = "DualPosHub"

    private val nsdManager: NsdManager =
        context.getSystemService(Context.NSD_SERVICE) as NsdManager

    private var registrationListener: NsdManager.RegistrationListener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    @Volatile
    var isRegistered = false
        private set

    @Volatile
    var isDiscovering = false
        private set

    @Volatile
    var discoveredHubIp: String? = null
        private set

    @Volatile
    var discoveredHubPort: Int = 8080
        private set

    /**
     * Registers this device as the In-Store Master Hub on the local network.
     */
    fun registerHubService(port: Int = 8080, onRegistered: (Boolean) -> Unit = {}) {
        if (isRegistered) {
            onRegistered(true)
            return
        }

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = SERVICE_NAME
            serviceType = SERVICE_TYPE
            this.port = port
        }

        registrationListener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "Hub service registered successfully: ${info.serviceName}")
                isRegistered = true
                Handler(Looper.getMainLooper()).post { onRegistered(true) }
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "Hub registration failed: code $errorCode")
                isRegistered = false
                Handler(Looper.getMainLooper()).post { onRegistered(false) }
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                Log.i(TAG, "Hub service unregistered")
                isRegistered = false
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "Hub unregistration failed: code $errorCode")
            }
        }

        try {
            nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, registrationListener)
        } catch (e: Exception) {
            Log.e(TAG, "Error starting registration: ${e.message}")
            onRegistered(false)
        }
    }

    /**
     * Unregisters the Hub advertisement.
     */
    fun unregisterHubService() {
        if (isRegistered && registrationListener != null) {
            try {
                nsdManager.unregisterService(registrationListener)
            } catch (e: Exception) {
                Log.w(TAG, "Error unregistering: ${e.message}")
            } finally {
                isRegistered = false
                registrationListener = null
            }
        }
    }

    /**
     * Client mode: Discovers active Hub on the local network.
     */
    fun discoverHub(timeoutMs: Long = 5000, onFound: (ip: String, port: Int) -> Unit, onNotFound: () -> Unit = {}) {
        if (isDiscovering) {
            stopDiscovery()
        }

        var resolved = false
        val timeoutHandler = Handler(Looper.getMainLooper())
        val timeoutRunnable = Runnable {
            if (!resolved) {
                stopDiscovery()
                onNotFound()
            }
        }

        discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                Log.i(TAG, "Service discovery started")
                isDiscovering = true
            }

            override fun onServiceFound(service: NsdServiceInfo) {
                Log.d(TAG, "Service found: ${service.serviceName}, type=${service.serviceType}")
                if (service.serviceType.contains("dualposhub", ignoreCase = true)) {
                    try {
                        nsdManager.resolveService(service, object : NsdManager.ResolveListener {
                            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                                Log.e(TAG, "Resolve failed: code $errorCode")
                            }

                            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                                val host: InetAddress = serviceInfo.host
                                val ip = host.hostAddress ?: ""
                                val port = serviceInfo.port
                                Log.i(TAG, "Hub Resolved: $ip:$port")
                                if (ip.isNotEmpty() && !ip.startsWith("127.")) {
                                    resolved = true
                                    discoveredHubIp = ip
                                    discoveredHubPort = port
                                    timeoutHandler.removeCallbacks(timeoutRunnable)
                                    stopDiscovery()
                                    Handler(Looper.getMainLooper()).post {
                                        onFound(ip, port)
                                    }
                                }
                            }
                        })
                    } catch (e: Exception) {
                        Log.e(TAG, "Resolve exception: ${e.message}")
                    }
                }
            }

            override fun onServiceLost(service: NsdServiceInfo) {
                Log.w(TAG, "Service lost: ${service.serviceName}")
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.i(TAG, "Discovery stopped")
                isDiscovering = false
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "Discovery start failed: code $errorCode")
                isDiscovering = false
                timeoutHandler.removeCallbacks(timeoutRunnable)
                Handler(Looper.getMainLooper()).post { onNotFound() }
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.e(TAG, "Discovery stop failed: code $errorCode")
            }
        }

        timeoutHandler.postDelayed(timeoutRunnable, timeoutMs)

        try {
            nsdManager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        } catch (e: Exception) {
            Log.e(TAG, "Error initiating discovery: ${e.message}")
            timeoutHandler.removeCallbacks(timeoutRunnable)
            onNotFound()
        }
    }

    fun stopDiscovery() {
        if (isDiscovering && discoveryListener != null) {
            try {
                nsdManager.stopServiceDiscovery(discoveryListener)
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping discovery: ${e.message}")
            } finally {
                isDiscovering = false
                discoveryListener = null
            }
        }
    }
}
