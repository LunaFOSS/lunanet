package com.lunanet.app

import org.junit.Assert.*
import org.junit.Test

class BackupTest {
    @Test fun encryptedBackupsRejectTamperingAndWrongPassword() {
        val secret = "PrivateKey and policy"
        val password = "a long test password"
        val encrypted = Backup.export(secret, password)
        assertFalse(encrypted.decodeToString().contains(secret))
        assertEquals(secret, Backup.restore(encrypted, password))
        assertThrows(java.security.GeneralSecurityException::class.java) { Backup.restore(encrypted, password + "!") }
        encrypted[encrypted.lastIndex] = encrypted.last().inc()
        assertThrows(java.security.GeneralSecurityException::class.java) { Backup.restore(encrypted, password) }
    }
}
