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

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import me.ahoo.test.asserts.assert
import me.ahoo.test.asserts.assertThrownBy
import me.ahoo.wow.api.aggregate.Creation
import me.ahoo.wow.api.decide.Decision
import me.ahoo.wow.api.query.annotation.Sensitive
import me.ahoo.wow.api.query.annotation.SensitivityLevel
import me.ahoo.wow.kernel.AggregateModel
import me.ahoo.wow.kernel.aggregate
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

/**
 * Verifies #8678 end to end in [AggregateSpec]: committed states and events holding polymorphic (`@JsonTypeInfo` /
 * `sealed`) values whose Manifest schema emits `anyOf` + `x-wow-class` pass [SchemaConsistencyCheck], while
 * undeclared properties and sensitive leaks inside polymorphic subtypes still fail.
 */
class PolymorphicSchemaConsistencyTest {
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
    @JsonSubTypes(
        JsonSubTypes.Type(value = SF::class, name = "SF"),
        JsonSubTypes.Type(value = Deppon::class, name = "DEPPON"),
    )
    sealed interface ServiceProvider

    @JsonTypeName("SF")
    open class SF(
        val account: String,
        @field:Sensitive(SensitivityLevel.CONFIDENTIAL) val token: String = "",
    ) : ServiceProvider {
        override fun equals(other: Any?): Boolean = other is SF && account == other.account && token == other.token
        override fun hashCode(): Int = 31 * account.hashCode() + token.hashCode()
    }

    @JsonTypeName("SF")
    class ExtendedSF(account: String, val undeclared: String) : SF(account)

    @JsonTypeName("DEPPON")
    data class Deppon(val stationCode: String) : ServiceProvider

    class CarrierState(val id: String) {
        var provider: ServiceProvider? = null
        var leakedNote: String? = null
    }

    data class ConfigureProvider(val provider: ServiceProvider, val note: String? = null)
    data class ProviderConfigured(val provider: ServiceProvider, val note: String? = null)

    private val carrierModel: AggregateModel<CarrierState> = aggregate("logistics", "carrier") {
        initial { ref -> CarrierState(ref.id) }
        decide<ConfigureProvider>(Creation.ALLOWED) { _, body ->
            Decision.events(ProviderConfigured(body.provider, body.note))
        }
        evolve<ProviderConfigured> {
            provider = it.provider
            leakedNote = it.note
        }
    }

    private val mapper = JsonMapper.builder().build()

    private val carrierManifest: JsonNode = mapper.readTree(
        """
        {
          "format": 1,
          "contexts": [
            {
              "name": "logistics",
              "aggregates": [
                {
                  "name": "carrier",
                  "state": { "schema": "#/${'$'}defs/CarrierState" },
                  "events": [
                    { "name": "ProviderConfigured", "schema": "#/${'$'}defs/ProviderConfigured" }
                  ]
                }
              ]
            }
          ],
          "${'$'}defs": {
            "SF": {
              "type": "object",
              "properties": {
                "account": { "type": "string" },
                "token": { "type": "string", "x-wow-sensitive": { "level": "confidential" } }
              },
              "required": ["account", "token"],
              "x-wow-class": "${SF::class.java.name}"
            },
            "Deppon": {
              "type": "object",
              "properties": { "stationCode": { "type": "string" } },
              "required": ["stationCode"],
              "x-wow-class": "${Deppon::class.java.name}"
            },
            "ServiceProvider": {
              "anyOf": [
                {
                  "allOf": [
                    { "${'$'}ref": "#/${'$'}defs/SF" },
                    { "type": "object", "properties": { "type": { "const": "SF" } }, "required": ["type"] }
                  ]
                },
                {
                  "allOf": [
                    { "${'$'}ref": "#/${'$'}defs/Deppon" },
                    { "type": "object", "properties": { "type": { "const": "DEPPON" } }, "required": ["type"] }
                  ]
                }
              ],
              "x-wow-class": "${ServiceProvider::class.java.name}"
            },
            "CarrierState": {
              "type": "object",
              "properties": {
                "id": { "type": "string" },
                "provider": { "anyOf": [{ "type": "null" }, { "${'$'}ref": "#/${'$'}defs/ServiceProvider" }] },
                "leakedNote": { "type": ["string", "null"] }
              },
              "required": ["id"],
              "x-wow-class": "${CarrierState::class.java.name}"
            },
            "ProviderConfigured": {
              "type": "object",
              "properties": {
                "provider": { "${'$'}ref": "#/${'$'}defs/ServiceProvider" },
                "note": { "type": ["string", "null"] }
              },
              "required": ["provider"],
              "x-wow-class": "${ProviderConfigured::class.java.name}"
            }
          }
        }
        """.trimIndent(),
    )

    @Test
    fun `nested polymorphic field in aggregate state and event passes for valid subtypes and rejects extra properties`() {
        aggregateSpec(carrierModel) {
            schemas = ClassPathSchemas.of(carrierManifest)
            whenCommand(ConfigureProvider(SF("sf-100", "CANARY-SF-TOKEN"))) {
                expectEvents(ProviderConfigured(SF("sf-100", "CANARY-SF-TOKEN")))
                expectState {
                    (provider as SF).account.assert().isEqualTo("sf-100")
                }
            }
            whenCommand(ConfigureProvider(Deppon("DP-09"))) {
                expectEvents(ProviderConfigured(Deppon("DP-09")))
                expectState {
                    (provider as Deppon).stationCode.assert().isEqualTo("DP-09")
                }
            }
        }

        // An undeclared property on a polymorphic subtype still fails schema consistency.
        assertThrownBy<AssertionError> {
            aggregateSpec(carrierModel) {
                schemas = ClassPathSchemas.of(carrierManifest)
                whenCommand(ConfigureProvider(ExtendedSF("sf-100", "sneaky"))) {
                    expectEventTypes(ProviderConfigured::class)
                }
            }
        }.hasMessageContaining("$.provider.undeclared: undeclared property")

        // A sensitive field inside a polymorphic subtype still catches leaks into unmasked fields.
        assertThrownBy<AssertionError> {
            aggregateSpec(carrierModel) {
                schemas = ClassPathSchemas.of(carrierManifest)
                whenCommand(ConfigureProvider(SF("sf-100", "CANARY-LEAK-77"), note = "copied:CANARY-LEAK-77")) {
                    expectEventTypes(ProviderConfigured::class)
                }
            }
        }.message()
            .contains("$.leakedNote: sensitive value from CarrierState.provider.token leaked")
            .doesNotContain("CANARY-LEAK-77")
    }
}
