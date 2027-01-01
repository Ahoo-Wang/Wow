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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Command
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.RequestLookup
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.IOException

/** The one comparison of a command's source commit with the one its request key is held under ([SourceCommits]). */
class SourceCommitsTest {
    data class Cancel(val secret: String)

    private val ref = AggregateType("shop", "order").ref("t", "o-1")

    private fun command(source: String?): Command<Cancel> =
        Command("c-1", "r-1", ref, Cancel("s3cret"), headers = mapOf("app" to "hidden-app"), sourceAppendId = source)

    private fun stream(source: String?): RequestLookup = EventStreamRecord(
        ref = ref,
        version = 1,
        commandId = "c-0",
        requestId = "r-1",
        commandType = "shop.order.Cancel",
        commitTime = 1L,
        events = listOf(EventRecord("shop.order.Cancelled", 1, """{"note":"s3cret"}""")),
        scope = Scope.NONE,
        sourceAppendId = source,
    )

    private val held = mapOf<String, (String?) -> RequestLookup>(
        "a commit" to { source: String? -> stream(source) },
        "a void" to { source: String? -> RequestLookup.Voided.of(source) },
    )

    @Test
    fun `a command of no source is compared with nothing, whatever the target holds`() {
        held.values.forEach { holding ->
            listOf("append-a", null).forEach { SourceCommits.check(command(null), holding(it)) }
        }
    }

    @Test
    fun `a command of the source the target holds is a repeat`() {
        held.values.forEach { SourceCommits.check(command("append-a"), it("append-a")) }
    }

    @Test
    fun `a command of another source than the target holds, or than none, conflicts, naming both`() {
        held.forEach { (what, holding) ->
            val other = assertThrows<SourceCommitConflictException> {
                SourceCommits.check(command("append-b"), holding("append-a"))
            }
            other.ref.assert().describedAs(what).isEqualTo(ref)
            other.requestId.assert().describedAs(what).isEqualTo("r-1")
            other.sent.assert().describedAs(what).isEqualTo("append-b")
            other.stored.assert().describedAs(what).isEqualTo("append-a")
            other.message.assert().describedAs(what).contains("append-b", "append-a", "r-1")

            val none = assertThrows<SourceCommitConflictException> {
                SourceCommits.check(command("append-b"), holding(null))
            }
            none.stored.assert().describedAs(what).isNull()
            none.message.assert().describedAs(what).contains("append-b", "no source commit stored")

            listOf(other, none).forEach {
                it.message.assert().describedAs(what).doesNotContain("s3cret").doesNotContain("hidden-app")
            }
        }
    }

    @Test
    fun `a conflict says nothing of the store, nor does a fatal error, which is the node's`() {
        SourceCommits.isOfTheStore(SourceCommitConflictException(ref, "r-1", "append-b", null)).assert().isFalse()
        SourceCommits.isOfTheStore(OutOfMemoryError("down")).assert().isFalse()
        SourceCommits.isOfTheStore(IOException("wrapped", OutOfMemoryError("down"))).assert().isFalse()
        SourceCommits.isOfTheStore(StorageUnavailableException("down")).assert().isTrue()
        SourceCommits.isOfTheStore(IOException("down")).assert().isTrue()
    }
}
