package com.smpn1damai.exambro

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExamSessionTest {
    private val token = "AbCdEfGhIjKlMnOpQrStUvWxYz0123456789-_"

    @Test
    fun acceptsNewQrPayloadForms() {
        assertEquals(token, ExamQrPayload.extractToken("EXAMBRO1:$token"))
        assertEquals(
            token,
            ExamQrPayload.extractToken("https://exambro.smpn1damai.web.id/q/$token")
        )
        assertEquals(token, ExamQrPayload.extractToken(token))
    }

    @Test
    fun rejectsLegacyQr() {
        val legacy = "https://forms.gle/example?pwd=ABC123"
        assertNull(ExamQrPayload.extractToken(legacy))
        assertTrue(ExamQrPayload.isLegacy(legacy))
        assertNull(ExamQrPayload.extractToken("https://example.com/ujian"))
    }

    @Test
    fun verifiesPbkdf2HexAndBase64Url() {
        val hexVerifier = ExitPasswordVerifier(
            algorithm = "PBKDF2WithHmacSHA256",
            salt = "30313233343536373839616263646566",
            hash = "3af0d63e27487638cf85e18481d86ca729e4ada7353739765060a4ecb4d74e73",
            iterations = 120_000
        )
        val base64Verifier = hexVerifier.copy(
            salt = "MDEyMzQ1Njc4OWFiY2RlZg==",
            hash = "OvDWPidIdjjPheGEgdhspynkrac1Nzl2UGCk7LTXTnM="
        )
        assertTrue(PasswordVerifier.verify("K7M2QX", hexVerifier))
        assertTrue(PasswordVerifier.verify("K7M2QX", base64Verifier))
        assertFalse(PasswordVerifier.verify("SALAH", hexVerifier))
    }

    @Test
    fun shizukuStartBlockPolicy() {
        assertFalse(
            ShizukuRisk(
                binderActive = false,
                managerTrace = false,
                adbEnabled = true,
                wirelessDebuggingEnabled = true
            ).blockStart
        )
        assertFalse(
            ShizukuRisk(
                binderActive = false,
                managerTrace = true,
                adbEnabled = false,
                wirelessDebuggingEnabled = false
            ).blockStart
        )
        assertTrue(
            ShizukuRisk(
                binderActive = false,
                managerTrace = true,
                adbEnabled = false,
                wirelessDebuggingEnabled = true
            ).blockStart
        )
        assertTrue(
            ShizukuRisk(
                binderActive = true,
                managerTrace = false,
                adbEnabled = false,
                wirelessDebuggingEnabled = false
            ).blockStart
        )
    }

    @Test
    fun rootSignalsAreTelemetryOnlyAndNeverBlockStart() {
        val hardRootSignals = listOf(
            "su_binary_path", "root_manager_path", "magisk_mount",
            "kernelsu_mount", "apatch_mount", "magisk_package",
            "kernelsu_package", "apatch_package", "which_su",
            "dangerous_root_app", "selinux_permissive", "ro_debuggable",
            "ro_secure_0", "busybox_path", "test_keys",
            "verified_boot_not_green", "bootloader_unlocked"
        )
        val report = IntegrityReport(
            signingCertSha256 = SigningCertPolicy.EXPECTED_SHA256,
            signingCertsSha256 = listOf(SigningCertPolicy.EXPECTED_SHA256),
            tampered = false,
            rootScore = RootSignalScoring.score(hardRootSignals),
            rootSignals = hardRootSignals
        )
        assertTrue(report.rootScore > 0)
        assertFalse(report.blockStart)
        assertEquals(
            30,
            RootSignalScoring.score(
                setOf("test_keys", "test_keys", "bootloader_unlocked", "verified_boot_not_green")
            )
        )
    }

    @Test
    fun tamperedCertificateStillBlocksStart() {
        val report = IntegrityReport(
            signingCertSha256 = "00".repeat(32),
            signingCertsSha256 = listOf("00".repeat(32)),
            tampered = true,
            rootScore = 0,
            rootSignals = emptyList()
        )
        assertTrue(report.blockStart)
    }

    @Test
    fun keyAttestationCanonicalPayloadAndTokenHash() {
        assertEquals(
            "EXAMBRO-JOIN-v1\nchallenge-123\ndevice-456\n" +
                "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
            KeyAttestation.canonicalJoinPayload("challenge-123", "device-456", "abc")
        )
    }

    @Test
    fun base64UrlRoundTripWithoutPadding() {
        val samples = listOf(
            byteArrayOf(),
            byteArrayOf(0x66),
            byteArrayOf(0x66, 0x6f),
            byteArrayOf(0x66, 0x6f, 0x6f),
            byteArrayOf(0xfb.toByte(), 0xff.toByte(), 0xfe.toByte()),
            ByteArray(32) { it.toByte() }
        )
        for (sample in samples) {
            val encoded = Base64Url.encode(sample)
            assertFalse(encoded.contains('='))
            assertFalse(encoded.contains('+'))
            assertFalse(encoded.contains('/'))
            assertTrue(sample.contentEquals(Base64Url.decode(encoded)))
            assertTrue(sample.contentEquals(Base64Url.decode("$encoded==")))
        }
        assertEquals("-__-", Base64Url.encode(byteArrayOf(0xfb.toByte(), 0xff.toByte(), 0xfe.toByte())))
        assertNull(Base64Url.decode("bukan base64url!"))
        assertNull(Base64Url.decode("a"))
    }

    @Test
    fun attestationUnavailableIsExplicitFallback() {
        val unavailable = AttestationJoinData.unavailable(
            IllegalStateException("TEE tidak tersedia")
        )
        assertFalse(unavailable.available)
        assertEquals(
            "IllegalStateException: TEE tidak tersedia",
            unavailable.unavailableError
        )
        assertTrue(
            AttestationJoinData(
                challengeId = "challenge-123",
                certificateChain = listOf("DER"),
                signature = "SIG"
            ).available
        )
    }

    @Test
    fun signingCertPolicyRequiresExpectedCertificate() {
        assertFalse(
            SigningCertPolicy.isTampered(
                listOf(SigningCertPolicy.EXPECTED_SHA256.uppercase())
            )
        )
        assertFalse(
            SigningCertPolicy.isTampered(
                listOf("00".repeat(32), SigningCertPolicy.EXPECTED_SHA256)
            )
        )
        assertTrue(SigningCertPolicy.isTampered(listOf("00".repeat(32))))
        assertTrue(SigningCertPolicy.isTampered(emptyList()))
    }
}
