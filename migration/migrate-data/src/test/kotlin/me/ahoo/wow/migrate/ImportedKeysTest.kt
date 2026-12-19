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

import io.mockk.every
import io.mockk.spyk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.spi.reservation.ReservationScope
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.io.BufferedReader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.CountDownLatch
import kotlin.io.path.listDirectoryEntries

class ImportedKeysTest {
    @TempDir
    lateinit var directory: Path

    private val owner = AggregateType("example", "order").ref("(0)", "o-1")
    private val scope = ReservationScope.of(owner.type, ReservationScope.SYSTEM_TENANT, "order.no")

    private fun key(name: String, key: String) = ImportedKey.of(name, key, scope, owner)

    private suspend fun FileImportedKeys.keysOf(name: String): List<ImportedKey> =
        mutableListOf<ImportedKey>().also { keys -> forEach(name) { keys += it } }

    @Test
    fun `the file keeps the keys in order, and retain rewrites only those of its PrepareKey`(): Unit = runTest {
        val path = directory.resolve("checkpoint.json.reservations.jsonl")
        val keys = FileImportedKeys(path)
        keys.keysOf("order_no").assert().isEmpty()
        keys.retain("order_no") { true }
        keys.add(emptyList())
        Files.exists(path).assert().isFalse()

        keys.add(listOf(key("order_no", "NO-1"), key("order_code", "C-1")))
        keys.add(listOf(key("order_no", "NO-2")))
        val reopened = FileImportedKeys(path)
        reopened.keysOf("order_no").assert().containsExactly(key("order_no", "NO-1"), key("order_no", "NO-2"))
        keys.keysOf("order_no").first().also {
            it.scope().assert().isEqualTo(scope)
            it.owner().assert().isEqualTo(owner)
        }

        keys.retain("order_no") { it.key == "NO-2" }
        keys.keysOf("order_no").assert().containsExactly(key("order_no", "NO-2"))
        keys.keysOf("order_code").assert().containsExactly(key("order_code", "C-1"))
    }

    @Test
    fun `clear forgets every key, the file keeping its mark, and a missing file stays missing (#9850)`(): Unit =
        runTest {
            val path = directory.resolve("keys.jsonl")
            FileImportedKeys(path).clear()
            Files.exists(path).assert().isFalse()
            val keys = FileImportedKeys(path)
            keys.add(listOf(key("order_no", "NO-1"), key("sku", "S-1")))
            keys.clear()
            keys.keysOf("order_no").assert().isEmpty()
            keys.keysOf("sku").assert().isEmpty()
            Files.readString(path).assert().isEqualTo("{\"format\":1}\n")
            keys.add(listOf(key("order_no", "NO-2")))
            keys.keysOf("order_no").assert().containsExactly(key("order_no", "NO-2"))
        }

    @Test
    fun `a last line cut short is ignored, a broken line before it is not`(): Unit = runTest {
        val path = directory.resolve("keys.jsonl")
        val keys = FileImportedKeys(path)
        keys.add(listOf(key("order_no", "NO-1")))
        Files.writeString(path, "{\"name\":\"order_no\",\"cont", StandardOpenOption.APPEND)
        keys.keysOf("order_no").assert().containsExactly(key("order_no", "NO-1"))

        // The key line after the format mark, written again after the line it completes, which is broken.
        Files.writeString(path, "\n" + Files.readAllLines(path)[1] + "\n", StandardOpenOption.APPEND)
        assertThrows<MigrationException> { keys.keysOf("order_no") }.message!!.assert().contains("Line 3 of $path")
    }

    @Test
    fun `keys added after a line cut short follow the last whole line, and every key is read back`(): Unit = runTest {
        val path = directory.resolve("keys.jsonl")
        val keys = FileImportedKeys(path)
        keys.add(listOf(key("order_no", "NO-1")))
        val whole = Files.size(path)
        Files.writeString(path, "{\"name\":\"order_no\",\"cont", StandardOpenOption.APPEND)
        keys.add(listOf(key("order_no", "NO-2"), key("order_no", "NO-3")))
        keys.keysOf("order_no").assert()
            .containsExactly(key("order_no", "NO-1"), key("order_no", "NO-2"), key("order_no", "NO-3"))

        // A single key after the cut is read back too, not taken for a last line cut short.
        Files.writeString(path, "{\"name\":", StandardOpenOption.APPEND)
        keys.add(listOf(key("order_no", "NO-4")))
        keys.keysOf("order_no").map { it.key }.assert().containsExactly("NO-1", "NO-2", "NO-3", "NO-4")
        keys.retain("order_no") { true }
        keys.keysOf("order_no").map { it.key }.assert().containsExactly("NO-1", "NO-2", "NO-3", "NO-4")

        // A whole key the stop left without its line break was never confirmed: it is cut off like any cut line.
        val cutWhole = directory.resolve("cut-whole.jsonl")
        Files.write(cutWhole, Files.readAllBytes(path).copyOf(whole.toInt() - 1))
        FileImportedKeys(cutWhole).keysOf("order_no").assert().isEmpty()
        FileImportedKeys(cutWhole).add(listOf(key("order_no", "NO-5")))
        FileImportedKeys(cutWhole).keysOf("order_no").map { it.key }.assert().containsExactly("NO-5")
    }

    @Test
    fun `a line cut short longer than a read of the tail is cut off whole`(): Unit = runTest {
        val path = directory.resolve("keys.jsonl")
        val keys = FileImportedKeys(path)
        keys.add(listOf(key("order_no", "NO-1")))
        Files.writeString(path, "x".repeat(10_000), StandardOpenOption.APPEND)
        keys.add(listOf(key("order_no", "NO-2")))
        keys.keysOf("order_no").map { it.key }.assert().containsExactly("NO-1", "NO-2")

        val noBreak = directory.resolve("no-break.jsonl")
        Files.writeString(noBreak, "y".repeat(10_000))
        FileImportedKeys(noBreak).add(listOf(key("order_no", "NO-3")))
        FileImportedKeys(noBreak).keysOf("order_no").map { it.key }.assert().containsExactly("NO-3")
    }

    @Test
    fun `a retain of more keys than one chunk holds keeps each kept key, in order`(): Unit = runTest {
        val path = directory.resolve("keys.jsonl")
        val keys = FileImportedKeys(path)
        keys.add((1..KEYS).map { key("order_no", "NO-$it") } + key("order_code", "C-1"))
        keys.retain("order_no") { it.key.removePrefix("NO-").toInt() % 2 == 0 }
        keys.keysOf("order_no").map { it.key }.assert().containsExactlyElementsOf((2..KEYS step 2).map { "NO-$it" })
        keys.keysOf("order_code").map { it.key }.assert().containsExactly("C-1")
        directory.listDirectoryEntries("*.tmp").assert().isEmpty()
    }

    @Test
    fun `a retain that fails leaves the record as it was, and no temporary file`(): Unit = runTest {
        val path = directory.resolve("keys.jsonl")
        val keys = FileImportedKeys(path)
        keys.add(listOf(key("order_no", "NO-1"), key("order_no", "NO-2")))
        assertThrows<IllegalStateException> { keys.retain("order_no") { error("V10 is unavailable") } }
        keys.keysOf("order_no").map { it.key }.assert().containsExactly("NO-1", "NO-2")
        directory.listDirectoryEntries("*.tmp").assert().isEmpty()
    }

    /**
     * #7983: a cancel while a retain opens the record's replacement. On `main` the open's result was dropped as the
     * cancelled call returned: its temporary file was left beside the record, and its channel open.
     */
    @Test
    fun `a cancel while a retain opens its replacement leaves no temporary file`(): Unit = runBlocking {
        val path = directory.resolve("keys.jsonl")
        FileImportedKeys(path).add(listOf(key("order_no", "NO-1")))
        val opening = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val files = spyk(DurableFiles())
        every { files.replacing(any()) } answers {
            opening.countDown()
            cancelled.await()
            callOriginal()
        }
        val retain = launch(Dispatchers.Default) { FileImportedKeys(path, files).retain("order_no") { false } }
        withContext(Dispatchers.IO) { opening.await() }
        retain.cancel()
        cancelled.countDown()
        retain.join()
        directory.listDirectoryEntries("*.tmp").assert().isEmpty()
        FileImportedKeys(path).keysOf("order_no").map { it.key }.assert().containsExactly("NO-1")
    }

    /** #7983: a cancel while a read opens the record. On `main` the reader it opened was dropped unclosed. */
    @Test
    fun `a cancel while a read opens the record closes what it opened`(): Unit = runBlocking {
        val path = directory.resolve("keys.jsonl")
        FileImportedKeys(path).add(listOf(key("order_no", "NO-1")))
        val opening = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val keys = FileImportedKeys(path) { file ->
            opening.countDown()
            cancelled.await()
            object : BufferedReader(Files.newBufferedReader(file)) {
                override fun close() {
                    closed.countDown()
                    super.close()
                }
            }
        }
        val read = launch(Dispatchers.Default) { keys.forEach("order_no") { } }
        withContext(Dispatchers.IO) { opening.await() }
        read.cancel()
        cancelled.countDown()
        read.join()
        closed.count.assert().isZero()
    }

    @Test
    fun `in memory keys retain as the file does`(): Unit = runTest {
        val keys = InMemoryImportedKeys()
        keys.add(listOf(key("order_no", "NO-1"), key("order_code", "C-1"), key("order_no", "NO-2")))
        keys.retain("order_no") { it.key == "NO-1" }
        keys.all.assert().containsExactly(key("order_no", "NO-1"), key("order_code", "C-1"))
        mutableListOf<String>().also { seen -> keys.forEach("order_code") { seen += it.key } }
            .assert().containsExactly("C-1")
    }

    private companion object {
        /** More keys than one chunk of a retain's writes holds. */
        const val KEYS = 200
    }
}
