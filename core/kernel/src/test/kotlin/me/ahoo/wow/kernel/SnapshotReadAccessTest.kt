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
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/**
 * The attributes a state read is admitted on, from a snapshot's state read leniently ([readAccessOf], #7471): every
 * value the snapshot stores, in objects and arrays alike, must be kept by the state it binds, or the read keeps the
 * snapshot's stored attributes (null here).
 */
class SnapshotReadAccessTest {
    class Room(val name: String = "")

    class Office(val id: String) {
        var department: String? = null
        var tags: Set<String> = emptySet()
        var rooms: List<Room> = emptyList()
    }

    private val department = AccessAttribute.single<Office, String>("department", String::class.java)

    private val model = aggregate<Office>("office", "office") {
        initial { Office(it.id) }
        access(department) { it.department?.uppercase() }
    }

    private val codec = EventCodec()
    private val ref = model.type.ref("t", "o-1")

    private fun accessOf(state: String): Map<String, Any?>? {
        val snapshot = codec.snapshotOf(model, ref, state, 1, Scope.NONE, 1L, 1L, access = emptyMap())
        return codec.readAccessOf(model, snapshot, WowJson.mapper.readTree(state))
    }

    @Test
    fun `every stored value kept, in its sets and its lists of objects, the state's attributes are derived`() {
        accessOf("""{"id":"o-1","department":"legal","tags":["a","b"],"rooms":[{"name":"r1"}]}""")
            .assert().isEqualTo(mapOf("department" to "LEGAL"))
    }

    @Test
    fun `a value a set collapses, or a property an element of a list does not have, is lost`() {
        accessOf("""{"id":"o-1","department":"legal","tags":["a","a"],"rooms":[]}""").assert().isNull()
        accessOf("""{"id":"o-1","department":"legal","tags":[],"rooms":[{"name":"r1","wing":"east"}]}""")
            .assert().isNull()
    }

    @Test
    fun `a snapshot of another state revision is admitted on what it stored`() {
        val state = """{"id":"o-1","department":"legal","tags":[],"rooms":[]}"""
        val snapshot = codec.snapshotOf(model, ref, state, 1, Scope.NONE, 1L, 1L, access = emptyMap())
        val tree = WowJson.mapper.readTree(state)
        codec.readAccessOf(model, snapshot.copyWith(stateRevision = 2), tree).assert().isNull()
    }
}
