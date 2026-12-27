package com.lunanet.app

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal fun newCaptureKey() = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES")

internal fun encryptCapture(key: SecretKeySpec, binding: ByteArray, bytes: ByteArray) = Cipher.getInstance("AES/GCM/NoPadding").run {
    init(Cipher.ENCRYPT_MODE, key)
    updateAAD(binding)
    iv + doFinal(bytes)
}

internal fun decryptCapture(key: SecretKeySpec, binding: ByteArray, bytes: ByteArray,
    cipher: Cipher = Cipher.getInstance("AES/GCM/NoPadding")) = cipher.run {
    init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
    updateAAD(binding)
    doFinal(bytes, 12, bytes.size - 12)
}
