package com.nyangi.proctor.scan

import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 기기 주소를 해시로 바꾼다. 같은 [secret]이면 같은 기기는 늘 같은 값이 된다.
 * 앱을 껐다 켜도 이어서 비교하려면 [secret]을 저장해 두고, 시험이 끝나면 버린다.
 */
class DeviceKeys(secret: ByteArray = newSecret()) {
    private val key = SecretKeySpec(secret.copyOf(), "HmacSHA256")

    fun keyOf(kind: SignalKind, address: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(key) }
        return mac.doFinal("$kind|${address.uppercase()}".toByteArray())
            .take(8).joinToString("") { "%02x".format(it) }
    }

    companion object {
        fun newSecret(): ByteArray = ByteArray(32).also(SecureRandom()::nextBytes)
    }
}
