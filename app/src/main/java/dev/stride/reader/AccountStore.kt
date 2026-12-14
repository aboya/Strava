package dev.stride.reader

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class AccountStore(context: Context, name: String = "account") {
    private val file = AtomicFile(File(context.noBackupFilesDir, "$name.enc"))
    private val alias = "stride.$name.v1"
    private val keystore by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    private fun key(): SecretKey? = keystore.getKey(alias, null) as? SecretKey

    private fun generateKey(): SecretKey {
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return generator.generateKey()
    }

    @Synchronized fun read(): Account? {
        if (!file.baseFile.exists()) return null
        return AccountCodec.decode(file.readFully(), checkNotNull(key()))
    }

    @Synchronized fun save(account: Account) {
        val bytes = AccountCodec.encode(account, key() ?: generateKey())
        val stream = file.startWrite()
        try {
            stream.write(bytes)
            file.finishWrite(stream)
        } catch (e: Exception) {
            file.failWrite(stream)
            throw e
        }
    }

    @Synchronized fun delete() {
        file.delete()
        keystore.deleteEntry(alias)
    }
}
