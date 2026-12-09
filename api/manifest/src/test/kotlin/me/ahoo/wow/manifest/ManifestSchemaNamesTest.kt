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

package me.ahoo.wow.manifest

import com.networknt.schema.InputFormat
import com.networknt.schema.SchemaRegistry
import com.networknt.schema.SpecificationVersion
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.naming.NameRules
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import tools.jackson.module.kotlin.jacksonObjectMapper
import java.nio.file.Path

/**
 * The schema's `pattern`s are the rules of [NameRules] that the contract generators (`ContractNames`, wow-generator's
 * `checkNames`) hold a Manifest to, and the rule of [ContextName] that every reader holds a context's name to
 * ([ManifestTree.read], wow-generator's `checkContexts`), on the entries they hold: every string of the table they
 * share, put in each entry, is valid under the schema exactly when that reader accepts it there. So the schema refuses
 * nothing a reader accepts, and accepts nothing a reader refuses.
 */
class ManifestSchemaNamesTest {
    private val mapper = jacksonObjectMapper()

    private val schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
        .getSchema(mapper.writeValueAsString(ManifestSchema.schema), InputFormat.JSON)

    /** A Manifest valid under the schema with an entry of each kind: the fragment and a framework error code. */
    private val manifest: ObjectNode = mapper.valueToTree<ObjectNode>(ManifestTree.write(Manifests.fragment())).also {
        it.withArray("errors").addObject().put("code", "wow.request.malformed").put("status", 400)
    }

    /**
     * Every string of the shared table: the context names, the names, the codes and the framework names, accepted and
     * refused.
     */
    private val strings: List<String> = mapper.readTree(
        Path.of("..", "..", "typescript", "wow-generator", "test", "fixtures", "name-rules.json").toFile(),
    ).let { table ->
        listOf("contextName", "name", "aggregateName", "code", "frameworkName").flatMap { rule ->
            listOf("accepted", "refused").flatMap { verdict -> table.path(rule).path(verdict).values() }
        }.map(JsonNode::asString).distinct()
    }

    /**
     * The entries a pattern stands on, each with the rule its reader holds it to (`ContractNames.check`, and
     * [ManifestTree.read] for a context's name and an aggregate's separators).
     */
    private val entries: Map<String, (String) -> Boolean> = linkedMapOf(
        "/contexts/0" to ContextName::isValid,
        "/contexts/0/aggregates/0" to NameRules::isAggregateName,
        "/contexts/0/aggregates/0/commands/0" to { NameRules.isName(it) || NameRules.isFrameworkName(it) },
        "/contexts/0/aggregates/0/events/0" to { NameRules.isName(it) || NameRules.isFrameworkName(it) },
        "/contexts/0/subscriptions/0" to { it.split('.').all(NameRules::isName) },
        "/contexts/0/errors/0" to NameRules::isCode,
        // The framework's own codes: no reader holds them to a rule, and neither does the schema.
        "/errors/0" to { true },
    )

    private fun valid(document: JsonNode): Boolean =
        schema.validate(mapper.writeValueAsString(document), InputFormat.JSON).isEmpty()

    @Test
    fun `the Manifest each case is put in should be valid as it is`() {
        valid(manifest).assert().isTrue()
        entries.keys.forEach { manifest.at(it).isObject.assert().describedAs(it).isTrue() }
        strings.size.assert().isGreaterThan(50)
    }

    @Test
    fun `every string should be valid in an entry exactly when its reader accepts it there`() {
        val disagreements = entries.flatMap { (pointer, accepts) ->
            val field = if (pointer.endsWith("errors/0")) "code" else "name"
            strings.mapNotNull { value ->
                val document = manifest.deepCopy().also { (it.at(pointer) as ObjectNode).put(field, value) }
                val (reader, schema) = accepts(value) to valid(document)
                "$pointer/$field = ${mapper.writeValueAsString(value)}: reader $reader, schema $schema"
                    .takeIf { reader != schema }
            }
        }
        disagreements.assert().isEmpty()
    }

    @Test
    fun `both should refuse and accept some of each entry`() {
        entries.filterKeys { it != "/errors/0" }.forEach { (pointer, accepts) ->
            strings.any(accepts).assert().describedAs(pointer).isTrue()
            strings.any { !accepts(it) }.assert().describedAs(pointer).isTrue()
        }
    }
}
