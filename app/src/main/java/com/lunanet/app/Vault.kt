package com.lunanet.app

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

private const val MODE = "AES/GCM/NoPadding"

internal class Vault(context: Context) {
    val activityFile = File(context.noBackupFilesDir, "activity.db")
    private val root = File(context.noBackupFilesDir, "vault")
    private val key by lazy {
        val alias = "LunaNet.v1"
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        store.getKey(alias, null) as? SecretKey ?: KeyGenerator.getInstance("AES", "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setKeySize(256)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
            generateKey()
        }
    }
    private fun file(name: String): AtomicFile {
        require(name.matches(Regex("[a-zA-Z0-9-]+")))
        return AtomicFile(File(root, name))
    }
    @Synchronized fun read(name: String): String? {
        val encrypted = try { file(name).readFully() } catch (_: FileNotFoundException) { return null }
        return Cipher.getInstance(MODE).run {
            init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, encrypted, 0, 12))
            updateAAD(name.toByteArray())
            doFinal(encrypted, 12, encrypted.size - 12).decodeToString()
        }
    }
    @Synchronized fun write(name: String, value: String) {
        val bytes = Cipher.getInstance(MODE).run {
            init(Cipher.ENCRYPT_MODE, key)
            updateAAD(name.toByteArray())
            iv + doFinal(value.toByteArray())
        }
        val target = file(name)
        val stream = target.startWrite()
        try {
            stream.write(bytes)
            target.finishWrite(stream)
        } catch (e: Exception) {
            target.failWrite(stream)
            throw e
        }
    }
    @Synchronized fun delete(name: String) = file(name).delete()

    @Synchronized fun size(name: String): Long = file(name).baseFile.length()

    // AtomicFile may leave a temporary file if the process dies while writing.
    @Synchronized fun discardUnlistedSnapshots(kept: Set<String>) {
        root.listFiles()?.forEach { item ->
            if (item.name.startsWith("snapshot-") && item.name.substringBefore('.') !in kept && item.isFile) {
                check(item.delete() || !item.exists())
            }
        }
    }
}

internal object Backup {
    private val header = "LUNANET1".toByteArray()
    private fun derive(password: String, salt: ByteArray): SecretKey {
        val spec = PBEKeySpec(password.toCharArray(), salt, 600_000, 256)
        return try {
            SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
        } finally { spec.clearPassword() }
    }
    fun export(text: String, password: String): ByteArray {
        require(password.length >= 12)
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        return Cipher.getInstance(MODE).run {
            init(Cipher.ENCRYPT_MODE, derive(password, salt))
            updateAAD(header)
            header + salt + iv + doFinal(text.toByteArray())
        }
    }
    fun restore(data: ByteArray, password: String): String {
        require(data.size >= 52 && data.copyOfRange(0, 8).contentEquals(header))
        return Cipher.getInstance(MODE).run {
            init(Cipher.DECRYPT_MODE, derive(password, data.copyOfRange(8, 24)), GCMParameterSpec(128, data, 24, 12))
            updateAAD(header)
            doFinal(data, 36, data.size - 36).decodeToString()
        }
    }
}
