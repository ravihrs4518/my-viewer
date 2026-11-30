package com.example.myviewer

import android.os.Build
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.GeneralSecurityException
import java.security.NoSuchAlgorithmException
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object CryptoHelper {

    private val MAGIC = byteArrayOf('M'.code.toByte(), 'Y'.code.toByte(), 'V'.code.toByte(), '1'.code.toByte())
    private const val KDF_PBKDF2_SHA256: Byte = 1
    private const val KDF_PBKDF2_SHA1: Byte = 2

    private const val SALT_LENGTH = 16
    private const val IV_LENGTH = 12
    private const val GCM_TAG_BITS = 128
    private const val KEY_BITS = 256
    private const val PBKDF2_ITERATIONS = 120_000
    private const val MAX_FILE_BYTES = 50 * 1024 * 1024 // 50 MB safety cap

    private val secureRandom = SecureRandom()

    @Throws(IOException::class, GeneralSecurityException::class)
    fun encryptFile(inputFile: File, outputFile: File, password: String) {
        require(password.isNotEmpty()) { "Password cannot be empty." }
        if (!inputFile.exists() || !inputFile.isFile) {
            throw IOException("Source file does not exist.")
        }
        if (inputFile.length() > MAX_FILE_BYTES) {
            throw IOException("File exceeds maximum supported encryption size (50 MB).")
        }

        val salt = ByteArray(SALT_LENGTH).also { secureRandom.nextBytes(it) }
        val iv = ByteArray(IV_LENGTH).also { secureRandom.nextBytes(it) }
        val (kdfId, secretKey) = deriveKey(password, salt, preferredKdfId = null)

        val originalNameBytes = inputFile.name.toByteArray(StandardCharsets.UTF_8)
        val rawBytes = inputFile.readBytes()

        // Embed authenticated original filename inside the AES-GCM plaintext payload
        val payloadOut = ByteArrayOutputStream(2 + originalNameBytes.size + rawBytes.size)
        DataOutputStream(payloadOut).use { dos ->
            dos.writeShort(originalNameBytes.size)
            dos.write(originalNameBytes)
            dos.write(rawBytes)
        }
        val plaintextPayload = payloadOut.toByteArray()

        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
        cipher.updateAAD(MAGIC)
        val ciphertext = cipher.doFinal(plaintextPayload)

        FileOutputStream(outputFile).use { fos ->
            fos.write(MAGIC)
            fos.write(byteArrayOf(kdfId))
            fos.write(salt)
            fos.write(iv)
            fos.write(ciphertext)
            fos.flush()
        }
    }

    @Throws(IOException::class, GeneralSecurityException::class)
    fun decryptFile(inputFile: File, vaultManager: VaultManager, password: String): File {
        require(password.isNotEmpty()) { "Password cannot be empty." }
        if (!inputFile.exists() || !inputFile.isFile) {
            throw IOException("Encrypted file does not exist.")
        }

        val headerSize = MAGIC.size + 1 + SALT_LENGTH + IV_LENGTH
        if (inputFile.length() <= headerSize) {
            throw IOException("Invalid or truncated .myv file.")
        }

        val allBytes = FileInputStream(inputFile).use { it.readBytes() }
        val fileMagic = allBytes.copyOfRange(0, MAGIC.size)
        if (!fileMagic.contentEquals(MAGIC)) {
            throw IOException("Unsupported or corrupted .myv file format.")
        }

        val kdfId = allBytes[MAGIC.size]
        val saltStart = MAGIC.size + 1
        val ivStart = saltStart + SALT_LENGTH
        val cipherStart = ivStart + IV_LENGTH

        val salt = allBytes.copyOfRange(saltStart, ivStart)
        val iv = allBytes.copyOfRange(ivStart, cipherStart)
        val ciphertext = allBytes.copyOfRange(cipherStart, allBytes.size)

        val (_, secretKey) = deriveKey(password, salt, preferredKdfId = kdfId)

        val decryptedPayload = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(GCM_TAG_BITS, iv))
            cipher.updateAAD(MAGIC)
            cipher.doFinal(ciphertext)
        } catch (e: AEADBadTagException) {
            throw GeneralSecurityException("Incorrect password or file has been tampered with.", e)
        }

        DataInputStream(ByteArrayInputStream(decryptedPayload)).use { dis ->
            val nameLen = dis.readUnsignedShort()
            if (nameLen <= 0 || nameLen > decryptedPayload.size - 2) {
                throw IOException("Corrupted metadata inside decrypted .myv file.")
            }
            val nameBytes = ByteArray(nameLen)
            dis.readFully(nameBytes)
            val originalName = String(nameBytes, StandardCharsets.UTF_8)
            val contentBytes = ByteArray(decryptedPayload.size - 2 - nameLen)
            dis.readFully(contentBytes)

            val outputFile = vaultManager.generateUniqueFile(originalName)
            FileOutputStream(outputFile).use { fos ->
                fos.write(contentBytes)
                fos.flush()
            }
            return outputFile
        }
    }

    private fun deriveKey(
        password: String,
        salt: ByteArray,
        preferredKdfId: Byte?
    ): Pair<Byte, SecretKey> {
        val passwordChars = password.toCharArray()
        return try {
            val useSha256 = when (preferredKdfId) {
                KDF_PBKDF2_SHA256 -> true
                KDF_PBKDF2_SHA1 -> false
                else -> Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
            }
            val algo = if (useSha256) "PBKDF2WithHmacSHA256" else "PBKDF2WithHmacSHA1"
            val factory = try {
                SecretKeyFactory.getInstance(algo)
            } catch (e: NoSuchAlgorithmException) {
                if (preferredKdfId == KDF_PBKDF2_SHA256) {
                    throw GeneralSecurityException(
                        "This device lacks PBKDF2WithHmacSHA256 required to decrypt this file.",
                        e
                    )
                }
                SecretKeyFactory.getInstance("PBKDF2WithHmacSHA1")
            }

            val spec = PBEKeySpec(passwordChars, salt, PBKDF2_ITERATIONS, KEY_BITS)
            try {
                val encoded = factory.generateSecret(spec).encoded
                val actualKdfId = if (factory.algorithm.equals("PBKDF2WithHmacSHA256", ignoreCase = true)) {
                    KDF_PBKDF2_SHA256
                } else {
                    KDF_PBKDF2_SHA1
                }
                actualKdfId to SecretKeySpec(encoded, "AES")
            } finally {
                spec.clearPassword()
            }
        } finally {
            passwordChars.fill('\u0000')
        }
    }
}
