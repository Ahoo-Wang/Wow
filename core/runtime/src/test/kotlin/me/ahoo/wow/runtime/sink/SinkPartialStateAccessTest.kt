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

package me.ahoo.wow.runtime.sink

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.Kernel
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.kernel.memory.InMemoryEventLog
import me.ahoo.wow.runtime.state.SharedStateReader
import me.ahoo.wow.runtime.state.SharedStates
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.state.StateEventRecord
import org.junit.jupiter.api.Test

/**
 * The access attributes of a record whose stream holds none, or not the model's: those of the state after it, unless
 * this node computed the state without a field of its events. A Sink stamps what a record holds over the documents
 * before it, so what a partial state derives is never written.
 */
class SinkPartialStateAccessTest {
    class Document(val id: String) {
        var department: String? = null
    }

    data class Moved(val department: String)

    private val department = AccessAttribute.single<Document, String>("department", String::class.java)
    private val model = aggregate<Document>("office", "document") {
        initial { Document(it.id) }
        evolve<Moved> { department = it.department }
        access(department) { it.department }
    }
    private val codec = EventCodec()
    private val log = InMemoryEventLog(1)
    private val scope = Scope("alice")

    /** The record of a stream of [id] whose event is [body], stored with [access]. */
    private suspend fun recordOf(id: String, body: String, access: Map<String, Any?>?): StateEventRecord {
        val written = ArrayList<StateEventRecord>()
        val sink = SinkSubscription(
            "store",
            model.type,
            { written += it },
            SharedStateReader(
                "store",
                listOf(model),
                Kernel(log, codec = codec),
                codec,
                SharedStates(codec, mapOf("store" to setOf(model.type))),
            ),
            masks = null,
            accessEpochOf = { 4 },
        ).subscription
        val stream = EventStreamRecord(
            ref = model.type.ref("t", id),
            version = 1,
            commandId = "c-$id",
            requestId = "r-$id",
            commandType = "office.document.Move",
            commitTime = 1,
            events = listOf(EventRecord("office.document.Moved", 1, body)),
            scope = scope,
            access = access,
        )
        log.append(stream)
        sink.handle(sink.decoder.decode(stream, log.positionOf(stream.ref, 1), null))
        return written.single()
    }

    @Test
    fun `a bare stream's record holds what its whole state derives, of its version and this node's epoch`(): Unit =
        runBlocking {
            val record = recordOf("d-1", """{"department":"legal"}""", access = null)
            record.access.assert().isEqualTo(AccessValues.ofStream(mapOf("department" to "legal"), scope))
            record.accessVersion.assert().isEqualTo(1)
            record.accessEpoch.assert().isEqualTo(4)
        }

    @Test
    fun `a bare stream's record stays bare where the state lacks a field of its events`(): Unit = runBlocking {
        val record = recordOf("d-2", """{"department":"legal","effective":"finance"}""", access = null)
        record.access.assert().isNull()
        record.accessVersion.assert().isNull()
        record.accessEpoch.assert().isZero()
        record.state!!.schemaFingerprint.assert().contains(" without ")
    }

    @Test
    fun `a stream of another release's attributes keeps them where the state lacks a field of its events`(): Unit =
        runBlocking {
            val stored = AccessValues.ofStream(mapOf("region" to "eu"), scope)
            val record = recordOf("d-3", """{"department":"legal","effective":"finance"}""", access = stored)
            record.access.assert().isEqualTo(stored)
            record.accessVersion.assert().isEqualTo(1)
            recordOf("d-4", """{"department":"legal"}""", access = stored).access.assert()
                .isEqualTo(AccessValues.ofStream(mapOf("department" to "legal"), scope))
        }

    @Test
    fun `a record tells what its state class declares sensitive beside the state's schema`(): Unit = runBlocking {
        recordOf("d-5", """{"department":"legal"}""", access = null).state!!.sensitivityFingerprint.assert()
            .isEqualTo(codec.stateSensitivityFingerprint(model))
            .isEqualTo(codec.stateSensitivityFingerprint(model))
    }
}
