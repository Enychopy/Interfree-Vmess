
package com.interfree.vmess

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.VpnService
import android.net.ConnectivityManager
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import libXray.DialerController
import libXray.LibXray
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.concurrent.Executors

class InterfreeVpnService : VpnService() {

    private var vpnInterface: ParcelFileDescriptor? = null
    private val worker = Executors.newSingleThreadExecutor()
    private var activeDialerController: DialerController? = null

    @Volatile
    private var xrayStarted = false

    @Volatile
    private var dnsConfigured = false

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int
    ): Int {
        when (intent?.action) {
            ACTION_START -> {
                val profileJson = intent.getStringExtra(EXTRA_PROFILE_JSON).orEmpty()
                startInForeground()
                worker.execute {
                    startTunnel(profileJson)
                }
            }

            ACTION_STOP -> {
                worker.execute {
                    stopTunnel()
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun startInForeground() {
        val channelId = "interfree_vpn"

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                channelId,
                "INTERFREE VPN",
                NotificationManager.IMPORTANCE_LOW
            )
            getSystemService(NotificationManager::class.java)
                .createNotificationChannel(channel)
        }

        val notification: Notification =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, channelId)
                    .setContentTitle("INTERFREE VPN")
                    .setContentText("Servicio VPN en ejecución")
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setOngoing(true)
                    .build()
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
                    .setContentTitle("INTERFREE VPN")
                    .setContentText("Servicio VPN en ejecución")
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setOngoing(true)
                    .build()
            }

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SYSTEM_EXEMPTED
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun startTunnel(profileJson: String) {
        try {
            if (profileJson.isBlank()) {
                throw IllegalArgumentException("No se recibió un perfil VMess.")
            }
            val profile = VmessProfile.fromJson(profileJson)
            try {
                UUID.fromString(profile.uuid)
            } catch (_: Exception) {
                throw IllegalArgumentException("El UUID del perfil VMess no es válido.")
            }

            stopXrayIfNeeded()

            try {
                vpnInterface?.close()
            } catch (_: Exception) {
            }

            val connectivityManager = getSystemService(ConnectivityManager::class.java)
            val activeNetwork = connectivityManager.activeNetwork
                ?: throw IllegalStateException("Android no detectó una red física activa.")
            val linkProperties = connectivityManager.getLinkProperties(activeNetwork)
                ?: throw IllegalStateException("No se pudieron leer las propiedades de la red física.")
            val outboundInterface = linkProperties.interfaceName
                ?.takeIf { it.isNotBlank() && it != "tun0" }
                ?: throw IllegalStateException("No se pudo identificar la interfaz física de salida.")

            Log.i(TAG, "Interfaz física de salida detectada: $outboundInterface")

            val tun = Builder()
                .setSession("INTERFREE VPN")
                .setMtu(1500)
                .addAddress("172.19.0.2", 24)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("1.1.1.1")
                .addDnsServer("8.8.8.8")
                .establish()
                ?: throw IllegalStateException(
                    "Android no permitió crear la interfaz VPN"
                )

            vpnInterface = tun
            Log.i(TAG, "Android TUN establecido: fd=${tun.fd}, mtu=1500, IPv4=172.19.0.2/24")

            activeDialerController = object : DialerController {
                override fun protectFd(fd: Long): Boolean {
                    val protected = this@InterfreeVpnService.protect(fd.toInt())
                    Log.i(TAG, "ProtectFd: fd=$fd resultado=$protected")
                    return protected
                }
            }

            LibXray.touch()
            LibXray.registerDialerController(activeDialerController)
            LibXray.registerListenerController(activeDialerController)
            LibXray.setDNS(activeDialerController, "1.1.1.1:53")
            dnsConfigured = true
            Log.i(TAG, "Controladores libXray registrados; DNS del proceso configurado.")

            val xrayConfig = buildXrayConfig(profile, tun.fd, outboundInterface)
            Log.i(TAG, "Configuración Xray preparada: tunFd=${tun.fd}, outboundInterface=$outboundInterface, network=${profile.network}, tls=${profile.tls}, destino=${profile.address}:${profile.port}")

            val request = JSONObject()
                .put("apiVersion", 3)
                .put("method", "runXray")
                .put(
                    "payload",
                    JSONObject().put("xrayJson", xrayConfig.toString())
                )

            val responseText = LibXray.invoke(request.toString())
            val response = JSONObject(responseText)

            if (!response.optBoolean("success", false)) {
                val error = response.optString("error", "Xray falló al arrancar")
                Log.e(TAG, "runXray rechazado: $error")
                throw IllegalStateException("Xray no pudo iniciar: $error")
            }

            xrayStarted = true
            Log.i(TAG, "Xray inició correctamente; comienza prueba de salida.")

            broadcastState(
                "CONECTANDO",
                "Motor Xray iniciado. Comprobando salida a Internet..."
            )

            var isConnected = false
            var lastError = "Xray inició, pero la prueba de Internet no obtuvo respuesta."

            for (i in 1..4) {
                var connection: HttpURLConnection? = null
                try {
                    connection = URL("https://cp.cloudflare.com/generate_204")
                        .openConnection() as HttpURLConnection
                    connection.requestMethod = "GET"
                    connection.connectTimeout = 7000
                    connection.readTimeout = 7000
                    connection.instanceFollowRedirects = false
                    connection.useCaches = false

                    val statusCode = connection.responseCode
                    Log.i(TAG, "Prueba de salida intento $i: HTTP $statusCode")

                    if (statusCode == 204 || statusCode == 200) {
                        isConnected = true
                        break
                    }
                    lastError = "Xray inició, pero la prueba de Internet respondió HTTP $statusCode."
                } catch (e: Exception) {
                    Log.w(TAG, "Prueba de salida intento $i falló: ${e.javaClass.simpleName}")
                    lastError = when (e) {
                        is java.net.SocketTimeoutException ->
                            "Xray inició, pero agotó el tiempo la prueba de Internet."
                        else ->
                            "Xray inició, pero falló la prueba de Internet: ${e.javaClass.simpleName}."
                    }
                } finally {
                    connection?.disconnect()
                }

                if (!isConnected && i < 4) Thread.sleep(1500)
            }

            if (isConnected) {
                Log.i(TAG, "Salida a Internet verificada.")
                broadcastState(
                    "CONECTADO",
                    "Conexión VMess activa. Salida a Internet verificada."
                )
            } else {
                // No detener el túnel solo porque falle la comprobación DNS/HTTPS.
                // El fallo puede pertenecer a la prueba y no demuestra que Xray se haya detenido.
                Log.e(TAG, "Xray sigue iniciado; salida a Internet aún no verificada. $lastError")
                broadcastState(
                    "CONECTANDO",
                    "Xray sigue iniciado, pero no se pudo verificar Internet: $lastError. Prueba abrir una página; la conexión aún no está confirmada."
                )
            }

        } catch (e: Exception) {
            stopTunnel()
            broadcastState(
                "DESCONECTADO",
                e.message ?: "Error desconocido"
            )
        }
    }

    private fun buildXrayConfig(profile: VmessProfile, tunFd: Int, outboundInterface: String): JSONObject {
        val vmessUser = JSONObject().put("id", profile.uuid).put("alterId", profile.alterId).put("security", profile.security)
        val vmessSettings = JSONObject().put("vnext", JSONArray().put(JSONObject()
            .put("address", profile.address).put("port", profile.port).put("users", JSONArray().put(vmessUser))))
        val streamSettings = JSONObject().put("network", profile.network).put("security", if (profile.tls) "tls" else "none")
        if (profile.tls) {
            val tlsSettings = JSONObject()
                .put("serverName", profile.serverName.ifBlank { profile.host.ifBlank { profile.address } })
                .put("fingerprint", profile.fingerprint).put("allowInsecure", false)
            if (profile.alpn.isNotBlank()) {
                val alpnValues = JSONArray()
                profile.alpn.split(",").map { it.trim() }.filter { it.isNotEmpty() }.forEach { alpnValues.put(it) }
                if (alpnValues.length() > 0) tlsSettings.put("alpn", alpnValues)
            }
            streamSettings.put("tlsSettings", tlsSettings)
        }
        if (profile.network == "ws") {
            val headers = JSONObject()
            if (profile.host.isNotBlank()) headers.put("Host", profile.host)
            val wsSettings = JSONObject().put("path", profile.path)
            if (headers.length() > 0) wsSettings.put("headers", headers)
            streamSettings.put("wsSettings", wsSettings)
        }
        val tunSettings = JSONObject()
            .put("name", "tun0")
            .put("mtu", 1500)
            .put("autoOutboundsInterface", outboundInterface)
        val inbound = JSONObject().put("tag", "tun-in").put("port", 0).put("protocol", "tun")
            .put("settings", tunSettings)
        val outboundProxy = JSONObject().put("tag", "proxy").put("protocol", "vmess")
            .put("settings", vmessSettings).put("streamSettings", streamSettings)
        val outboundDirect = JSONObject().put("tag", "direct").put("protocol", "freedom")
        val routing = JSONObject().put("domainStrategy", "AsIs").put("rules", JSONArray()
            .put(JSONObject().put("type", "field").put("port", "53").put("network", "udp,tcp").put("outboundTag", "proxy"))
            .put(JSONObject().put("type", "field").put("outboundTag", "proxy").put("network", "tcp,udp")))
        val dns = JSONObject().put("servers", JSONArray().put("1.1.1.1").put("8.8.8.8")).put("queryStrategy", "UseIP")
        val env = JSONObject().put("xray.tun.fd", tunFd.toString())
        return JSONObject().put("env", env).put("log", JSONObject().put("loglevel", "info"))
            .put("dns", dns).put("inbounds", JSONArray().put(inbound))
            .put("outbounds", JSONArray().put(outboundProxy).put(outboundDirect)).put("routing", routing)
    }

    private fun stopXrayIfNeeded() {
        if (xrayStarted) {
            try {
                val request = JSONObject()
                    .put("apiVersion", 3)
                    .put("method", "stopXray")
                    .put("payload", JSONObject())

                LibXray.invoke(request.toString())

            } catch (_: Exception) {
            } finally {
                xrayStarted = false
            }
        }

        if (dnsConfigured) {
            try {
                LibXray.resetDNS()
            } catch (_: Exception) {
            }

            dnsConfigured = false
        }
    }

    private fun stopTunnel() {
        stopXrayIfNeeded()

        try {
            vpnInterface?.close()
        } catch (_: Exception) {
        }

        vpnInterface = null
        activeDialerController = null

        stopForegroundCompat()
        stopSelf()
    }

    private fun broadcastState(
        state: String,
        message: String
    ) {
        sendBroadcast(
            Intent(ACTION_STATUS)
                .setPackage(packageName)
                .putExtra(EXTRA_STATE, state)
                .putExtra(EXTRA_MESSAGE, message)
        )
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    override fun onDestroy() {
        stopTunnel()
        worker.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START =
            "com.interfree.vmess.START"

        const val ACTION_STOP =
            "com.interfree.vmess.STOP"

        const val ACTION_STATUS =
            "com.interfree.vmess.STATUS"

        const val EXTRA_UUID = "uuid"
        const val EXTRA_PROFILE_JSON = "profile_json"
        const val EXTRA_STATE = "state"
        const val EXTRA_MESSAGE = "message"

        private const val TAG = "INTERFREE_VPN"
        private const val NOTIFICATION_ID = 4107

        private const val SERVER_ADDRESS =
            "103.232.95.108"

        private const val TLS_SNI =
            "www.googletagmanager.com"

        private const val WS_HOST =
            "interfree-vpn.duckdns.org"
    }
}
