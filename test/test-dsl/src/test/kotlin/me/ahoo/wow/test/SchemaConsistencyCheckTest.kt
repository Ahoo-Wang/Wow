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

package me.ahoo.wow.test

import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonValue
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.Dependencies
import me.ahoo.wow.kernel.EventCodec
import me.ahoo.wow.kernel.ModelProvider
import me.ahoo.wow.kernel.aggregate
import me.ahoo.wow.spi.json.StateJson
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.io.ByteArrayInputStream
import java.net.URL
import java.net.URLConnection
import java.net.URLStreamHandler
import java.util.Collections
import java.util.Enumeration
import java.util.Optional
import kotlin.time.Duration.Companion.minutes

/**
 * Verifies #7965 and the `wow-test` schema & redaction consistency check:
 * - Committed states and events are validated against the module's completed Manifest `$defs` schemas, catching
 *   open-class subclasses that rename, hide, add, or reshape properties at runtime.
 * - After redacting `writeOnly` and `x-wow-sensitive` schema paths, no non-blank value of any `@Sensitive` member
 *   (including hidden/`@JsonIgnore` fields copied to other getters, or values inside `Any?`, collections, maps, or
 *   open classes) leaks into the remaining JSON.
 */
class SchemaConsistencyCheckTest {
    // --- Open-class fixtures (#7965) ---

    open class Contact(open val value: String)

    class RenamedEmail(
        @get:JsonProperty("address") override val value: String,
    ) : Contact(value)

    class HiddenContact(
        @get:JsonIgnore override val value: String,
    ) : Contact(value)

    class ExtendedContact(value: String, val ext: String) : Contact(value)

    class ScalarContact(value: String) : Contact(value) {
        @JsonValue
        fun raw(): String = value
    }

    // --- Sensitive & redaction fixtures ---

    @Sensitive(SensitivityLevel.CONFIDENTIAL)
    @Target(AnnotationTarget.CLASS)
    annotation class PiiClass

    @PiiClass
    data class SecretToken(val raw: String)

    interface SensitiveContract {
        val secret: String
    }

    @PiiClass
    interface MarkedSecretInterface : SensitiveContract

    data class InterfaceSecret(override val secret: String) : MarkedSecretInterface

    data class NestedSecret(
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val code: String,
    )

    class HiddenLeakState(val id: String) {
        @field:JsonIgnore
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
        var ssn: String = ""

        @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
        var propMarked: String = ""

        @get:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val computedSecret: String
            get() = if (exposeComputed) "COMPUTED-SECRET-77" else ""

        var exposeComputed: Boolean = false
        var contact: Contact? = null
        var payload: Any? = null
        var safeSecret: String? = null
        var leakedCopy: String? = null
        var tags: Map<String, String> = emptyMap()
        var items: List<Any?> = emptyList()
        var boxedArray: Array<Any?> = emptyArray()
        var optionalSecret: Optional<NestedSecret> = Optional.empty()
    }

    class CyclicNode(
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val secret: String,
    ) {
        @JsonIgnore
        var self: CyclicNode? = null
    }

    // --- Commands & Events ---

    data class SetContact(val contact: Contact)
    data class ContactSet(val contact: Contact)

    data class SetLeak(
        val ssn: String = "",
        val copy: String? = null,
        val safeSecret: String? = null,
        val payload: Any? = null,
        val tags: Map<String, String> = emptyMap(),
        val items: List<Any?> = emptyList(),
        val exposeComputed: Boolean = false,
        val propMarked: String = "",
    )

    data class LeakApplied(
        val ssn: String = "",
        val copy: String? = null,
        val safeSecret: String? = null,
        val payload: Any? = null,
        val tags: Map<String, String> = emptyMap(),
        val items: List<Any?> = emptyList(),
        val exposeComputed: Boolean = false,
        val propMarked: String = "",
    )

    data class ScheduleBadContact(val address: String)
    data class ApplyRenamedContact(val address: String)
    data class BadContactScheduled(val address: String)
    data class RenamedContactApplied(val address: String)

    data class EmitBadEventOnly(val contact: Contact)
    data class BadEventOnly(val contact: Contact)

    data class EmitHiddenEvent(val secret: String)
    class HiddenFieldEvent(
        @field:JsonIgnore
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL)
        val hidden: String = "",
        val leaked: String = hidden,
    )

    private val aggregateType = AggregateType("crm", "profile")

    private val profileModel: AggregateModel<HiddenLeakState> = aggregate("crm", "profile") {
        initial { ref -> HiddenLeakState(ref.id) }
        decide<SetContact>(Creation.ALLOWED) { _, body -> Decision.events(ContactSet(body.contact)) }
        decide<SetLeak>(Creation.ALLOWED) { _, body ->
            Decision.events(
                LeakApplied(
                    body.ssn,
                    body.copy,
                    body.safeSecret,
                    body.payload,
                    body.tags,
                    body.items,
                    body.exposeComputed,
                    body.propMarked,
                ),
            )
        }
        decide<ScheduleBadContact>(Creation.ALLOWED) { _, body ->
            schedule("delayed", ScheduleRule.after(5.minutes), ApplyRenamedContact(body.address))
            Decision.events(BadContactScheduled(body.address))
        }
        decide<ApplyRenamedContact>(Creation.ALLOWED) { _, body ->
            Decision.events(RenamedContactApplied(body.address))
        }
        decide<EmitBadEventOnly>(Creation.ALLOWED) { _, body -> Decision.events(BadEventOnly(body.contact)) }
        decide<EmitHiddenEvent>(Creation.ALLOWED) { _, body -> Decision.events(HiddenFieldEvent(body.secret)) }
        evolve<ContactSet> { contact = it.contact }
        evolve<LeakApplied> {
            ssn = it.ssn
            leakedCopy = it.copy
            safeSecret = it.safeSecret
            payload = it.payload
            tags = it.tags
            items = it.items
            exposeComputed = it.exposeComputed
            propMarked = it.propMarked
        }
        evolve<BadContactScheduled> { }
        evolve<RenamedContactApplied> { contact = RenamedEmail(it.address) }
        evolve<BadEventOnly> { }
        evolve<HiddenFieldEvent> { }
    }

    private val mapper = JsonMapper.builder().build()

    private val profileManifest: JsonNode = mapper.readTree(
        """
        {
          "format": 1,
          "contexts": [
            {
              "name": "crm",
              "aggregates": [
                {
                  "name": "profile",
                  "state": { "schema": "#/${'$'}defs/ProfileState" },
                  "events": [
                    { "name": "ContactSet", "aliases": ["ContactUpdated"], "schema": "#/${'$'}defs/ContactSet" },
                    { "name": "LeakApplied", "schema": "#/${'$'}defs/LeakApplied" },
                    { "name": "BadEventOnly", "schema": "#/${'$'}defs/ContactSet" },
                    { "name": "HiddenFieldEvent", "schema": "#/${'$'}defs/HiddenFieldEvent" }
                  ]
                }
              ]
            }
          ],
          "${'$'}defs": {
            "Contact": {
              "type": "object",
              "properties": { "value": { "type": "string" } },
              "required": ["value"],
              "x-wow-class": "${Contact::class.java.name}"
            },
            "ProfileState": {
              "type": "object",
              "properties": {
                "id": { "type": "string" },
                "propMarked": { "type": "string", "x-wow-sensitive": { "level": "confidential" } },
                "computedSecret": { "type": "string" },
                "exposeComputed": { "type": "boolean" },
                "contact": { "anyOf": [{ "type": "null" }, { "${'$'}ref": "#/${'$'}defs/Contact" }] },
                "payload": {},
                "safeSecret": { "type": ["string", "null"], "x-wow-sensitive": { "level": "confidential" } },
                "leakedCopy": { "type": ["string", "null"] },
                "tags": { "type": "object", "additionalProperties": { "type": "string" } },
                "items": { "type": "array", "items": {} },
                "boxedArray": { "type": "array", "items": {} },
                "optionalSecret": { "anyOf": [{ "type": "null" }, { "type": "object", "properties": { "code": { "type": "string", "x-wow-sensitive": { "level": "confidential" } } } }] }
              },
              "required": ["id"],
              "x-wow-class": "${HiddenLeakState::class.java.name}"
            },
            "ContactSet": {
              "type": "object",
              "properties": { "contact": { "${'$'}ref": "#/${'$'}defs/Contact" } },
              "required": ["contact"],
              "x-wow-class": "${ContactSet::class.java.name}"
            },
            "LeakApplied": {
              "type": "object",
              "properties": {
                "ssn": { "type": "string", "x-wow-sensitive": { "level": "confidential" } },
                "copy": { "type": ["string", "null"] },
                "safeSecret": { "type": ["string", "null"], "x-wow-sensitive": { "level": "confidential" } },
                "payload": {},
                "tags": { "type": "object", "additionalProperties": { "type": "string" } },
                "items": { "type": "array", "items": {} },
                "exposeComputed": { "type": "boolean" },
                "propMarked": { "type": "string", "x-wow-sensitive": { "level": "confidential" } }
              },
              "required": ["ssn"],
              "x-wow-class": "${LeakApplied::class.java.name}"
            },
            "HiddenFieldEvent": {
              "type": "object",
              "properties": { "leaked": { "type": "string" } },
              "required": ["leaked"],
              "x-wow-class": "${HiddenFieldEvent::class.java.name}"
            }
          }
        }
        """.trimIndent(),
    )

    private fun specWithSchemas(block: AggregateSpec<HiddenLeakState>.() -> Unit) {
        aggregateSpec(profileModel) {
            schemas = ClassPathSchemas.of(profileManifest)
            block()
        }
    }

    @Test
    fun `open-class base value passes while subclasses renaming, hiding, adding, or reshaping fail (#7965)`() {
        // Plain base Contact passes both event and state checks, including across forks and expectEvents.
        specWithSchemas {
            whenCommand(SetContact(Contact("alice@example.com"))) {
                expectEvents(ContactSet(Contact("alice@example.com")))
                expectState { contact?.value.assert().isEqualTo("alice@example.com") }
            }
            fork("renamed-email") {
                assertThrownBy<AssertionError> {
                    whenCommand(SetContact(RenamedEmail("bob@example.com"))) {
                        expectEventTypes(ContactSet::class)
                    }
                }.hasMessageContaining(
                    "In fork \"renamed-email\"",
                    "$.contact.address: undeclared property",
                    "$.contact.value: missing required property",
                )
            }
        }

        // Subclass hiding inherited required property fails.
        assertThrownBy<AssertionError> {
            specWithSchemas {
                whenCommand(SetContact(HiddenContact("hidden"))) { expectEventTypes(ContactSet::class) }
            }
        }.hasMessageContaining("$.contact.value: missing required property")

        // Subclass adding undeclared property fails.
        assertThrownBy<AssertionError> {
            specWithSchemas {
                whenCommand(SetContact(ExtendedContact("ok", "x123"))) { expectEventTypes(ContactSet::class) }
            }
        }.hasMessageContaining("$.contact.ext: undeclared property")

        // Subclass reshaping object into scalar via @JsonValue fails.
        assertThrownBy<AssertionError> {
            specWithSchemas {
                whenCommand(SetContact(ScalarContact("ok"))) { expectEventTypes(ContactSet::class) }
            }
        }.hasMessageContaining("$.contact: expected object, was string")

        // Committed event violating schema while state remains valid reports the event name.
        assertThrownBy<AssertionError> {
            specWithSchemas {
                whenCommand(EmitBadEventOnly(RenamedEmail("evt@example.com"))) {
                    expectEventTypes(BadEventOnly::class)
                }
            }
        }.hasMessageContaining(
            "Committed event crm.profile.BadEventOnly disagrees with its Manifest schema:",
            "$.contact.address: undeclared property",
        )
    }

    @Test
    fun `scheduled command fired by advanceTime is also checked against Manifest schemas`() {
        specWithSchemas {
            // BadContactScheduled is absent from eventSchemas -> skipped cleanly when scheduling.
            whenCommand(ScheduleBadContact("due@example.com")) {
                expectEventTypes(BadContactScheduled::class)
            }
            assertThrownBy<AssertionError> {
                advanceTime(5.minutes) { expectEventTypes(RenamedContactApplied::class) }
            }.hasMessageContaining("$.contact.address: undeclared property")
        }
    }

    @Test
    fun `properly masked sensitive values pass while hidden getter leaks and Any or map key leaks fail`() {
        // Properly marked sensitive field and blank values pass.
        specWithSchemas {
            whenCommand(SetLeak(ssn = "   ", safeSecret = "CANARY-SAFE-01", propMarked = "CANARY-PROP-02")) {
                expectEventTypes(LeakApplied::class)
            }
        }

        // Hidden @JsonIgnore @Sensitive field copied to an unmasked getter fails without printing the secret.
        val hiddenFailure = assertThrownBy<AssertionError> {
            specWithSchemas {
                whenCommand(SetLeak(ssn = "CANARY-SSN-999", copy = "masked:CANARY-SSN-999")) {
                    expectEventTypes(LeakApplied::class)
                }
            }
        }
        hiddenFailure.hasMessageContaining("$.leakedCopy: sensitive value from HiddenLeakState.ssn leaked")
        hiddenFailure.message().doesNotContain("CANARY-SSN-999")

        // Computed @get:Sensitive getter whose schema lacks x-wow-sensitive fails.
        assertThrownBy<AssertionError> {
            specWithSchemas {
                whenCommand(SetLeak(exposeComputed = true)) { expectEventTypes(LeakApplied::class) }
            }
        }.hasMessageContaining("$.computedSecret: sensitive value from HiddenLeakState.computedSecret leaked")

        // Any? holding a @Sensitive object or meta-annotated @Sensitive class or interface fails.
        assertThrownBy<AssertionError> {
            specWithSchemas {
                whenCommand(SetLeak(payload = SecretToken("CANARY-TOK-42"))) { expectEventTypes(LeakApplied::class) }
            }
        }.hasMessageContaining("$.payload.raw: sensitive value from HiddenLeakState.payload.raw leaked")

        assertThrownBy<AssertionError> {
            specWithSchemas {
                whenCommand(SetLeak(payload = InterfaceSecret("CANARY-IFACE-7"))) {
                    expectEventTypes(LeakApplied::class)
                }
            }
        }.hasMessageContaining("$.payload.secret: sensitive value from HiddenLeakState.payload.secret leaked")

        // Sensitive value inside a List and leaked as a Map key fails.
        assertThrownBy<AssertionError> {
            specWithSchemas {
                whenCommand(SetLeak(items = listOf(NestedSecret("CANARY-LIST-8")))) {
                    expectEventTypes(LeakApplied::class)
                }
            }
        }.hasMessageContaining("$.items[0].code: sensitive value from HiddenLeakState.items[0].code leaked")

        assertThrownBy<AssertionError> {
            specWithSchemas {
                whenCommand(SetLeak(ssn = "CANARY-KEY-9", tags = mapOf("k-CANARY-KEY-9" to "v"))) {
                    expectEventTypes(LeakApplied::class)
                }
            }
        }.hasMessageContaining("$.tags.k-CANARY-KEY-9: sensitive value from HiddenLeakState.ssn leaked as object key")
    }

    @Test
    fun `a short sensitive value is found only as a whole value or key, a long one inside text too (#9865)`() {
        // A gender beside a name that holds its letter: nothing leaked.
        specWithSchemas {
            whenCommand(SetLeak(ssn = "F", copy = "Fred")) { expectEventTypes(LeakApplied::class) }
        }
        // The same short value copied whole, as a value or as a key, still leaks.
        assertThrownBy<AssertionError> {
            specWithSchemas {
                whenCommand(SetLeak(ssn = "4321", copy = "4321")) { expectEventTypes(LeakApplied::class) }
            }
        }.hasMessageContaining("$.leakedCopy: sensitive value from HiddenLeakState.ssn leaked")
        assertThrownBy<AssertionError> {
            specWithSchemas {
                whenCommand(SetLeak(ssn = "4321", tags = mapOf("4321" to "v"))) { expectEventTypes(LeakApplied::class) }
            }
        }.hasMessageContaining("$.tags.4321: sensitive value from HiddenLeakState.ssn leaked as object key")
    }

    @Test
    fun `live expected event in expectEvents catches hidden JsonIgnore Sensitive field leak`() {
        assertThrownBy<AssertionError> {
            specWithSchemas {
                whenCommand(EmitHiddenEvent("CANARY-EVT-55")) {
                    expectEvents(HiddenFieldEvent("CANARY-EVT-55"))
                }
            }
        }.hasMessageContaining("Event crm.profile.HiddenFieldEvent disagrees with its Manifest schema", "$.leaked")
    }

    @Test
    fun `sensitive walk handles arrays, Optionals, primitives, enums, and cyclic object graphs safely`() {
        val cycle = CyclicNode("CANARY-CYCLE-1").apply { self = this }
        val state = HiddenLeakState("s-1").apply {
            payload = cycle
            boxedArray = arrayOf(NestedSecret("CANARY-ARR-2"), 42, true, SensitivityLevel.CONFIDENTIAL)
            optionalSecret = Optional.of(NestedSecret("CANARY-OPT-3"))
        }
        val schemas = ClassPathSchemas.of(profileManifest).forAggregate(aggregateType)!!
        val check = SchemaConsistencyCheck(profileModel, EventCodec(), schemas)
        val method = SchemaConsistencyCheck::class.java
            .getDeclaredMethod("collectSensitives", Any::class.java)
            .apply { isAccessible = true }
        val leaves = method.invoke(check, state) as List<*>
        leaves.size.assert().isEqualTo(3)
    }

    class CyclicState(val id: String) {
        @JsonIgnore
        var self: CyclicState? = null

        @JsonIgnore
        val list: MutableList<Any?> = mutableListOf()

        @JsonIgnore
        val map: MutableMap<String, Any?> = LinkedHashMap()
        val createdAt: java.time.Instant = java.time.Instant.EPOCH
        val empty: String? = null
        val isActive: Boolean = true
        var note: String = ""

        @get:Sensitive(SensitivityLevel.CONFIDENTIAL)
        @get:JsonIgnore
        val isSecretTag: String get() = "CYCLIC-TAG-$id"

        @JsonIgnore
        fun getBroken(): String = error("broken getter")

        fun get(): String = id
        fun `is`(): Boolean = isActive
        fun ping() = Unit

        companion object {
            const val STATIC_TAG = "ignore-static"
        }
    }

    data class SetNote(val note: String)
    data class RejectMe(val reason: String)
    data class NoteSet(val note: String)
    data class UnlistedEvent(val note: String)

    private val cyclicModel: AggregateModel<CyclicState> = aggregate("crm", "cyclic") {
        initial { ref ->
            CyclicState(ref.id).apply {
                self = this
                list.add(list)
                map["self"] = map
            }
        }
        decide<SetNote>(Creation.ALLOWED) { _, body ->
            Decision.events(NoteSet(body.note), UnlistedEvent(body.note))
        }
        decide<RejectMe>(Creation.ALLOWED) { _, body -> Decision.reject("BAD", body.reason) }
        evolve<NoteSet> { note = it.note }
        evolve<UnlistedEvent> { }
    }

    @Test
    fun `SchemaConsistencyCheck catches is-getter leaks across cyclic object graphs`() {
        val leakManifest = mapper.readTree(
            """
            {
              "${'$'}defs": {
                "State": { "type": "object", "additionalProperties": true },
                "Evt": { "type": "object", "properties": { "note": { "type": "string" } }, "required": ["note"] }
              },
              "contexts": [
                {
                  "name": "crm",
                  "aggregates": [
                    {
                      "name": "cyclic",
                      "state": { "schema": "#/${'$'}defs/State" },
                      "events": [
                        { "name": "NoteSet", "schema": "#/${'$'}defs/Evt" }
                      ]
                    }
                  ]
                }
              ]
            }
            """.trimIndent(),
        )
        assertThrownBy<AssertionError> {
            aggregateSpec(cyclicModel, id = "77") {
                schemas = ClassPathSchemas.of(leakManifest)
                whenCommand(SetNote("CYCLIC-TAG-77")) {
                    expectEvents(NoteSet("CYCLIC-TAG-77"), UnlistedEvent("CYCLIC-TAG-77"))
                }
            }
        }.message()
            .contains("sensitive value from CyclicState.isSecretTag leaked")
            .doesNotContain("CYCLIC-TAG-77")
    }

    @Test
    fun `SchemaConsistencyCheck skips dangling refs, missing state schemas, unlisted events, and rejected outcomes`() {
        val sparseManifest = mapper.readTree(
            """
            {
              "${'$'}defs": { "Other": { "type": "object" } },
              "contexts": [
                {
                  "name": "crm",
                  "aggregates": [
                    {
                      "name": "cyclic",
                      "state": { "schema": "#/${'$'}defs/MissingState" },
                      "events": [
                        { "name": "NoteSet", "schema": "#/${'$'}defs/MissingEvt" }
                      ]
                    }
                  ]
                }
              ]
            }
            """.trimIndent(),
        )
        aggregateSpec(cyclicModel) {
            schemas = ClassPathSchemas.of(sparseManifest)
            whenCommand(RejectMe("nope")) { expectRejected("BAD") }
            whenCommand(SetNote("safe")) {
                expectEvents(NoteSet("safe"), UnlistedEvent("safe"))
            }
        }

        val noStateManifest = mapper.readTree(
            """
            {
              "${'$'}defs": { "Other": { "type": "object" } },
              "contexts": [{ "name": "crm", "aggregates": [{ "name": "cyclic" }] }]
            }
            """.trimIndent(),
        )
        aggregateSpec(cyclicModel) {
            schemas = ClassPathSchemas.of(noStateManifest)
            whenCommand(SetNote("safe")) {
                expectEvents(NoteSet("safe"), UnlistedEvent("safe"))
            }
        }
    }

    @Test
    fun `ClassPathSchemas tolerates malformed fragments and missing fields`() {
        val malformed = listOf(
            """{"${'$'}defs":{}}""",
            """{"${'$'}defs":"not-obj"}""",
            """{"${'$'}defs":{"A":{}},"contexts":"not-array"}""",
            """{"${'$'}defs":{"A":{}},"contexts":[{"name":123},{"name":"c","aggregates":"bad"},{"name":"c","aggregates":[{"name":1},{"name":"ok","events":[{"name":"no-schema"},{"schema":"#/${'$'}defs/A","aliases":[123,"al"]}]}]}]}""",
        ).map(mapper::readTree)
        val parsed = ClassPathSchemas.of(*malformed.toTypedArray())
        val agg = parsed.forAggregate(AggregateType("c", "ok"))
        agg.assert().isNotNull()
        agg!!.stateSchema.assert().isNull()
        agg.eventSchemas["c.ok.al"].assert().isEqualTo("#/\$defs/A")
    }

    @Test
    fun `ClassPathSchemas loads completed fragments from ModelProvider on a ClassLoader and skips incomplete ones`() {
        val manifestJson = StateJson.mapper.writeValueAsString(profileManifest)
        val validUrl = memoryUrl("META-INF/wow/manifest/valid.json", manifestJson)
        val emptyDefsUrl = memoryUrl(
            "META-INF/wow/manifest/raw.json",
            """{"format":1,"contexts":[{"name":"raw","aggregates":[{"name":"a"}]}]}""",
        )
        val brokenUrl = memoryUrl("META-INF/wow/manifest/broken.json", "{not-json")
        val serviceEntry = "${FakeValidProvider::class.java.name}\n${FakeRawProvider::class.java.name}\n" +
            "${FakeBrokenProvider::class.java.name}\n"
        val serviceUrl = memoryUrl("META-INF/services/${ModelProvider::class.java.name}", serviceEntry)
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun getResources(name: String): Enumeration<URL> = when (name) {
                "META-INF/services/${ModelProvider::class.java.name}" -> Collections.enumeration(listOf(serviceUrl))
                else -> super.getResources(name)
            }

            override fun getResource(name: String): URL? = when (name) {
                "META-INF/wow/manifest/valid.json" -> validUrl
                "META-INF/wow/manifest/raw.json" -> emptyDefsUrl
                "META-INF/wow/manifest/broken.json" -> brokenUrl
                else -> super.getResource(name)
            }
        }

        val loaded = ClassPathSchemas.of(loader)
        val profile = loaded.forAggregate(aggregateType)
        profile.assert().isNotNull()
        profile!!.stateSchema.assert().isEqualTo("#/\$defs/ProfileState")
        profile.eventSchemas["ContactSet"].assert().isEqualTo("#/\$defs/ContactSet")
        profile.eventSchemas["ContactUpdated"].assert().isEqualTo("#/\$defs/ContactSet")
        profile.definition("#/\$defs/ProfileState").assert().isNotNull()
        profile.definition("invalid-ref").assert().isNull()
        loaded.forAggregate(AggregateType("raw", "a")).assert().isNull()
    }

    private fun memoryUrl(path: String, content: String): URL = URL.of(
        java.net.URI("memory", path, null),
        object : URLStreamHandler() {
            override fun openConnection(u: URL): URLConnection = object : URLConnection(u) {
                override fun connect() = Unit
                override fun getInputStream() = ByteArrayInputStream(content.toByteArray())
            }
        },
    )

    class FakeValidProvider : ModelProvider {
        override val binding: Int = ModelProvider.BINDING
        override val context: String = "crm"
        override val fragment: String = "META-INF/wow/manifest/valid.json"
        override fun models(dependencies: Dependencies): List<AggregateModel<*>> = emptyList()
    }

    class FakeRawProvider : ModelProvider {
        override val binding: Int = ModelProvider.BINDING
        override val context: String = "raw"
        override val fragment: String = "META-INF/wow/manifest/raw.json"
        override fun models(dependencies: Dependencies): List<AggregateModel<*>> = emptyList()
    }

    class FakeBrokenProvider : ModelProvider {
        override val binding: Int = ModelProvider.BINDING
        override val context: String = "broken"
        override val fragment: String = "META-INF/wow/manifest/broken.json"
        override fun models(dependencies: Dependencies): List<AggregateModel<*>> = emptyList()
    }
}
