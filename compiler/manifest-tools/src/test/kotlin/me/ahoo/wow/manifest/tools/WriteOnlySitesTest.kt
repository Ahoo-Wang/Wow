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
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.CommandManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.EventManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.manifest.tools.JavaWriteOnlySites.DeclaringCreator
import me.ahoo.wow.manifest.tools.JavaWriteOnlySites.InterfaceGetter
import me.ahoo.wow.manifest.tools.JavaWriteOnlySites.OnCreator
import me.ahoo.wow.manifest.tools.JavaWriteOnlySites.OnFactory
import me.ahoo.wow.manifest.tools.JavaWriteOnlySites.OnField
import me.ahoo.wow.manifest.tools.JavaWriteOnlySites.OnGetter
import me.ahoo.wow.manifest.tools.JavaWriteOnlySites.OnOverridingSetter
import me.ahoo.wow.manifest.tools.JavaWriteOnlySites.OnSetter
import me.ahoo.wow.manifest.tools.JavaWriteOnlySites.OwnCreator
import me.ahoo.wow.manifest.tools.JavaWriteOnlySites.Placed
import me.ahoo.wow.manifest.tools.JavaWriteOnlySites.Plain
import me.ahoo.wow.manifest.tools.JavaWriteOnlySites.ReadWriteGetter
import me.ahoo.wow.manifest.tools.JavaWriteOnlySites.SetterOnly
import me.ahoo.wow.manifest.tools.JavaWriteOnlySites.SuperclassGetter
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.defOf
import me.ahoo.wow.manifest.tools.WriteOnlySitesTest.Json.BOTH
import me.ahoo.wow.manifest.tools.WriteOnlySitesTest.Json.NEITHER
import me.ahoo.wow.manifest.tools.WriteOnlySitesTest.Json.READS
import me.ahoo.wow.manifest.tools.WriteOnlySitesTest.Json.WRITES
import me.ahoo.wow.manifest.tools.probe.UnheldStateMembers
import me.ahoo.wow.manifest.tools.probe.UnwrittenReads
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.WriteOnlyMarks
import me.ahoo.wow.spi.json.CommandBodyJson
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import tools.jackson.databind.JsonNode
import java.lang.reflect.Field
import java.lang.reflect.Modifier

/**
 * A property's schema is `writeOnly` exactly when Wow's JSON reads it from a body and writes none of it (#7835), as a
 * state, an event and a command, Kotlin and Java, wherever its `@JsonProperty(access = …)` stands: the field, the
 * getter, the setter, the constructor's parameter, with each target and with none; a bundle, before and after a rename;
 * an interface's or a superclass's getter it overrides; a superclass's field, inherited or declared anew; an inherited
 * property marked on the class's own creator and on the declaring class's; `READ_ONLY`, `READ_WRITE` and `AUTO` beside
 * `WRITE_ONLY`. What Wow's JSON does is run, not read from the marks: a body holding the PIN is read into the class,
 * and the object written back, by Wow's JSON and by the writer of a command's body ([CommandBodyJson]).
 *
 * An event or a state that reads a value Wow's JSON leaves out, whatever default its class gives it (#9143), and a command
 * that reads one the body a node writes leaves out, stop the generation ([UnwrittenReads]): those rows are refused,
 * naming the PIN. So does a write-only mark Wow's JSON
 * does not take, of a PIN it writes ([WriteOnlyMarks]), as a state, an event and a command alike.
 */
class WriteOnlySitesTest {
    @ParameterizedTest(name = "{0}, as {1}")
    @MethodSource("rows")
    fun `the schema marks write-only what Wow's JSON reads and does not write`(site: Site, payload: Payload) {
        val instance = WowJson.mapper.readValue(BODY, site.type)
        val pin = pinOf(site.type)
        (pin.get(instance) == PIN).assert().describedAs("$site: read").isEqualTo(site.read)
        pin.set(instance, PIN)
        WowJson.mapper.valueToTree<JsonNode>(instance).holdsPin().assert().describedAs("$site: written")
            .isEqualTo(site.written)
        CommandBodyJson.tree(instance).holdsPin().assert().describedAs("$site: carried").isEqualTo(site.carried)
        val unwritten = when (payload) {
            Payload.STATE, Payload.EVENT -> site.lostByWowJson
            Payload.COMMAND -> site.read && !site.carried
        }
        when {
            payload == Payload.STATE && site.unheld -> assertThrownBy<IllegalStateException> {
                writeOnly(site.type, payload)
            }.hasMessageContaining("States whose classes hold a value a sourcing function can assign")
                .hasMessageContaining("${site.type.name}#pin")
            payload == Payload.EVENT && site.unheldEvent -> assertThrownBy<IllegalStateException> {
                writeOnly(site.type, payload)
            }.hasMessageContaining(
                "Events whose classes hold a value given at construction or assigned after it that Wow's JSON " +
                    "does not write and read back"
            ).hasMessageContaining("${site.type.name}#pin")
            unwritten -> assertThrownBy<IllegalStateException> { writeOnly(site.type, payload) }
                .hasMessageContaining("${payload.label} whose classes read a value")
                .hasMessageContaining("(${site.type.name}): pin")
            site.untaken -> assertThrownBy<IllegalStateException> { writeOnly(site.type, payload) }
                .hasMessageContaining("Write-only marks Wow's JSON does not take:")
                .hasMessageContaining("${site.type.name}.pin, marked WRITE_ONLY on ${site.markedOn}")
            !site.read && !site.written -> writeOnly(site.type, payload).assert().describedAs("$site: omitted").isNull()
            else -> writeOnly(site.type, payload).assert().describedAs("$site: writeOnly")
                .isEqualTo(site.read && !site.written)
        }
    }

    /**
     * A class whose PIN's mark stands at a site: whether Wow's JSON reads it and writes it, whether the body a node
     * writes of a command carries it, whether an event or a state of the class is refused for reading what
     * Wow's JSON does not write ([UnwrittenReads]), whether a write-only mark Wow's JSON does not take refuses it
     * ([WriteOnlyMarks]), and whether a state of the class is refused for a `var` Wow's JSON does not read back, which
     * no snapshot holds ([UnheldStateMembers], #9181).
     */
    class Site(
        private val name: String,
        val type: Class<*>,
        json: Json,
        val carried: Boolean = json.read,
        val lostByWowJson: Boolean = json == READS,
        val untaken: Boolean = false,
        val markedOn: String = "",
        val unheld: Boolean = false,
    ) {
        val read: Boolean = json.read
        val written: Boolean = json.written

        // An event refuses one Wow's JSON does not read back, written or not (#9188, #9839).
        val unheldEvent: Boolean = unheld && !read

        override fun toString(): String = name
    }

    /** What Wow's JSON does with the PIN: reads it from a body, writes it, both or neither. */
    enum class Json(val read: Boolean, val written: Boolean) {
        BOTH(true, true),
        READS(true, false),
        WRITES(false, true),
        NEITHER(false, false),
    }

    /** A payload kind the class is described as, and how a refusal names it. */
    enum class Payload(val label: String) { STATE("States"), EVENT("Events"), COMMAND("Commands") }

    /** The `writeOnly` of the PIN in [type]'s schema, as [payload]; null when the schema describes no PIN. */
    private fun writeOnly(type: Class<*>, payload: Payload): Boolean? {
        val state = if (payload == Payload.STATE) type else ExtraPlain::class.java
        val schema = schemaRef(type.name)
        val aggregate = AggregateManifest(
            "plan",
            state = StateManifest(schemaRef(state.name)),
            events = listOfNotNull(EventManifest("Noted", schema = schema).takeIf { payload == Payload.EVENT }),
            commands = listOfNotNull(CommandManifest("Note", schema = schema).takeIf { payload == Payload.COMMAND }),
        )
        val fragment = Manifest(contexts = listOf(ContextManifest("shop", aggregates = listOf(aggregate))))
        val completed = SchemaIntrospector(javaClass.classLoader).complete(fragment)
        val properties = defOf(completed, type)["properties"] as Map<*, *>
        val pin = (properties["pin"] ?: properties["pinCode"]) as Map<*, *>? ?: return null
        return pin["writeOnly"] == true
    }

    /** The field the PIN's getter reads: the nearest declared along [type]'s superclasses. */
    private fun pinOf(type: Class<*>): Field = generateSequence(type) { it.superclass }
        .flatMap { it.declaredFields.asSequence() }
        .first { it.name == "pin" && !Modifier.isStatic(it.modifiers) }
        .apply { isAccessible = true }

    private fun JsonNode.holdsPin(): Boolean = has("pin") || has("pinCode")

    companion object {
        private const val PIN = "p"
        private const val BODY = """{"sku":"s","pin":"$PIN","pinCode":"$PIN"}"""
        private const val KOTLIN = "Kotlin,"
        private const val JAVA = "Java,"

        /** A site whose PIN Wow's JSON reads and writes, refused for a write-only mark Wow's JSON does not take. */
        private fun untaken(name: String, type: Class<*>, on: (Class<*>) -> String, carried: Boolean = true) =
            Site(name, type, BOTH, carried, untaken = true, markedOn = on(type))

        /** Where the refusal says the mark of the PIN of [type] stands, on its field. */
        private fun field(type: Class<*>) = "the field ${type.name}.pin"

        /** Where the refusal says the mark of the PIN of [type] stands, on its setter or one it overrides. */
        private fun setter(type: Class<*>) = "the method ${type.name}.setPin or one it overrides"

        /** Where the refusal says the mark stands, on the parameter [index] of the class's constructor. */
        private fun parameter(index: Int): (Class<*>) -> String =
            { "the parameter $index of the constructor of ${it.name}" }

        /** Where the refusal says the mark stands, on the first parameter of the constructor of [supertype]. */
        private fun placed(supertype: Class<*>): (Class<*>) -> String =
            { "${parameter(0)(supertype)}, where ${supertype.name} reads it" }

        private val SITES: List<Site> = listOf(
            Site("$KOTLIN no mark", PlainPin::class.java, BOTH),
            Site("$KOTLIN the field", FieldPin::class.java, READS),
            Site("$KOTLIN the getter", GetterPin::class.java, READS),
            Site("$KOTLIN the getter of a val", GetterValPin::class.java, READS),
            Site("$KOTLIN the setter", SetterPin::class.java, READS),
            Site("$KOTLIN the constructor's parameter", ParamPin::class.java, READS),
            Site("$KOTLIN a constructor's property, no target", UntargetedParamPin::class.java, READS),
            Site("$KOTLIN a class body's property, no target", UntargetedBodyPin::class.java, READS),
            Site("$KOTLIN a bundle on the field", BundledPin::class.java, READS),
            Site("$KOTLIN a bundle of a bundle on the field", DeepBundledPin::class.java, READS),
            Site("$KOTLIN a rename, then a write-only bundle", RenameBeforeBundlePin::class.java, READS),
            Site("$KOTLIN a write-only bundle, then a rename", BundleBeforeRenamePin::class.java, BOTH),
            // The getter and the setter named apart: written as `pinCode`, read as `pin`, so an event of it reads back
            // no value of it, and is refused.
            Site("$KOTLIN split names", SplitNamesPin::class.java, BOTH, carried = false, lostByWowJson = true),
            Site("$KOTLIN an interface's getter it overrides", InterfaceGetterPin::class.java, READS),
            Site("$KOTLIN an abstract class's getter it overrides", SuperclassGetterPin::class.java, READS),
            Site("$KOTLIN a superclass's field it inherits", InheritedFieldPin::class.java, READS),
            untaken("$KOTLIN a superclass's field it declares anew", RedeclaredFieldPin::class.java, {
                "${field(PinShelf::class.java)}, where ${PinShelf::class.java.name} reads it and writes none of it"
            }),
            untaken("$KOTLIN a READ_WRITE superclass's field declared anew", RedeclaredMixedPin::class.java, {
                field(MixedShelf::class.java)
            }),
            untaken("$KOTLIN a superclass's PIN neither read nor written", ReadWriteOverNeitherPin::class.java, {
                "the method ${NeitherShelf::class.java.name}.getPin or one it overrides"
            }),
            Site("$KOTLIN inherited, its own constructor's parameter", OwnCreatorPin::class.java, READS),
            untaken(
                "$KOTLIN inherited, the declaring class's parameter",
                DeclaringCreatorPin::class.java,
                placed(PinPlaced::class.java),
            ),
            untaken(
                "$KOTLIN a generic superclass's parameter",
                GenericDeclaringCreatorPin::class.java,
                placed(PlacedValue::class.java),
            ),
            untaken("$KOTLIN getter READ_WRITE, field WRITE_ONLY", ReadWriteGetterPin::class.java, ::field),
            untaken("$KOTLIN getter READ_WRITE, lateinit field WRITE_ONLY", LateinitPin::class.java, ::field),
            untaken(
                "$KOTLIN interface's getter READ_WRITE, field WRITE_ONLY",
                InterfaceReadWritePin::class.java,
                ::field,
            ),
            untaken("$KOTLIN WRITE_ONLY getter overridden READ_WRITE", ReadWriteOverInterfacePin::class.java, {
                "the method ${WriteOnlyPinVault::class.java.name}.getPin or one it overrides"
            }),
            untaken("$KOTLIN getter READ_WRITE, setter WRITE_ONLY", ReadWriteGetterSetterPin::class.java, ::setter),
            // Jackson's description for writing drops the setter under the READ_ONLY getter; that for reading holds it.
            untaken(
                "$KOTLIN getter READ_ONLY, setter WRITE_ONLY",
                ReadOnlyGetterSetterPin::class.java,
                ::setter,
                carried = false,
            ),
            // The superclass's setter's mark, merged into the override, which carries none in its source.
            untaken("$KOTLIN a superclass's setter WRITE_ONLY, overridden", MergedSetterPin::class.java, ::setter),
            untaken("$KOTLIN field READ_WRITE, parameter WRITE_ONLY", ReadWriteFieldPin::class.java, parameter(1)),
            untaken("$KOTLIN getter READ_ONLY, field WRITE_ONLY", ReadOnlyGetterPin::class.java, ::field, false),
            Site("$KOTLIN getter AUTO, field WRITE_ONLY", AutoGetterPin::class.java, READS),
            Site("$KOTLIN getter WRITE_ONLY, field READ_ONLY", ReadOnlyFieldPin::class.java, NEITHER, unheld = true),
            Site("$KOTLIN field READ_ONLY", ReadOnlyPin::class.java, WRITES, unheld = true),
            Site(
                "$KOTLIN field WRITE_ONLY, setter READ_ONLY",
                WriteOnlyFieldReadOnlySetterPin::class.java,
                NEITHER,
                unheld = true,
            ),
            Site("$KOTLIN an ignored getter, a named setter", SplitIgnoredPin::class.java, READS, carried = false),
            Site("$KOTLIN a private constructor property", PrivatePin::class.java, READS, carried = false),
            Site("$KOTLIN the parameter beside an ignored field", IgnoredPin::class.java, READS),
            Site("$JAVA no mark", Plain::class.java, BOTH),
            Site("$JAVA the field", OnField::class.java, READS),
            Site("$JAVA the getter", OnGetter::class.java, READS),
            Site("$JAVA the setter", OnSetter::class.java, READS),
            Site("$JAVA a setter overriding the superclass's", OnOverridingSetter::class.java, READS),
            Site("$JAVA the creator's parameter", OnCreator::class.java, READS),
            untaken("$JAVA a factory's parameter", OnFactory::class.java, { "the parameter 1 of ${it.name}.of" }),
            untaken("$JAVA getter READ_WRITE, field WRITE_ONLY", ReadWriteGetter::class.java, ::field),
            Site("$JAVA an interface's getter it overrides", InterfaceGetter::class.java, READS),
            Site("$JAVA an abstract class's getter it overrides", SuperclassGetter::class.java, READS),
            Site("$JAVA a setter and no getter", SetterOnly::class.java, READS, carried = false),
            Site("$JAVA inherited, its own creator's parameter", OwnCreator::class.java, READS),
            untaken(
                "$JAVA inherited, the declaring class's parameter",
                DeclaringCreator::class.java,
                placed(Placed::class.java),
            ),
        )

        @JvmStatic
        fun rows(): List<Array<Any>> = SITES.flatMap { site -> Payload.entries.map { arrayOf(site, it) } }
    }
}
