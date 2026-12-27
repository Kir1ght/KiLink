package com.csqtt.client.direct

import org.junit.Assert.*
import org.junit.Test

class RecoveryVaultTest {
    @Test fun encryptedFileAuthenticatesSettingsHeaderAndPassword() {
        val password = "тестовая строка 249".toCharArray()
        val plain = "Профили подключения".toByteArray()
        val data = Vault.seal(password,plain)
        assertArrayEquals(plain,Vault.open(password,data.inputStream()))
        assertFalse(data.contentEquals(Vault.seal(password,plain)))
        assertThrows(Exception::class.java) { Vault.open(password.reversedArray(),data.inputStream()) }
        for (i in listOf(0,5,21,32,data.lastIndex)) {
            val bad = data.copyOf()
            bad[i] = (bad[i].toInt() xor 1).toByte()
            assertThrows(Exception::class.java) { Vault.open(password,bad.inputStream()) }
        }
        assertThrows(IllegalArgumentException::class.java) { Vault.seal("short".toCharArray(),plain) }
    }

    @Test fun onlySustainedUnansweredActivityIsSuspicious() {
        val detector = SilenceDetector()
        fun step(up: Long, down: Long, seconds: Long) =
            detector.observe(IoPoint(down,up),seconds*1000,25_000)
        assertFalse(step(0,0,0))
        assertFalse(step(0,0,600))
        assertFalse(step(1200,0,601))
        assertFalse(step(2400,0,605))
        assertFalse(step(2400,100,620))
        assertFalse(step(3400,100,621))
        assertFalse(step(4400,100,630))
        assertTrue(step(5400,100,648))
        assertFalse(step(6000,100,680))
        assertFalse(step(0,0,690))
    }
}
