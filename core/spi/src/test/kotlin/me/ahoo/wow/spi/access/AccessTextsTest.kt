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

package me.ahoo.wow.spi.access

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.log.AggregateTail
import me.ahoo.wow.spi.log.Append
import me.ahoo.wow.spi.log.AppendOutcome
import me.ahoo.wow.spi.log.CommittedRequest
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.SnapshotTail
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.Test

/**
 * An aggregate's access attribute values in a text (#8117): a text names an attribute, never its values, which are
 * the domain's (an owner's region, a department, a customer id), as [SnapshotRecord] already does.
 */
class AccessTextsTest {
    private val ref = AggregateType("sales", "order").ref("tenant", "o-1")
    private val secret = "north-7"
    private val access = linkedMapOf<String, Any?>("owner" to "alice", "space" to null, "region" to secret)

    private fun stream(access: Map<String, Any?>? = this.access) = EventStreamRecord.of(
        ref = ref,
        version = 1,
        commandId = "c-1",
        requestId = "r-1",
        commandType = "sales.order.Place",
        commitTime = 7L,
        events = listOf(EventRecord.of("sales.order.Placed", 1, "{}")),
        scope = Scope("alice"),
        access = access,
        appendId = "append-1",
    )

    private val snapshot = SnapshotRecord.of(
        ref = ref,
        version = 1,
        schemaFingerprint = "f",
        state = "{}",
        firstEventTime = 1L,
        lastEventTime = 2L,
        access = mapOf("region" to secret),
        appendId = "append-1",
    )

    @Test
    fun `a stream and every text that prints one name its access attributes, never their values`() {
        val tail = AggregateTail.of(listOf(stream()), listOf(CommittedRequest.of(stream())))
        val texts = mapOf(
            "stream" to stream().toString(),
            "entry" to LogEntry.of(LogPosition(0, 1), stream()).toString(),
            "append" to Append.of(stream()).toString(),
            "tail" to tail.toString(),
            "snapshot tail" to SnapshotTail.of(snapshot, tail).toString(),
            "already committed" to AppendOutcome.AlreadyCommitted.of(stream()).toString(),
        )
        texts.forEach { (holder, text) ->
            text.assert().describedAs(holder).doesNotContain(secret).contains("access=[owner, space, region]")
        }
        // A stream not stamped says so, as before.
        stream(access = null).toString().assert().contains("access=null, accessVersion=null")
        // Equal by the values still: the text alone changed.
        stream().assert().isNotEqualTo(stream(access + ("region" to "south-1")))
    }

    @Test
    fun `a stamp names its access attributes, never their values`() {
        val stamp = AccessStamp(ref, access, asOf = 3, epoch = 1, from = 1, until = 3)
        stamp.toString().assert().isEqualTo(
            "AccessStamp(ref=$ref, access=[owner, space, region], asOf=3, epoch=1, from=1, until=3)",
        )
        stamp.assert().isNotEqualTo(stamp.copy(access = access + ("region" to "south-1")))
    }

    @Test
    fun `a refused access value is named by its type, never quoted`() {
        val refusals = mapOf(
            "not an object" to { AccessValues.parse("""["$secret"]""") },
            "a JSON number of no integer" to { AccessValues.parse("""{"ratio":0.125}""") },
            "a JSON object" to { AccessValues.parse("""{"region":{"name":"$secret"}}""") },
            "a decoded value of no attribute type" to { AccessValues.normalized(mapOf("ratio" to 0.125)) },
            "a value written of no attribute type" to { AccessValues.json(mapOf("ratios" to listOf(0.125))) },
        )
        val messages = refusals.mapValues { (_, refused) ->
            val failure = runCatching { refused() }.exceptionOrNull()
            failure.assert().isInstanceOf(IllegalArgumentException::class.java)
            failure!!.message.orEmpty()
        }
        messages.forEach { (refusal, message) ->
            message.assert().describedAs(refusal).doesNotContain(secret, "0.125")
        }
        messages.getValue("not an object").assert().isEqualTo("Access attributes are a JSON object, not ARRAY.")
        messages.getValue("a JSON number of no integer").assert()
            .isEqualTo("The access attribute ratio holds a JSON NUMBER: a string, an integer or a boolean is required.")
        messages.getValue("a JSON object").assert().startsWith("The access attribute region holds a JSON OBJECT:")
        messages.getValue("a decoded value of no attribute type").assert()
            .startsWith("The access attribute ratio holds a java.lang.Double:")
        messages.getValue("a value written of no attribute type").assert()
            .isEqualTo("An access value is a String, a Long or a Boolean, not java.lang.Double.")
        // A null among a multiple attribute's values is refused as null, as it was.
        val nullAmong = runCatching { AccessValues.json(mapOf("teams" to listOf("ops", null))) }.exceptionOrNull()
        nullAmong.assert().isInstanceOf(IllegalArgumentException::class.java)
        nullAmong!!.message.assert().isEqualTo("An access value is a String, a Long or a Boolean, not null.")
    }
}
