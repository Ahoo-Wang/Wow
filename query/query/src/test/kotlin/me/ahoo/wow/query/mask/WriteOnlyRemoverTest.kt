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

package me.ahoo.wow.query.mask

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.WriteOnlySchemas.Removal
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test

/**
 * A writer's removal of the write-only properties ([WriteOnlyRemover], #7711) walks what a payload holds: a property
 * it lacks, a value of another shape than its schema's, and a map's values beside its named properties are left as
 * they are.
 */
class WriteOnlyRemoverTest {
    private val removal = Removal(
        names = setOf("pin"),
        properties = mapOf("card" to Removal(setOf("cvv"), emptyMap(), null, null)),
        items = null,
        values = Removal(setOf("secret"), emptyMap(), null, null),
    )

    private fun removed(json: String): String =
        WriteOnlyRemover(removal).remove(WowJson.mapper.readTree(json)).toString()

    @Test
    fun `it removes the names, below a named property and in a map's other values`() {
        removed("""{"pin":"1","card":{"cvv":"2","n":1},"k":{"secret":"3","n":2}}""").assert()
            .isEqualTo("""{"card":{"n":1},"k":{"n":2}}""")
    }

    @Test
    fun `it leaves a payload of another shape, and a property it lacks, as they are`() {
        removed("""{"note":"n"}""").assert().isEqualTo("""{"note":"n"}""")
        removed("""{"card":"text"}""").assert().isEqualTo("""{"card":"text"}""")
        removed("""[{"pin":"1"}]""").assert().isEqualTo("""[{"pin":"1"}]""")
        removed("7").assert().isEqualTo("7")
    }
}
