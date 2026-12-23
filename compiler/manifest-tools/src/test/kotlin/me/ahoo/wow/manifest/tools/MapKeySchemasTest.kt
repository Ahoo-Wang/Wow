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

package me.ahoo.wow.manifest.tools

import com.fasterxml.jackson.annotation.JsonProperty
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.ServiceInfo
import me.ahoo.wow.manifest.copyWith
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.eventFragment
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.compat.Baseline
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.LocalDate
import java.util.UUID

enum class KeyDepot { A, B, C }
enum class KeyDepotLess { A, C }
enum class KeyDepotMore { A, B, C, D }
enum class KeyDepotRenamed {
    A,

    @JsonProperty("b-2")
    B,
    C,
}

@JvmInline
value class KeyCode(val value: String)

@JvmInline
value class KeyNumber(val value: Long)

data class KeyedByEnum(val counts: Map<KeyDepot, Int>)
data class KeyedByLess(val counts: Map<KeyDepotLess, Int>)
data class KeyedByMore(val counts: Map<KeyDepotMore, Int>)
data class KeyedByRenamed(val counts: Map<KeyDepotRenamed, Int>)
data class KeyedByString(val counts: Map<String, Int>)
data class KeyedByInt(val counts: Map<Int, Int>)
data class KeyedByLong(val counts: Map<Long, Int>)
data class KeyedByBoolean(val counts: Map<Boolean, Int>)
data class KeyedByUuid(val counts: Map<UUID, Int>)
data class KeyedByDate(val counts: Map<LocalDate, Int>)
data class KeyedByCode(val counts: Map<KeyCode, Int>)
data class KeyedByNumber(val counts: Map<KeyNumber, Int>)
data class KeyedByJsonKey(val counts: Map<ReadableJsonKey, Int>)
data class KeyedNullable(val counts: Map<KeyDepot, Int>?)
data class KeyedNested(val counts: Map<String, Map<KeyDepot, Int>>)
data class KeyedNestedLess(val counts: Map<String, Map<KeyDepotLess, Int>>)
data class KeyedInList(val counts: List<Map<KeyDepot, Int>>)
data class KeyedInListLess(val counts: List<Map<KeyDepotLess, Int>>)

/**
 * A map's schema says what its key is (`propertyNames`), and the gate refuses a change after which a stored key does not
 * read, or reads as another one, as it does the same change of a map's value (#10397).
 */
class MapKeySchemasTest {
    @TempDir
    lateinit var directory: File

    private val baseline by lazy { File(directory, "manifest/baseline.json") }
    private val current by lazy { File(directory, "build/manifest.json") }
    private val report by lazy { File(directory, "build/report.txt") }

    private fun completed(fragment: Manifest) = SchemaIntrospector(javaClass.classLoader).complete(fragment)

    private fun gate(before: Manifest, after: Manifest): String {
        Baseline.of(before, 10).write(baseline)
        ManifestJson.write(after.copyWith(service = ServiceInfo("shop", "10.1.0")), current.apply { parentFile.mkdirs() })
        return runCatching { ManifestTools.checkCompatibility(baseline, current, report, OWNER) }
            .exceptionOrNull()?.message.orEmpty()
    }

    @TestFactory
    fun `each kind of key says what its text is`(): List<DynamicTest> = KEYS.map { (type, names) ->
        dynamicTest(type.simpleName) {
            FRAGMENTS.forEach { fragment ->
                val properties = defOf(completed(fragment(type)), type)["properties"] as Map<*, *>
                (properties["counts"] as Map<*, *>)["propertyNames"].assert().isEqualTo(names)
            }
        }
    }

    @TestFactory
    fun `a key that no longer reads as written is refused by name`(): List<DynamicTest> =
        REFUSED.map { (before, after, reason) ->
            dynamicTest("${before.simpleName} to ${after.simpleName}") {
                gate(completed(eventFragment(before)), completed(eventFragment(after))).assert()
                    .contains("leave the service's own stored history unreadable", "{key}: $reason")
            }
        }

    @TestFactory
    fun `a key that still reads as written leaves the history readable`(): List<DynamicTest> =
        READ.map { (before, after) ->
            dynamicTest("${before.simpleName} to ${after.simpleName}") {
                gate(completed(eventFragment(before)), completed(eventFragment(after))).assert()
                    .doesNotContain("unreadable")
            }
        }

    @Test
    fun `a state's key that no longer reads as written breaks as its value does`() {
        gate(completed(stateFragment(KeyedByEnum::class.java)), completed(stateFragment(KeyedByLess::class.java)))
            .assert().contains("breaking change(s)", "counts{key}: enum value B removed").doesNotContain("unreadable")
    }

    @TestFactory
    fun `a baseline that says nothing of keys gains them as an addition, recorded with no flag`(): List<DynamicTest> =
        FRAGMENTS.flatMap { fragment ->
            listOf(KeyedByEnum::class.java, KeyedByString::class.java, KeyedByLong::class.java).map { type ->
                dynamicTest("${fragment.name} of ${type.simpleName}") {
                    val built = completed(fragment(type))
                    val before = built.copyWith(
                        defs = built.defs.mapValues { (_, schema) -> withoutKeys(schema) },
                    )
                    gate(before, built).assert().contains("1 additive change(s), 0 breaking one(s)")
                        .doesNotContain("unreadable", "breaking change(s)")
                    report.readText().assert().contains("counts{key}: the schema now says what a key is")
                    val record = File(directory, "build/record.txt")
                    ManifestTools.recordBaseline(current, baseline, false, record, OWNER)
                    ManifestTools.checkCompatibility(baseline, current, report, OWNER).assert().isEqualTo(0)
                }
            }
        }

    private fun withoutKeys(node: Any?): Any? = when (node) {
        is Map<*, *> -> node.filterKeys { it != "propertyNames" }.mapValues { (_, value) -> withoutKeys(value) }
        is List<*> -> node.map(::withoutKeys)
        else -> node
    }

    private companion object {
        const val OWNER = "project ':shop-server'"

        /** The places a map is held: a state, an event, a command. */
        val FRAGMENTS = listOf(
            SchemaIntrospectorFixtures::stateFragment,
            SchemaIntrospectorFixtures::eventFragment,
            SchemaIntrospectorFixtures::commandFragment,
        )
        val TEXT = mapOf("type" to "string")
        fun parsed(name: String) = TEXT + ("x-wow-class" to name)
        val DEPOTS = TEXT + ("enum" to listOf("A", "B", "C"))

        val KEYS: List<Pair<Class<*>, Map<String, Any?>>> = listOf(
            KeyedByEnum::class.java to DEPOTS,
            KeyedByRenamed::class.java to TEXT + ("enum" to listOf("A", "b-2", "C")),
            KeyedByString::class.java to TEXT,
            KeyedByInt::class.java to parsed("java.lang.Integer"),
            KeyedByLong::class.java to parsed("java.lang.Long"),
            KeyedByBoolean::class.java to parsed("java.lang.Boolean"),
            KeyedByUuid::class.java to TEXT + ("format" to "uuid"),
            KeyedByDate::class.java to TEXT + ("format" to "date"),
            KeyedByCode::class.java to TEXT,
            KeyedByNumber::class.java to parsed("java.lang.Long"),
            KeyedByJsonKey::class.java to TEXT,
            KeyedNullable::class.java to DEPOTS,
        )

        val REFUSED: List<Triple<Class<*>, Class<*>, String>> = listOf(
            Triple(KeyedByEnum::class.java, KeyedByLess::class.java, "enum value B removed"),
            Triple(KeyedByEnum::class.java, KeyedByRenamed::class.java, "enum value B removed"),
            Triple(KeyedByString::class.java, KeyedByLong::class.java, "read as java.lang.Long"),
            Triple(KeyedByLong::class.java, KeyedByInt::class.java, "read as java.lang.Integer"),
            Triple(KeyedByString::class.java, KeyedByUuid::class.java, "format uuid imposed"),
            Triple(KeyedByString::class.java, KeyedByEnum::class.java, "values restricted to the enum"),
            Triple(KeyedByEnum::class.java, KeyedByLong::class.java, "read as java.lang.Long"),
            Triple(KeyedByCode::class.java, KeyedByNumber::class.java, "read as java.lang.Long"),
            Triple(KeyedNested::class.java, KeyedNestedLess::class.java, "enum value B removed"),
            Triple(KeyedInList::class.java, KeyedInListLess::class.java, "enum value B removed"),
        )

        val READ: List<Pair<Class<*>, Class<*>>> = listOf(
            KeyedByEnum::class.java to KeyedByEnum::class.java,
            KeyedByEnum::class.java to KeyedByMore::class.java,
            KeyedByEnum::class.java to KeyedByString::class.java,
            KeyedByInt::class.java to KeyedByLong::class.java,
            KeyedByLong::class.java to KeyedByString::class.java,
            KeyedByString::class.java to KeyedByCode::class.java,
        )
    }
}
