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

import me.ahoo.test.asserts.assert
import org.junit.jupiter.api.Test
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper

class SchemaValidatorTest {
    private val mapper = JsonMapper.builder().build()

    private val defs: Map<String, JsonNode> by lazy {
        val defsNode = mapper.readTree(
            """
            {
              "Node": {
                "type": "object",
                "properties": {
                  "id": { "type": "string" },
                  "child": { "anyOf": [{ "type": "null" }, { "${'$'}ref": "#/${'$'}defs/Node" }] }
                },
                "required": ["id"]
              },
              "Base": {
                "type": "object",
                "properties": {
                  "amount": { "type": "integer" },
                  "secret": { "type": "string", "x-wow-sensitive": { "level": "confidential" } }
                },
                "required": ["amount"]
              },
              "SelfPoly": {
                "allOf": [
                  { "${'$'}ref": "#/${'$'}defs/Base" },
                  {
                    "allOf": [
                      {
                        "type": "object",
                        "properties": { "kind": { "const": "plain" } },
                        "required": ["kind"]
                      }
                    ]
                  }
                ]
              },
              "SiblingRef": {
                "${'$'}ref": "#/${'$'}defs/Base",
                "properties": { "extra": { "type": "boolean" } }
              },
              "LoopRef": { "${'$'}ref": "#/${'$'}defs/LoopRef" },
              "EmptyObj": { "type": "object", "x-wow-class": "example.Empty" },
              "FreeObj": { "type": "object" },
              "OpenObj": { "type": "object", "properties": { "a": { "type": "string" } }, "additionalProperties": true },
              "ClosedObj": { "type": "object", "properties": { "a": { "type": "string" } }, "additionalProperties": false },
              "MapObj": { "type": "object", "additionalProperties": { "type": "number" } },
              "WriteOnlyObj": {
                "type": "object",
                "properties": {
                  "sku": { "type": "string" },
                  "pin": { "type": "string", "writeOnly": true }
                },
                "required": ["sku", "pin"]
              },
              "Tuple": {
                "type": "array",
                "prefixItems": [{ "const": "tag" }, { "type": "integer" }],
                "items": false
              },
              "TupleWithRest": {
                "type": "array",
                "prefixItems": [{ "type": "string", "x-wow-sensitive": { "level": "confidential" } }],
                "items": { "type": "string", "enum": ["A", "B"] }
              },
              "OneOfShape": {
                "oneOf": [
                  { "type": "object", "properties": { "a": { "type": "string" } }, "required": ["a"] },
                  { "type": "object", "properties": { "b": { "type": "integer" } }, "required": ["b"] }
                ]
              },
              "OverlappingOneOf": {
                "oneOf": [
                  { "type": "string" },
                  { "enum": ["x", "y"] }
                ]
              },
              "AnyOfMulti": {
                "anyOf": [
                  { "type": "integer" },
                  { "type": "boolean" }
                ]
              },
              "AllOfSensitive": {
                "allOf": [
                  { "type": "string", "x-wow-sensitive": { "level": "confidential" } }
                ]
              },
              "AllOfArray": {
                "allOf": [
                  { "type": "array", "items": { "type": "integer" } }
                ]
              },
              "AllOfWithParentAndAlts": {
                "type": "object",
                "properties": { "base": { "type": "string" } },
                "additionalProperties": true,
                "allOf": [
                  {
                    "type": "object",
                    "additionalProperties": true,
                    "anyOf": [
                      { "properties": { "a": { "type": "number", "const": 1.0 } }, "additionalProperties": true },
                      { "properties": { "b": { "type": "boolean" } }, "additionalProperties": true }
                    ],
                    "oneOf": [
                      { "properties": { "tag": { "const": "t" } }, "additionalProperties": true }
                    ]
                  }
                ]
              },
              "AllOfClosedAndTyped": {
                "allOf": [
                  { "type": "object", "properties": { "a": { "type": "string" } }, "additionalProperties": true },
                  { "type": "object", "additionalProperties": { "type": "integer" } }
                ]
              },
              "AllOfClosedWins": {
                "allOf": [
                  { "type": "object", "properties": { "a": { "type": "string" } }, "additionalProperties": false },
                  { "type": "object", "additionalProperties": true }
                ]
              },
              "AllOfClosedWinsSecond": {
                "allOf": [
                  { "type": "object", "properties": { "a": { "type": "string" } }, "additionalProperties": true },
                  { "type": "object", "additionalProperties": false }
                ]
              },
              "SensitiveUnion": {
                "anyOf": [
                  { "type": "null" },
                  { "type": "string", "x-wow-sensitive": { "level": "confidential" } }
                ]
              },
              "SensitiveBranchUnion": {
                "oneOf": [
                  {
                    "type": "object",
                    "properties": {
                      "kind": { "const": "card" },
                      "pan": { "type": "string", "x-wow-sensitive": { "level": "confidential" } }
                    },
                    "required": ["kind", "pan"]
                  },
                  {
                    "type": "object",
                    "properties": { "kind": { "const": "cash" } },
                    "required": ["kind"]
                  }
                ]
              },
              "SensitiveMap": {
                "type": "object",
                "additionalProperties": { "type": "string", "x-wow-sensitive": { "level": "confidential" } }
              },
              "SensitiveList": {
                "type": "array",
                "items": { "type": "string", "x-wow-sensitive": { "level": "confidential" } }
              },
              "FreeArray": { "type": "array" },
              "SubA": {
                "type": "object",
                "properties": {
                  "account": { "type": "string" },
                  "apiKey": { "type": "string", "x-wow-sensitive": { "level": "confidential" } }
                },
                "required": ["account"],
                "x-wow-class": "example.SubA"
              },
              "SubB": {
                "type": "object",
                "properties": { "code": { "type": "integer" } },
                "required": ["code"],
                "x-wow-class": "example.SubB"
              },
              "EmptySub": {
                "type": "object",
                "x-wow-class": "example.EmptySub"
              },
              "PolyAnyOf": {
                "anyOf": [
                  {
                    "allOf": [
                      { "${'$'}ref": "#/${'$'}defs/SubA" },
                      { "type": "object", "properties": { "type": { "const": "A" } }, "required": ["type"] }
                    ]
                  },
                  {
                    "allOf": [
                      { "${'$'}ref": "#/${'$'}defs/SubB" },
                      { "type": "object", "properties": { "type": { "const": "B" } }, "required": ["type"] }
                    ]
                  },
                  {
                    "allOf": [
                      { "${'$'}ref": "#/${'$'}defs/EmptySub" },
                      { "type": "object", "properties": { "type": { "const": "EMPTY" } }, "required": ["type"] }
                    ]
                  }
                ],
                "x-wow-class": "example.PolyUnion"
              },
              "PolyOneOf": {
                "oneOf": [
                  {
                    "allOf": [
                      { "${'$'}ref": "#/${'$'}defs/SubA" },
                      { "type": "object", "properties": { "type": { "const": "A" } }, "required": ["type"] }
                    ]
                  },
                  {
                    "allOf": [
                      { "${'$'}ref": "#/${'$'}defs/SubB" },
                      { "type": "object", "properties": { "type": { "const": "B" } }, "required": ["type"] }
                    ]
                  }
                ],
                "x-wow-class": "example.PolyOneOfUnion"
              },
              "WrappedPolyAllOf": {
                "allOf": [
                  { "${'$'}ref": "#/${'$'}defs/PolyAnyOf" }
                ],
                "x-wow-class": "example.OuterPolyUnion"
              },
              "PropsWithAnyOfConstraint": {
                "type": "object",
                "properties": {
                  "a": { "type": "string" },
                  "b": { "type": "integer" }
                },
                "anyOf": [
                  { "required": ["a"] },
                  { "required": ["b"] }
                ],
                "x-wow-class": "example.PropsWithAnyOfConstraint"
              },
              "BoolDef": true,
              "MissingRef": { "${'$'}ref": "#/${'$'}defs/DoesNotExist" },
              "ExternalRef": { "${'$'}ref": "https://example.com/ext.json" },
              "BadTypeField": { "type": 123 }
            }
            """.trimIndent(),
        )
        LinkedHashMap<String, JsonNode>().apply {
            defsNode.properties().forEach { (k, v) -> put(k, v) }
        }
    }

    @Test
    fun `validates recursive refs, allOf, sibling refs, closed and open objects, and writeOnly`() {
        val validator = SchemaValidator(defs)

        validator.validate(mapper.readTree("""{"id":"1","child":{"id":"2","child":null}}"""), defs.getValue("Node"))
            .assert().isEmpty()
        validator.validate(mapper.readTree("""{"id":"1","child":{"id":123}}"""), defs.getValue("Node"))
            .single().assert().contains("$.child.id: expected string, was integer")

        val polyVal = mapper.readTree("""{"amount":10,"secret":"TOP","kind":"plain"}""")
        validator.validate(polyVal, defs.getValue("SelfPoly")).assert().isEmpty()
        validator.validate(mapper.readTree("""{"amount":10,"kind":"other"}"""), defs.getValue("SelfPoly"))
            .single().assert().contains("expected const")
        validator.redact(polyVal, defs.getValue("SelfPoly")).get("secret").isNull.assert().isTrue()

        validator.validate(mapper.readTree("""{"amount":1,"extra":true}"""), defs.getValue("SiblingRef"))
            .assert().isEmpty()
        validator.validate(mapper.readTree("""{"x":1}"""), defs.getValue("LoopRef")).assert().isEmpty()

        validator.validate(mapper.readTree("""{}"""), defs.getValue("EmptyObj")).assert().isEmpty()
        validator.validate(mapper.readTree("""{"x":1}"""), defs.getValue("EmptyObj"))
            .single().assert().contains("declared: [none]")
        validator.validate(mapper.readTree("""{"x":1}"""), defs.getValue("FreeObj")).assert().isEmpty()
        validator.validate(mapper.readTree("""{"a":"ok","extra":1}"""), defs.getValue("OpenObj")).assert().isEmpty()
        validator.validate(mapper.readTree("""{"a":"ok","extra":1}"""), defs.getValue("ClosedObj"))
            .single().assert().contains("$.extra: undeclared property")
        validator.validate(mapper.readTree("""{"n":1.5,"nan":"NaN","inf":"Infinity"}"""), defs.getValue("MapObj"))
            .assert().isEmpty()
        validator.validate(mapper.readTree("""{"bad":"text"}"""), defs.getValue("MapObj"))
            .single().assert().contains("$.bad: expected number, was string")

        validator.validate(mapper.readTree("""{"sku":"s1"}"""), defs.getValue("WriteOnlyObj")).assert().isEmpty()
        val withPin = mapper.readTree("""{"sku":"s1","pin":"1234"}""")
        validator.validate(withPin, defs.getValue("WriteOnlyObj"))
            .single().assert().contains("$.pin: writeOnly property must not be written")
        validator.redact(withPin, defs.getValue("WriteOnlyObj")).has("pin").assert().isFalse()
    }

    @Test
    fun `validates tuples, enums, oneOf, anyOf, and allOf redaction and arrays`() {
        val validator = SchemaValidator(defs)

        validator.validate(mapper.readTree("""["tag",7]"""), defs.getValue("Tuple")).assert().isEmpty()
        validator.validate(mapper.readTree("""["tag",7,"extra"]"""), defs.getValue("Tuple"))
            .single().assert().contains("$[2]: tuple allows at most 2 items")
        val restTuple = mapper.readTree("""["SEC","A","B"]""")
        validator.validate(restTuple, defs.getValue("TupleWithRest")).assert().isEmpty()
        validator.validate(mapper.readTree("""["SEC","C"]"""), defs.getValue("TupleWithRest"))
            .single().assert().contains("$[1]: expected one of")
        validator.redact(restTuple, defs.getValue("TupleWithRest")).get(0).isNull.assert().isTrue()

        validator.validate(mapper.readTree("""{"a":"hi"}"""), defs.getValue("OneOfShape")).assert().isEmpty()
        validator.validate(mapper.readTree("""{"c":true}"""), defs.getValue("OneOfShape"))
            .single().assert().contains("did not match any oneOf alternative")
        validator.validate(mapper.readTree(""""x""""), defs.getValue("OverlappingOneOf"))
            .single().assert().contains("matched 2 oneOf alternatives, expected exactly 1")
        validator.validate(mapper.readTree(""""nope""""), defs.getValue("AnyOfMulti"))
            .single().assert().contains("did not match any anyOf alternative")
        validator.redact(mapper.readTree(""""secret""""), defs.getValue("AllOfSensitive")).isNull.assert().isTrue()
        validator.validate(mapper.readTree(""""ok""""), defs.getValue("AllOfSensitive")).assert().isEmpty()
        validator.validate(mapper.readTree("""[1, 2]"""), defs.getValue("AllOfArray")).assert().isEmpty()
        validator.validate(mapper.readTree("""[1, "bad"]"""), defs.getValue("AllOfArray"))
            .single().assert().contains("$[1]: expected integer, was string")
    }

    @Test
    fun `redacts unions, maps, lists, and allOf chains`() {
        val validator = SchemaValidator(defs)

        validator.redact(mapper.readTree(""""secret""""), defs.getValue("SensitiveUnion")).isNull.assert().isTrue()
        validator.redact(mapper.readTree("""null"""), defs.getValue("SensitiveUnion")).isNull.assert().isTrue()
        val card = mapper.readTree("""{"kind":"card","pan":"4111-1111"}""")
        val maskedCard = validator.redact(card, defs.getValue("SensitiveBranchUnion"))
        maskedCard.get("kind").asString().assert().isEqualTo("card")
        maskedCard.get("pan").isNull.assert().isTrue()

        val secretMap = mapper.readTree("""{"a":"SEC-1"}""")
        validator.redact(secretMap, defs.getValue("SensitiveMap")).get("a").isNull.assert().isTrue()
        val secretList = mapper.readTree("""["SEC-2"]""")
        validator.redact(secretList, defs.getValue("SensitiveList")).get(0).isNull.assert().isTrue()
        validator.redact(mapper.readTree("""["keep"]"""), defs.getValue("FreeArray")).get(0).asString()
            .assert().isEqualTo("keep")
        validator.redact(mapper.readTree("""1"""), mapper.readTree("""{}""")).asInt().assert().isEqualTo(1)
        validator.redact(mapper.readTree("""1"""), mapper.readTree("""true""")).asInt().assert().isEqualTo(1)
        validator.redact(
            mapper.readTree(""""secret""""),
            mapper.readTree(
                """{"allOf":[{"type":"string","x-wow-sensitive":{"level":"confidential"}},{"type":"string"}]}""",
            ),
        ).isNull.assert().isTrue()
    }

    @Test
    fun `merges allOf additionalProperties and validates edge-case keywords`() {
        val validator = SchemaValidator(defs)

        validator.validate(
            mapper.readTree("""{"base":"ok","a":1,"tag":"t","extra":9}"""),
            defs.getValue("AllOfWithParentAndAlts"),
        ).assert().isEmpty()
        validator.validate(mapper.readTree(""""not-obj""""), defs.getValue("AllOfWithParentAndAlts"))
            .any { it.contains("expected object, was string") }.assert().isTrue()
        validator.validate(mapper.readTree("""{"a":"ok","extra":1}"""), defs.getValue("AllOfClosedAndTyped"))
            .assert().isEmpty()
        validator.validate(mapper.readTree("""{"a":"ok","extra":"bad"}"""), defs.getValue("AllOfClosedAndTyped"))
            .single().assert().contains("$.extra: expected integer, was string")
        validator.validate(mapper.readTree("""{"a":"ok","extra":1}"""), defs.getValue("AllOfClosedWins"))
            .single().assert().contains("$.extra: undeclared property")
        validator.validate(mapper.readTree("""{"a":"ok","extra":1}"""), defs.getValue("AllOfClosedWinsSecond"))
            .single().assert().contains("$.extra: undeclared property")
        validator.validate(
            mapper.readTree("""{"amount":1,"note":"hi"}"""),
            mapper.readTree("""{"${'$'}ref":"#/${'$'}defs/Base","properties":{"note":{"type":"string"}}}"""),
        ).assert().isEmpty()
        validator.validate(
            mapper.readTree("""1"""),
            mapper.readTree("""{"${'$'}ref":"#/${'$'}defs/BoolDef","title":"ok"}"""),
        ).assert().isEmpty()
        validator.validate(
            mapper.readTree("""{}"""),
            mapper.readTree(
                """{"type":"object","properties":{"w":{"type":"string","writeOnly":false}},"required":["w","undeclared",123]}""",
            ),
        ).size.assert().isEqualTo(2)
        validator.validate(
            mapper.readTree("""["a", 1, "extra"]"""),
            mapper.readTree("""{"type":"array","prefixItems":[{"type":"string"}],"items":true}"""),
        ).assert().isEmpty()
    }

    @Test
    fun `reports every JSON kind and handles edge-case union, number, const, and ref schemas`() {
        val validator = SchemaValidator(defs)
        val stringSchema = mapper.readTree("""{"type":"string"}""")

        validator.validate(mapper.readTree("""{}"""), stringSchema).single().assert().contains("was object")
        validator.validate(mapper.readTree("""[]"""), stringSchema).single().assert().contains("was array")
        validator.validate(mapper.readTree("""true"""), stringSchema).single().assert().contains("was boolean")
        validator.validate(mapper.readTree("""1.5"""), stringSchema).single().assert().contains("was number")
        validator.validate(mapper.readTree("""null"""), stringSchema).single().assert().contains("was null")
        validator.validate(mapper.readTree("""1"""), defs.getValue("MissingRef")).assert().isEmpty()
        validator.validate(mapper.readTree("""1"""), defs.getValue("ExternalRef")).assert().isEmpty()
        validator.validate(mapper.readTree("""1"""), defs.getValue("BadTypeField")).assert().isEmpty()
        validator.validate(mapper.readTree("""1"""), mapper.readTree("""true""")).assert().isEmpty()
        validator.validate(mapper.readTree("""1"""), mapper.readTree("""{}""")).assert().isEmpty()
        validator.validate(mapper.readTree("""null"""), defs.getValue("AnyOfMulti"))
            .single().assert().contains("did not match any anyOf alternative")
        validator.validate(mapper.readTree("""123"""), mapper.readTree("""{"anyOf":[{"type":"null"}]}"""))
            .single().assert().contains("did not match any anyOf alternative")
        validator.validate(
            mapper.readTree("""123"""),
            mapper.readTree("""{"anyOf":[{"type":"null","title":"N"},{"type":"string"}]}"""),
        ).single().assert().contains("did not match any anyOf alternative")
        validator.validate(mapper.readTree(""""nope""""), mapper.readTree("""{"type":"number"}"""))
            .single().assert().contains("expected number, was string")
        validator.validate(mapper.readTree("""1"""), mapper.readTree("""{"type":"custom"}""")).assert().isEmpty()
        validator.validate(mapper.readTree("""1"""), mapper.readTree("""{"type":["integer",99]}""")).assert().isEmpty()
        validator.validate(mapper.readTree("""2"""), mapper.readTree("""{"const":1.0}"""))
            .single().assert().contains("expected const")
        validator.validate(mapper.readTree(""""1.0""""), mapper.readTree("""{"const":1.0}"""))
            .single().assert().contains("expected const")
    }

    @Test
    fun `validates polymorphic anyOf and oneOf wrappers carrying x-wow-class without closing outer wrapper (#8678)`() {
        val validator = SchemaValidator(defs)

        val validA = mapper.readTree("""{"type":"A","account":"sf-01","apiKey":"SECRET-KEY"}""")
        validator.validate(validA, defs.getValue("PolyAnyOf")).assert().isEmpty()
        validator.validate(mapper.readTree("""{"type":"B","code":42}"""), defs.getValue("PolyAnyOf"))
            .assert().isEmpty()
        validator.validate(mapper.readTree("""{"type":"EMPTY"}"""), defs.getValue("PolyAnyOf"))
            .assert().isEmpty()

        val redactedA = validator.redact(validA, defs.getValue("PolyAnyOf"))
        redactedA.get("account").asString().assert().isEqualTo("sf-01")
        redactedA.get("apiKey").isNull.assert().isTrue()

        // Undeclared properties on any branch are still rejected by that branch's closed object schema.
        validator.validate(mapper.readTree("""{"type":"A","account":"sf-01","extra":1}"""), defs.getValue("PolyAnyOf"))
            .single().assert().contains("did not match any anyOf alternative", "$.extra: undeclared property")
        validator.validate(mapper.readTree("""{"type":"EMPTY","extra":1}"""), defs.getValue("PolyAnyOf"))
            .single().assert().contains("did not match any anyOf alternative", "$.extra: undeclared property")

        // oneOf carrying x-wow-class behaves identically.
        validator.validate(mapper.readTree("""{"type":"A","account":"sf-01"}"""), defs.getValue("PolyOneOf"))
            .assert().isEmpty()
        validator.validate(mapper.readTree("""{"type":"B","code":7,"extra":true}"""), defs.getValue("PolyOneOf"))
            .single().assert().contains("did not match any oneOf alternative", "$.extra: undeclared property")

        // An allOf wrapper carrying x-wow-class around a polymorphic union also leaves closure to the branches.
        validator.validate(mapper.readTree("""{"type":"B","code":9}"""), defs.getValue("WrappedPolyAllOf"))
            .assert().isEmpty()
        validator.validate(mapper.readTree("""{"type":"B","code":9,"extra":"x"}"""), defs.getValue("WrappedPolyAllOf"))
            .single().assert().contains("did not match any anyOf alternative", "$.extra: undeclared property")

        // A schema declaring top-level properties alongside constraint-only anyOf remains closed to undeclared fields.
        validator.validate(mapper.readTree("""{"a":"ok"}"""), defs.getValue("PropsWithAnyOfConstraint"))
            .assert().isEmpty()
        validator.validate(mapper.readTree("""{"a":"ok","extra":1}"""), defs.getValue("PropsWithAnyOfConstraint"))
            .single().assert().contains("$.extra: undeclared property")
    }
}
