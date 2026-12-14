package com.vortexmq.domain.policy

import java.security.MessageDigest
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Implementa assinatura criptográfica **HMAC-SHA256** para disparos HTTP Push (padrão Zero-Trust Webhook Signing).
 *
 * ### Por que isso é essencial na arquitetura?
 * Como o worker de destino expõe um endpoint HTTP para receber as tasks via Push, ele precisa garantir:
 * 1. **Autenticidade:** A requisição realmente partiu do VortexMQ (que conhece o `hmacSecret` da fila).
 * 2. **Integridade:** O payload (`body`) não foi adulterado em trânsito.
 * 3. **Proteção Anti-Replay:** O timestamp (`t=...`) está assinado junto com o payload; se um atacante
 *    interceptar a requisição e tentar reenviá-la minutos depois, o worker rejeita por *clock skew*.
 *
 * Formato do header `X-VortexMQ-Signature`:
 * ```
 * t={timestampMs},v1={hmacSha256Hex(secret, "{timestampMs}.{taskId}.{body}")}
 * ```
 */
object HmacSigner {

    private const val ALGORITHM = "HmacSHA256"

    fun computeSignatureHex(
        secret: String,
        timestampMs: Long,
        taskId: String,
        body: String?
    ): String {
        val canonicalPayload = "$timestampMs.$taskId.${body ?: ""}"
        val mac = Mac.getInstance(ALGORITHM)
        val keySpec = SecretKeySpec(secret.toByteArray(Charsets.UTF_8), ALGORITHM)
        mac.init(keySpec)
        val rawHmac = mac.doFinal(canonicalPayload.toByteArray(Charsets.UTF_8))
        return rawHmac.joinToString("") { "%02x".format(it) }
    }

    fun buildSignatureHeader(
        secret: String,
        timestampMs: Long,
        taskId: String,
        body: String?
    ): String {
        val sig = computeSignatureHex(secret, timestampMs, taskId, body)
        return "t=$timestampMs,v1=$sig"
    }

    /**
     * Verifica em tempo constante (constant-time comparison contra timing attacks) se o header
     * `X-VortexMQ-Signature` é válido e está dentro da janela de tolerância de relógio.
     */
    fun verifySignatureHeader(
        secret: String,
        signatureHeader: String,
        taskId: String,
        body: String?,
        nowMs: Long = System.currentTimeMillis(),
        maxSkewMs: Long = 300_000L // 5 minutos
    ): Boolean {
        val parts = signatureHeader.split(",")
            .mapNotNull {
                val kv = it.split("=", limit = 2)
                if (kv.size == 2) kv[0].trim() to kv[1].trim() else null
            }
            .toMap()

        val timestampMs = parts["t"]?.toLongOrNull() ?: return false
        val providedSig = parts["v1"] ?: return false

        if (kotlin.math.abs(nowMs - timestampMs) > maxSkewMs) {
            return false
        }

        val expectedSig = computeSignatureHex(secret, timestampMs, taskId, body)
        return MessageDigest.isEqual(
            expectedSig.toByteArray(Charsets.UTF_8),
            providedSig.toByteArray(Charsets.UTF_8)
        )
    }
}
