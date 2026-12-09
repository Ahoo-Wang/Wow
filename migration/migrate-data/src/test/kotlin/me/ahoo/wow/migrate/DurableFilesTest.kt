/*
 * Copyright [2021-present] [ahoo wang <ahoowang@qq.com> (https://github.com/Ahoo-Wang)].
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *      http://www.apache.org/licenses/LICENSE-2.0
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package me.ahoo.wow.migrate

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.reservation.ReservationScope
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * #7319: the tool's own files replaced so that a machine stopped at any point leaves the old content or the new one
 * whole ([DurableFiles]): the new content forced to the disk before it moves over the file, the move forced after it.
 * The record of the imported keys ([FileImportedKeys.retain]) moved its rewrite over the file unforced.
 *
 * #7883: each record a later run reads is durable before the run relies on it, a file's name as much as its content:
 * the record of the imported keys has its name forced into its directory before a run first confirms keys, by the
 * run's first [FileImportedKeys.add], whether it created the record or an earlier run that stopped before the force
 * did; and a force of a directory that fails fails the write instead of being passed over.
 */
internal class DurableFilesTest {
    @TempDir
    lateinit var directory: Path

    private fun key(name: String, key: String) = ImportedKey.of(name, key, scope, owner)

    /** What a force saw: the path it forced, what that path held then if a file, and what [file] held then. */
    private data class Forced(val at: Path, val held: String?, val file: String)

    /** [DurableFiles] that records each force of [file]'s replacement before it forces. */
    private fun recording(file: Path, forced: MutableList<Forced>) = DurableFiles { at, channel ->
        forced += Forced(at, at.takeIf { Files.isRegularFile(it) }?.let(Files::readString), Files.readString(file))
        channel.force(true)
    }

    private fun keysIn(text: String?): List<String> = text.orEmpty().lines().filter { it.isNotEmpty() }
        .filterNot { it == "{\"format\":1}" }
        .map { WowJson.mapper.readValue(it, ImportedKey::class.java).key }

    @Test
    fun `retain forces the kept keys to the disk before they replace the record, and the move after`(): Unit = runTest {
        val path = directory.resolve("checkpoint.json.reservations.jsonl")
        val forced = mutableListOf<Forced>()
        val keys = FileImportedKeys(path, recording(path, forced))
        keys.add(listOf(key("order_no", "NO-1"), key("order_code", "C-1"), key("order_no", "NO-2")))
        // The add created the record, and forced its name into the directory (#7883).
        forced.map { it.at }.assert().containsExactly(directory)
        forced.clear()

        keys.retain("order_no") { it.key == "NO-2" }

        forced.size.assert().isEqualTo(2)
        // The kept keys, forced in a file beside the record while the record still holds every key.
        forced[0].at.parent.assert().isEqualTo(directory)
        forced[0].at.assert().isNotEqualTo(path)
        keysIn(forced[0].held).assert().containsExactly("C-1", "NO-2")
        keysIn(forced[0].file).assert().containsExactly("NO-1", "C-1", "NO-2")
        // Then the directory, once the record holds the kept keys.
        forced[1].at.assert().isEqualTo(directory)
        keysIn(forced[1].file).assert().containsExactly("C-1", "NO-2")
        leftovers().assert().isEmpty()
    }

    @Test
    fun `a retain that fails midway leaves the record as it was, and no file beside it`(): Unit = runTest {
        val path = directory.resolve("keys.jsonl")
        val keys = FileImportedKeys(path)
        keys.add(listOf(key("order_no", "NO-1"), key("order_no", "NO-2")))
        assertThrows<IllegalStateException> {
            keys.retain("order_no") { key ->
                check(key.key == "NO-1") { "stopped" }
                true
            }
        }
        keysIn(Files.readString(path)).assert().containsExactly("NO-1", "NO-2")
        leftovers().assert().isEmpty()
    }

    @Test
    fun `the checkpoints file is replaced the same way`(): Unit = runBlocking {
        val path = directory.resolve("checkpoint.json")
        val aggregate = NineXAggregate("example-service", "order")
        val forced = mutableListOf<Forced>()
        Files.writeString(path, WowJson.mapper.writeValueAsString(ImportCheckpoints.EMPTY))
        FileCheckpointRepository(path, recording(path, forced)).update {
            it.with(aggregate, AggregateCheckpoint(startedAt = 1))
        }
        forced.map { it.at.parent }.assert().containsExactly(directory, directory.parent)
        forced[0].held!!.assert().contains("example-service.order")
        forced[0].file.assert().doesNotContain("example-service.order")
        forced[1].file.assert().contains("example-service.order")
        leftovers().assert().isEmpty()
    }

    /**
     * [write] through a [DurableFiles] that records each path it forces, as `directory` or `temporary` (a file beside
     * the record); one whose force of a directory fails ([failing]) answers the failure.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("rows")
    fun `each record a later run reads is durable before the run relies on it`(
        case: String,
        write: suspend (DurableFiles, Path) -> Unit,
        failing: Boolean,
        expected: String,
    ): Unit = runTest {
        val forced = mutableListOf<String>()
        val files = DurableFiles { at, channel ->
            if (Files.isDirectory(at)) {
                if (failing) {
                    throw IOException("Input/output error")
                }
                // The record's own directory, or which one was forced instead.
                forced += if (at == directory) "directory" else "directory $at"
            } else {
                forced += "temporary"
            }
            channel.force(true)
        }
        val answer = try {
            write(files, directory)
            forced.joinToString()
        } catch (failure: IOException) {
            "failed: ${failure.message}"
        }
        answer.assert().describedAs(case).isEqualTo(expected)
    }

    @Test
    fun `a directory that does not open fails the write, and only a platform that opens none passes over it`(): Unit = runBlocking {
        val forced = mutableListOf<Path>()
        assertThrows<NoSuchFileException> {
            DurableFiles { at, _ -> forced.add(at) }.named(directory.resolve("gone").resolve("checkpoint.json"))
        }
        // As on Windows, which opens no directory as a channel: nothing is forced, and nothing fails.
        DurableFiles(opensDirectories = false) { at, _ -> forced.add(at) }.named(directory.resolve("checkpoint.json"))
        forced.assert().isEmpty()
        val platforms = listOf("Windows Server 2022", "Linux", "Mac OS X")
        platforms.map(::opensDirectories).assert().containsExactly(false, true, true)
    }

    /**
     * #7958's review: `draft-map` writes the map a person on the host then resolves, so the map is readable as they
     * made it: a new map gets what a plain create gives in its directory (the umask's), and `--force` keeps the
     * permissions of the map it replaces. A checkpoint stays its owner's alone.
     */
    @ParameterizedTest(name = "{0}")
    @MethodSource("mapPermissions")
    fun `the map draft is readable as a plain create, or as the map it replaces`(
        case: String,
        before: String?
    ): Unit = runBlocking {
        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())
        val map = directory.resolve("migration-map.json")
        val expected = if (before == null) {
            PosixFilePermissions.toString(Files.getPosixFilePermissions(Files.createFile(directory.resolve("plain"))))
        } else {
            Files.setPosixFilePermissions(Files.createFile(map), PosixFilePermissions.fromString(before))
            before
        }
        DurableFiles().write(map, "{\"drafted\": true}")
        PosixFilePermissions.toString(Files.getPosixFilePermissions(map)).assert().describedAs(case).isEqualTo(expected)
        checkpoints(directory).save(ImportCheckpoints.EMPTY)
        PosixFilePermissions.toString(Files.getPosixFilePermissions(directory.resolve("checkpoint.json"))).assert()
            .isEqualTo("rw-------")
    }

    @Test
    fun `a channel that fails to open leaves no temporary file behind in replacing or write`() {
        val checkpoint = directory.resolve("checkpoint.json")
        Files.writeString(checkpoint, "{\"before\":true}")
        val files = DurableFiles(openWrite = { throw IOException("Too many open files") })

        assertThrows<IOException> {
            files.replacing(checkpoint)
        }.message.assert().isEqualTo("Too many open files")
        leftovers().assert().isEmpty()
        Files.readString(checkpoint).assert().isEqualTo("{\"before\":true}")

        val draft = directory.resolve("migration-map.json")
        assertThrows<IOException> {
            files.write(draft, "{\"drafted\":true}")
        }.message.assert().isEqualTo("Too many open files")
        leftovers().assert().isEmpty()
        Files.exists(draft).assert().isFalse()
    }

    private fun leftovers(): List<String> =
        directory.listDirectoryEntries().map { it.name }.filter { it.endsWith(".tmp") }

    companion object {
        @JvmStatic
        fun mapPermissions(): List<Arguments> = listOf(
            Arguments.of("a new map", null),
            Arguments.of("--force over a map of rw-rw-r--", "rw-rw-r--"),
        )

        private val owner = AggregateType("example", "order").ref("(0)", "o-1")
        private val scope = ReservationScope.of(owner.type, ReservationScope.SYSTEM_TENANT, "order.no")
        private val aggregate = NineXAggregate("example-service", "order")

        private fun keys(directory: Path, files: DurableFiles = DurableFiles()) =
            FileImportedKeys(directory.resolve("checkpoint.json.reservations.jsonl"), files)

        private fun checkpoints(directory: Path, files: DurableFiles = DurableFiles()) =
            FileCheckpointRepository(directory.resolve("checkpoint.json"), files)

        private suspend fun add(directory: Path, files: DurableFiles = DurableFiles()) =
            keys(directory, files).add(listOf(ImportedKey.of("order_no", "NO-1", scope, owner)))

        /** Two adds through one record of the imported keys, as one run makes them; its file [removedBetween] them. */
        private suspend fun addTwice(directory: Path, files: DurableFiles, removedBetween: Boolean = false) {
            val keys = keys(directory, files)
            keys.add(listOf(ImportedKey.of("order_no", "NO-1", scope, owner)))
            if (removedBetween) {
                Files.delete(directory.resolve("checkpoint.json.reservations.jsonl"))
            }
            keys.add(listOf(ImportedKey.of("order_no", "NO-2", scope, owner)))
        }

        private suspend fun retain(files: DurableFiles, directory: Path) {
            add(directory)
            keys(directory, files).retain("order_no") { false }
        }

        /** `draft-map --force`'s write of the map over one a person may have edited. */
        private fun draft(files: DurableFiles, directory: Path) {
            val map = directory.resolve("migration-map.json")
            Files.writeString(map, "{\"edited\": true}")
            files.write(map, "{\"drafted\": true}")
        }

        private suspend fun save(files: DurableFiles, directory: Path) =
            checkpoints(directory, files).save(ImportCheckpoints.EMPTY)

        private suspend fun update(files: DurableFiles, directory: Path) {
            save(DurableFiles(), directory)
            checkpoints(directory, files).update { it.with(aggregate, AggregateCheckpoint(startedAt = 1)) }
        }

        private const val REPLACED = "temporary, directory"
        private const val FAILED = "failed: Input/output error"

        private val ROWS: List<Pair<String, Arguments>> = listOf(
            "the imported keys: add, creating the record (#7883)" to
                row({ files, at -> add(at, files) }, expected = "directory"),
            "the imported keys: the first add of a run, to the record an earlier run created" to
                row({ files, at ->
                    // The earlier run may have stopped between creating the record and forcing its name.
                    add(at)
                    add(at, files)
                }, expected = "directory"),
            "the imported keys: a later add of the run, the name forced by its first" to
                row({ files, at -> addTwice(at, files) }, expected = "directory"),
            "the imported keys: a later add of the run that creates the record again, removed since" to
                row({ files, at -> addTwice(at, files, removedBetween = true) }, expected = "directory, directory"),
            "the imported keys: retain, replacing the record" to
                row({ files, at -> retain(files, at) }, expected = REPLACED),
            "the checkpoints: the first save, creating the file" to
                row({ files, at -> save(files, at) }, expected = REPLACED),
            "the checkpoints: an update, replacing the file" to
                row({ files, at -> update(files, at) }, expected = REPLACED),
            "a force of the directory that fails: add, creating the record" to
                row({ files, at -> add(at, files) }, failing = true, expected = FAILED),
            "a force of the directory that fails: retain" to
                row({ files, at -> retain(files, at) }, failing = true, expected = FAILED),
            "a force of the directory that fails: the checkpoints' save" to
                row({ files, at -> save(files, at) }, failing = true, expected = FAILED),
            "a force of the directory that fails: the checkpoints' update" to
                row({ files, at -> update(files, at) }, failing = true, expected = FAILED),
            "the map draft: written over a map" to
                row({ files, at -> draft(files, at) }, expected = REPLACED),
            "a force of the directory that fails: the map draft" to
                row({ files, at -> draft(files, at) }, failing = true, expected = FAILED),
        )

        private fun row(write: suspend (DurableFiles, Path) -> Unit, failing: Boolean = false, expected: String) =
            Arguments.of(write, failing, expected)

        @JvmStatic
        fun rows(): List<Arguments> = ROWS.map { (case, row) -> Arguments.of(case, *row.get()) }
    }
}
