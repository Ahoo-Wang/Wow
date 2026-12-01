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

import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A credential of two kinds that disagree on `code`: one hides it (write-only), the other answers it. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
@JsonSubTypes(
    JsonSubTypes.Type(Credential.Pin::class, name = "pin"),
    JsonSubTypes.Type(Credential.Badge::class, name = "badge"),
)
sealed interface Credential {
    data class Pin(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val code: String) : Credential

    data class Badge(val code: String) : Credential
}

data class Door(val credential: Credential)

/** A class Jackson writes more of than its properties (an any-getter), beside a write-only one: an open object. */
class Tagged(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val secret: String) {
    @JsonAnyGetter
    fun extras(): Map<String, Any> = emptyMap()
}

data class Labelled(val tags: Tagged)

/** A recursive type holding a write-only property. */
data class Folder(
    val name: String,
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val key: String?,
    val children: List<Folder>,
)

data class Drive(val root: Folder)

/** An ordinary class with a write-only property: its schema says so, and the build takes it. */
data class Account(val owner: String, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val password: String)

/** A class whose cards' schema the module declares, which may use any shape. */
data class Purse(val cards: Map<String, String>)

/**
 * A property a schema marks `writeOnly` is never answered nor published (#7711): a node removes it by its name, as
 * the closed object it is in and the writer's walk of the schema say. So the build refuses, naming the payload, the
 * path and the name, each shape where that would not be decided: alternatives, `allOf` parts or a `$ref`'s siblings of
 * one value that disagree on the name; a write-only property in an object that stays open, or beside an open
 * alternative; and a recursive type that holds one. A generator's schema meets the first in a sealed hierarchy whose
 * subtypes disagree, the second in a class with an any-getter, the third in a tree.
 */
class WriteOnlyShapesTest {
    private fun refusal(type: Class<*>, overrides: Map<String, String> = emptyMap()): String =
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, overrides).complete(stateFragment(type))
        }.message.orEmpty()

    @Test
    fun `an ordinary class with a write-only property is taken, its schema saying so`() {
        val defs = SchemaIntrospector(javaClass.classLoader).complete(stateFragment(Account::class.java)).defs
        val properties = (defs.getValue(Account::class.java.name) as Map<*, *>)["properties"] as Map<*, *>
        (properties["password"] as Map<*, *>)["writeOnly"].assert().isEqualTo(true)
    }

    @Test
    fun `a sealed hierarchy whose subtypes disagree on a name should fail the generation`() {
        refusal(Door::class.java).assert().contains("shop.plan state: state.credential", "write-only", "code")
    }

    @Test
    fun `a write-only property in an object that stays open should fail the generation`() {
        refusal(Labelled::class.java).assert().contains("shop.plan state: state.tags", "write-only", "secret")
    }

    @Test
    fun `a recursive type that holds a write-only property should fail the generation`() {
        refusal(Drive::class.java).assert().contains("shop.plan state", "write-only", "key", Folder::class.java.name)
    }

    @Test
    fun `parts and a reference's siblings that disagree should fail the generation, as an open alternative should`() {
        val written = """{"type":"object","properties":{"code":{"type":"string","writeOnly":true}}}"""
        val readable = """{"type":"object","properties":{"code":{"type":"string"}}}"""
        mapOf(
            "parts" to """{"allOf":[$written,$readable]}""",
            "alternatives" to """{"oneOf":[$written,$readable]}""",
            "an open alternative" to """{"oneOf":[$written,{"type":"object","additionalProperties":{"type":"string"}}]}""",
        ).forEach { (shape, schema) ->
            refusal(Purse::class.java, mapOf("${Purse::class.java.name}#cards" to schema)).assert().describedAs(shape)
                .contains("shop.plan state: state.cards", "write-only", "code")
        }
    }
}
