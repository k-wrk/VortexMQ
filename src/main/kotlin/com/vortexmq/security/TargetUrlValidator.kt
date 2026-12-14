// SPDX-License-Identifier: Apache-2.0
package com.vortexmq.security

import com.vortexmq.config.VortexConfig
import com.vortexmq.domain.model.DomainValidationException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.URI

/**
 * Validates outbound HTTP target URLs (tasks and DLQ webhooks) to protect against SSRF.
 *
 * Enforces scheme restrictions, optional host allowlists, and blocks loopback, RFC1918,
 * link-local (cloud metadata `169.254.169.254`), CGNAT, and IPv6 ULA targets unless
 * explicitly allowed via `VORTEXMQ_ALLOW_PRIVATE_TARGETS=true`.
 */
class TargetUrlValidator(
    private val allowPrivateTargets: Boolean = false,
    private val requireHttpsTargets: Boolean = false,
    private val allowedTargetHosts: Set<String> = emptySet(),
    private val dnsResolver: (String) -> Array<InetAddress> = { InetAddress.getAllByName(it) }
) {
    constructor(config: VortexConfig) : this(
        allowPrivateTargets = config.allowPrivateTargets,
        requireHttpsTargets = config.requireHttpsTargets,
        allowedTargetHosts = config.allowedTargetHosts
    )

    fun validate(rawUrl: String, fieldName: String = "targetUrl") {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) {
            throw DomainValidationException("$fieldName cannot be blank.")
        }

        val uri = try {
            URI(trimmed)
        } catch (e: Exception) {
            throw DomainValidationException("Invalid $fieldName '$trimmed': ${e.message}")
        }

        val scheme = uri.scheme?.lowercase()
        val allowedSchemes = if (requireHttpsTargets) setOf("https") else setOf("http", "https")
        if (scheme == null || scheme !in allowedSchemes) {
            throw DomainValidationException(
                "Invalid scheme '${scheme ?: "none"}' for $fieldName. Allowed: ${allowedSchemes.joinToString(", ")}."
            )
        }

        val host = uri.host?.lowercase()?.trimEnd('.')
            ?: throw DomainValidationException("$fieldName must include a valid host.")

        if (allowedTargetHosts.isNotEmpty() && !isHostAllowed(host)) {
            throw DomainValidationException(
                "Target host '$host' is not in VORTEXMQ_ALLOWED_TARGET_HOSTS."
            )
        }

        if (!allowPrivateTargets) {
            resolveAndValidateAddresses(host)
        }
    }

    /**
     * Resolves and validates every IP address for [rawHost] at connection time (used by OkHttp Dns
     * to prevent DNS rebinding / TOCTOU SSRF attacks).
     */
    fun resolveAndValidateAddresses(rawHost: String): List<InetAddress> {
        val host = rawHost.trim().lowercase().trimEnd('.')
        if (allowedTargetHosts.isNotEmpty() && !isHostAllowed(host)) {
            throw DomainValidationException(
                "Target host '$host' is not in VORTEXMQ_ALLOWED_TARGET_HOSTS."
            )
        }
        val addresses = try {
            dnsResolver(host)
        } catch (e: Exception) {
            throw DomainValidationException("Unable to resolve target host '$host': ${e.message}")
        }
        if (addresses.isEmpty()) {
            throw DomainValidationException("Target host '$host' did not resolve to any IP address.")
        }
        if (!allowPrivateTargets) {
            for (addr in addresses) {
                if (isBlockedAddress(addr)) {
                    throw DomainValidationException(
                        "Target host '$host' resolves to a blocked private/internal IP address (${addr.hostAddress}). " +
                            "Set VORTEXMQ_ALLOW_PRIVATE_TARGETS=true only for trusted private networks."
                    )
                }
            }
        }
        return addresses.toList()
    }

    private fun isHostAllowed(host: String): Boolean {
        return allowedTargetHosts.any { pattern ->
            if (pattern.startsWith("*.")) {
                val suffix = pattern.removePrefix("*")
                host.endsWith(suffix) && host.length > suffix.length
            } else {
                host == pattern
            }
        }
    }

    companion object {
        fun isBlockedAddress(address: InetAddress): Boolean {
            if (address.isAnyLocalAddress ||
                address.isLoopbackAddress ||
                address.isLinkLocalAddress ||
                address.isSiteLocalAddress ||
                address.isMulticastAddress
            ) {
                return true
            }

            if (address is Inet4Address) {
                val b = address.address
                val first = b[0].toInt() and 0xFF
                val second = b[1].toInt() and 0xFF
                // 0.0.0.0/8 ("this network")
                if (first == 0) return true
                // 100.64.0.0/10 (Carrier-Grade NAT / Shared Address Space)
                if (first == 100 && second in 64..127) return true
                // 169.254.0.0/16 (Link-local / AWS & GCP Instance Metadata)
                if (first == 169 && second == 254) return true
                // 192.0.0.0/24 & 198.18.0.0/15 (IETF / Benchmark)
                if (first == 198 && (second == 18 || second == 19)) return true
            }

            if (address is Inet6Address) {
                val b = address.address
                val first = b[0].toInt() and 0xFF
                // fc00::/7 (Unique Local Addresses)
                if ((first and 0xFE) == 0xFC) return true
            }

            return false
        }
    }
}
