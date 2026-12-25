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
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.SensitiveSchemas
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/** A credential of two kinds that disagree on `code`: one hides it (write-only), the other answers it. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
@JsonSubTypes(
    JsonSubTypes.Type(Credential.Pin::class, name = "pin"),
    JsonSubTypes.Type(Credential.Badge::class, name = "badge"),
)
sealed interface Credential {
    data class Pin(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val code: String = "") : Credential

    data class Badge(val code: String) : Credential
}

data class Door(val credential: Credential)

/** A class Jackson writes more of than its properties (an any-getter), beside a write-only one: an open object. */
class Tagged(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val secret: String) {
    @JsonAnyGetter
    fun extras(): Map<String, Any> = emptyMap()

    @Suppress("UnusedParameter")
    @JsonAnySetter
    fun put(key: String, value: Any?) = Unit
}

data class Labelled(val tags: Tagged)

/** A recursive type holding a write-only property. */
data class Folder(
    val name: String,
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val key: String? = null,
    val children: List<Folder>,
)

data class Drive(val root: Folder)

/** An ordinary class with a write-only property: its schema says so, and the build takes it. */
data class Account(val owner: String, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val password: String = "")

/** A class whose cards' schema the module declares, which may use any shape. */
data class Purse(val cards: Map<String, String>)

/** A card's number, write-only, and a voucher's, read: one level below the subtypes that hold them. */
data class TenderCard(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val number: String)

data class TenderVoucher(val number: String)

/** A tender whose subtypes agree on `card` and disagree on the `number` inside it. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
@JsonSubTypes(
    JsonSubTypes.Type(Tender.ByCard::class, name = "card"),
    JsonSubTypes.Type(Tender.ByVoucher::class, name = "voucher"),
)
sealed interface Tender {
    data class ByCard(val card: TenderCard) : Tender

    data class ByVoucher(val card: TenderVoucher) : Tender
}

data class Till(val tender: Tender)

/** [Credential]'s two kinds, written as `[type id, value]` (`WRAPPER_ARRAY`): alternatives of tuples. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_ARRAY)
@JsonSubTypes(
    JsonSubTypes.Type(WrappedCredential.Pin::class, name = "pin"),
    JsonSubTypes.Type(WrappedCredential.Badge::class, name = "badge"),
)
sealed interface WrappedCredential {
    data class Pin(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val code: String) : WrappedCredential

    data class Badge(val code: String) : WrappedCredential
}

data class Turnstile(val credential: WrappedCredential)

/** A subtype that holds its sibling: no recursion, the sibling being no definition the walk is inside. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
@JsonSubTypes(
    JsonSubTypes.Type(Auth.Password::class, name = "password"),
    JsonSubTypes.Type(Auth.Mfa::class, name = "mfa"),
)
sealed interface Auth {
    data class Password(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val secret: String = "") : Auth

    data class Mfa(val primary: Password, val code: String) : Auth
}

data class Login(val auth: Auth)

/** A sealed type whose empty subtype, a `data object`, is a closed class beside one holding a write-only name. */
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
@JsonSubTypes(
    JsonSubTypes.Type(Lock.Keyed::class, name = "keyed"),
    JsonSubTypes.Type(Lock.Open::class, name = "open"),
)
sealed interface Lock {
    data class Keyed(@JsonProperty(access = JsonProperty.Access.WRITE_ONLY) val key: String = "") : Lock

    data object Open : Lock
}

data class Safe(val lock: Lock)

/**
 * A property a schema marks `writeOnly` is never answered nor published (#7711): a node removes it by its name, as
 * the closed object it is in and the writer's walk of the schema say. So the build refuses, naming the payload, the
 * path and the name, each shape where that would not be decided: alternatives, `allOf` parts or a `$ref`'s siblings of
 * one value that disagree on the name; a write-only property in an object that stays open, or beside an open
 * alternative; and a recursive type that holds one. A generator's schema meets the first in a sealed hierarchy whose
 * subtypes disagree, the second in a class with an any-getter, the third in a tree.
 */
class WriteOnlyShapesTest {
    /** A fragment of [command] as a command of `shop.plan`, its state a plain class. */
    private fun commandFragment(command: Class<*>): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                aggregates = listOf(
                    AggregateManifest(
                        "plan",
                        state = StateManifest(Manifest.schemaRef(Purse::class.java.name)),
                        commands = listOf(CommandManifest("Enter", schema = Manifest.schemaRef(command.name))),
                    ),
                ),
            ),
        ),
    )

    private fun refusal(type: Class<*>, overrides: Map<String, String> = emptyMap()): String =
        assertThrows<IllegalStateException> {
            SchemaIntrospector(javaClass.classLoader, overrides).complete(stateFragment(type))
        }.message.orEmpty()

    /**
     * The refusal of [type] as a state for a value Wow's JSON does not write (#9143), before its shape is asked of: a
     * write-only member of a state's class is no more; the shape's refusals hold for a declared schema (below).
     */
    private fun unwritten(type: Class<*>, place: String) = refusal(type).assert().describedAs(type.name)
        .contains("States whose classes read a value Wow's JSON leaves out: shop.plan state (${type.name}): $place")

    @Test
    fun `an ordinary class with a write-only property is taken, its schema saying so`() {
        val completed = SchemaIntrospector(javaClass.classLoader).complete(commandFragment(Account::class.java))
        val properties = SchemaIntrospectorFixtures.defOf(completed, Account::class.java)["properties"] as Map<*, *>
        (properties["password"] as Map<*, *>)["writeOnly"].assert().isEqualTo(true)
    }

    @Test
    fun `a sealed hierarchy whose subtypes disagree on a name should fail the generation`() {
        unwritten(Door::class.java, "credential<Pin>.code")
    }

    @Test
    fun `a write-only property in an object that stays open is taken on a command and refused on a state (#9180)`() {
        val completed = SchemaIntrospector(javaClass.classLoader).complete(commandFragment(Labelled::class.java))
        SensitiveSchemas.writeOnlyIn(
            SchemaIntrospectorFixtures.defOf(completed, Labelled::class.java),
            completed.defs,
        ).assert()
            .isEqualTo("secret")
        unwritten(Labelled::class.java, "tags.secret")
    }

    @Test
    fun `subtypes that agree on a name and disagree on a name inside it should fail the generation`() {
        unwritten(Till::class.java, "tender<ByCard>.card.number")
    }

    @Test
    fun `the same disagreement written as a type id's tuple should fail the generation`() {
        unwritten(Turnstile::class.java, "credential")
    }

    @Test
    fun `a polymorphic value of a state holding a write-only name is refused, naming the way out, a sibling no recursion`() {
        unwritten(Login::class.java, "auth<Mfa>.primary.secret")
        unwritten(Safe::class.java, "lock")
    }

    @Test
    fun `a command's polymorphic value holding a write-only name is taken`() {
        SchemaIntrospector(javaClass.classLoader).complete(commandFragment(Login::class.java))
    }

    @Test
    fun `a write-only mark on no property should fail the generation, naming the place`() {
        val string = """{"type":"string","writeOnly":true}"""
        mapOf(
            "an array's items" to """{"type":"array","items":$string}""",
            "a map's values" to """{"type":"object","additionalProperties":$string}""",
            "a tuple's position" to """{"type":"array","prefixItems":[{"type":"string"},$string]}""",
            "an alternative" to """{"oneOf":[$string,{"type":"integer","format":"int32"}]}""",
        ).forEach { (shape, schema) ->
            refusal(Purse::class.java, mapOf("${Purse::class.java.name}#cards" to schema)).assert().describedAs(shape)
                .contains("shop.plan state", "write-only", "cards")
        }
        val root = """{"type":"object","writeOnly":true,"properties":{"cards":{"type":"string"}}}"""
        refusal(Purse::class.java, mapOf(Purse::class.java.name to root)).assert()
            .contains("shop.plan state", "write-only")
    }

    @Test
    fun `a write-only property below a key no walk reads should fail the generation`() {
        val outsideDialect = """{"type":"object","properties":{"a":{"type":"string"}},""" +
            """"patternProperties":{"^x":{"type":"object","properties":{"p":{"type":"string","writeOnly":true}}}}}"""
        assertThrows<IllegalArgumentException> {
            SchemaIntrospector(javaClass.classLoader, mapOf("${Purse::class.java.name}#cards" to outsideDialect))
                .complete(stateFragment(Purse::class.java))
        }.message.assert().contains("patternProperties")
        val unreadInDialect = """{"type":"object","properties":{"a":{"type":"string"}},""" +
            """"items":{"type":"object","properties":{"p":{"type":"string","writeOnly":true}}}}"""
        refusal(Purse::class.java, mapOf("${Purse::class.java.name}#cards" to unreadInDialect)).assert()
            .contains("shop.plan state", "items", "write-only")
        // Nor below a name no query path takes, which no read reads below.
        val unnamed = """{"type":"object","properties":{"a b":""" +
            """{"type":"object","properties":{"p":{"type":"string","writeOnly":true}}}}}"""
        refusal(Purse::class.java, mapOf("${Purse::class.java.name}#cards" to unnamed)).assert()
            .contains("shop.plan state", "a b", "write-only p")
    }

    @Test
    fun `a recursive type that holds a write-only property should fail the generation`() {
        unwritten(Drive::class.java, "root.key")
    }

    @Test
    fun `alternatives that disagree should fail the generation, as an open alternative should, at any depth`() {
        val written = """{"type":"object","properties":{"code":{"type":"string","writeOnly":true}}}"""
        val readable = """{"type":"object","properties":{"code":{"type":"string"}}}"""
        val map = """{"type":"object","additionalProperties":{"type":"string"}}"""
        mapOf(
            "alternatives" to """{"oneOf":[$written,$readable]}""",
            "an open alternative" to """{"oneOf":[$written,$map]}""",
            "an open object one level down" to
                """{"oneOf":[{"type":"object","properties":{"card":$written}},""" +
                """{"type":"object","properties":{"card":$map}}]}""",
            // An open object anywhere below a union that holds a removal anywhere below it.
            "a map of the removal beside an object's map" to
                """{"oneOf":[{"type":"object","properties":{"card":$map}},""" +
                """{"type":"object","additionalProperties":$written}]}""",
            "a class of no type beside a removal" to """{"oneOf":[$written,{"x-wow-class":"shop.X"}]}""",
        ).forEach { (shape, schema) ->
            refusal(Purse::class.java, mapOf("${Purse::class.java.name}#cards" to schema)).assert().describedAs(shape)
                .contains("shop.plan state: state.cards", "write-only", "code")
        }
    }

    @Test
    fun `parts or a reference's siblings that add the mark are one object, taken, its name write-only`() {
        val written = """{"type":"object","properties":{"code":{"type":"string","writeOnly":true}}}"""
        val readable = """{"type":"object","properties":{"code":{"type":"string"}}}"""
        // A reference's siblings are the node's reader row's (WriteOnlyMasksTest): a declared schema here holds parts.
        val overrides = mapOf("${Purse::class.java.name}#cards" to """{"allOf":[$readable,$written]}""")
        SchemaIntrospector(javaClass.classLoader, overrides).complete(stateFragment(Purse::class.java))
    }
}
