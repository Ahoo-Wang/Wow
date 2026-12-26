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

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.model.KotlinMembers
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenNode
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.reflect.KTypeParameter

/** Properties a creator takes: one of former names, one of a default, one that takes null; and one a setter sets. */
class WfCreated(
    @param:JsonAlias("former", "older") val sku: String,
    val count: Int = 1,
    val note: String?,
) {
    var later: String = ""
}

/** A creator's parameter no property holds: the class keeps what it computes of it. */
class WfComputing(val id: String, label: String?) {
    val text: String = label.orEmpty()
}

/** A property whose type a subclass binds, and one the subclass does not inherit as a property. */
open class WfBox<T>(val value: T, private val hidden: String) {
    fun shown(): String = hidden
}

class WfMaybeText(value: String?, hidden: String) : WfBox<String?>(value, hidden)

/** The value of an entry beside the properties of an open object. */
class WfEntry(val amount: Int)

/** An object of entries, which a function gives and another takes. */
class WfOpenByFunctions(val id: String) {
    private val held = LinkedHashMap<String, WfEntry>()

    @JsonAnyGetter
    fun entries(): Map<String, WfEntry> = held

    @JsonAnySetter
    fun put(key: String, value: WfEntry) {
        held[key] = value
    }
}

/** An object of entries, which one map holds. */
class WfOpenByMap(val id: String) {
    @JsonAnyGetter
    @JsonAnySetter
    val entries: MutableMap<String, WfEntry> = linkedMapOf()
}

/** A value written as its text. */
class WfText(@get:JsonValue val text: String)

/** What the model says of a property's members, its creator's parameter and its Kotlin type, and of an open object's values. */
class WrittenModelFactsTest {
    private fun objectOf(type: Class<*>): WrittenNode.Object = objectOf(WrittenModel.of(type))

    private fun objectOf(model: WrittenModel): WrittenNode.Object = checkNotNull(model.objectOf(model.root))

    private fun propertyOf(type: Class<*>, name: String): WrittenNode.Property =
        checkNotNull(objectOf(type).property(name))

    @Test
    fun `a property should hold its former names`() {
        propertyOf(WfCreated::class.java, "sku").aliases.assert().isEqualTo(setOf("former", "older"))
        propertyOf(WfCreated::class.java, "count").aliases.assert().isEmpty()
    }

    @Test
    fun `a property should hold its creator's parameter, its default and whether it takes null`() {
        val parameters = listOf("sku", "count", "note").associateWith {
            checkNotNull(propertyOf(WfCreated::class.java, it).parameter)
        }
        parameters.filterValues { it.required }.keys.assert().containsExactly("sku")
        parameters.filterValues { it.hasDefault }.keys.assert().containsExactly("count")
        parameters.filterValues { it.takesNull }.keys.assert().containsExactly("note")
        propertyOf(WfCreated::class.java, "later").parameter.assert().isNull()
    }

    @Test
    fun `a Java creator's parameter should have no default and take null unless it is a primitive`() {
        val owner = checkNotNull(propertyOf(JavaOpenAccount::class.java, "owner").parameter)
        val count = checkNotNull(propertyOf(JavaOpenAccount::class.java, "count").parameter)
        listOf(owner, count).forEach {
            it.kotlin.assert().isNull()
            it.hasDefault.assert().isFalse()
        }
        owner.takesNull.assert().isTrue()
        count.takesNull.assert().isFalse()
    }

    @Test
    fun `a property should hold its owner and every member it is written or read by`() {
        val later = propertyOf(WfCreated::class.java, "later")
        later.owner.assert().isEqualTo(WfCreated::class.java)
        later.accessor?.member?.name.assert().isEqualTo("getLater")
        later.members.map { it.member.name }.assert().contains("getLater", "setLater")
        // One a creator alone reads has no accessor, and its parameter for a member.
        val label = propertyOf(WfComputing::class.java, "label")
        label.accessor.assert().isNull()
        label.members.map { it.member.declaringClass }.assert().containsExactly(WfComputing::class.java)
    }

    @Test
    fun `a property's Kotlin type should be the one its owner binds`() {
        val bound = checkNotNull(propertyOf(WfMaybeText::class.java, "value").kotlinType)
        bound.classifier.assert().isEqualTo(String::class)
        bound.isMarkedNullable.assert().isTrue()
        // A type parameter of the owner itself stays one.
        checkNotNull(propertyOf(WfBox::class.java, "value").kotlinType).classifier.assert()
            .isInstanceOf(KTypeParameter::class.java)
    }

    @Test
    fun `a property no Kotlin property is behind should have its parameter's Kotlin type, a Java class's none`() {
        val label = checkNotNull(propertyOf(WfComputing::class.java, "label").kotlinType)
        label.classifier.assert().isEqualTo(String::class)
        label.isMarkedNullable.assert().isTrue()
        propertyOf(JavaOpenAccount::class.java, "owner").kotlinType.assert().isNull()
    }

    @Test
    fun `a member's bound type should be its declaring class's where its owner does not inherit it`() {
        val hidden = WfBox::class.java.getDeclaredField("hidden")
        KotlinMembers.boundTypeOf(WfMaybeText::class.java, hidden)?.classifier.assert().isEqualTo(String::class)
        KotlinMembers.boundTypeOf(WfMaybeText::class.java, null).assert().isNull()
        KotlinMembers.boundTypeOf(String::class.java, String::class.java.getMethod("length")).assert().isNull()
    }

    @Test
    fun `an open object should hold the types of the values it writes and reads, walked when asked for`() {
        listOf(WfOpenByFunctions::class.java, WfOpenByMap::class.java).forEach { type ->
            val model = WrittenModel.of(type)
            val open = objectOf(model)
            listOf(open.anyGetterValue, open.anySetterValue).forEach { value ->
                val later = checkNotNull(value)
                later.type.rawClass.assert().describedAs(type.simpleName).isEqualTo(WfEntry::class.java)
                val entry = checkNotNull(model.objectOf(model.laterAt(later)))
                entry.properties.map { it.name }.assert().containsExactly("amount")
            }
            // No place of the model's own: what the entries hold joins none of its objects.
            model.objects.map { it.type.rawClass }.assert().containsExactly(type)
        }
    }

    @Test
    fun `an object of no entries should hold no type of them`() {
        val closed = objectOf(WfCreated::class.java)
        closed.anyGetterValue.assert().isNull()
        closed.anySetterValue.assert().isNull()
    }

    @Test
    fun `a value written as its member should hold what the member gives`() {
        val model = WrittenModel.of(WfText::class.java)
        val root = model.root as WrittenNode.Declared
        root.by.assert().isEqualTo(WrittenNode.DeclaredBy.JSON_VALUE)
        val written = checkNotNull(root.written)
        written.type.rawClass.assert().isEqualTo(String::class.java)
        model.laterAt(written).assert().isInstanceOf(WrittenNode.Scalar::class.java)
    }

    @Test
    fun `tools model and probe packages should not import upper manifest-tools packages`() {
        val root = Path.of("src/main/kotlin/me/ahoo/wow/manifest/tools")
        fun violations(dir: String, forbidden: List<String>): List<String> =
            Files.walk(root.resolve(dir)).use { stream ->
                stream.filter { it.toString().endsWith(".kt") }.toList().flatMap { file ->
                    Files.readAllLines(file).filter { line ->
                        line.startsWith("import ") && forbidden.any(line::contains)
                    }.map { "${root.relativize(file)}: $it" }
                }
            }
        violations(
            "model",
            listOf(
                "me.ahoo.wow.manifest.tools.probe.",
                "me.ahoo.wow.manifest.tools.schema.",
                "me.ahoo.wow.manifest.tools.codegen.",
                "me.ahoo.wow.manifest.tools.generate.",
                "com.github.victools.",
                "com.fasterxml.classmate.",
            ),
        ).assert().describedAs("tools/model must stay acyclic and victools-free").isEmpty()
        violations(
            "probe",
            listOf(
                "me.ahoo.wow.manifest.tools.schema.",
                "me.ahoo.wow.manifest.tools.codegen.",
                "me.ahoo.wow.manifest.tools.generate.",
            ),
        ).assert().describedAs("tools/probe must stay acyclic below schema, codegen, and generate").isEmpty()
        violations(
            "generate",
            listOf(
                "com.github.victools.",
                "com.fasterxml.classmate.",
            ),
        ).assert().describedAs("tools/generate must not depend on victools or classmate").isEmpty()
    }
}
