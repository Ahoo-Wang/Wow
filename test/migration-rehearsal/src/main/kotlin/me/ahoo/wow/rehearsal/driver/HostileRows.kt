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

package me.ahoo.wow.rehearsal.driver

import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ArrayNode
import tools.jackson.databind.node.ObjectNode
import java.io.File

/**
 * The hostile rows of the rehearsal (`driver hostile --base=<v10 view store url> --expected=<file>
 * --store=mongo|postgres`): the views `seed-hostile.js` wrote straight into the 9.x store, each read from V10 and
 * compared with the state [expected] holds, `hostile-expected.json`, which a person wrote. Neither 9.x nor
 * migrate-data's decoder has a say in it, so it sees a value both sides of `migrate-data compare` read wrong alike.
 *
 * It holds the import's rule, P1: every value a 9.x store can hold reaches V10 unchanged, or is refused by name before
 * the import starts. So the comparison is stricter than the other steps': a number by its digits (`2.50` is not `2.5`),
 * and a `null` member is not a missing one. A view [store] cannot hold (the file's `refusedBy`), which the map leaves
 * out, must not be there. Each line it prints of a broken rule starts with `P1` and the view's id.
 */
internal class HostileRows(
    private val endpoints: ViewEndpoints,
    private val expected: File,
    private val store: String,
) {
    /** The exit code: 3 when a view is not as the file says. */
    fun run(): Int {
        val file = Endpoints.MAPPER.readTree(expected)
        val tenant = file.get("tenant").asString()
        val owner = file.get("owner").asString()
        val rows = file.get("views").properties().associate { (id, row) -> id to row }
        val held = endpoints.readStates(rows.keys.map { ViewRef(it, tenant, owner) })
        val broken = rows.mapValues { (id, row) -> problemsOf(row, held.getValue(id)) }.filterValues { it.isNotEmpty() }
        broken.forEach { (id, problems) -> problems.forEach { System.err.println("P1 $id: $it") } }
        val refused = rows.values.count { reasonOf(it) != null }
        println(
            """{"command":"hostile","store":"$store","rows":${rows.size},"refused":$refused,"broken":${broken.size}}"""
        )
        return if (broken.isEmpty()) OK else DIFFERS
    }

    /** Why [store] cannot hold [row]; null when it can. */
    private fun reasonOf(row: JsonNode): String? = row.get("refusedBy")?.get(store)?.asString()

    /**
     * What is wrong with [held], V10's answer about [row]. Only an answer that the view is absent shows that a row
     * [store] refuses was left out: a failed read shows nothing, and a deleted view was imported.
     */
    private fun problemsOf(row: JsonNode, held: ViewState): List<String> {
        val refused = reasonOf(row)?.let { "$store refuses it ($it), yet V10 holds it" }
        return when (held) {
            is ViewState.ReadFailure ->
                listOf("V10 does not say whether it holds it: http-${held.status} ${held.detail}")
            is ViewState.Deleted ->
                listOf("${refused ?: "V10 holds it"} deleted, at version ${held.version}")
            ViewState.Absent -> if (refused == null) listOf("V10 does not hold it") else emptyList()
            is ViewState.Present -> if (refused == null) differencesOf(row, held) else listOf(refused)
        }
    }

    private fun differencesOf(row: JsonNode, held: ViewState.Present): List<String> {
        val wanted = row.get("version").asInt()
        val wrongVersion = "V10 holds version ${held.version}, not $wanted".takeIf { held.version != wanted }
        return listOfNotNull(wrongVersion) + differences("state", row.get("state"), held.state)
    }

    private fun differences(path: String, wanted: JsonNode?, held: JsonNode?): List<String> = when {
        wanted is ObjectNode && held is ObjectNode ->
            (wanted.propertyNames() + held.propertyNames()).distinct().flatMap { name ->
                differences("$path.$name", wanted.get(name), held.get(name))
            }

        wanted is ArrayNode && held is ArrayNode ->
            (0 until maxOf(wanted.size(), held.size())).flatMap { index ->
                differences("$path[$index]", wanted.get(index), held.get(index))
            }

        same(wanted, held) -> emptyList()
        else -> listOf("$path: V10 holds ${held ?: NOTHING}, expected ${wanted ?: NOTHING}")
    }

    private fun same(wanted: JsonNode?, held: JsonNode?): Boolean =
        if (wanted?.isNumber == true && held?.isNumber == true) {
            wanted.decimalValue().toPlainString() == held.decimalValue().toPlainString()
        } else {
            wanted == held
        }

    private companion object {
        const val OK = 0
        const val DIFFERS = 3
        const val NOTHING = "nothing"
    }
}
