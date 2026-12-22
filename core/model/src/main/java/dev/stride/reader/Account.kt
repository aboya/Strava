package dev.stride.reader

import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class Account(val email: String, val password: String) {
    fun updated(newEmail: String, newPassword: String): Account {
        val keep = newEmail.equals(email, ignoreCase = true) && newPassword.isEmpty()
        return Account(newEmail, if (keep) password else newPassword)
    }
}

object AccountCodec {
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val IV_SIZE = 12

    fun encode(account: Account, key: SecretKey): ByteArray {
        require(account.email.isNotBlank() && '\n' !in account.email)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        check(cipher.iv.size == IV_SIZE)
        val data = (account.email + "\n" + account.password).toByteArray()
        return try {
            cipher.iv + cipher.doFinal(data)
        } finally {
            data.fill(0)
        }
    }

    fun decode(encoded: ByteArray, key: SecretKey): Account {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encoded, 0, IV_SIZE))
        val data = cipher.doFinal(encoded, IV_SIZE, encoded.size - IV_SIZE)
        return try {
            val split = data.indexOf(10.toByte())
            require(split > 0)
            Account(String(data, 0, split, Charsets.UTF_8),
                String(data, split + 1, data.size - split - 1, Charsets.UTF_8))
        } finally {
            data.fill(0)
        }
    }
}
