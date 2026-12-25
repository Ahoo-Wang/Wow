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

package me.ahoo.wow.kernel

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateRef
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.spi.log.EventStreamRecord
import org.junit.jupiter.api.Test

/**
 * Two commands a transformer made of one input under one request id are one request, whatever it made of the input each
 * time: another aggregate, another command (#10876). They are known by the headers admission records the input under,
 * its name and the aggregate it named. [KernelRequestReuseTest] holds the rule for every other command: another
 * aggregate or another command under a used request id is a request id reused.
 */
class KernelSameInputTest {
    data class Open(val name: String)
    data class Edit(val name: String)
    data class Guard(val name: String)

    /** Mounted: the input the commands are made of, renamed from [FORMER]. */
    data class Put(val name: String)
    data class Drop(val name: String)
    data class Opened(val name: String)
    data class Edited(val name: String)

    class Account

    private val decided = ArrayList<String>()
    private var hold: CompletableDeferred<Unit>? = null
    private val editing = CompletableDeferred<Unit>()

    private val model = aggregate<Account>("same", "account") {
        initial { Account() }
        decide<Open>(Creation.REQUIRED) { _, body ->
            decided += "Open"
            Decision.events(Opened(body.name))
        }
        decideSuspending<Edit> { _, body ->
            decided += "Edit"
            editing.complete(Unit)
            hold?.await()
            Decision.events(Edited(body.name))
        }
        decide<Guard> { _, body -> Decision.reject("guarded", body.name, listOf(Edited(body.name))) }
        mount<Put>()
        mount<Drop>()
        alias<Put>("Store")
        alias<Edit>("Change")
        evolve<Opened> { }
        evolve<Edited> { }
    }

    /** Mounted on a second aggregate to test cross-aggregate transformer inputs. */
    data class OtherPut(val name: String)
    data class OtherFormer(val name: String)
    class Thing

    private val otherModel = aggregate<Thing>("other", "thing") {
        initial { Thing() }
        mount<OtherPut>("other.thing.Put")
        mount<OtherFormer>("other.thing.Former")
    }
    private val log = InMemoryEventLog(partitions = 4)
    private val kernel = Kernel(log, commandTypes = CommandTypes.of(listOf(model, otherModel)))
    private val alice = Scope("alice")
    private val a = model.type.ref("t", "a")
    private val b = model.type.ref("t", "b")

    /** The headers admission records an input under; their names are stored, so they are written out here. */
    private fun from(input: String, id: String? = null): Map<String, String> = buildMap {
        put("wow.transformed-from", input)
        id?.let { put("wow.transformed-from-id", it) }
    }

    private var sent = 0

    private suspend fun send(
        ref: AggregateRef,
        body: Any,
        headers: Map<String, String> = from(PUT),
        scope: Scope = alice,
        requestId: String = "r-1",
    ): CommandOutcome =
        kernel.execute(model, Command("c-${++sent}", requestId, ref, body, scope = scope, headers = headers))

    private suspend fun opened(vararg refs: AggregateRef) {
        refs.forEach { send(it, Open("savings"), emptyMap(), requestId = "open-${it.id}") }
        decided.clear()
    }

    private fun CommandOutcome.code() = (this as CommandOutcome.Rejected).rejection.code

    @Test
    fun `the same input under the same request is its commit's duplicate, on another aggregate or as another command`():
        Unit = runBlocking {
        opened(a, b)
        val committed = (send(a, Edit("x")) as CommandOutcome.Committed).stream
        decided.clear()

        listOf(send(b, Edit("x")), send(a, Open("x")), send(model.type.ref("t", "new"), Open("x"))).forEach {
            (it as CommandOutcome.AlreadyCommitted).stream.assert().isEqualTo(committed)
        }
        decided.assert().doesNotContain("Edit")
        listOf("a" to 2, "b" to 1, "new" to 0).forEach { (id, version) ->
            log.read(model.type.ref("t", id)).toList().size.assert().isEqualTo(version)
        }
    }

    @Test
    fun `a rejection the same input committed is its answer, and names the aggregate it was committed on`(): Unit =
        runBlocking {
            opened(a, b)
            (send(a, Guard("x")) as CommandOutcome.Committed).rejection!!.code
                .assert().isEqualTo("same.account.guarded")

            val answered = send(b, Edit("x")) as CommandOutcome.Rejected
            answered.duplicate.assert().isTrue()
            answered.code().assert().isEqualTo("same.account.guarded")
            answered.version.assert().isEqualTo(2)
            answered.ref.assert().isEqualTo(a)
            log.read(b).toList().size.assert().isEqualTo(1)
        }

    @Test
    fun `another input, another aggregate named by it, or none recorded is a request id reused`(): Unit = runBlocking {
        opened(a, b)
        send(a, Edit("x"), from(PUT, "named"))
        send(a, Edit("x"), emptyMap(), requestId = "r-2")

        val reused = listOf(
            from(DROP, "named"),
            from(PUT, "other"),
            from(PUT),
            mapOf("wow.transformed-from-id" to "named"),
            emptyMap(),
        )
        reused.forEach { headers ->
            listOf(send(b, Edit("x"), headers), send(a, Open("x"), headers)).forEach {
                it.code().assert().describedAs(headers.toString()).isEqualTo(FrameworkCodes.COMMAND_REQUEST_ID_REUSED)
            }
        }
        // Committed by a command no transformer made.
        send(b, Edit("x"), requestId = "r-2").code().assert().isEqualTo(FrameworkCodes.COMMAND_REQUEST_ID_REUSED)
        log.read(b).toList().size.assert().isEqualTo(1)
    }

    /** An attempt of a node that knows the input by its former name, met at the request key by one that knows both. */
    @Test
    fun `the same input under its former name is the same, mounted or decided, and an unknown input is undecided`():
        Unit = runBlocking {
        opened(a, b)
        val committed = listOf(FORMER, "same.account.Change", "other.thing.Former", "same.account.NewName")
            .mapIndexed { index, former ->
                (send(a, Edit("x"), from(former), requestId = "r-$index") as CommandOutcome.Committed).stream
            }

        (send(b, Edit("x"), from(PUT), requestId = "r-0") as CommandOutcome.AlreadyCommitted).stream
            .assert().isEqualTo(committed[0])
        (send(b, Edit("x"), from("same.account.Edit"), requestId = "r-1") as CommandOutcome.AlreadyCommitted).stream
            .assert().isEqualTo(committed[1])
        // Another known input's name (same aggregate or another aggregate known to the node) is refused as reused.
        listOf("r-0" to "same.account.Edit", "r-1" to PUT, "r-2" to "other.thing.Put").forEach { (request, input) ->
            send(b, Edit("x"), from(input), requestId = request).code()
                .assert().describedAs(request).isEqualTo(FrameworkCodes.COMMAND_REQUEST_ID_REUSED)
        }
        // An input name unknown to every model on this node (a newer release's rename) is undecided, never reused.
        send(b, Edit("x"), from(PUT), requestId = "r-3")
            .assert().describedAs("r-3").isInstanceOf(CommandOutcome.Unknown::class.java)
        log.read(b).toList().size.assert().isEqualTo(1)
    }

    /** Who may be told of the commit is decided first, as for every retry. */
    @Test
    fun `the same input of a caller out of the scope of the aggregate that committed is told nothing of it`(): Unit =
        runBlocking {
            opened(a)
            val bobs = model.type.ref("t", "bobs")
            send(bobs, Open("x"), emptyMap(), Scope("bob"), requestId = "open-bobs")
            send(a, Edit("x"))

            val refused = send(bobs, Edit("x"), scope = Scope("bob")) as CommandOutcome.Rejected
            refused.code().assert().isEqualTo(FrameworkCodes.AGGREGATE_NOT_FOUND)
            refused.rejection.message.assert().isEqualTo("$bobs does not exist.")
            refused.duplicate.assert().isFalse()
        }

    /** Neither is committed when the other looks it up: the request key, which spans the type here, meets them. */
    @Test
    fun `two attempts at once that were given two aggregates commit once`(): Unit = runBlocking {
        opened(a, b)
        val release = CompletableDeferred<Unit>()
        hold = release
        val first = async { send(a, Edit("x")) }
        editing.await()
        hold = null
        val committed = (send(b, Edit("x")) as CommandOutcome.Committed).stream
        release.complete(Unit)

        (first.await() as CommandOutcome.AlreadyCommitted).stream.assert().isEqualTo(committed)
        log.read(a).toList().size.assert().isEqualTo(1)
    }

    /** Admission asks so with the input's own body, which nothing decides, on the aggregate that committed. */
    @Test
    fun `a commit answers a retry by itself, whatever its body is and whether or not its command is decided still`():
        Unit = runBlocking {
        opened(a)
        val stream = (send(a, Edit("x"), from(FORMER)) as CommandOutcome.Committed).stream
        decided.clear()

        suspend fun answer(scope: Scope = alice, existing: EventStreamRecord = stream): CommandOutcome? =
            kernel.answerOf(model, Command("c-retry", "r-1", a, "a body", scope = scope, headers = from(PUT)), existing)

        (answer() as CommandOutcome.AlreadyCommitted).stream.assert().isEqualTo(stream)
        val gone = stream.copyWith(commandType = "same.account.Gone")
        (answer(existing = gone) as CommandOutcome.AlreadyCommitted).stream.assert().isEqualTo(gone)
        answer(Scope("bob")).assert().isNull()
        answer(Scope("bob"), gone).assert().isNull()
        decided.assert().isEmpty()
    }

    private companion object {
        /** The name [Put] had before. */
        const val FORMER = "same.account.Store"
        const val PUT = "same.account.Put"
        const val DROP = "same.account.Drop"
    }
}
