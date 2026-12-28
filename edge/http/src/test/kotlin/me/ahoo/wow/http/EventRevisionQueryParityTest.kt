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

package me.ahoo.wow.http

import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.ChangeKind
import me.ahoo.wow.manifest.tools.ManifestCompatibility
import me.ahoo.wow.query.memory.InMemoryEventQueryStorage
import me.ahoo.wow.query.schema.EventsQuerySchemas
import me.ahoo.wow.query.schema.QueryCapability
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySensitivityPolicy
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory

/**
 * Conformance test holding `manifest-tools`'s `EventQueryFields` to `query/query`'s real [EventsQuerySchemas] +
 * [QueryModelCompiler] (#10390): for every Manifest pair in the table, both the lost body paths AND the sharing
 * sibling events reported by [ManifestCompatibility.compare] on an event's first raise past revision 1 must match
 * the exact paths and declaring siblings computed by the real compiled query schemas.
 */
class EventRevisionQueryParityTest {
    private val type = AggregateType("shop", "cart")
    private val string = mapOf("type" to "string")
    private val integer = mapOf("type" to "integer")
    private val free = mapOf("type" to "object")
    private val open = mapOf("description" to "any")
    private val confidential = string + ("x-wow-sensitive" to mapOf("level" to "confidential"))
    private val display = string + ("x-wow-sensitive" to mapOf("level" to "display"))

    private fun obj(vararg properties: Pair<String, Any?>): Map<String, Any?> =
        mapOf("type" to "object", "properties" to properties.toMap())

    private fun mapOfValues(values: Any): Map<String, Any?> =
        mapOf("type" to "object", "additionalProperties" to values)

    private fun arrayOfItems(items: Map<String, Any?>): Map<String, Any?> =
        mapOf("type" to "array", "items" to items)

    private fun manifest(vararg events: Triple<String, Int, Map<String, Any?>>): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "cart",
                        state = StateManifest(Manifest.schemaRef("shop.CartState")),
                        events = events.map { (name, rev, _) ->
                            EventManifest(name, revision = rev, schema = Manifest.schemaRef("shop.$name"))
                        },
                        queries = listOf(QueryManifest(QueryRoutes.EVENTS)),
                    ),
                ),
            ),
        ),
        defs = mapOf("shop.CartState" to obj()) +
            events.associate { (name, _, schema) -> "shop.$name" to schema },
    )

    private fun Manifest.raise(eventName: String, to: Int = 2): Manifest = copyWith(
        contexts = contexts.map { ctx ->
            ctx.copyWith(
                aggregates = ctx.aggregates.map { agg ->
                    agg.copyWith(
                        events = agg.events.map { e -> if (e.name == eventName) e.copyWith(revision = to) else e },
                    )
                },
            )
        },
    )

    private fun Manifest.onlyEvent(eventName: String): Manifest = copyWith(
        contexts = contexts.map { ctx ->
            ctx.copyWith(
                aggregates = ctx.aggregates.map { agg ->
                    agg.copyWith(events = agg.events.filter { it.name == eventName }.map { it.copyWith(revision = 1) })
                },
            )
        },
    )

    private fun row(
        name: String,
        baseline: Manifest,
        probes: List<String>,
        raisedEvent: String = "ItemAdded",
        current: Manifest = baseline.raise(raisedEvent),
        expectBreaking: Boolean = false,
    ): Row = Row(name, baseline, current, raisedEvent, probes, expectBreaking)

    private fun compileEvents(manifest: Manifest): QueryModelSchema = runBlocking {
        val storage = InMemoryEventQueryStorage({ emptyList() }).binding(type).storage
        QueryModelCompiler.of(
            events = EventsQuerySchemas(manifest),
            sensitivity = QuerySensitivityPolicy(displayComparable = true),
        ).compile(QuerySchemaContext(QueryModelRef.Events(type)), storage).schema()
    }

    /** Whether [queryPath] has any usable filter, aggregation, or non-purely-protected element scope in [schema]. */
    private fun hasCapability(schema: QueryModelSchema, queryPath: String): Boolean {
        val field = schema.field(QueryField("events.body.$queryPath")) ?: return false
        val ancestors = field.elementAncestors ?: return false
        val scopeGranted = ancestors.all { ancestor ->
            schema.field(ancestor)?.capabilities?.contains(QueryCapability.ELEMENT_SCOPE) == true
        }
        if (!scopeGranted) return false
        val usableElementScope = QueryCapability.ELEMENT_SCOPE in field.capabilities && !field.purelyProtected
        return field.effective.operators.isNotEmpty() || field.effective.aggregatable || usableElementScope
    }

    private fun reportedLostFields(description: String): Set<String> {
        val marker = "(the store compares stored bodies): "
        val start = description.indexOf(marker)
        if (start < 0) return emptySet()
        val tail = description.substring(start + marker.length)
        val listPart = tail.substringBefore("; also shared with ").substringBefore(". Query these fields")
        return listPart.split(", ").mapTo(linkedSetOf()) { it.removePrefix("body.") }
    }

    private fun reportedSharedEvents(description: String): Map<String, Set<String>> {
        val marker = "; also shared with "
        val start = description.indexOf(marker)
        if (start < 0) return emptyMap()
        val tail = description.substring(start + marker.length).substringBefore(". Query these fields")
        return Regex("""([A-Za-z0-9_]+) \(([^)]+)\)""").findAll(tail).associate { match ->
            val event = match.groupValues[1]
            val fields = match.groupValues[2].split(", ").mapTo(linkedSetOf()) { it.removePrefix("body.") }
            event to fields
        }
    }

    private data class Row(
        val name: String,
        val baseline: Manifest,
        val current: Manifest,
        val raisedEvent: String,
        val probes: List<String>,
        val expectBreaking: Boolean = false,
    )

    private fun capabilityRows(): List<Row> = listOf(
        row(
            "shared scalar fields",
            manifest(
                Triple("ItemAdded", 1, obj("productId" to string, "quantity" to integer)),
                Triple("ItemRemoved", 1, obj("productId" to string, "reason" to string)),
            ),
            listOf("productId", "quantity", "reason"),
        ),
        row(
            "free object and open value",
            manifest(
                Triple("ItemAdded", 1, obj("extra" to free, "anyVal" to open)),
                Triple("ItemTagged", 1, obj("extra" to obj("flag" to string), "anyVal" to obj("deep" to string))),
            ),
            listOf("extra", "extra.flag", "anyVal", "anyVal.deep"),
        ),
        row(
            "open map beside rev-2 scalar map",
            manifest(
                Triple("ItemAdded", 1, obj("meta" to mapOfValues(true))),
                Triple("ItemAdjusted", 2, obj("meta" to mapOfValues(string))),
                Triple("ItemTagged", 1, obj("meta" to obj("region" to obj("code" to string)))),
            ),
            listOf("meta", "meta.*", "meta.region", "meta.region.code"),
        ),
        row(
            "confidential vs display and plain sibling",
            manifest(
                Triple(
                    "ItemAdded",
                    1,
                    obj(
                        "phone" to confidential,
                        "email" to display,
                        "contact" to obj("secret" to confidential, "city" to string),
                    ),
                ),
                Triple("ItemUpdated", 1, obj("phone" to string, "email" to string)),
            ),
            listOf("phone", "email", "contact", "contact.secret", "contact.city"),
        ),
        row(
            "root map against named sibling",
            manifest(
                Triple("ItemAdded", 1, mapOfValues(string)),
                Triple("ItemRemoved", 1, obj("own" to string, "nested" to obj("inner" to string))),
            ),
            listOf("*", "own", "nested", "nested.inner"),
        ),
        row(
            "named field beside root-map sibling",
            manifest(
                Triple("ItemAdded", 1, obj("own" to string)),
                Triple("ItemNoted", 1, mapOfValues(string)),
            ),
            listOf("own"),
        ),
    )

    private fun mapRows(): List<Row> = listOf(
        row(
            "class against sibling map",
            manifest(
                Triple("ItemAdded", 1, obj("m" to obj("region" to string))),
                Triple("ItemTagged", 1, obj("m" to mapOfValues(string))),
            ),
            listOf("m", "m.*", "m.region"),
        ),
        row(
            "scalar against sibling map",
            manifest(
                Triple("ItemAdded", 1, obj("m" to string)),
                Triple("ItemTagged", 1, obj("m" to mapOfValues(string))),
            ),
            listOf("m", "m.*"),
        ),
        row(
            "class against sibling map of class",
            manifest(
                Triple("ItemAdded", 1, obj("m" to obj("a" to string))),
                Triple("ItemTagged", 1, obj("m" to mapOfValues(obj("a" to string, "b" to string)))),
            ),
            listOf("m", "m.*", "m.a", "m.*.a", "m.*.b"),
        ),
        row(
            "nested object against sibling map of class",
            manifest(
                Triple("ItemAdded", 1, obj("m" to obj("k" to obj("a" to string)))),
                Triple("ItemTagged", 1, obj("m" to mapOfValues(obj("a" to string, "b" to string)))),
            ),
            listOf("m", "m.*", "m.*.a", "m.*.b", "m.k", "m.k.a"),
        ),
        row(
            "mirror rev-2 class already stripped sibling map",
            manifest(
                Triple("ItemAdded", 1, obj("m" to mapOfValues(string))),
                Triple("ItemAdjusted", 2, obj("m" to obj("region" to string))),
            ),
            listOf("m", "m.*", "m.region"),
        ),
    )

    private fun arrayScopeRows(): List<Row> = listOf(
        row(
            "arrays with different item classes lose sibling item fields",
            manifest(
                Triple("ItemAdded", 1, obj("lines" to arrayOfItems(obj("sku" to string)))),
                Triple("OrderPlaced", 1, obj("lines" to arrayOfItems(obj("sku" to string, "price" to integer)))),
            ),
            listOf("lines", "lines.sku", "lines.price"),
        ),
        row(
            "mirror rev-2 array already stripped sibling item fields",
            manifest(
                Triple("ItemAdded", 1, obj("lines" to arrayOfItems(obj("price" to integer)))),
                Triple("ItemAdjusted", 2, obj("lines" to arrayOfItems(obj("sku" to string)))),
            ),
            listOf("lines", "lines.sku", "lines.price"),
        ),
        row(
            "object against array disagrees on element scope",
            manifest(
                Triple("ItemAdded", 1, obj("x" to obj("a" to string))),
                Triple("OrderPlaced", 1, obj("x" to arrayOfItems(obj("a" to string)))),
            ),
            listOf("x", "x.a"),
        ),
        row(
            "mixed confidential array keeps scope while purely confidential array does not",
            manifest(
                Triple(
                    "ItemAdded",
                    1,
                    obj(
                        "lines" to arrayOfItems(obj("sku" to string, "secret" to confidential)),
                        "secrets" to arrayOfItems(obj("pin" to confidential)),
                    ),
                ),
            ),
            listOf("lines", "lines.sku", "lines.secret", "secrets", "secrets.pin"),
        ),
    )

    private fun evolutionRows(): List<Row> {
        val evolvedBase = manifest(
            Triple("ItemAdded", 1, obj("productId" to string, "oldField" to string)),
            Triple("ItemPriced", 1, obj("currency" to string)),
        )
        val evolvedCurrent = evolvedBase.copyWith(
            defs = evolvedBase.defs + (
                "shop.ItemAdded" to obj("productId" to integer, "currency" to string, "brandNew" to string)
                ),
        ).raise("ItemAdded")
        val recursiveBody = obj(
            "label" to string,
            "children" to arrayOfItems(mapOf("\$ref" to "#/\$defs/shop.NodeAdded")),
        )
        return listOf(
            row(
                "added, shared-added, removed, and retyped fields",
                evolvedBase,
                listOf("productId", "currency", "brandNew"),
                current = evolvedCurrent,
                expectBreaking = true,
            ),
            row(
                "self-referencing event body",
                manifest(
                    Triple("NodeAdded", 1, recursiveBody),
                    Triple("NodeLinked", 1, obj("children" to arrayOfItems(obj("other" to string)))),
                ),
                listOf("label", "children", "children.label", "children.other"),
                raisedEvent = "NodeAdded",
            ),
            row(
                "open additionalProperties depth 2 vs depth 3",
                manifest(
                    Triple("ItemAdded", 1, obj("detail" to mapOfValues(true))),
                    Triple("ItemPaid", 1, obj("detail" to obj("shallow" to string, "nested" to obj("deep" to string)))),
                ),
                listOf("detail", "detail.*", "detail.shallow", "detail.nested", "detail.nested.deep"),
            ),
        )
    }

    @TestFactory
    fun `manifest-tools first-raise lost fields and sharing events match real EventsQuerySchemas`(): List<DynamicTest> =
        (capabilityRows() + mapRows() + arrayScopeRows() + evolutionRows()).map { row ->
            dynamicTest(row.name) {
                val before = compileEvents(row.baseline)
                val after = compileEvents(row.current)
                val actuallyLost = row.probes.filterTo(linkedSetOf()) { displayPath ->
                    val probePath = displayPath.replace("*", "__probe__")
                    hasCapability(before, probePath) && !hasCapability(after, probePath)
                }
                val report = ManifestCompatibility.compare(row.baseline, row.current)
                if (!row.expectBreaking) {
                    report.failed.assert().describedAs(row.name).isFalse()
                }
                val revChange = report.changes.single {
                    it.path == "contexts[shop].aggregates[cart].events[${row.raisedEvent}].revision"
                }
                revChange.kind.assert().describedAs(row.name).isEqualTo(ChangeKind.ADDITIVE)
                val reported = reportedLostFields(revChange.description)
                reported.assert().describedAs("${row.name}: reported=$reported vs actual=$actuallyLost")
                    .isEqualTo(actuallyLost)

                val siblingNames = row.current.contexts.single().aggregates.single().events
                    .map { it.name }.filter { it != row.raisedEvent }
                val actualShared = siblingNames.mapNotNull { sibling ->
                    val singleSchema = compileEvents(row.current.onlyEvent(sibling))
                    val declared = actuallyLost.filterTo(linkedSetOf()) { displayPath ->
                        val probePath = displayPath.replace("*", "__probe__")
                        singleSchema.field(QueryField("events.body.$probePath")) != null
                    }
                    declared.takeIf { it.isNotEmpty() }?.let { sibling to it }
                }.toMap()
                val reportedShared = reportedSharedEvents(revChange.description)
                reportedShared.assert()
                    .describedAs("${row.name}: shared reported=$reportedShared vs actual=$actualShared")
                    .isEqualTo(actualShared)
            }
        }
}
