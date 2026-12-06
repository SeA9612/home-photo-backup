package com.homephotobackup.app.net

import android.annotation.SuppressLint
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.X509TrustManager

/**
 * PC 프로그램의 자체 인증서를 지문(SHA-256)으로 확인한다. 통신규약.md 3항.
 * - pinned == null: 등록 중. 처음 보는 인증서를 받아들이고 지문을 기록한다.
 * - pinned != null: 등록 후. 저장한 지문과 같을 때만 연결한다.
 */
@SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
class FingerprintTrustManager(private val pinned: String?) : X509TrustManager {

    @Volatile
    var seenFingerprint: String? = null
        private set

    @Volatile
    var mismatch: Boolean = false
        private set

    override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        val leaf = chain?.firstOrNull() ?: throw CertificateException("인증서 없음")
        val fingerprint = sha256Hex(leaf.encoded)
        seenFingerprint = fingerprint
        if (pinned != null && !fingerprint.equals(pinned, ignoreCase = true)) {
            mismatch = true
            throw CertificateException("인증서 지문 불일치")
        }
    }

    override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
        throw CertificateException("사용하지 않음")
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()

    companion object {
        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02X".format(it) }
    }
}
