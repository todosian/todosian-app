package com.isotjs.todosian.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.UUID

/** The complete before and after contents of a move, used to finish or undo it after a failure. */
internal data class MoveRecord(
    val folderKey: String,
    val sourceKey: String,
    val targetKey: String,
    val sourceOriginal: ByteArray,
    val sourceExpected: ByteArray,
    val targetOriginal: ByteArray,
    val targetExpected: ByteArray,
)

internal data class StoredMove(
    val id: String,
    val record: MoveRecord,
)

internal interface MoveDocumentStore {
    fun read(key: String): ByteArray

    fun write(key: String, bytes: ByteArray)
}

internal interface MoveJournal {
    fun list(): List<StoredMove>

    fun save(record: MoveRecord): String

    fun delete(id: String)
}

/** The move failed, and both files were verified in their original state. */
internal class MoveRolledBackException(cause: Throwable) :
    IllegalStateException("Move failed and was rolled back", cause)

/** A move is partially applied and needs recovery before either file is used. */
internal class MoveRecoveryException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)

/**
 * Moves a todo between two documents without leaving them half changed.
 *
 * The originals are journaled before the first write. A failure restores every file the operation
 * touched. If that restoration cannot be verified, or the process stops during the move, [recover]
 * uses the journal to complete or undo the move before either document is read again.
 */
internal class TodoMoveTransaction(
    private val documents: MoveDocumentStore,
    private val journal: MoveJournal,
) {
    fun move(record: MoveRecord): Result<Unit> = runCatching {
        recover(record.folderKey)

        val journalId = journal.save(record)
        val attemptedKeys = mutableListOf<String>()
        try {
            replaceIfOriginal(record, record.targetKey, record.targetOriginal, record.targetExpected, attemptedKeys)
            replaceIfOriginal(record, record.sourceKey, record.sourceOriginal, record.sourceExpected, attemptedKeys)
        } catch (failure: Exception) {
            if (restoreRecognizedFiles(record, attemptedKeys)) {
                deleteJournal(journalId)
                throw MoveRolledBackException(failure)
            }
            throw MoveRecoveryException("A move could not be rolled back", failure)
        }

        val targetAfterMove = try {
            documents.read(record.targetKey)
        } catch (failure: Exception) {
            throw MoveRecoveryException("The moved todo could not be verified", failure)
        }
        if (!targetAfterMove.contentEquals(record.targetExpected)) {
            throw MoveRecoveryException("The moved todo changed before the move completed")
        }
        deleteJournal(journalId)
    }

    fun recover(folderKey: String) {
        try {
            journal.list()
                .filter { it.record.folderKey == folderKey }
                .forEach(::recover)
        } catch (failure: MoveRecoveryException) {
            throw failure
        } catch (failure: Exception) {
            throw MoveRecoveryException("A pending move could not be read", failure)
        }
    }

    private fun recover(stored: StoredMove) {
        val record = stored.record
        val source = documents.read(record.sourceKey)
        val target = documents.read(record.targetKey)
        val sourceState = stateOf(source, record.sourceOriginal, record.sourceExpected)
        val targetState = stateOf(target, record.targetOriginal, record.targetExpected)

        if (sourceState == FileState.EXPECTED && targetState == FileState.EXPECTED) {
            deleteJournal(stored.id)
            return
        }

        if (!restoreRecognizedFiles(record, listOf(record.targetKey, record.sourceKey))) {
            throw MoveRecoveryException("A pending move conflicts with the current files")
        }
        deleteJournal(stored.id)
    }

    private fun replaceIfOriginal(
        record: MoveRecord,
        key: String,
        original: ByteArray,
        expected: ByteArray,
        attemptedKeys: MutableList<String>,
    ) {
        if (!documents.read(key).contentEquals(original)) {
            throw IOException("File changed before the move")
        }
        attemptedKeys += key
        documents.write(key, expected)
        if (!documents.read(key).contentEquals(expected)) {
            throw IOException("The saved file did not match the move")
        }
    }

    private fun restoreRecognizedFiles(record: MoveRecord, keys: List<String>): Boolean {
        val states = mapOf(
            record.sourceKey to readState(record.sourceKey, record.sourceOriginal, record.sourceExpected),
            record.targetKey to readState(record.targetKey, record.targetOriginal, record.targetExpected),
        )
        var restoredAll = states.values.all { it != null && it != FileState.UNKNOWN }

        keys.asReversed().forEach { key ->
            val state = states[key]
            if (state == null || state == FileState.UNKNOWN) {
                restoredAll = false
                return@forEach
            }
            if (state == FileState.ORIGINAL) return@forEach

            val original = originalFor(record, key)
            if (original == null) {
                restoredAll = false
                return@forEach
            }
            try {
                documents.write(key, original)
                if (!documents.read(key).contentEquals(original)) restoredAll = false
            } catch (_: Exception) {
                restoredAll = false
            }
        }
        return restoredAll
    }

    private fun readState(key: String, original: ByteArray, expected: ByteArray): FileState? = try {
        stateOf(documents.read(key), original, expected)
    } catch (_: Exception) {
        null
    }

    private fun originalFor(record: MoveRecord, key: String): ByteArray? = when (key) {
        record.sourceKey -> record.sourceOriginal
        record.targetKey -> record.targetOriginal
        else -> null
    }

    private fun stateOf(actual: ByteArray, original: ByteArray, expected: ByteArray): FileState = when {
        actual.contentEquals(original) -> FileState.ORIGINAL
        actual.contentEquals(expected) -> FileState.EXPECTED
        looksLikePartialWrite(actual, original, expected) -> FileState.PARTIAL
        else -> FileState.UNKNOWN
    }

    private fun looksLikePartialWrite(actual: ByteArray, original: ByteArray, expected: ByteArray): Boolean {
        if (isPrefixOf(actual, expected) || isPrefixOf(actual, original)) return true

        // A provider that ignores truncation leaves the unwritten tail of the original file.
        if (actual.size != original.size) return false
        val matchingExpectedPrefix = commonPrefixLength(actual, expected)
        var firstDifferenceFromOriginal = -1
        for (index in actual.indices) {
            if (actual[index] != original[index]) firstDifferenceFromOriginal = index
        }
        return firstDifferenceFromOriginal + 1 <= matchingExpectedPrefix
    }

    private fun isPrefixOf(value: ByteArray, full: ByteArray): Boolean {
        if (value.size > full.size) return false
        for (index in value.indices) {
            if (value[index] != full[index]) return false
        }
        return true
    }

    private fun commonPrefixLength(first: ByteArray, second: ByteArray): Int {
        val limit = minOf(first.size, second.size)
        var index = 0
        while (index < limit && first[index] == second[index]) index++
        return index
    }

    private fun deleteJournal(id: String) {
        try {
            journal.delete(id)
        } catch (failure: Exception) {
            throw MoveRecoveryException("The move journal could not be cleared", failure)
        }
    }

    private enum class FileState {
        ORIGINAL,
        EXPECTED,
        PARTIAL,
        UNKNOWN,
    }
}

internal object MoveRecordCodec {
    private const val MAGIC = 0x544D4F56
    private const val VERSION = 1

    fun encode(record: MoveRecord): ByteArray {
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use { output ->
            output.writeInt(MAGIC)
            output.writeByte(VERSION)
            output.writeSizedString(record.folderKey)
            output.writeSizedString(record.sourceKey)
            output.writeSizedString(record.targetKey)
            output.writeSizedBytes(record.sourceOriginal)
            output.writeSizedBytes(record.sourceExpected)
            output.writeSizedBytes(record.targetOriginal)
            output.writeSizedBytes(record.targetExpected)
        }
        return bytes.toByteArray()
    }

    fun decode(bytes: ByteArray): MoveRecord {
        DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            if (input.readInt() != MAGIC || input.readUnsignedByte() != VERSION) {
                throw IOException("Unsupported move journal record")
            }
            val record = MoveRecord(
                folderKey = input.readSizedString(),
                sourceKey = input.readSizedString(),
                targetKey = input.readSizedString(),
                sourceOriginal = input.readSizedBytes(),
                sourceExpected = input.readSizedBytes(),
                targetOriginal = input.readSizedBytes(),
                targetExpected = input.readSizedBytes(),
            )
            if (input.available() != 0) throw IOException("Unexpected move journal data")
            return record
        }
    }

    private fun DataOutputStream.writeSizedString(value: String) {
        writeSizedBytes(value.toByteArray(Charsets.UTF_8))
    }

    private fun DataOutputStream.writeSizedBytes(value: ByteArray) {
        writeInt(value.size)
        write(value)
    }

    private fun DataInputStream.readSizedString(): String = readSizedBytes().toString(Charsets.UTF_8)

    private fun DataInputStream.readSizedBytes(): ByteArray {
        val size = readInt()
        if (size < 0 || size > available()) {
            throw IOException("Invalid move journal field size")
        }
        return ByteArray(size).also(::readFully)
    }
}

internal class FileMoveJournal(private val directory: File) : MoveJournal {
    override fun list(): List<StoredMove> {
        val files = directory.listFiles { file -> file.isFile && file.name.endsWith(EXTENSION) }.orEmpty()
        return files.map { file ->
            StoredMove(
                id = file.name.removeSuffix(EXTENSION),
                record = MoveRecordCodec.decode(file.readBytes()),
            )
        }
    }

    override fun save(record: MoveRecord): String {
        if (!directory.isDirectory && !directory.mkdirs()) {
            throw IOException("Unable to create the move journal directory")
        }
        val id = UUID.randomUUID().toString()
        val temporary = File(directory, "$id$TEMPORARY_EXTENSION")
        val destination = File(directory, "$id$EXTENSION")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(MoveRecordCodec.encode(record))
                output.fd.sync()
            }
            if (!temporary.renameTo(destination)) throw IOException("Unable to store the move journal record")
        } finally {
            if (temporary.exists()) temporary.delete()
        }
        return id
    }

    override fun delete(id: String) {
        val file = File(directory, "$id$EXTENSION")
        if (file.exists() && !file.delete()) throw IOException("Unable to delete the move journal record")
    }

    private companion object {
        const val EXTENSION = ".move"
        const val TEMPORARY_EXTENSION = ".tmp"
    }
}
