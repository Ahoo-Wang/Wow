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

package me.ahoo.wow.rehearsal

import com.sun.net.httpserver.HttpServer
import me.ahoo.test.asserts.assert
import me.ahoo.wow.rehearsal.driver.RehearsalDriver
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger

/**
 * `driver views states` and `driver views await` pass only on views the host shows, and say of any other what the host
 * answered: a read that failed is never taken for a view that is not there.
 */
class ViewStatesTest {
    @TempDir
    lateinit var tempDir: Path

    /** The book, or the touched file, of the views [ids], each at version 2. */
    private fun booked(vararg ids: String): File = tempDir.resolve("views.tsv").toFile().apply {
        writeText(ids.joinToString("") { "$it\tt0\tu-0001\tView $it\t2\t0\n" })
    }

    /**
     * The exit code of `driver views` with [args], and what it printed, against a host that gives [answer], a status and
     * a body, for the last part of a request's path but `state`: a view's id on V10.
     */
    private fun views(vararg args: String, answer: (String) -> Pair<Int, String>): Pair<Int, String> {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val (status, body) = answer(exchange.requestURI.path.removeSuffix("/state").substringAfterLast('/'))
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val out = ByteArrayOutputStream()
        val before = System.out to System.err
        PrintStream(out, true).let {
            System.setOut(it)
            System.setErr(it)
        }
        try {
            val base = "--base=http://127.0.0.1:${server.address.port}"
            return RehearsalDriver(listOf("views", *args, base)).run() to out.toString().trim()
        } finally {
            System.setOut(before.first)
            System.setErr(before.second)
            server.stop(0)
        }
    }

    @Test
    fun `states names each view the host does not show, and what it answered, and fails`() {
        val out = tempDir.resolve("states.json").toFile()
        val book = booked("a", "b", "c", "d")
        val (exit, log) = views("states", "--version=v10", "--book=$book", "--out=$out") { view ->
            when (view) {
                "a" -> 200 to """{"version":2,"state":{"title":"View a"}}"""
                "b" -> 503 to """{"status":503}"""
                "c" -> 200 to """{"version":2,"deleted":true,"state":{}}"""
                else -> 404 to "{}"
            }
        }
        exit.assert().describedAs(log).isEqualTo(1)
        log.lines().assert().containsExactly(
            """MISSING view b: ReadFailure(status=503, detail={"status":503})""",
            "MISSING view c: Deleted(version=2)",
            "MISSING view d: Absent",
            """{"command":"views-states","sampled":4,"read":1,"unread":1,"stale":0}""",
        )
        out.readText().assert().isEqualTo("""{"a":{"title":"View a","version":2}}""")
    }

    @Test
    fun `states passes when the host shows every view`() {
        val out = tempDir.resolve("states.json").toFile()
        val (exit, log) = views("states", "--version=v10", "--book=${booked("a", "b")}", "--out=$out") {
            200 to """{"version":2,"state":{}}"""
        }
        exit.assert().describedAs(log).isEqualTo(0)
        log.assert().isEqualTo("""{"command":"views-states","sampled":2,"read":2,"unread":0,"stale":0}""")
    }

    @Test
    fun `states tells a snapshot 9x does not list from a list it does not give`() {
        val out = tempDir.resolve("states.json").toFile()
        val arguments = arrayOf("states", "--version=9x", "--book=${booked("a", "b")}", "--out=$out")
        val (unlisted, listed) = views(*arguments) { 200 to """[{"aggregateId":"a","version":2,"state":{}}]""" }
        unlisted.assert().describedAs(listed).isEqualTo(1)
        listed.assert().contains("MISSING view b: Absent", "\"read\":1,\"unread\":0")

        val (failed, log) = views(*arguments) { 500 to """{"errorCode":"Err"}""" }
        failed.assert().describedAs(log).isEqualTo(1)
        log.assert().contains(
            """MISSING view a: ReadFailure(status=500, detail={"errorCode":"Err"})""",
            """MISSING view b: ReadFailure(status=500, detail={"errorCode":"Err"})""",
            "\"read\":0,\"unread\":2",
        )
    }

    /** The exit code and the output of `states` for the views a and b of 9.x, whose snapshot list answers [body]. */
    private fun listed(body: String): Pair<Int, String> {
        val out = tempDir.resolve("states.json")
        return views("states", "--version=9x", "--book=${booked("a", "b")}", "--out=$out") { 200 to body }
    }

    /** Holds that `states` reads neither a nor b of a snapshot list that answers [body], and fails. */
    private fun readsNoneOf(body: String) {
        val (exit, log) = listed(body)
        exit.assert().describedAs("$body:\n$log").isEqualTo(1)
        log.lines().assert().containsExactly(
            "MISSING view a: ReadFailure(status=200, detail=$body)",
            "MISSING view b: ReadFailure(status=200, detail=$body)",
            """{"command":"views-states","sampled":2,"read":0,"unread":2,"stale":0}""",
        )
    }

    @Test
    fun `states reads no view of a 9x answer that is no list`() {
        val cutShort = """[{"aggregateId":"a","version":2,"state":{}}"""
        listOf("{}", "", "null", "\"a\"", "[", cutShort, "<html>").forEach(::readsNoneOf)
    }

    @Test
    fun `states tells a deleted 9x snapshot and a malformed one from a view 9x does not list`() {
        val b = """{"aggregateId":"b","version":2,"deleted":false,"state":{}}"""
        val deleted = listOf(
            """{"aggregateId":"a","version":3,"deleted":true,"state":{}}""",
            """{"aggregateId":"a","version":3,"deleted":true}""",
        )
        val malformed = listOf(
            """{"aggregateId":"a","version":0,"state":{}}""",
            """{"aggregateId":"a","version":-1,"state":{}}""",
            """{"aggregateId":"a","version":0,"deleted":true}""",
            """{"aggregateId":"a","version":"2","state":{}}""",
            """{"aggregateId":"a","version":2.5,"state":{}}""",
            """{"aggregateId":"a","version":null,"state":{}}""",
            """{"aggregateId":"a","state":{}}""",
            """{"aggregateId":"a","version":2}""",
            """{"aggregateId":"a","version":2,"state":null}""",
            """{"aggregateId":"a","version":2,"state":[]}""",
            """{"aggregateId":"a","version":2,"deleted":"true","state":{}}""",
            """{"aggregateId":"a","deleted":true}""",
        )
        for (a in deleted + malformed) {
            val held = if (a in deleted) "Deleted(version=3)" else "ReadFailure(status=200, detail=$a)"
            val unread = if (a in deleted) 0 else 1
            val (exit, log) = listed("[$a,$b]")
            exit.assert().describedAs("$a:\n$log").isEqualTo(1)
            log.lines().assert().containsExactly(
                "MISSING view a: $held",
                """{"command":"views-states","sampled":2,"read":1,"unread":$unread,"stale":0}""",
            )
        }
    }

    @Test
    fun `states reads no view of a 9x list that holds anything but a snapshot of one it asked for`() {
        val a = """{"aggregateId":"a","version":2,"state":{}}"""
        val b = """{"aggregateId":"b","version":2,"deleted":null,"state":{}}"""
        val unnamed = """{"aggregateId":1,"version":2,"state":{}}"""
        val unasked = a.replace("\"a\"", "\"c\"")
        for (stranger in listOf("1", "null", "[]", "{}", unnamed, unasked)) {
            // In place of a view it leaves out, and beside every view asked for.
            readsNoneOf("[$stranger,$b]")
            readsNoneOf("[$a,$b,$stranger]")
        }
    }

    @Test
    fun `states tells a view the 9x list holds twice from one it leaves out`() {
        val b = """{"aggregateId":"b","version":2,"deleted":null,"state":{}}"""
        val (twice, log) = listed("[$b,$b]")
        twice.assert().describedAs(log).isEqualTo(1)
        log.assert().contains(
            "MISSING view a: Absent",
            "MISSING view b: ReadFailure(status=200, detail=[$b, $b]",
            "\"read\":0,\"unread\":1",
        )
    }

    @Test
    fun `states refuses a book that names a view twice, and reads none`() {
        val reads = AtomicInteger()
        for (version in listOf("9x", "v10")) {
            val out = tempDir.resolve("states-$version.json").toFile()
            val book = booked("a", "b", "a")
            val (exit, log) = views("states", "--version=$version", "--book=$book", "--out=$out") {
                reads.incrementAndGet()
                200 to """{"version":2,"state":{}}"""
            }
            exit.assert().describedAs(log).isEqualTo(1)
            log.assert().isEqualTo("DUPLICATE view a: the book names it 2 times")
            out.exists().assert().isFalse()
        }
        reads.get().assert().isEqualTo(0)
    }

    @Test
    fun `states refuses a view the book names twice where the sample or a deletion leaves one of the two out`() {
        val reads = AtomicInteger()
        fun refused(book: File, vararg sample: String) {
            val out = tempDir.resolve("states.json").toFile()
            val (exit, log) = views("states", "--version=9x", "--book=$book", "--out=$out", *sample) {
                reads.incrementAndGet()
                200 to "[]"
            }
            exit.assert().describedAs(log).isEqualTo(1)
            log.assert().isEqualTo("DUPLICATE view a: the book names it 2 times")
            out.exists().assert().isFalse()
        }

        refused(booked("a", "a", "b"), "--sample=10")
        refused(booked("a", "b").apply { appendText("a\tt0\tu-0001\tView a\t3\t1\n") })
        reads.get().assert().isEqualTo(0)
    }

    @Test
    fun `await goes on past a read that fails and past a version before the touched one`() {
        val answers = listOf(503 to "", 404 to "{}", 200 to """{"version":1,"state":{}}""")
        val reads = AtomicInteger()
        val (exit, log) = views("await", "--touched=${booked("a")}") {
            answers.getOrElse(reads.getAndIncrement()) { 200 to """{"version":2,"state":{}}""" }
        }
        exit.assert().describedAs(log).isEqualTo(0)
        log.assert().contains("\"behind\":0,\"unread\":0")
        reads.get().assert().isEqualTo(4)
    }

    @Test
    fun `await fails on a view it waited for in vain, and says what it last read of it`() {
        val (exit, log) = views("await", "--touched=${booked("a", "b")}", "--timeout=1") { view ->
            if (view == "a") 503 to """{"status":503}""" else 200 to """{"version":3,"deleted":true}"""
        }
        exit.assert().describedAs(log).isEqualTo(1)
        log.assert().contains(
            """BEHIND view a, booked at v2: ReadFailure(status=503, detail={"status":503})""",
            "BEHIND view b, booked at v2: Deleted(version=3)",
            "\"views\":2,\"behind\":2,\"unread\":1",
        )
    }
}
