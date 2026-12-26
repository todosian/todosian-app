package com.isotjs.todosian.data

import java.io.File
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TodoMoveTransactionTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun move_writesBothFilesAndClearsJournal() {
        val store = FakeStore(originalFiles())
        val journal = FakeJournal()
        val transaction = TodoMoveTransaction(store, journal)

        transaction.move(record()).getOrThrow()

        assertEquals("- [ ] a\n", store.text("source"))
        assertEquals("- [ ] c\n- [ ] b\n", store.text("target"))
        assertTrue(journal.records.isEmpty())
    }

    @Test
    fun move_partialTargetWriteRestoresBothFiles() {
        val store = FakeStore(originalFiles())
        val journal = FakeJournal()
        val transaction = TodoMoveTransaction(store, journal)
        store.writeHook = { key, data ->
            if (key == "target") {
                store.writeHook = null
                store.files[key] = data.copyOf(2)
                throw IOException("Target write failed")
            }
        }

        val failure = transaction.move(record()).exceptionOrNull()

        assertTrue(failure is MoveRolledBackException)
        assertEquals("- [ ] a\n- [ ] b\n", store.text("source"))
        assertEquals("- [ ] c\n", store.text("target"))
        assertTrue(journal.records.isEmpty())
    }

    @Test
    fun move_partialSourceWriteRestoresTarget() {
        val store = FakeStore(originalFiles())
        val journal = FakeJournal()
        val transaction = TodoMoveTransaction(store, journal)
        store.writeHook = { key, data ->
            if (key == "source") {
                store.writeHook = null
                store.files[key] = data.copyOf(1)
                throw IOException("Source write failed")
            }
        }

        val failure = transaction.move(record()).exceptionOrNull()

        assertTrue(failure is MoveRolledBackException)
        assertEquals("- [ ] a\n- [ ] b\n", store.text("source"))
        assertEquals("- [ ] c\n", store.text("target"))
        assertTrue(journal.records.isEmpty())
    }

    @Test
    fun failedRestoreKeepsJournalUntilRecovery() {
        val store = FakeStore(originalFiles())
        val journal = FakeJournal()
        val transaction = TodoMoveTransaction(store, journal)
        var targetWrites = 0
        store.writeHook = { key, data ->
            if (key == "target") {
                targetWrites++
                if (targetWrites == 1) {
                    store.files[key] = data.copyOf(2)
                    throw IOException("Target write failed")
                }
                if (targetWrites == 2) throw IOException("Restore failed")
            }
        }

        val failure = transaction.move(record()).exceptionOrNull()

        assertTrue(failure is MoveRecoveryException)
        assertEquals("- [ ] a\n- [ ] b\n", store.text("source"))
        assertEquals("- ", store.text("target"))
        assertEquals(1, journal.records.size)

        store.writeHook = null
        transaction.recover("folder")

        assertEquals("- [ ] a\n- [ ] b\n", store.text("source"))
        assertEquals("- [ ] c\n", store.text("target"))
        assertTrue(journal.records.isEmpty())
    }

    @Test
    fun journalDeleteFailureAfterVerifiedMoveRetainsRecord() {
        val store = FakeStore(originalFiles())
        val journal = FakeJournal()
        val transaction = TodoMoveTransaction(store, journal)
        journal.deleteHook = { throw IOException("Delete failed") }

        val failure = transaction.move(record()).exceptionOrNull()

        assertTrue(failure is MoveRecoveryException)
        assertEquals("- [ ] a\n", store.text("source"))
        assertEquals("- [ ] c\n- [ ] b\n", store.text("target"))
        assertEquals(1, journal.records.size)

        journal.deleteHook = null
        transaction.recover("folder")
        assertTrue(journal.records.isEmpty())
    }

    @Test
    fun journalDeleteFailureAfterRollbackRetainsRecord() {
        val store = FakeStore(originalFiles())
        val journal = FakeJournal()
        val transaction = TodoMoveTransaction(store, journal)
        store.writeHook = { key, data ->
            if (key == "target") {
                store.writeHook = null
                store.files[key] = data.copyOf(2)
                throw IOException("Target write failed")
            }
        }
        journal.deleteHook = { throw IOException("Delete failed") }

        val failure = transaction.move(record()).exceptionOrNull()

        assertTrue(failure is MoveRecoveryException)
        assertEquals("- [ ] a\n- [ ] b\n", store.text("source"))
        assertEquals("- [ ] c\n", store.text("target"))
        assertEquals(1, journal.records.size)

        journal.deleteHook = null
        transaction.recover("folder")
        assertTrue(journal.records.isEmpty())
    }

    @Test
    fun rollbackLeavesUnknownContentUntouched() {
        val store = FakeStore(originalFiles())
        val journal = FakeJournal()
        val transaction = TodoMoveTransaction(store, journal)
        store.writeHook = { key, _ ->
            if (key == "target") {
                store.writeHook = null
                store.files[key] = bytes("edited elsewhere")
                throw IOException("Target write failed")
            }
        }

        val failure = transaction.move(record()).exceptionOrNull()

        assertTrue(failure is MoveRecoveryException)
        assertEquals("- [ ] a\n- [ ] b\n", store.text("source"))
        assertEquals("edited elsewhere", store.text("target"))
        assertEquals(1, journal.records.size)
    }

    @Test
    fun move_doesNotOverwriteTargetChangedBeforeVerification() {
        val store = FakeStore(originalFiles())
        val journal = FakeJournal()
        val transaction = TodoMoveTransaction(store, journal)
        var targetReads = 0
        store.readHook = { key ->
            if (key == "target") {
                targetReads++
                if (targetReads == 3) {
                    store.readHook = null
                    store.files[key] = bytes("edited elsewhere")
                }
            }
        }

        val failure = transaction.move(record()).exceptionOrNull()

        assertTrue(failure is MoveRecoveryException)
        assertEquals("- [ ] a\n", store.text("source"))
        assertEquals("edited elsewhere", store.text("target"))
        assertEquals(1, journal.records.size)
    }

    @Test
    fun recoveryCompletesVerifiedMove() {
        val record = record()
        val store = FakeStore(
            mapOf("source" to record.sourceExpected, "target" to record.targetExpected),
        )
        val journal = FakeJournal().apply { save(record) }
        val transaction = TodoMoveTransaction(store, journal)

        transaction.recover("folder")

        assertEquals("- [ ] a\n", store.text("source"))
        assertEquals("- [ ] c\n- [ ] b\n", store.text("target"))
        assertTrue(journal.records.isEmpty())
    }

    @Test
    fun recoveryRollsBackMixedFiles() {
        val record = record()
        val store = FakeStore(
            mapOf("source" to record.sourceExpected, "target" to record.targetOriginal),
        )
        val journal = FakeJournal().apply { save(record) }
        val transaction = TodoMoveTransaction(store, journal)

        transaction.recover("folder")

        assertEquals("- [ ] a\n- [ ] b\n", store.text("source"))
        assertEquals("- [ ] c\n", store.text("target"))
        assertTrue(journal.records.isEmpty())
    }

    @Test
    fun recoveryRestoresPartialWriteWithoutTruncation() {
        val record = MoveRecord(
            folderKey = "folder",
            sourceKey = "source",
            targetKey = "target",
            sourceOriginal = bytes("a"),
            sourceExpected = bytes(""),
            targetOriginal = bytes("abc"),
            targetExpected = bytes("XYZ"),
        )
        val untruncatedPartial = bytes("Xbc")
        val store = FakeStore(
            mapOf("source" to record.sourceOriginal, "target" to untruncatedPartial),
        )
        val journal = FakeJournal().apply { save(record) }
        val transaction = TodoMoveTransaction(store, journal)

        transaction.recover("folder")

        assertEquals("a", store.text("source"))
        assertEquals("abc", store.text("target"))
        assertTrue(journal.records.isEmpty())
    }

    @Test
    fun recoveryLeavesUnknownContentUntouched() {
        val record = record()
        val store = FakeStore(
            mapOf("source" to record.sourceExpected.copyOf(4), "target" to bytes("edited elsewhere")),
        )
        val journal = FakeJournal().apply { save(record) }
        val transaction = TodoMoveTransaction(store, journal)

        try {
            transaction.recover("folder")
            fail("Expected recovery conflict")
        } catch (expected: MoveRecoveryException) {
            assertEquals("- [ ] a\n- [ ] b\n", store.text("source"))
            assertEquals("edited elsewhere", store.text("target"))
            assertEquals(1, journal.records.size)
        }
    }

    @Test
    fun recoveryOnlyTouchesSelectedFolder() {
        val record = record()
        val store = FakeStore(
            mapOf("source" to record.sourceOriginal, "target" to record.targetExpected),
        )
        val journal = FakeJournal().apply { save(record) }
        val transaction = TodoMoveTransaction(store, journal)

        transaction.recover("other-folder")

        assertEquals("- [ ] a\n- [ ] b\n", store.text("source"))
        assertEquals("- [ ] c\n- [ ] b\n", store.text("target"))
        assertEquals(1, journal.records.size)
    }

    @Test
    fun sequentialMovesKeepEveryTodoExactlyOnce() {
        val store = FakeStore(
            mapOf("source" to bytes("- [ ] one\n- [ ] two\n- [ ] three\n"), "target" to bytes("")),
        )
        val journal = FakeJournal()
        val transaction = TodoMoveTransaction(store, journal)

        listOf("- [ ] one\n", "- [ ] two\n", "- [ ] three\n").forEach { line ->
            val source = store.text("source")
            val target = store.text("target")
            transaction.move(
                MoveRecord(
                    folderKey = "folder",
                    sourceKey = "source",
                    targetKey = "target",
                    sourceOriginal = bytes(source),
                    sourceExpected = bytes(source.replace(line, "")),
                    targetOriginal = bytes(target),
                    targetExpected = bytes(target + line),
                ),
            ).getOrThrow()
        }

        assertEquals("", store.text("source"))
        assertEquals("- [ ] one\n- [ ] two\n- [ ] three\n", store.text("target"))
        assertTrue(journal.records.isEmpty())
    }

    @Test
    fun moveRecordCodecRoundTrips() {
        val record = MoveRecord(
            folderKey = "content://folder/Â£",
            sourceKey = "content://source",
            targetKey = "content://target",
            sourceOriginal = byteArrayOf(0, 1, -1),
            sourceExpected = bytes("# Title\r\n- [ ] task 🎉\r\n"),
            targetOriginal = ByteArray(0),
            targetExpected = byteArrayOf(127, -128, 10),
        )

        val decoded = MoveRecordCodec.decode(MoveRecordCodec.encode(record))

        assertEquals(record.folderKey, decoded.folderKey)
        assertEquals(record.sourceKey, decoded.sourceKey)
        assertEquals(record.targetKey, decoded.targetKey)
        assertArrayEquals(record.sourceOriginal, decoded.sourceOriginal)
        assertArrayEquals(record.sourceExpected, decoded.sourceExpected)
        assertArrayEquals(record.targetOriginal, decoded.targetOriginal)
        assertArrayEquals(record.targetExpected, decoded.targetExpected)
    }

    @Test
    fun fileJournalRoundTripsAndIgnoresTemporaryFiles() {
        val directory = temporaryFolder.newFolder("pending-moves")
        val journal = FileMoveJournal(directory)
        val record = record()
        File(directory, "unfinished.tmp").writeText("ignored")

        val id = journal.save(record)
        val stored = journal.list().single()

        assertEquals(id, stored.id)
        assertEquals(record.folderKey, stored.record.folderKey)
        assertArrayEquals(record.sourceExpected, stored.record.sourceExpected)
        journal.delete(id)
        assertTrue(journal.list().isEmpty())
        assertTrue(File(directory, "unfinished.tmp").exists())
    }

    private fun originalFiles(): Map<String, ByteArray> {
        val record = record()
        return mapOf("source" to record.sourceOriginal, "target" to record.targetOriginal)
    }

    private fun record(): MoveRecord = MoveRecord(
        folderKey = "folder",
        sourceKey = "source",
        targetKey = "target",
        sourceOriginal = bytes("- [ ] a\n- [ ] b\n"),
        sourceExpected = bytes("- [ ] a\n"),
        targetOriginal = bytes("- [ ] c\n"),
        targetExpected = bytes("- [ ] c\n- [ ] b\n"),
    )

    private fun bytes(value: String): ByteArray = value.toByteArray(Charsets.UTF_8)

    private class FakeStore(initial: Map<String, ByteArray>) : MoveDocumentStore {
        val files = initial.mapValues { it.value.copyOf() }.toMutableMap()
        var readHook: ((String) -> Unit)? = null
        var writeHook: ((String, ByteArray) -> Unit)? = null

        override fun read(key: String): ByteArray {
            readHook?.invoke(key)
            return files[key]?.copyOf() ?: throw IOException("Missing file $key")
        }

        override fun write(key: String, bytes: ByteArray) {
            writeHook?.invoke(key, bytes)
            files[key] = bytes.copyOf()
        }

        fun text(key: String): String = files.getValue(key).toString(Charsets.UTF_8)
    }

    private class FakeJournal : MoveJournal {
        val records = linkedMapOf<String, MoveRecord>()
        var deleteHook: (() -> Unit)? = null
        private var nextId = 0

        override fun list(): List<StoredMove> = records.map { StoredMove(it.key, it.value) }

        override fun save(record: MoveRecord): String {
            val id = "record-${++nextId}"
            records[id] = record
            return id
        }

        override fun delete(id: String) {
            deleteHook?.invoke()
            records.remove(id)
        }
    }
}
