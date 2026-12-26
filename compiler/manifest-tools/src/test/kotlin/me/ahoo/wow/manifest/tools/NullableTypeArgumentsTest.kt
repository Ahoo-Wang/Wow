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

import com.fasterxml.jackson.annotation.JsonIgnoreType
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import jakarta.validation.constraints.Size
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.RouteManifest
import me.ahoo.wow.manifest.ServiceRouteManifest
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.ValueClassPayloads.ANY_OBJECT
import me.ahoo.wow.manifest.tools.ValueClassPayloads.outcomeOf
import me.ahoo.wow.manifest.tools.ValueClassPayloads.readsBack
import me.ahoo.wow.manifest.tools.ValueClassPayloads.requireReadBack
import me.ahoo.wow.manifest.tools.generate.SchemaType
import me.ahoo.wow.manifest.tools.generate.SchemaTypes
import me.ahoo.wow.manifest.tools.model.KotlinMembers
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import java.io.Serializable
import java.util.Optional

data class NtHome(val street: String, val zip: String)

data class NtOptHome(val street: String? = null, val zip: String? = null)

/** An unwrapped member of a type parameter, which each use of the class gives its type. */
open class NtBase<T>(val sku: String, @get:JsonUnwrapped val value: T)

/** One a subclass gives a type that may be null, itself or through a class between. */
class NtSub(sku: String, value: NtHome?) : NtBase<NtHome?>(sku, value)

class NtSubOpt(sku: String, value: NtOptHome?) : NtBase<NtOptHome?>(sku, value)

open class NtMiddle<U>(sku: String, value: U) : NtBase<U>(sku, value)

class NtSubDeep(sku: String, value: NtHome?) : NtMiddle<NtHome?>(sku, value)

/** One the class that holds it gives such a type, at each place a type argument stands. */
class NtShown(val held: NtBase<NtHome?>)

class NtListed(val all: List<NtBase<NtHome?>>)

class NtArray(val all: Array<NtBase<NtHome?>>)

class NtMapped(val all: Map<String, NtBase<NtHome?>>)

class NtOptional(val held: Optional<NtBase<NtHome?>>)

class NtBox<T>(val content: T)

class NtNested(val box: NtBox<NtBase<NtHome?>>)

/** One that hands on its own type parameter. */
open class NtPassing<U>(val held: NtBase<U>)

class NtPassed(val passing: NtPassing<NtHome?>)

class NtPassingNull<T>(val held: NtBase<T?>)

class NtPassedDoubleNull(val passing: NtPassingNull<NtHome?>)

class NtOffice(val office: String)

class NtOfficeShown(val held: NtBase<NtOffice?>)

class NtUnwrappedInner(val id: String, @get:JsonUnwrapped val inner: NtBase<NtHome?>)

class NtGenericNullable<T>(val tag: T, @get:JsonUnwrapped val home: NtHome?)

class NtUnwrappedGenericNullable(val id: String, @get:JsonUnwrapped val inner: NtGenericNullable<String?>)

open class NtPage<T>(val held: NtBase<T>)

open class NtMiddlePage<U>(held: NtBase<U>) : NtPage<U>(held)

class NtHomePage(held: NtBase<NtHome?>) : NtPage<NtHome?>(held)

class NtDeepHomePage(held: NtBase<NtHome?>) : NtMiddlePage<NtHome?>(held)

open class NtGenericPage<T>(val held: NtGenericNullable<T>)

class NtNullablePage(held: NtGenericNullable<String?>) : NtGenericPage<String?>(held)

class NtHomes : ArrayList<NtBase<NtHome?>>()

class NtHomeListHolder(val homes: NtHomes)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
sealed interface NtSealed<T>

class NtSealedBranch<T>(val held: NtBase<T>) : NtSealed<T>

class NtSealedOther<T>(val code: String) : NtSealed<T>

class NtSealedResponse(val held: NtSealed<NtHome?>)

class NtStarResponse(val held: NtGenericNullable<*>)

@JvmInline
value class NtCodes(val all: List<String?>)

class NtCodesState(val codes: NtCodes)

class NtDoubleBox(val box: NtBox<NtBox<NtBase<NtHome?>>>)

@JvmInline
value class NtWrapped(val held: NtBase<NtHome?>)

class NtInValueClass(val wrapped: NtWrapped)

class NtEntries(val id: String) : WvEntries<NtBase<NtHome?>>()

/** The same uses, given a type that is never null. */
class NtSubOk(sku: String, value: NtHome) : NtBase<NtHome>(sku, value)

class NtSubDeepOk(sku: String, value: NtHome) : NtMiddle<NtHome>(sku, value)

class NtShownOk(val held: NtBase<NtHome>)

class NtListedOk(val all: List<NtBase<NtHome>>)

class NtMappedOk(val all: Map<String, NtBase<NtHome>>)

class NtNestedOk(val box: NtBox<NtBase<NtHome>>)

class NtPassedOk(val passing: NtPassing<NtHome>)

@JvmInline
value class NtWrappedOk(val held: NtBase<NtHome>)

class NtInValueClassOk(val wrapped: NtWrappedOk)

/** A value that may be null, of a class whose own member may not. */
class NtHeldNullableOk(val held: NtBase<NtHome>?)

/** Both uses of the one JVM type, in either order. */
class NtBoth(val maybe: NtBase<NtHome?>, val sure: NtBase<NtHome>)

class NtBothTurned(val first: NtBase<NtHome>, val second: NtBase<NtHome?>)

/** A member that is never null, whatever its type parameter is given. */
open class NtDefinite<T>(val sku: String, @get:JsonUnwrapped val value: T & Any)

class NtDefiniteSub(sku: String, value: NtHome) : NtDefinite<NtHome?>(sku, value)

class NtDefiniteHeld(val held: NtDefinite<NtHome?>)

open class NtPair<A, B>(val note: A, @get:JsonUnwrapped val value: B)

class NtPairResponse(val held: NtPair<Any?, NtHome?>)

class NtArrayArgResponse(val held: NtPair<Array<NtHome?>, NtHome?>)

open class NtPrefixedBase<T>(val sku: String, @get:JsonUnwrapped(prefix = "home_") val value: T)

class NtPrefixedResponse(val held: NtPrefixedBase<NtHome?>)

class NtRefResponse(val held: NtBase<Optional<NtHome>?>)

/** Inherited, boxed, and sealed-branch `@Sensitive` / `@Size` / `@JsonProperty(defaultValue)` / `@JsonIgnoreType` with nullable args. */
open class NtSensitiveBase<T>(@field:Sensitive(level = SensitivityLevel.CONFIDENTIAL) val value: T)

class NtPhone(value: String?) : NtSensitiveBase<String?>(value)

data class NtSensitiveBox<T>(@field:Sensitive(level = SensitivityLevel.CONFIDENTIAL) val value: T)

data class NtSensitiveBoxHolder(val box: NtSensitiveBox<String?>)

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
sealed interface NtSensitiveOutcome<out T> {
    data class Ok<T>(@field:Sensitive(level = SensitivityLevel.CONFIDENTIAL) val value: T) : NtSensitiveOutcome<T>

    data class Failed(val reason: String) : NtSensitiveOutcome<Nothing>
}

data class NtSensitiveOutcomeHolder(val outcome: NtSensitiveOutcome<String?>)

open class NtSizedTextBase<T>(
    @field:Size(max = 20)
    @field:JsonProperty(defaultValue = "anon")
    val value: T,
)

class NtSizedPhone(value: String?) : NtSizedTextBase<String?>(value)

open class NtSizedListBase<T>(@field:Size(min = 1, max = 5) val items: T)

class NtSizedList(items: List<String>?) : NtSizedListBase<List<String>?>(items)

@JsonIgnoreType
class NtIgnored

data class NtIgnoredBox<T>(val keep: String, val hidden: T)

data class NtIgnoredHolder(val box: NtIgnoredBox<NtIgnored?>)

/** Kotlin getter function, bounded wildcard, `T & Any`, nested nullable supertype, `Array<T>`, and list subtype. */
class NtGetterResponse {
    fun getHeld(): NtBase<NtHome?> = NtBase("a", null)
}

data class NtScored<T : Number>(val score: T, @get:JsonUnwrapped val home: NtHome?)

data class NtScoredResponse(val held: NtScored<*>)

data class NtNonNullHeld<T>(val held: NtGenericNullable<T & Any>)

data class NtNonNullHeldResponse(val outer: NtNonNullHeld<String?>)

open class NtOuterSuper<T>(val value: T)

open class NtMidSuper<U>(value: NtBox<U>?) : NtOuterSuper<NtBox<U>?>(value)

class NtLeafSuper(value: NtBox<String?>?) : NtMidSuper<String?>(value)

data class NtArrayOfArg<T>(val items: Array<T>)

data class NtArrayOfArgHolder(val held: NtArrayOfArg<String?>)

class NtTags : ArrayList<String?>()

data class NtTagsHolder(val tags: NtTags)

open class NtSelf<T : NtSelf<T>>

data class NtSelfHolder(val self: NtSelf<*>)

/** Definitely non-null `T & Any` properties (direct and inherited) and generic `Serializable` subtype of `Any`. */
open class NtDefiniteValueBase<T>(val value: T & Any, val items: List<T & Any>)

class NtDefiniteValueSub(value: String, items: List<String>) : NtDefiniteValueBase<String?>(value, items)

data class NtDefiniteValueBox<T>(val value: T & Any)

data class NtDefiniteValueBoxHolder(val box: NtDefiniteValueBox<String?>)

data class NtSerializableWrapper<T>(val tag: String, val items: List<T>) : Serializable {
    companion object {
        private const val serialVersionUID = 1L
    }
}

data class NtAnySerializableHolder(
    @field:JsonSubTypes(
        JsonSubTypes.Type(NtSerializableWrapper::class),
        JsonSubTypes.Type(NtHome::class),
    )
    val payload: Any,
)

/**
 * An unwrapped member of a type parameter may be null where the type argument it is given may be (#10549): refused in a
 * state, an event and a command as one declared so is (#10409), whatever schema is declared, and let through where the
 * argument is never null. The JVM has one type for both, so the walk keeps the two apart.
 */
class NullableTypeArgumentsTest {
    private val stored = listOf(ValueClassPayload.STATE, ValueClassPayload.EVENT, ValueClassPayload.COMMAND)

    private fun assertRefused(type: Class<*>, path: String, extraOverrides: List<Map<String, String>> = emptyList()) {
        val overridesList = listOf(
            emptyMap<String, String>(),
            mapOf(type.name to ANY_OBJECT),
            mapOf(NtBase::class.java.name to ANY_OBJECT),
            mapOf("${NtBase::class.java.name}#value" to ANY_OBJECT),
        ) + extraOverrides
        overridesList.forEach { overrides ->
            stored.forEach { payload ->
                outcomeOf(type, payload, overrides).assert()
                    .describedAs("${type.simpleName} as $payload, ${overrides.keys} declared").isNotNull()
                    .contains("Unwrapped members that may be null")
                    .contains("${type.name}$path.value (${NtBase::class.java.name}#value)")
            }
        }
    }

    @Test
    fun `a superclass's type argument that may be null is refused`() {
        assertRefused(NtSub::class.java, "")
        assertRefused(NtSubOpt::class.java, "")
        assertRefused(NtSubDeep::class.java, "")
        assertRefused(JavaNtSub::class.java, "")
    }

    @Test
    fun `a holder's type argument that may be null is refused at each place it stands`() {
        assertRefused(NtShown::class.java, ".held", listOf(mapOf("${NtShown::class.java.name}#held" to ANY_OBJECT)))
        assertRefused(NtListed::class.java, ".all[]")
        assertRefused(NtArray::class.java, ".all[]")
        assertRefused(NtMapped::class.java, ".all{}")
        assertRefused(NtOptional::class.java, ".held")
        assertRefused(NtNested::class.java, ".box.content")
        assertRefused(NtPassed::class.java, ".passing.held")
        assertRefused(NtPassedDoubleNull::class.java, ".passing.held")
        assertRefused(JavaNtPassingSub::class.java, ".held")
        assertRefused(NtInValueClass::class.java, ".wrapped")
        assertRefused(NtEntries::class.java, "{}")
    }

    @Test
    fun `a type argument that is never null builds in each payload`() {
        listOf(
            NtSubOk::class.java,
            NtSubDeepOk::class.java,
            NtShownOk::class.java,
            NtListedOk::class.java,
            NtMappedOk::class.java,
            NtNestedOk::class.java,
            NtPassedOk::class.java,
            NtInValueClassOk::class.java,
            NtHeldNullableOk::class.java,
        ).forEach { type ->
            (stored + ValueClassPayload.RESPONSE).forEach { payload ->
                outcomeOf(type, payload).assert().describedAs("${type.simpleName} as $payload").isNull()
            }
        }
    }

    @Test
    fun `a member that is never null whatever its type parameter is given is not refused`() {
        (stored + ValueClassPayload.REQUEST + ValueClassPayload.RESPONSE).forEach { payload ->
            outcomeOf(NtDefiniteSub::class.java, payload).assert()
                .describedAs("NtDefiniteSub as $payload").isNull()
            outcomeOf(NtDefiniteHeld::class.java, payload).assert()
                .describedAs("NtDefiniteHeld as $payload").isNull()
        }
        val unwrapped = WrittenModel.of(NtDefiniteHeld::class.java).objects
            .single { it.type.rawClass == NtDefinite::class.java }
            .property("value")?.unwrapped
        checkNotNull(unwrapped).mayHoldNull.assert().isFalse()
        val responseManifest = completeRoute(response = NtDefiniteHeld::class.java)
        val held = propertySchema(responseManifest, NtDefiniteHeld::class.java, "held")
        requiredOf(held).assert().containsExactlyInAnyOrder("sku", "street", "zip")
    }

    @Test
    fun `a service route's response builds for nullable unwrapped arguments with none of their names required`() {
        listOf(
            NtSub::class.java,
            NtSubDeep::class.java,
            JavaNtSub::class.java,
            NtShown::class.java,
            NtListed::class.java,
            NtArray::class.java,
            NtMapped::class.java,
            NtOptional::class.java,
            NtNested::class.java,
            NtPassed::class.java,
            NtInValueClass::class.java,
            NtBoth::class.java,
            NtBothTurned::class.java,
            NtEntries::class.java,
        ).forEach { type ->
            outcomeOf(type, ValueClassPayload.RESPONSE).assert().describedAs("${type.simpleName} response").isNull()
        }

        listOf(NtSub::class.java, NtSubDeep::class.java, JavaNtSub::class.java).forEach { type ->
            val manifest = completeRoute(response = type)
            val schema = SchemaIntrospectorFixtures.defOf(manifest, type)
            declaredOf(schema).assert().describedAs(type.simpleName).containsExactlyInAnyOrder("sku", "street", "zip")
            requiredOf(schema).assert().describedAs(type.simpleName).containsExactly("sku")
        }

        val shown = completeRoute(response = NtShown::class.java)
        val shownHeld = propertySchema(shown, NtShown::class.java, "held")
        declaredOf(shownHeld).assert().containsExactlyInAnyOrder("sku", "street", "zip")
        requiredOf(shownHeld).assert().containsExactly("sku")

        val wrapped = completeRoute(response = NtInValueClass::class.java)
        val wrappedHeld = propertySchema(wrapped, NtInValueClass::class.java, "wrapped")
        declaredOf(wrappedHeld).assert().containsExactlyInAnyOrder("sku", "street", "zip")
        requiredOf(wrappedHeld).assert().containsExactly("sku")

        listOf(NtBoth::class.java to ("maybe" to "sure"), NtBothTurned::class.java to ("second" to "first"))
            .forEach { (type, names) ->
                val manifest = completeRoute(response = type)
                val (nullableName, nonNullName) = names
                requiredOf(propertySchema(manifest, type, nullableName)).assert()
                    .describedAs("${type.simpleName}.$nullableName").containsExactly("sku")
                requiredOf(propertySchema(manifest, type, nonNullName)).assert()
                    .describedAs("${type.simpleName}.$nonNullName").containsExactlyInAnyOrder("sku", "street", "zip")
            }
    }

    @Test
    fun `a response keeps nullable unwrapped names optional beside a non-null event, and required when read in a request`() {
        val mixed = completeRoute(response = NtShown::class.java, event = NtShownOk::class.java)
        requiredOf(propertySchema(mixed, NtShown::class.java, "held")).assert().containsExactly("sku")
        requiredOf(propertySchema(mixed, NtShownOk::class.java, "held")).assert()
            .containsExactlyInAnyOrder("sku", "street", "zip")

        listOf(NtSub::class.java, NtShown::class.java).forEach { type ->
            val shared = completeRoute(request = type, response = type)
            val target = if (type == NtSub::class.java) {
                SchemaIntrospectorFixtures.defOf(shared, type)
            } else {
                propertySchema(shared, type, "held")
            }
            requiredOf(target).assert().describedAs("${type.simpleName} request+response")
                .containsExactlyInAnyOrder("sku", "street", "zip")
        }
    }

    @Test
    fun `a null unwrapped argument loses the null on JSON round-trip while a non-null argument round-trips`() {
        val subJson = StateJson.mapper.writeValueAsString(NtSub("s", null))
        subJson.assert().isEqualTo("""{"sku":"s"}""")
        readsBack(NtSub("s", null)).assert().isFalse()
        readsBack(NtShown(NtBase("s", null))).assert().isFalse()

        val optJson = StateJson.mapper.writeValueAsString(NtSubOpt("s", null))
        optJson.assert().isEqualTo("""{"sku":"s"}""")
        StateJson.mapper.readValue(optJson, NtSubOpt::class.java).value.assert().isEqualTo(NtOptHome(null, null))

        requireReadBack(NtSubOk("s", NtHome("Main", "100")))
        requireReadBack(NtShownOk(NtBase("s", NtHome("Main", "100"))))
    }

    @Test
    fun `response unwrapping handles nullable Any sibling arguments, prefixes, and still refuses nullable references`() {
        val pair = completeRoute(response = NtPairResponse::class.java)
        val pairHeld = propertySchema(pair, NtPairResponse::class.java, "held")
        declaredOf(pairHeld).assert().containsExactlyInAnyOrder("note", "street", "zip")
        requiredOf(pairHeld).assert().containsExactly("note")

        val arrayArg = completeRoute(response = NtArrayArgResponse::class.java)
        val arrayArgHeld = propertySchema(arrayArg, NtArrayArgResponse::class.java, "held")
        declaredOf(arrayArgHeld).assert().containsExactlyInAnyOrder("note", "street", "zip")
        requiredOf(arrayArgHeld).assert().containsExactly("note")

        val prefixed = completeRoute(response = NtPrefixedResponse::class.java)
        val prefixedHeld = propertySchema(prefixed, NtPrefixedResponse::class.java, "held")
        declaredOf(prefixedHeld).assert().containsExactlyInAnyOrder("sku", "home_street", "home_zip")
        requiredOf(prefixedHeld).assert().containsExactly("sku")

        outcomeOf(NtRefResponse::class.java, ValueClassPayload.RESPONSE).assert().isNotNull()
            .contains("${NtBase::class.java.name}#value")
    }

    @Test
    fun `response optionality holds through nested unwrapped members, supertypes, containers, sealed subtypes, and Java`() {
        val unwrappedInner = completeRoute(response = NtUnwrappedInner::class.java)
        requiredOf(SchemaIntrospectorFixtures.defOf(unwrappedInner, NtUnwrappedInner::class.java))
            .assert().containsExactlyInAnyOrder("id", "sku")

        val unwrappedGeneric = completeRoute(response = NtUnwrappedGenericNullable::class.java)
        requiredOf(SchemaIntrospectorFixtures.defOf(unwrappedGeneric, NtUnwrappedGenericNullable::class.java))
            .assert().containsExactlyInAnyOrder("id", "tag")

        listOf(NtHomePage::class.java, NtDeepHomePage::class.java, JavaNtPassingSub::class.java).forEach { type ->
            val manifest = completeRoute(response = type)
            requiredOf(propertySchema(manifest, type, "held")).assert()
                .describedAs(type.simpleName).containsExactly("sku")
        }

        val nullablePage = completeRoute(response = NtNullablePage::class.java)
        requiredOf(propertySchema(nullablePage, NtNullablePage::class.java, "held")).assert().containsExactly("tag")

        val doubleNull = completeRoute(response = NtPassedDoubleNull::class.java)
        val doubleNullBase = resolved(doubleNull, propertySchema(doubleNull, NtPassedDoubleNull::class.java, "passing"))
        requiredOf(resolved(doubleNull, (doubleNullBase["properties"] as Map<*, *>)["held"] as Map<*, *>))
            .assert().containsExactly("sku")

        val homes = completeRoute(response = NtHomeListHolder::class.java)
        val homesProp = propertySchema(homes, NtHomeListHolder::class.java, "homes")
        requiredOf(resolved(homes, homesProp["items"] as Map<*, *>)).assert().containsExactly("sku")

        val sealed = completeRoute(response = NtSealedResponse::class.java)
        val sealedBranches = (propertySchema(sealed, NtSealedResponse::class.java, "held")["anyOf"] as List<*>)
            .filterIsInstance<Map<*, *>>()
        val branch = sealedBranches.single { "held" in declaredOf(it, sealed) }
        val branchHeld = resolved(sealed, propertyIn(branch, "held", sealed))
        declaredOf(branchHeld).assert().containsExactlyInAnyOrder("sku", "street", "zip")
        requiredOf(branchHeld).assert().containsExactly("sku")

        val star = completeRoute(response = NtStarResponse::class.java)
        val starHeld = propertySchema(star, NtStarResponse::class.java, "held")
        declaredOf(starHeld).assert().containsExactlyInAnyOrder("tag", "street", "zip")
        requiredOf(starHeld).assert().containsExactly("tag")
    }

    @Test
    fun `response optionality isolates distinct bound arguments, covers container holders, and marks value-class items`() {
        val distinct = completeRoute(request = NtOfficeShown::class.java, response = NtShown::class.java)
        requiredOf(propertySchema(distinct, NtShown::class.java, "held")).assert().containsExactly("sku")
        requiredOf(propertySchema(distinct, NtOfficeShown::class.java, "held")).assert()
            .containsExactlyInAnyOrder("sku", "office")

        val javaShared = completeRoute(response = JavaNtPassingSub::class.java, event = NtShownOk::class.java)
        requiredOf(propertySchema(javaShared, JavaNtPassingSub::class.java, "held")).assert()
            .containsExactlyInAnyOrder("sku", "street", "zip")

        listOf(NtListed::class.java, NtArray::class.java).forEach { type ->
            val manifest = completeRoute(response = type)
            val item = resolved(manifest, propertySchema(manifest, type, "all")["items"] as Map<*, *>)
            requiredOf(item).assert().describedAs(type.simpleName).containsExactly("sku")
        }
        val mapped = completeRoute(response = NtMapped::class.java)
        val mappedProp = propertySchema(mapped, NtMapped::class.java, "all")
        requiredOf(resolved(mapped, mappedProp["additionalProperties"] as Map<*, *>)).assert().containsExactly("sku")

        val optional = completeRoute(response = NtOptional::class.java)
        val optionalHeld = unwrapNullable(optional, propertySchema(optional, NtOptional::class.java, "held"))
        requiredOf(optionalHeld).assert().containsExactly("sku")

        val nested = completeRoute(response = NtNested::class.java)
        val box = resolved(nested, propertySchema(nested, NtNested::class.java, "box"))
        requiredOf(resolved(nested, (box["properties"] as Map<*, *>)["content"] as Map<*, *>))
            .assert().containsExactly("sku")

        val passed = completeRoute(response = NtPassed::class.java)
        val passing = resolved(passed, propertySchema(passed, NtPassed::class.java, "passing"))
        requiredOf(resolved(passed, (passing["properties"] as Map<*, *>)["held"] as Map<*, *>))
            .assert().containsExactly("sku")

        val codes = ValueClassPayloads.propertiesOf(NtCodesState::class.java)["codes"] as Map<*, *>
        val items = codes["items"] as Map<*, *>
        (items["type"] as List<*>).assert().containsExactlyInAnyOrder("string", "null")

        val arrayField = NtArray::class.java.getDeclaredField("all")
        val arrayJavaType = StateJson.mapper.typeFactory.constructType(arrayField.genericType)
        SchemaTypes.fromJavaType(arrayJavaType, NtArray::all.returnType).component?.arguments?.singleOrNull()
            ?.nullableValue?.raw.assert().isEqualTo(NtHome::class.java)
        val doubleBox = completeRoute(response = NtDoubleBox::class.java)
        val outer = resolved(doubleBox, propertySchema(doubleBox, NtDoubleBox::class.java, "box"))
        val inner = resolved(doubleBox, (outer["properties"] as Map<*, *>)["content"] as Map<*, *>)
        requiredOf(resolved(doubleBox, (inner["properties"] as Map<*, *>)["content"] as Map<*, *>))
            .assert().containsExactly("sku")
    }

    @Test
    fun `nullable type arguments preserve sensitive marks, validation bounds, defaults, and ignore-type on non-unwrapped classes`() {
        val phoneValue = ValueClassPayloads.propertiesOf(NtPhone::class.java)["value"] as Map<*, *>
        phoneValue["x-wow-sensitive"].assert().isNotNull()
        (phoneValue["type"] as List<*>).assert().containsExactlyInAnyOrder("string", "null")

        val boxManifest = SchemaIntrospector(javaClass.classLoader)
            .complete(SchemaIntrospectorFixtures.stateFragment(NtSensitiveBoxHolder::class.java))
        val boxedValue = propertySchema(boxManifest, NtSensitiveBoxHolder::class.java, "box")
            .let { (it["properties"] as Map<*, *>)["value"] as Map<*, *> }
        boxedValue["x-wow-sensitive"].assert().isNotNull()
        (boxedValue["type"] as List<*>).assert().containsExactlyInAnyOrder("string", "null")

        val outcomeManifest = SchemaIntrospector(javaClass.classLoader)
            .complete(SchemaIntrospectorFixtures.stateFragment(NtSensitiveOutcomeHolder::class.java))
        val outcomeProp = propertySchema(outcomeManifest, NtSensitiveOutcomeHolder::class.java, "outcome")
        (outcomeProp["x-wow-class"] as String).assert().contains("java.lang.String?")
        val okBranch = (outcomeProp["anyOf"] as List<*>).filterIsInstance<Map<*, *>>()
            .single { "value" in declaredOf(it, outcomeManifest) }
        val okValue = propertyIn(okBranch, "value", outcomeManifest)
        okValue["x-wow-sensitive"].assert().isNotNull()
        (okValue["type"] as List<*>).assert().containsExactlyInAnyOrder("string", "null")

        val sizedPhone = ValueClassPayloads.propertiesOf(NtSizedPhone::class.java)["value"] as Map<*, *>
        sizedPhone["maxLength"].assert().isEqualTo(20)
        sizedPhone["default"].assert().isEqualTo("anon")

        val sizedList = ValueClassPayloads.propertiesOf(NtSizedList::class.java)["items"] as Map<*, *>
        sizedList["minItems"].assert().isEqualTo(1)
        sizedList["maxItems"].assert().isEqualTo(5)

        val ignoredManifest = completeRoute(response = NtIgnoredHolder::class.java)
        val ignoredBox = propertySchema(ignoredManifest, NtIgnoredHolder::class.java, "box")
        (ignoredBox["properties"] as Map<*, *>).keys.assert().containsExactly("keep")

        val tags = ValueClassPayloads.propertiesOf(NtTagsHolder::class.java)["tags"] as Map<*, *>
        ((tags["items"] as Map<*, *>)["type"] as List<*>).assert().containsExactlyInAnyOrder("string", "null")
    }

    @Test
    fun `response optionality and nested nullability cover getter functions, bounded wildcards, non-null intersections, and arrays`() {
        val getter = completeRoute(response = NtGetterResponse::class.java)
        val getterHeld = unwrapNullable(getter, propertySchema(getter, NtGetterResponse::class.java, "held"))
        declaredOf(getterHeld).assert().containsExactlyInAnyOrder("sku", "street", "zip")
        requiredOf(getterHeld).assert().containsExactly("sku")

        val scored = completeRoute(response = NtScoredResponse::class.java)
        val scoredHeld = propertySchema(scored, NtScoredResponse::class.java, "held")
        declaredOf(scoredHeld).assert().containsExactlyInAnyOrder("score", "street", "zip")
        requiredOf(scoredHeld).assert().containsExactly("score")

        val nonNull = completeRoute(response = NtNonNullHeldResponse::class.java)
        val outerProp = resolved(nonNull, propertySchema(nonNull, NtNonNullHeldResponse::class.java, "outer"))
        val heldProp = resolved(nonNull, (outerProp["properties"] as Map<*, *>)["held"] as Map<*, *>)
        declaredOf(heldProp).assert().containsExactlyInAnyOrder("tag", "street", "zip")
        requiredOf(heldProp).assert().containsExactly("tag")
        propertyIn(heldProp, "tag", nonNull)["type"].assert().isEqualTo("string")

        val leafManifest = SchemaIntrospector(javaClass.classLoader)
            .complete(SchemaIntrospectorFixtures.stateFragment(NtLeafSuper::class.java))
        val leafBox = unwrapNullable(leafManifest, propertySchema(leafManifest, NtLeafSuper::class.java, "value"))
        val leafContent = (leafBox["properties"] as Map<*, *>)["content"] as Map<*, *>
        (leafContent["type"] as List<*>).assert().containsExactlyInAnyOrder("string", "null")

        val arrayArgManifest = SchemaIntrospector(javaClass.classLoader)
            .complete(SchemaIntrospectorFixtures.stateFragment(NtArrayOfArgHolder::class.java))
        val arrayArgItems = propertySchema(arrayArgManifest, NtArrayOfArgHolder::class.java, "held")
            .let { (it["properties"] as Map<*, *>)["items"] as Map<*, *> }
        ((arrayArgItems["items"] as Map<*, *>)["type"] as List<*>).assert().containsExactlyInAnyOrder("string", "null")

        val selfField = NtSelfHolder::class.java.getDeclaredField("self")
        val selfJavaType = StateJson.mapper.typeFactory.constructType(selfField.genericType)
        SchemaTypes.fromJavaType(selfJavaType, NtSelfHolder::self.returnType).raw.assert().isEqualTo(NtSelf::class.java)

        val nullableHome = SchemaType.nullableOf(SchemaTypes.of(NtHome::class.java))
        SchemaType.nullableOf(nullableHome).assert().isEqualTo(nullableHome)
        KotlinMembers.boundTypeOf(JavaNtPassingSub::class.java, NtPassing::class.java.getDeclaredField("held"))
            .assert().isNotNull()

        val definiteSubProps = ValueClassPayloads.propertiesOf(NtDefiniteValueSub::class.java)
        (definiteSubProps["value"] as Map<*, *>)["type"].assert().isEqualTo("string")
        ((definiteSubProps["items"] as Map<*, *>)["items"] as Map<*, *>)["type"].assert().isEqualTo("string")

        val definiteBoxManifest = SchemaIntrospector(javaClass.classLoader)
            .complete(SchemaIntrospectorFixtures.stateFragment(NtDefiniteValueBoxHolder::class.java))
        val definiteBoxValue = propertySchema(definiteBoxManifest, NtDefiniteValueBoxHolder::class.java, "box")
            .let { (it["properties"] as Map<*, *>)["value"] as Map<*, *> }
        definiteBoxValue["type"].assert().isEqualTo("string")

        val serializableManifest = SchemaIntrospector(javaClass.classLoader)
            .complete(SchemaIntrospectorFixtures.stateFragment(NtAnySerializableHolder::class.java))
        val payloadAlternatives = (
            propertySchema(serializableManifest, NtAnySerializableHolder::class.java, "payload")["anyOf"] as List<*>
            ).filterIsInstance<Map<*, *>>()
        payloadAlternatives.any { "tag" in declaredOf(it, serializableManifest) }.assert().isTrue()
    }

    @Suppress("UNCHECKED_CAST")
    private fun propertyIn(schema: Map<*, *>, name: String, manifest: Manifest): Map<String, Any?> {
        ((schema["properties"] as? Map<*, *>)?.get(name) as? Map<String, Any?>)?.let { return it }
        (schema["allOf"] as? List<*>)?.filterIsInstance<Map<*, *>>()
            ?.forEach { runCatching { return propertyIn(it, name, manifest) } }
        val ref = schema["\$ref"] as? String ?: error("Property '$name' not found in $schema")
        return propertyIn(manifest.defs.getValue(Manifest.schemaKey(ref)) as Map<*, *>, name, manifest)
    }

    @Suppress("UNCHECKED_CAST")
    private fun resolved(manifest: Manifest, schema: Map<*, *>): Map<String, Any?> {
        val ref = schema["\$ref"] as? String ?: return schema as Map<String, Any?>
        return manifest.defs.getValue(Manifest.schemaKey(ref)) as Map<String, Any?>
    }

    private fun unwrapNullable(manifest: Manifest, schema: Map<*, *>): Map<String, Any?> {
        val branches = (schema["anyOf"] as? List<*>)?.filterIsInstance<Map<*, *>>() ?: return resolved(manifest, schema)
        val nonNull = branches.first { it["type"] != "null" }
        return resolved(manifest, nonNull)
    }

    private fun completeRoute(
        request: Class<*>? = null,
        response: Class<*>? = null,
        event: Class<*>? = null,
    ): Manifest {
        val route = ServiceRouteManifest(
            name = "show",
            route = RouteManifest("POST", "/show"),
            request = request?.let { mapOf("\$ref" to schemaRef(it.name)) },
            response = response?.let { mapOf("\$ref" to schemaRef(it.name)) },
        )
        val aggregate = AggregateManifest(
            "plan",
            state = StateManifest(schemaRef(NtHome::class.java.name)),
            events = listOfNotNull(event?.let { EventManifest("Shown", schema = schemaRef(it.name)) }),
        )
        val fragment = Manifest(
            contexts = listOf(ContextManifest("shop", aggregates = listOf(aggregate), routes = listOf(route))),
        )
        return SchemaIntrospector(javaClass.classLoader).complete(fragment)
    }

    @Suppress("UNCHECKED_CAST")
    private fun propertySchema(manifest: Manifest, owner: Class<*>, property: String): Map<String, Any?> {
        val ownerDef = SchemaIntrospectorFixtures.defOf(manifest, owner)
        val prop = (ownerDef["properties"] as Map<String, Map<String, Any?>>).getValue(property)
        val ref = prop["\$ref"] as? String ?: return prop
        return manifest.defs.getValue(Manifest.schemaKey(ref)) as Map<String, Any?>
    }

    private fun declaredOf(schema: Map<*, *>, manifest: Manifest? = null): Set<String> = buildSet {
        (schema["properties"] as? Map<*, *>)?.keys?.forEach { add("$it") }
        (schema["allOf"] as? List<*>)?.filterIsInstance<Map<*, *>>()?.forEach { addAll(declaredOf(it, manifest)) }
        if (manifest != null) {
            (schema["\$ref"] as? String)?.let { ref ->
                addAll(declaredOf(manifest.defs.getValue(Manifest.schemaKey(ref)) as Map<*, *>, manifest))
            }
        }
    }

    private fun requiredOf(schema: Map<*, *>, manifest: Manifest? = null): Set<String> = buildSet {
        (schema["required"] as? List<*>)?.forEach { add("$it") }
        (schema["allOf"] as? List<*>)?.filterIsInstance<Map<*, *>>()?.forEach { addAll(requiredOf(it, manifest)) }
        if (manifest != null) {
            (schema["\$ref"] as? String)?.let { ref ->
                addAll(requiredOf(manifest.defs.getValue(Manifest.schemaKey(ref)) as Map<*, *>, manifest))
            }
        }
    }

    @Test
    fun `two uses of one JVM type in one payload are told apart, whichever is walked first`() {
        assertRefused(NtBoth::class.java, ".maybe")
        assertRefused(NtBothTurned::class.java, ".second")
        stored.forEach { payload ->
            outcomeOf(NtBoth::class.java, payload).assert().isNotNull().doesNotContain(".sure.")
            outcomeOf(NtBothTurned::class.java, payload).assert().isNotNull().doesNotContain(".first.")
        }
    }

    @Test
    fun `the model keeps an object of each use, and what the class itself says of its member (#10549)`() {
        listOf(NtBoth::class.java, NtBothTurned::class.java).forEach { type ->
            WrittenModel.of(type).objects.filter { it.type.rawClass == NtBase::class.java }
                .map { checkNotNull(it.property("value")?.unwrapped) }
                .map { it.takesNull to it.mayHoldNull }.assert().describedAs(type.simpleName)
                .containsExactlyInAnyOrder(false to false, false to true)
        }
    }
}
