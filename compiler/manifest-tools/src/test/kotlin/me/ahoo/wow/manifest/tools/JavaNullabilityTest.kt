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

import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.Manifest
import org.junit.jupiter.api.Test

/** A Kotlin class whose property's type is inferred from a Java method's: a platform type, which may hold `null`. */
class PlatformTyped {
    val inferred = JavaNullsBean.source()
    val declared: String = "d"
}

/** A Kotlin class that extends a Java class: the property it inherits is a Java reference. */
class KotlinOfJava(val own: String) : JavaNamedBase()

/**
 * A property's schema says whether it takes `null` as Wow's JSON reads and writes it (#7706): a Java reference does,
 * unless a mark the generator reads at run time names it never `null` (Jakarta's `@NotNull`, `@NotEmpty` and
 * `@NotBlank`, JSpecify's `@NonNull`, or a JSpecify `@NullMarked` scope) on any member Jackson takes the property from;
 * JetBrains' marks, of class retention, are not read; a primitive never does. A Kotlin property of a platform type
 * does. And a primitive a creator takes is required, as Wow's JSON refuses a body without it.
 */
class JavaNullabilityTest {
    private fun defsOf(type: Class<*>): Map<String, Any?> =
        SchemaIntrospector(javaClass.classLoader).complete(QueryKeywordsTest.fragment(type)).defs

    private fun schemaOf(type: Class<*>): Map<*, *> = defsOf(type).getValue(type.name) as Map<*, *>

    private fun Map<*, *>.properties(): Map<*, *> = this["properties"] as Map<*, *>

    private fun Map<*, *>.property(name: String): Map<*, *> = checkNotNull(properties()[name]) as Map<*, *>

    /** The names of the properties that take `null`, sorted. */
    private fun Map<*, *>.nullables(): List<String> =
        properties().filterValues { takesNull(it) }.keys.map { "$it" }.sorted()

    private fun Map<*, *>.required(): List<String> = (this["required"] as? List<*>).orEmpty().map { "$it" }.sorted()

    /** Whether [schema] takes `null`: among its types, or as an alternative beside a reference. */
    private fun takesNull(schema: Any?): Boolean {
        val node = schema as Map<*, *>
        val type = node["type"]
        return type == "null" || (type as? List<*>)?.contains("null") == true ||
            (node["anyOf"] as? List<*>)?.any { (it as? Map<*, *>)?.get("type") == "null" } == true
    }

    @Test
    fun `a Java reference takes null unless a mark the generator reads names it never null, and a primitive never does`() {
        val record = schemaOf(JavaNullsRecord::class.java)
        record.nullables().assert().containsExactly("boxed", "item", "jetbrains", "marked", "plain", "tags")
        record.property("plain")["type"].assert().isEqualTo(listOf("string", "null"))
        record.property("boxed")["type"].assert().isEqualTo(listOf("integer", "null"))
        record.property("count")["type"].assert().isEqualTo("integer")
        record.property("jakarta")["type"].assert().isEqualTo("string")
        record.property("blank")["type"].assert().isEqualTo("string")
        record.property("blank")["minLength"].assert().isEqualTo(1)
        record.property("jspecify")["type"].assert().isEqualTo("string")
        // Only a property's own nullability is read: a list's elements are as written.
        (record.property("tags")["items"] as Map<*, *>)["type"].assert().isEqualTo("string")
    }

    @Test
    fun `a mark counts on any member Jackson takes the property from, the field, the getter or the creator's parameter`() {
        // A computed property, a getter with no field, is a reference like any other.
        schemaOf(JavaNullsBean::class.java).nullables().assert().containsExactly("none", "summary")
    }

    @Test
    fun `a primitive a creator takes is required, and one only a setter takes is not`() {
        schemaOf(JavaNullsRecord::class.java).required().assert().containsExactly("count")
        val bean = schemaOf(JavaNullsBean::class.java)
        bean.required().assert().containsExactly("count")
        takesNull(bean.property("tally")).assert().isFalse()
    }

    @Test
    fun `a JSpecify null-marked scope names a reference never null, but where @Nullable marks it, nested classes too`() {
        val defs = defsOf(JavaNullMarked::class.java)
        val record = defs.getValue(JavaNullMarked::class.java.name) as Map<*, *>
        record.nullables().assert().containsExactly("marked")
        record.required().assert().containsExactly("count")
        fun resolved(name: String) = record.property(name).let { node ->
            (node[SchemaShapes.REF] as? String)?.let { defs.getValue(Manifest.schemaKey(it)) as Map<*, *> } ?: node
        }
        resolved("nested").nullables().assert().isEmpty()
        // A class marked @NullUnmarked within the scope leaves it.
        resolved("loose").nullables().assert().containsExactly("code")
    }

    @Test
    fun `a Kotlin property of a platform type takes null, and a Java property a Kotlin class inherits is a Java reference`() {
        val platform = schemaOf(PlatformTyped::class.java)
        platform.nullables().assert().containsExactly("inferred")
        // A property of the class body is always written: required, null or not.
        platform.required().assert().containsExactly("declared", "inferred")
        val inherited = schemaOf(KotlinOfJava::class.java)
        inherited.nullables().assert().containsExactly("name")
        inherited.required().assert().containsExactly("own")
    }
}
