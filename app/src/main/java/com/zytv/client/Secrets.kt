package com.zytv.client

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 本机加密存储（NAS 密码等）：AES-GCM，密钥在安卓 Keystore 里、导不出来。
 * 加密后的串以 enc1: 开头；没有前缀的按明文处理（兼容旧数据）。
 * 手机 ⇄ 电视同步时导出前解密、收到后用本机的密钥重新加密（两台设备的密钥不同）。
 */
object Secrets {
    private const val ALIAS = "zytv_secrets"
    private const val PREFIX = "enc1:"

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val g = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        g.init(
            KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .build(),
        )
        return g.generateKey()
    }

    fun isEncrypted(s: String): Boolean = s.startsWith(PREFIX)

    fun encrypt(plain: String): String {
        if (plain.isEmpty() || isEncrypted(plain)) return plain
        return try {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key())
            PREFIX + Base64.encodeToString(c.iv + c.doFinal(plain.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
        } catch (e: Exception) {
            // Keystore 不可用（个别 ROM）：退回明文，至少能用
            plain
        }
    }

    fun decrypt(s: String): String {
        if (!isEncrypted(s)) return s
        return try {
            val b = Base64.decode(s.removePrefix(PREFIX), Base64.NO_WRAP)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, b, 0, 12))
            String(c.doFinal(b, 12, b.size - 12), Charsets.UTF_8)
        } catch (e: Exception) {
            ""
        }
    }

    /** 共享列表 JSON 里的 password 字段整体加密 / 解密（同步导出导入用） */
    fun mapSharePasswords(json: String, f: (String) -> String): String = try {
        val arr = org.json.JSONArray(json)
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            if (o.has("password")) o.put("password", f(o.optString("password")))
        }
        arr.toString()
    } catch (e: Exception) {
        json
    }
}
