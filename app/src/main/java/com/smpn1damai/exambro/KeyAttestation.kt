package com.smpn1damai.exambro

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONArray
import org.json.JSONObject
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec

/**
 * Bukti Key Attestation untuk satu kali join.
 *
 * Bentuk sukses mengikuti SPEC-031 persis:
 * {challengeId, certificateChain:[DER base64url], signature}.
 * Bentuk gagal: {status:"unavailable", error:"..."} dan join tetap
 * dilanjutkan agar server memberi flag kuning, bukan memblokir HP tua
 * atau TEE yang bermasalah.
 */
data class AttestationJoinData(
    val challengeId: String? = null,
    val certificateChain: List<String> = emptyList(),
    val signature: String? = null,
    val unavailableError: String? = null
) {
    val available: Boolean
        get() = unavailableError == null &&
            !challengeId.isNullOrBlank() &&
            certificateChain.isNotEmpty() &&
            !signature.isNullOrBlank()

    fun toJson(): JSONObject {
        return if (available) {
            JSONObject()
                .put("challengeId", challengeId)
                .put("certificateChain", JSONArray(certificateChain))
                .put("signature", signature)
        } else {
            JSONObject()
                .put("status", "unavailable")
                .put("error", unavailableError ?: "Key Attestation tidak tersedia")
        }
    }

    companion object {
        fun unavailable(error: Throwable): AttestationJoinData =
            unavailable(KeyAttestation.shortError(error))

        fun unavailable(message: String): AttestationJoinData =
            AttestationJoinData(unavailableError = message.take(200))
    }
}

object KeyAttestation {
    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "exambro_attestation_join"

    /**
     * Buat kunci EC sekali pakai di AndroidKeyStore dengan challenge
     * server, ambil rantai sertifikat DER, lalu tandatangani payload
     * kanonik join. Semua kegagalan perangkat/TEE menjadi unavailable.
     */
    fun create(
        challengeId: String,
        challenge: ByteArray,
        deviceId: String,
        token: String
    ): AttestationJoinData {
        if (challengeId.isBlank()) {
            return AttestationJoinData.unavailable("challengeId kosong")
        }
        if (challenge.size != 32) {
            return AttestationJoinData.unavailable(
                "challenge server bukan 32 byte (${challenge.size})"
            )
        }

        var keyStore: KeyStore? = null
        return try {
            keyStore = KeyStore.getInstance(KEYSTORE).apply { load(null) }
            if (keyStore.containsAlias(ALIAS)) {
                keyStore.deleteEntry(ALIAS)
            }

            val spec = KeyGenParameterSpec.Builder(
                ALIAS,
                KeyProperties.PURPOSE_SIGN
            )
                .setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                .setDigests(KeyProperties.DIGEST_SHA256)
                .setAttestationChallenge(challenge)
                .build()

            KeyPairGenerator.getInstance(
                KeyProperties.KEY_ALGORITHM_EC,
                KEYSTORE
            ).apply {
                initialize(spec)
                generateKeyPair()
            }

            val chain = keyStore.getCertificateChain(ALIAS)
                ?: throw IllegalStateException("Rantai sertifikat attestation kosong")
            if (chain.isEmpty()) {
                throw IllegalStateException("Rantai sertifikat attestation kosong")
            }
            val encodedChain = chain.map { certificate ->
                Base64Url.encode(certificate.encoded)
            }

            val privateKey = keyStore.getKey(ALIAS, null) as? PrivateKey
                ?: throw IllegalStateException("Kunci attestation tidak ditemukan")
            val payload = canonicalJoinPayload(challengeId, deviceId, token)
            val signatureBytes = Signature.getInstance("SHA256withECDSA").run {
                initSign(privateKey)
                update(payload.toByteArray(Charsets.UTF_8))
                sign()
            }

            AttestationJoinData(
                challengeId = challengeId,
                certificateChain = encodedChain,
                signature = Base64Url.encode(signatureBytes)
            )
        } catch (e: Exception) {
            AttestationJoinData.unavailable(e)
        } finally {
            // Kunci hanya untuk membuktikan kepemilikan pada join ini.
            // Rantai sertifikat dan tanda tangan sudah diambil di atas.
            try {
                if (keyStore?.containsAlias(ALIAS) == true) {
                    keyStore.deleteEntry(ALIAS)
                }
            } catch (_: Exception) {
                // Alias lama juga dihapus pada join berikutnya.
            }
        }
    }

    fun canonicalJoinPayload(
        challengeId: String,
        deviceId: String,
        token: String
    ): String =
        "EXAMBRO-JOIN-v1\n$challengeId\n$deviceId\n${sha256Hex(token)}"

    fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }

    internal fun shortError(error: Throwable): String {
        val type = error.javaClass.simpleName.ifBlank { "Exception" }
        val message = error.message
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.take(160)
        return if (message.isNullOrBlank()) type else "$type: $message"
    }
}

/**
 * Base64url tanpa padding, ditulis manual agar hasil dan decoder-nya
 * dapat diuji di unit test JVM dan tidak ambigu dengan string hex.
 */
object Base64Url {
    private const val ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    fun encode(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val out = StringBuilder((bytes.size + 2) / 3 * 4)
        var index = 0
        while (index + 3 <= bytes.size) {
            val value = ((bytes[index].toInt() and 0xff) shl 16) or
                ((bytes[index + 1].toInt() and 0xff) shl 8) or
                (bytes[index + 2].toInt() and 0xff)
            out.append(ALPHABET[(value shr 18) and 0x3f])
            out.append(ALPHABET[(value shr 12) and 0x3f])
            out.append(ALPHABET[(value shr 6) and 0x3f])
            out.append(ALPHABET[value and 0x3f])
            index += 3
        }
        when (bytes.size - index) {
            1 -> {
                val value = (bytes[index].toInt() and 0xff) shl 16
                out.append(ALPHABET[(value shr 18) and 0x3f])
                out.append(ALPHABET[(value shr 12) and 0x3f])
            }
            2 -> {
                val value = ((bytes[index].toInt() and 0xff) shl 16) or
                    ((bytes[index + 1].toInt() and 0xff) shl 8)
                out.append(ALPHABET[(value shr 18) and 0x3f])
                out.append(ALPHABET[(value shr 12) and 0x3f])
                out.append(ALPHABET[(value shr 6) and 0x3f])
            }
        }
        return out.toString()
    }

    fun decode(value: String): ByteArray? {
        val clean = value.trim().trimEnd('=')
        if (clean.isEmpty()) return ByteArray(0)
        if (clean.length % 4 == 1) return null
        val out = ArrayList<Byte>(clean.length * 3 / 4 + 3)
        var buffer = 0
        var bits = 0
        for (ch in clean) {
            val digit = ALPHABET.indexOf(ch)
            if (digit < 0) return null
            buffer = (buffer shl 6) or digit
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.add(((buffer shr bits) and 0xff).toByte())
            }
        }
        return ByteArray(out.size) { out[it] }
    }
}
