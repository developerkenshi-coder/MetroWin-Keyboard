package com.metrowin.keyboard.backup

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.CipherOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/** A backup closed with a password: a mark, the salt, the nonce, then the zip under AES-GCM with a key made from the password. */
object Vault {
    val MARK = "MWKB1\n".toByteArray()

    private fun cipher(mode: Int, password: String, salt: ByteArray, nonce: ByteArray): Cipher {
        val key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(PBEKeySpec(password.toCharArray(), salt, 200_000, 256)).encoded
        return Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce)) }
    }

    fun seal(out: OutputStream, password: String): OutputStream {
        val salt = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val nonce = ByteArray(12).also { SecureRandom().nextBytes(it) }
        out.write(MARK); out.write(salt); out.write(nonce)
        return CipherOutputStream(out, cipher(Cipher.ENCRYPT_MODE, password, salt, nonce))
    }

    /** Opens what follows the mark into [target]. Throws when the password is wrong or the file was changed. */
    fun open(input: InputStream, password: String, target: File) {
        val data = java.io.DataInputStream(input)
        val salt = ByteArray(16).also { data.readFully(it) }
        val nonce = ByteArray(12).also { data.readFully(it) }
        val c = cipher(Cipher.DECRYPT_MODE, password, salt, nonce)
        target.outputStream().use { out ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = data.read(buf); if (n < 0) break
                c.update(buf, 0, n)?.let { out.write(it) }
            }
            out.write(c.doFinal())
        }
    }
}
