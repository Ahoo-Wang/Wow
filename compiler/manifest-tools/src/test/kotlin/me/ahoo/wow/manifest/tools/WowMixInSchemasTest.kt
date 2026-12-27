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

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.result.FunctionKind
import me.ahoo.wow.api.schedule.Misfire
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.schedule.SetSchedule
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.FunctionManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.Manifest.Companion.schemaRef
import me.ahoo.wow.manifest.SubscriptionKind
import me.ahoo.wow.manifest.SubscriptionManifest
import me.ahoo.wow.manifest.SubscriptionSource
import me.ahoo.wow.manifest.tools.SchemaIntrospectorFixtures.stateFragment
import me.ahoo.wow.manifest.tools.generate.GenerationInputs
import me.ahoo.wow.manifest.tools.generate.ModelSchemaGenerator
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.schema.LeftOutMembers
import me.ahoo.wow.manifest.tools.schema.SchemaIntrospector
import me.ahoo.wow.manifest.tools.schema.WireTypes
import me.ahoo.wow.manifest.tools.schema.WowMixInSchemas
import me.ahoo.wow.spi.json.WowJson
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tools.jackson.databind.json.JsonMapper
import java.nio.file.Path
import java.time.Instant
import kotlin.time.Duration.Companion.seconds

/**
 * Polymorphic types whose `@JsonTypeInfo` and `@JsonSubTypes` come from a `WowJson` mix-in (`ScheduleRule` via
 * `ScheduleRuleJson`, #8065): completed without user `schemaOverrides`, emitting an `anyOf` (or single-subtype
 * `allOf`) base definition and adding the required `const` discriminator property onto each listed subtype's object
 * definition, while letting explicit user `schemaOverrides` win.
 */
class WowMixInSchemasTest {
    data class RulesHolder(
        val required: ScheduleRule,
        val optional: ScheduleRule?,
        val list: List<ScheduleRule>,
        val byKey: Map<String, ScheduleRule>,
        val concrete: ScheduleRule.At,
    )

    sealed class SingleBase {
        class EmptyBranch : SingleBase()

        class UnlistedBranch(val label: String) : SingleBase()
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY)
    @JsonSubTypes(JsonSubTypes.Type(value = SingleBase.EmptyBranch::class))
    private abstract class SingleBaseMixIn

    sealed interface ExistingDiscriminatorBase {
        data class Named(val kind: String, val value: Int) : ExistingDiscriminatorBase
    }

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = ExistingDiscriminatorBase.Named::class, name = "named"))
    private abstract class ExistingDiscriminatorMixIn

    data class PlainTarget(val x: String)

    private abstract class NoTypeInfoMixIn

    @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, include = JsonTypeInfo.As.PROPERTY, property = "type")
    @JsonSubTypes(JsonSubTypes.Type(value = PlainTarget::class, name = "plain"))
    private abstract class ClassIdMixIn

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @JsonSubTypes(JsonSubTypes.Type(value = PlainTarget::class, name = "plain"))
    private abstract class WrapperObjectMixIn

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
    private abstract class NoSubTypesMixIn

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
    @JsonSubTypes
    private abstract class EmptySubTypesMixIn

    private fun rejectedSetScheduleFragment(): Manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                "shop",
                subscriptions = listOf(
                    SubscriptionManifest(
                        name = "Repro.onSetScheduleRejected",
                        kind = SubscriptionKind.SAGA,
                        source = SubscriptionSource(),
                        function = FunctionManifest(FunctionKind.SAGA, "shop", "Repro", "onSetScheduleRejected"),
                        rejected = listOf(schemaRef(SetSchedule::class.java.name)),
                    ),
                ),
            ),
        ),
    )

    @Test
    fun `completing a fragment with a saga handling Rejected SetSchedule produces ScheduleRule schema (#8065)`(
        @TempDir dir: Path,
    ) {
        val input = dir.resolve("fragment.json").toFile()
        val output = dir.resolve("completed.json").toFile()
        ManifestJson.write(rejectedSetScheduleFragment(), input)

        ManifestTools.completeFragment(input, output, emptyMap())

        val completed = ManifestJson.read(output)
        val rawSetSchedule = SchemaIntrospectorFixtures.defOf(completed, SetSchedule::class.java)
        val setSchedule = Polymorphs.resolved(completed.defs, rawSetSchedule)
        (setSchedule["required"] as List<*>).assert().containsExactlyInAnyOrder("command", "commandType", "key", "rule")
        val ruleSchema = Polymorphs.property(completed.defs, SetSchedule::class.java, "rule")
        ruleSchema[WireTypes.CLASS_KEYWORD].assert().isEqualTo(ScheduleRule::class.java.name)

        val alternatives = Polymorphs.alternatives(completed.defs, ruleSchema)
        alternatives.map { Polymorphs.constOf(it, "type") }.assert().containsExactlyInAnyOrder("at", "after", "cron")

        // Every ScheduleRule kind written by WowJson matches its generated alternative's discriminator and fields.
        val writer = WowJson.mapper.writerFor(ScheduleRule::class.java)
        listOf(
            ScheduleRule.at(Instant.ofEpochMilli(1_700_000_000_000L)) to setOf("type", "epochMillis"),
            ScheduleRule.after(30.seconds) to setOf("type", "millis"),
            ScheduleRule.cron("0 0/5 * * * *", "Asia/Shanghai", Misfire.CATCH_UP) to
                setOf("type", "expression", "misfire", "timeZone"),
        ).forEach { (rule, expectedFields) ->
            val tree = WowJson.mapper.readTree(writer.writeValueAsString(rule))
            val typeName = tree["type"].asString()
            val alternative = alternatives.single { Polymorphs.constOf(it, "type") == typeName }
            val props = alternative["properties"] as Map<*, *>
            props.keys.assert().containsExactlyInAnyOrder(*expectedFields.toTypedArray())
            props["type"].assert().isEqualTo(mapOf("const" to typeName))
            val required = alternative["required"] as List<*>
            required.assert().contains("type")
            alternative[WireTypes.CLASS_KEYWORD].assert().isEqualTo(rule.javaClass.name)
            when (typeName) {
                "at" -> (props["epochMillis"] as Map<*, *>)["format"].assert().isEqualTo("int64")
                "after" -> (props["millis"] as Map<*, *>)["format"].assert().isEqualTo("int64")
                "cron" -> {
                    val misfire = Polymorphs.resolved(completed.defs, props["misfire"] as Map<*, *>)
                    (misfire["enum"] as List<*>).assert().containsExactlyInAnyOrder("coalesce", "catch-up")
                    tree["misfire"].asString().assert().isEqualTo("catch-up")
                    required.assert().containsExactlyInAnyOrder("expression", "type")
                }
            }
        }
    }

    @Test
    fun `ScheduleRule in nullable, list, map, and concrete positions matches WowJson discriminators`() {
        val completed = SchemaIntrospector(javaClass.classLoader).complete(stateFragment(RulesHolder::class.java))
        val defs = completed.defs
        val holder = SchemaIntrospectorFixtures.defOf(completed, RulesHolder::class.java)
        val props = holder["properties"] as Map<*, *>

        // Nullable ScheduleRule wraps the $ref beside {"type": "null"}
        val optional = props["optional"] as Map<*, *>
        (optional["anyOf"] as List<*>).assert().containsExactlyInAnyOrder(
            mapOf("type" to "null"),
            mapOf("\$ref" to schemaRef("wow.schedule.ScheduleRule")),
        )

        // Required, list items, and map values all resolve to ScheduleRule with all 3 discriminators
        listOf("required", "list", "byKey").forEach { name ->
            val resolved = Polymorphs.property(defs, RulesHolder::class.java, name)
            Polymorphs.alternatives(defs, resolved).map { Polymorphs.constOf(it, "type") }.assert()
                .containsExactlyInAnyOrder("at", "after", "cron")
        }

        // Concrete ScheduleRule.At held directly still carries its "at" discriminator as WowJson writes it
        val concrete = Polymorphs.property(defs, RulesHolder::class.java, "concrete")
        Polymorphs.constOf(concrete, "type").assert().isEqualTo("at")
        concrete[WireTypes.CLASS_KEYWORD].assert().isEqualTo(ScheduleRule.At::class.java.name)
    }

    @Test
    fun `an explicit user schemaOverrides entry for ScheduleRule or a subtype still takes precedence`() {
        val custom = """{"type":"object","properties":{"custom":{"type":"string"}}}"""
        val defs = SchemaIntrospector(
            javaClass.classLoader,
            mapOf(
                ScheduleRule::class.java.name to custom,
                ScheduleRule.At::class.java.name to custom,
            ),
        ).complete(stateFragment(RulesHolder::class.java)).defs
        (Polymorphs.property(defs, RulesHolder::class.java, "required")["properties"] as Map<*, *>)
            .keys.assert().containsExactly("custom")
        (Polymorphs.property(defs, RulesHolder::class.java, "concrete")["properties"] as Map<*, *>)
            .keys.assert().containsExactly("custom")
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `single-subtype mix-in emits anyOf with x-wow-type-id, creates properties and required on empty subtype, and ignores unlisted subclasses`() {
        val mapper = JsonMapper.builder()
            .addMixIn(SingleBase::class.java, SingleBaseMixIn::class.java)
            .build()
        val mixIns = WowMixInSchemas(mapper)
        val spec = checkNotNull(mixIns.mixInSpecOf(SingleBase::class.java))
        spec.property.assert().isEqualTo("@type")
        spec.subtypes.map { it.value.java }.assert().containsExactly(SingleBase.EmptyBranch::class.java)
        val sub = checkNotNull(mixIns.subtypeOf(SingleBase.EmptyBranch::class.java))
        (sub.property to sub.name).assert().isEqualTo("@type" to "EmptyBranch")
        sub.isDefault.assert().isFalse()
        mixIns.subtypeOf(SingleBase.UnlistedBranch::class.java).assert().isNull()

        val generator = ModelSchemaGenerator(
            GenerationInputs(WrittenModels(), emptyMap(), emptySet(), LeftOutMembers.EMPTY, mixIns = mixIns),
            javaClass.classLoader::loadClass,
        )
        val schemas = generator.generate(
            mapOf(
                SingleBase::class.java.name to SingleBase::class.java,
                SingleBase.EmptyBranch::class.java.name to SingleBase.EmptyBranch::class.java,
                SingleBase.UnlistedBranch::class.java.name to SingleBase.UnlistedBranch::class.java,
            ),
        ).schemas
        val base = schemas.getValue(SingleBase::class.java.name)
        base[WireTypes.CLASS_KEYWORD].assert().isEqualTo(SingleBase::class.java.name)
        base["x-wow-type-id"].assert().isEqualTo(mapOf("property" to "@type"))
        val alts = base["anyOf"] as List<*>
        alts.assert().hasSize(1)
        ((alts.single() as Map<*, *>)["\$ref"] as String).assert().contains("EmptyBranch")

        val empty = schemas.getValue(SingleBase.EmptyBranch::class.java.name)
        ((empty["properties"] as Map<*, *>)["@type"] as Map<*, *>)["const"].assert().isEqualTo("EmptyBranch")
        (empty["required"] as List<*>).assert().containsExactly("@type")

        val unlisted = schemas.getValue(SingleBase.UnlistedBranch::class.java.name)
        ((unlisted["properties"] as Map<*, *>).containsKey("@type")).assert().isFalse()
    }

    @Suppress("UNCHECKED_CAST")
    @Test
    fun `subtype mix-in resolves explicit property and does not duplicate required entry`() {
        val mapper = JsonMapper.builder()
            .addMixIn(ExistingDiscriminatorBase::class.java, ExistingDiscriminatorMixIn::class.java)
            .build()
        val mixIns = WowMixInSchemas(mapper)
        val namedSub = checkNotNull(mixIns.subtypeOf(ExistingDiscriminatorBase.Named::class.java))
        (namedSub.property to namedSub.name).assert().isEqualTo("kind" to "named")

        val generator = ModelSchemaGenerator(
            GenerationInputs(WrittenModels(), emptyMap(), emptySet(), LeftOutMembers.EMPTY, mixIns = mixIns),
            javaClass.classLoader::loadClass,
        )
        val schemas = generator.generate(
            mapOf(ExistingDiscriminatorBase.Named::class.java.name to ExistingDiscriminatorBase.Named::class.java),
        ).schemas
        val named = schemas.getValue(ExistingDiscriminatorBase.Named::class.java.name)
        ((named["properties"] as Map<*, *>)["kind"] as Map<*, *>)["const"].assert().isEqualTo("named")
        (named["required"] as List<*>).assert().containsExactly("kind", "value")
    }

    @Test
    fun `mix-ins without NAME-PROPERTY JsonTypeInfo and non-empty JsonSubTypes return no mix-in spec`() {
        listOf(
            NoTypeInfoMixIn::class.java,
            ClassIdMixIn::class.java,
            WrapperObjectMixIn::class.java,
            NoSubTypesMixIn::class.java,
            EmptySubTypesMixIn::class.java,
        ).forEach { mixIn ->
            val mapper = JsonMapper.builder().addMixIn(PlainTarget::class.java, mixIn).build()
            WowMixInSchemas(mapper).mixInSpecOf(PlainTarget::class.java).assert().isNull()
        }
    }
}
