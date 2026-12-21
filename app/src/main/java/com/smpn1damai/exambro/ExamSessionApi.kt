package com.smpn1damai.exambro

import android.content.Context
import android.os.Build
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

data class ExitPasswordVerifier(
    val algorithm: String,
    val salt: String,
    val hash: String,
    val iterations: Int
)

data class JoinedExamSession(
    val sessionId: String,
    val sessionToken: String,
    val code: String,
    val room: String,
    val title: String,
    val formUrl: String,
    val exitPasswordVerifier: ExitPasswordVerifier,
    val status: String,
    val pollAfterMs: Long
)

data class PollResult(
    val status: String,
    val pollAfterMs: Long
)

class ExamSessionException(message: String) : Exception(message)

object ExamQrPayload {
    private val tokenPattern = Regex("^[A-Za-z0-9_-]{16,256}$")

    fun extractToken(raw: String): String? {
        val value = raw.trim()
        if (value.isEmpty()) return null
        if (value.contains("pwd=", ignoreCase = true)) return null

        if (value.startsWith("EXAMBRO1:", ignoreCase = true)) {
            return value.substringAfter(':').trim().takeIf { tokenPattern.matches(it) }
        }

        val urlPrefix = "https://exambro.smpn1damai.web.id/q/"
        if (value.startsWith(urlPrefix, ignoreCase = true)) {
            val token = value.substring(urlPrefix.length)
                .substringBefore('?')
                .substringBefore('#')
                .trim('/')
            return token.takeIf { tokenPattern.matches(it) }
        }

        // Input manual boleh token mentah dari QR baru. URL Form lama
        // sengaja tidak diterima lagi pada 0.3.1.
        return value.takeIf { tokenPattern.matches(it) }
    }

    fun isLegacy(raw: String): Boolean {
        val value = raw.trim()
        return value.contains("pwd=", ignoreCase = true) ||
            value.startsWith("http://", ignoreCase = true) ||
            (value.startsWith("https://", ignoreCase = true) &&
                !value.startsWith("https://exambro.smpn1damai.web.id/q/", ignoreCase = true))
    }
}

object PasswordVerifier {
    fun verify(candidate: String, verifier: ExitPasswordVerifier): Boolean {
        if (candidate.isEmpty() || verifier.iterations <= 0) return false
        if (!verifier.algorithm.equals("PBKDF2WithHmacSHA256", ignoreCase = true)) return false
        val salt = decodeBytes(verifier.salt) ?: return false
        val expected = decodeBytes(verifier.hash) ?: return false
        if (salt.isEmpty() || expected.isEmpty()) return false

        return try {
            val spec = PBEKeySpec(
                candidate.toCharArray(),
                salt,
                verifier.iterations,
                expected.size * 8
            )
            val actual = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded
            MessageDigest.isEqual(actual, expected)
        } catch (_: Exception) {
            false
        }
    }

    // Server boleh mengirim hex atau base64/base64url. Decoder dibuat
    // sendiri agar unit test JVM tidak bergantung java.util.Base64
    // dan unit test JVM tidak bergantung android.util.Base64.
    internal fun decodeBytes(value: String): ByteArray? {
        val clean = value.trim()
        if (clean.isEmpty()) return null
        if (clean.length % 2 == 0 && clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return try {
                ByteArray(clean.length / 2) { i ->
                    clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
                }
            } catch (_: Exception) {
                null
            }
        }
        return decodeBase64(clean)
    }

    private fun decodeBase64(value: String): ByteArray? {
        val normalized = value.replace('-', '+').replace('_', '/').trimEnd('=')
        if (normalized.isEmpty() || normalized.length % 4 == 1) return null
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val out = ArrayList<Byte>(normalized.length * 3 / 4 + 3)
        var buffer = 0
        var bits = 0
        for (ch in normalized) {
            val digit = alphabet.indexOf(ch)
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

object ExamSessionApi {
    private const val BASE_URL = "https://exambro.smpn1damai.web.id/api/exambro/v1"
    private const val PREFS = "exambro_session"
    private const val KEY_DEVICE_ID = "device_id"

    fun join(context: Context, token: String, integrity: IntegrityReport): JoinedExamSession {
        val deviceId = deviceId(context)
        val attestation = requestAttestation(token, deviceId)
        val body = JSONObject()
            .put("token", token)
            .put("deviceId", deviceId)
            .put("androidVersion", Build.VERSION.RELEASE ?: Build.VERSION.SDK_INT.toString())
            .put("appVersion", "0.3.2")
            .put("integrity", integrity.toJson())
            .put("attestation", attestation.toJson())
        val json = postJson("$BASE_URL/sessions/join", body, null, 10_000)
        val verifierJson = json.optJSONObject("exitPasswordVerifier")
            ?: throw ExamSessionException("Respons server tidak lengkap. Lapor ke pengawas.")
        val session = JoinedExamSession(
            sessionId = json.optString("sessionId"),
            sessionToken = json.optString("sessionToken"),
            code = json.optString("code"),
            room = json.optString("room"),
            title = json.optString("title"),
            formUrl = json.optString("formUrl"),
            exitPasswordVerifier = ExitPasswordVerifier(
                algorithm = verifierJson.optString("algorithm"),
                salt = verifierJson.optString("salt"),
                hash = verifierJson.optString("hash"),
                iterations = verifierJson.optInt("iterations", 0)
            ),
            status = json.optString("status", "active"),
            pollAfterMs = json.optLong("pollAfterMs", 5_000L).coerceIn(2_000L, 30_000L)
        )
        if (session.sessionId.isBlank() || session.sessionToken.isBlank() ||
            !session.code.matches(Regex("^\\d{2}$")) ||
            !session.formUrl.startsWith("https://") ||
            session.exitPasswordVerifier.salt.isBlank() ||
            session.exitPasswordVerifier.hash.isBlank() ||
            session.exitPasswordVerifier.iterations <= 0
        ) {
            throw ExamSessionException("Respons server tidak valid. Lapor ke pengawas.")
        }
        return session
    }

    /**
     * Challenge -> Key Attestation -> join. Kegagalan challenge maupun
     * AndroidKeyStore tidak memblokir: join dikirim sebagai unavailable
     * agar server menandai sesi kuning. Token yang memang tidak valid
     * tetap ditolak oleh endpoint join sesudahnya.
     */
    private fun requestAttestation(token: String, deviceId: String): AttestationJoinData {
        return try {
            val challengeJson = postJson(
                "$BASE_URL/sessions/challenge",
                JSONObject().put("token", token),
                null,
                10_000
            )
            val challengeId = challengeJson.optString("challengeId").trim()
            val challengeText = challengeJson.optString("challenge").trim()
            if (challengeId.isBlank() || challengeText.isBlank()) {
                return AttestationJoinData.unavailable(
                    "Respons challenge server tidak lengkap"
                )
            }
            val challenge = Base64Url.decode(challengeText)
                ?: return AttestationJoinData.unavailable(
                    "Challenge server bukan base64url valid"
                )
            KeyAttestation.create(challengeId, challenge, deviceId, token)
        } catch (e: Exception) {
            AttestationJoinData.unavailable(e)
        }
    }

    fun poll(
        sessionId: String,
        sessionToken: String,
        state: String,
        violation: String?,
        integrity: IntegrityReport? = null
    ): PollResult {
        val encodedId = URLEncoder.encode(sessionId, "UTF-8")
        val body = JSONObject().put("state", state)
        if (!violation.isNullOrBlank()) body.put("violation", violation)
        if (integrity != null) body.put("integrity", integrity.toJson())
        val json = postJson(
            "$BASE_URL/sessions/$encodedId/poll",
            body,
            sessionToken,
            6_000
        )
        return PollResult(
            status = json.optString("status", "active"),
            pollAfterMs = json.optLong("pollAfterMs", 5_000L).coerceIn(2_000L, 30_000L)
        )
    }

    private fun deviceId(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_DEVICE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_DEVICE_ID, created).apply()
        return created
    }

    private fun postJson(
        urlText: String,
        body: JSONObject,
        bearerToken: String?,
        timeoutMs: Int
    ): JSONObject {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(urlText).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                doInput = true
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "application/json")
                if (!bearerToken.isNullOrBlank()) {
                    setRequestProperty("Authorization", "Bearer $bearerToken")
                }
            }
            OutputStreamWriter(connection.outputStream, Charsets.UTF_8).use {
                it.write(body.toString())
            }
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val text = if (stream == null) "" else BufferedReader(
                InputStreamReader(stream, Charsets.UTF_8)
            ).use { it.readText() }
            val json = try {
                if (text.isBlank()) JSONObject() else JSONObject(text)
            } catch (_: Exception) {
                JSONObject()
            }
            if (status !in 200..299) {
                throw ExamSessionException(
                    json.optString("message").ifBlank {
                        "Server ujian menolak permintaan ($status). Lapor ke pengawas."
                    }
                )
            }
            return json
        } catch (e: ExamSessionException) {
            throw e
        } catch (_: Exception) {
            throw ExamSessionException(
                "Tidak bisa menghubungi server ujian. Periksa internet, lalu coba lagi."
            )
        } finally {
            connection?.disconnect()
        }
    }
}
