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

package me.ahoo.wow.spi.json

import me.ahoo.test.asserts.assert
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.ObjectReader
import tools.jackson.databind.json.JsonMapper

/**
 * One shape of a command's body in the contract of [CommandBodyJson] (#7534): [body], as code builds it, is written as
 * [written], exactly what its class reads, and the class reads that back as an equal body.
 *
 * A shape the writer cannot carry so is a row too, with [carried] false: what it writes still holds nothing its class
 * ignores, and [why] says what does not travel and why.
 */
class BodyRow(
    val shape: String,
    val body: Any,
    val written: String,
    val carried: Boolean = true,
    val why: String = "",
) {
    override fun toString(): String = shape
}

/** The reader of a body that comes from another node or a topic, as the cluster codec's mapper reads one. */
private val readerMapper: JsonMapper = WowJson.readerBuilder()
    .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
    .build()

/** A command's body read as a port and the command intake read it: a property its class does not have refuses it. */
private fun strict(type: Class<*>): ObjectReader =
    JsonReadFailures(readerMapper).requestReader.forType(type).with(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)

/**
 * Holds [row]: [CommandBodyJson] writes exactly [BodyRow.written]; the class reads it strictly, refusing a property it
 * ignores as well as one it does not have, so what was written holds nothing the class ignores; and the body read back
 * equals the one written, unless the row is one the writer cannot carry.
 */
fun assertCarries(row: BodyRow) {
    val tree = CommandBodyJson.tree(row.body)
    tree.assert().isEqualTo(readerMapper.readTree(row.written))
    val read = strict(row.body.javaClass).with(DeserializationFeature.FAIL_ON_IGNORED_PROPERTIES).readValue<Any>(tree)
    if (row.carried) {
        read.assert().isEqualTo(row.body)
    } else {
        row.why.assert().isNotBlank()
        read.assert().isNotEqualTo(row.body)
    }
}
