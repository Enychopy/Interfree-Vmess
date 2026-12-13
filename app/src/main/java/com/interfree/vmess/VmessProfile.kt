package com.interfree.vmess

import android.util.Base64
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Parsed VMess share profile. Secrets are kept in memory and are not logged.
 */
data class VmessProfile(
    val name: String,
    val address: String,
    val port: Int,
    val uuid: String,
    val alterId: Int,
    val security: String,
    val network: String,
    val headerType: String,
    val host: String,
    val path: String,
    val tls: Boolean,
    val serverName: String,
    val fingerprint: String,
    val alpn: String
) {
    fun toJson(): String = JSONObject()
        .put("name", name)
        .put("address", address)
        .put("port", port)
        .put("uuid", uuid)
        .put("alterId", alterId)
        .put("security", security)
        .put("network", network)
        .put("headerType", headerType)
        .put("host", host)
        .put("path", path)
        .put("tls", tls)
        .put("serverName", serverName)
        .put("fingerprint", fingerprint)
        .put("alpn", alpn)
        .toString()

    companion object {
        fun fromJson(value: String): VmessProfile {
            val json = JSONObject(value)
            return VmessProfile(
                name = json.optString("name", "Servidor VMess"),
                address = json.getString("address"),
                port = json.getInt("port"),
                uuid = json.getString("uuid"),
                alterId = json.optInt("alterId", 0),
                security = json.optString("security", "auto"),
                network = json.optString("network", "tcp"),
                headerType = json.optString("headerType", "none"),
                host = json.optString("host", ""),
                path = json.optString("path", "/"),
                tls = json.optBoolean("tls", false),
                serverName = json.optString("serverName", ""),
                fingerprint = json.optString("fingerprint", "chrome"),
                alpn = json.optString("alpn", "")
            )
        }

        fun parseShareLink(link: String): VmessProfile {
            val normalized = link.trim()
            require(normalized.startsWith("vmess://", ignoreCase = true)) {
                "El enlace debe comenzar con vmess://"
            }

            val encoded = normalized.substringAfter("://").substringBefore('#').trim()
            require(encoded.isNotEmpty()) { "El enlace VMess está vacío." }

            val decoded = decodeBase64(encoded)
            val json = JSONObject(decoded)

            val address = json.optString("add").trim()
            val port = json.optString("port").toIntOrNull()
                ?: throw IllegalArgumentException("El puerto del perfil VMess no es válido.")
            val uuid = json.optString("id").trim()
            val alterId = json.optString("aid", "0").toIntOrNull() ?: 0
            val network = json.optString("net", "tcp").trim().lowercase()
            val tlsValue = json.optString("tls").trim().lowercase()

            require(address.isNotBlank()) { "El perfil no contiene la dirección del servidor." }
            require(port in 1..65535) { "El puerto debe estar entre 1 y 65535." }
            try {
                UUID.fromString(uuid)
            } catch (_: Exception) {
                throw IllegalArgumentException("El UUID del perfil VMess no es válido.")
            }
            require(alterId >= 0) { "El alterId no puede ser negativo." }
            require(network in setOf("tcp", "ws")) {
                "Transporte VMess no compatible todavía: $network"
            }

            return VmessProfile(
                name = json.optString("ps", "Servidor VMess").ifBlank { "Servidor VMess" },
                address = address,
                port = port,
                uuid = uuid,
                alterId = alterId,
                security = json.optString("scy", "auto").ifBlank { "auto" },
                network = network,
                headerType = json.optString("type", "none").ifBlank { "none" },
                host = json.optString("host").trim(),
                path = json.optString("path", "/").ifBlank { "/" },
                tls = tlsValue == "tls" || tlsValue == "true",
                serverName = json.optString("sni").trim().ifBlank {
                    json.optString("host").trim()
                },
                fingerprint = json.optString("fp", "chrome").ifBlank { "chrome" },
                alpn = json.optString("alpn").trim()
            )
        }

        private fun decodeBase64(value: String): String {
            val compact = value.filterNot { it.isWhitespace() }
            val padded = compact + "=".repeat((4 - compact.length % 4) % 4)
            val flags = Base64.DEFAULT
            val decoded = try {
                Base64.decode(padded, flags)
            } catch (_: IllegalArgumentException) {
                Base64.decode(padded, Base64.URL_SAFE or Base64.NO_WRAP)
            }
            return String(decoded, StandardCharsets.UTF_8).also {
                require(it.startsWith("{") && it.endsWith("}")) {
                    "El contenido del enlace no es un perfil VMess JSON válido."
                }
            }
        }
    }
}
