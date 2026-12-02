package com.androidface.recognition

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.core.util.AtomicFile
import com.androidface.detection.EDGE_DIMENSIONS
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.Executors
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class RosterStore(context: Context) {
    private val path = File(context.noBackupFilesDir, "identity-roster")
    private val file = AtomicFile(path)

    fun read(): Roster {
        val encrypted = try {
            file.openRead().use { stream ->
                val length = stream.channel.size()
                require(length in MIN_BYTES.toLong()..MAX_BYTES.toLong())
                ByteArray(length.toInt()).also { DataInputStream(stream).readFully(it) }
            }
        } catch (failure: FileNotFoundException) {
            if (path.exists() || File(path.path + ".bak").exists()) throw failure
            return Roster()
        }
        require(encrypted.copyOfRange(0, HEADER.size).contentEquals(HEADER))
        val cipher = Cipher.getInstance(CIPHER)
        cipher.init(Cipher.DECRYPT_MODE, key(false), GCMParameterSpec(128, encrypted, HEADER.size, NONCE_BYTES))
        cipher.updateAAD(HEADER)
        val plaintext = cipher.doFinal(encrypted, HEADER.size + NONCE_BYTES, encrypted.size - HEADER.size - NONCE_BYTES)
        return try {
            deserialize(plaintext)
        } finally {
            plaintext.fill(0)
        }
    }

    fun replace(expectedRevision: Long, identities: List<Identity>): Roster {
        val current = read()
        check(current.revision == expectedRevision) { "Stale roster revision" }
        val next = Roster(Math.addExact(expectedRevision, 1L), identities)
        val plaintext = serialize(next)
        val encrypted = try {
            val cipher = Cipher.getInstance(CIPHER)
            cipher.init(Cipher.ENCRYPT_MODE, key(current.revision == 0L))
            cipher.updateAAD(HEADER)
            check(cipher.iv.size == NONCE_BYTES)
            HEADER + cipher.iv + cipher.doFinal(plaintext)
        } finally {
            plaintext.fill(0)
        }
        val stream = file.startWrite()
        try {
            stream.write(encrypted)
            stream.fd.sync()
        } catch (failure: Exception) {
            file.failWrite(stream)
            throw failure
        }
        file.finishWrite(stream)
        val stored = file.openRead().use { it.readBytes() }
        check(stored.contentEquals(encrypted)) { "Roster write was not committed" }
        return next
    }

    fun eraseUnreadable(): Roster {
        check(runCatching { read() }.isFailure) { "Roster is readable; use ordinary deletion" }
        file.delete()
        val remnants = listOf(path, File(path.path + ".bak"), File(path.path + ".new"))
        check(remnants.none(File::exists)) { "Roster deletion not confirmed" }
        return read().also { check(it.revision == 0L) }
    }

    private fun key(create: Boolean): SecretKey {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keys.getKey(KEY, null) as? SecretKey)?.let { return it }
        check(create) { "Roster key unavailable" }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(KEY, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .setRandomizedEncryptionRequired(true)
                .build())
            generateKey()
        }
    }

    private fun serialize(roster: Roster): ByteArray {
        validate(roster)
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeLong(roster.revision)
            output.writeInt(roster.identities.size)
            for (identity in roster.identities) {
                output.writeUTF(identity.id)
                output.writeUTF(identity.name)
                output.writeInt(identity.consentVersion)
                output.writeLong(identity.consentAt)
                output.writeLong(identity.updatedAt)
                output.writeUTF(identity.space)
                output.writeInt(identity.templates.size)
                for (template in identity.templates) template.forEach(output::writeFloat)
            }
        }
        return bytes.toByteArray()
    }

    private fun deserialize(bytes: ByteArray): Roster = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
        val revision = input.readLong()
        val identities = List(input.readInt().also { require(it in 0..RecognitionProfile.ROSTER_LIMIT) }) {
            val id = input.readUTF()
            val name = input.readUTF()
            val consentVersion = input.readInt()
            val consentAt = input.readLong()
            val updatedAt = input.readLong()
            val space = input.readUTF()
            val templates = List(input.readInt().also { require(it in 1..RecognitionProfile.TEMPLATE_LIMIT) }) {
                FloatArray(EDGE_DIMENSIONS) { input.readFloat() }
            }
            Identity(id, name, consentVersion, consentAt, updatedAt, space, templates)
        }
        check(input.read() == -1)
        Roster(revision, identities).also(::validate)
    }

    private fun validate(roster: Roster) {
        require(roster.revision > 0 && roster.identities.size <= RecognitionProfile.ROSTER_LIMIT)
        require(roster.identities.map { it.id }.distinct().size == roster.identities.size)
        for (identity in roster.identities) {
            require(UUID.fromString(identity.id).toString() == identity.id)
            require(identity.name.isNotBlank() && identity.name.length <= 40 && identity.name.none(Char::isISOControl))
            require(identity.consentVersion > 0 && identity.consentAt > 0 && identity.updatedAt >= identity.consentAt)
            require(identity.space.length in 1..128 && identity.templates.size in 1..RecognitionProfile.TEMPLATE_LIMIT)
            require(identity.templates.all(Biometrics::isUnit))
        }
    }

    companion object {
        val io = Executors.newSingleThreadExecutor { Thread(it, "AndroidFace-roster") }
        private const val KEY = "androidface.identity-roster.v1"
        private const val CIPHER = "AES/GCM/NoPadding"
        private const val NONCE_BYTES = 12
        private const val MIN_BYTES = 44
        private const val MAX_BYTES = 3 * 1024 * 1024
        private val HEADER = byteArrayOf(65, 70, 82, 1)
    }
}
