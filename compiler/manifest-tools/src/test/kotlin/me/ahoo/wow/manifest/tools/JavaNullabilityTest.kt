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
import me.ahoo.wow.manifest.tools.schema.Requiredness
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import tools.jackson.databind.DatabindException

/** A Kotlin class whose property's type is inferred from a Java method's: a platform type, which may hold `null`. */
class PlatformTyped {
    val inferred = JavaNullsBean.source()
    val declared: String = "d"
}

/** A Kotlin class that extends a Java class: the property it inherits is a Java reference. */
class KotlinOfJava(val own: String) : JavaNamedBase()

/** A Kotlin class a Java class extends ([JavaOfKotlin]): its own constructor gives the property a default. */
open class KotlinCounted(val count: Int = 0)

/** A Kotlin class whose constructor takes the property it inherits with no default: required, as Jackson reads it. */
class KotlinCountedSub(count: Int, val label: String) : KotlinCounted(count)

/** A Kotlin class whose property has a default, and a subclass whose constructor does not take it. */
open class KotlinTagged(val tag: String = "")

data class KotlinRename(val name: String) : KotlinTagged()

/** A sealed class whose property has a default, and an `object` of it. */
sealed class KotlinFlagged(val flag: String = "") {
    object Raised : KotlinFlagged()
}

/** A Kotlin class whose property has no default, and subclasses that take it with a default or nullable. */
open class KotlinNamed(val tag: String)

class KotlinDefaultedName(tag: String = "none") : KotlinNamed(tag)

class KotlinOptionalName(tag: String?) : KotlinNamed(tag ?: "none")

/**
 * A property's schema says whether it takes `null` as Wow's JSON reads and writes it (#7706): a Java reference does,
 * whatever marks it, since Wow's JSON reads one a body leaves out as `null` and writes it back so; a Java primitive
 * never does. A Kotlin property of a platform type does. And a primitive the described class's creator takes is
 * required, as Wow's JSON refuses a body without it. A Kotlin property is required as the constructor that takes it
 * says: the creator Jackson reads the described class through, and a property it does not take is required only as a
 * non-null Kotlin property of a class body ([Requiredness]; the shapes of #7728 are [CreatorRequirednessTest]'s).
 */
class JavaNullabilityTest {
    private fun defsOf(type: Class<*>): Map<String, Any?> =
        SchemaIntrospector(javaClass.classLoader).complete(QueryKeywordsTest.fragment(type)).defs

    private fun schemaOf(type: Class<*>): Map<*, *> =
        SchemaIntrospectorFixtures.defOf(Manifest(defs = defsOf(type)), type)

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
    fun `a Java reference takes null whatever marks it, and a primitive never does`() {
        val record = schemaOf(JavaNullsRecord::class.java)
        record.nullables().assert().containsExactly(
            "blank", "boxed", "item", "jakarta", "jetbrains", "jspecify", "marked", "maybe", "plain", "tags",
        )
        record.property("plain")["type"].assert().isEqualTo(listOf("string", "null"))
        record.property("boxed")["type"].assert().isEqualTo(listOf("integer", "null"))
        record.property("count")["type"].assert().isEqualTo("integer")
        record.property("jakarta")["type"].assert().isEqualTo(listOf("string", "null"))
        // A Jakarta constraint's validation keywords stay.
        record.property("blank")["minLength"].assert().isEqualTo(1)
        record.property("maybe")["type"].assert().isEqualTo(listOf("string", "null"))
        // Only a property's own nullability is read: a list's elements are as written.
        (record.property("tags")["items"] as Map<*, *>)["type"].assert().isEqualTo("string")
    }

    @Test
    fun `a bean's references take null, marked on the field, the getter or the creator's parameter or not`() {
        // A computed property, a getter with no field, is a reference like any other.
        schemaOf(JavaNullsBean::class.java).nullables().assert()
            .containsExactly("none", "onField", "onGetter", "onParameter", "summary")
    }

    @Test
    fun `a primitive a creator takes is required, and one only a setter takes is not`() {
        schemaOf(JavaNullsRecord::class.java).required().assert().containsExactly("count")
        val bean = schemaOf(JavaNullsBean::class.java)
        bean.required().assert().containsExactly("count")
        takesNull(bean.property("tally")).assert().isFalse()
    }

    /**
     * What Wow's JSON does with a body without a primitive a Java creator takes, which the schema says is required: it
     * refuses it, left out or `null`, on Boot's Jackson (3.1, `test`) and on the one springdoc lifts an application to
     * (3.2, `testOnSpringdocJackson`), which read a left-out one as `0` until #7760 (found by #7728's review). The read
     * and the schema give one answer on both.
     */
    @Test
    fun `a body without a primitive a Java creator takes is refused on every Jackson minor`() {
        schemaOf(JavaCountedSub::class.java).required().assert().containsExactly("count")
        listOf("""{"count":null,"label":"l"}""", """{"label":"l"}""").forEach { body ->
            assertThrows<DatabindException> { WowJson.mapper.readValue(body, JavaCountedSub::class.java) }
        }
    }

    @Test
    fun `a JSpecify null-marked scope changes nothing, its references take null all the same`() {
        val defs = defsOf(JavaNullMarked::class.java)
        val record = SchemaIntrospectorFixtures.defOf(Manifest(defs = defs), JavaNullMarked::class.java)
        record.nullables().assert().containsExactly("loose", "marked", "nested", "plain")
        // The classes nested in the scope, the one that leaves it too: each reference takes null.
        listOf("nested", "loose").forEach { name ->
            val branches = record.property(name)["anyOf"] as List<*>
            val ref = branches.map { it as Map<*, *> }.single { it["type"] != "null" }["\$ref"] as String
            (defs.getValue(Manifest.schemaKey(ref)) as Map<*, *>).nullables().assert()
                .describedAs(name).containsExactly("code")
        }
        record.required().assert().containsExactly("count")
    }

    @Test
    fun `a primitive the described class's creator takes is required, for a field its superclass declares`() {
        val sub = schemaOf(JavaCountedSub::class.java)
        sub.required().assert().containsExactly("count")
        sub.nullables().assert().containsExactly("label")
        // A Java class's creator decides, not the Kotlin constructor of the class it extends.
        val ofKotlin = schemaOf(JavaOfKotlin::class.java)
        ofKotlin.required().assert().containsExactly("count")
        ofKotlin.nullables().assert().containsExactly("label")
        // And no creator of a Java bean takes it, whatever the Kotlin class says.
        val beanOfKotlin = schemaOf(JavaBeanOfKotlin::class.java)
        beanOfKotlin.required().assert().isEmpty()
        beanOfKotlin.nullables().assert().containsExactly("label")
        // A Kotlin class's own constructor decides, not the one of the class it extends.
        schemaOf(KotlinCountedSub::class.java).required().assert().containsExactly("count", "label")
    }

    @Test
    fun `a Kotlin property the described class's constructor does not take is required as its declaring class says`() {
        // Not taken by the subclass, defaulted by the class that declares it: Wow's JSON reads a body without it.
        schemaOf(KotlinRename::class.java).required().assert().containsExactly("name")
        schemaOf(KotlinFlagged.Raised::class.java).required().assert().isEmpty()
        // Taken by the subclass, with a default or nullable: its constructor decides.
        schemaOf(KotlinDefaultedName::class.java).required().assert().isEmpty()
        schemaOf(KotlinOptionalName::class.java).required().assert().isEmpty()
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
