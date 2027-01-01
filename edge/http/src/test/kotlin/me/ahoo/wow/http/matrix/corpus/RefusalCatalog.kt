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

package me.ahoo.wow.http.matrix.corpus

/** What a refused class is in its fragment. */
internal enum class Refused { STATE, EVENT, COMMAND }

/**
 * A shape the build refuses since no read could keep its mark: the class `Root` of the package of [id], as [payload],
 * declared by [kotlin] and, where a Java class is the shape, by [java]; [phrase] is what the refusal says of the cause.
 */
internal class Refusal(
    val id: String,
    val shape: String,
    val payload: Refused,
    val phrase: String,
    val kotlin: String,
    val java: String? = null,
) {
    val packageName: String get() = "corpus.${id.lowercase()}"

    val rootClass: String get() = "$packageName.${Names.ROOT}"

    override fun toString(): String = "$id: $shape"
}

/** The refused shapes, one of each cause. The corpus's own cases stop where these begin. */
internal object RefusalCatalog {
    private const val DISPLAY = "SensitivityLevel.DISPLAY"
    private const val CONFIDENTIAL = "SensitivityLevel.CONFIDENTIAL"
    private const val WRITE_ONLY = "JsonProperty(access = JsonProperty.Access.WRITE_ONLY)"
    private const val FLATTENED = "is a member flattened into its owner by @JsonUnwrapped"
    private const val OPEN_OBJECT = "is an object open to names its class does not declare"
    private const val VALUE_CLASS = "@JvmInline @Sensitive($CONFIDENTIAL) value class Code(val value: String)"
    private const val NAMED_IN_WRAPPER =
        "@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)"

    private val sensitive: List<Refusal> = listOf(
        Refusal(
            "R01",
            "a sensitive list of plain strings",
            Refused.STATE,
            "a sensitive field must have the String JVM type",
            "data class Root(val note: String, @field:Sensitive($CONFIDENTIAL) val secrets: List<String>)",
        ),
        Refusal(
            "R02",
            "a sensitive map of plain strings",
            Refused.STATE,
            "a sensitive field must have the String JVM type",
            "data class Root(val note: String, @field:Sensitive($CONFIDENTIAL) val secrets: Map<String, String>)",
        ),
        Refusal(
            "R03",
            "a property looser than its value type",
            Refused.STATE,
            "loosens its value type",
            """
                @Sensitive($CONFIDENTIAL)
                data class Secret
                @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
                constructor(@get:JsonValue val text: String)

                data class Root(val note: String, @field:Sensitive($DISPLAY) val secret: Secret)
            """,
        ),
        Refusal(
            "R04",
            "a property looser than the interface getter it overrides",
            Refused.STATE,
            "an overridden member's sensitivity holds",
            """
                interface Vault {
                    @get:Sensitive($CONFIDENTIAL) val secret: String
                }

                data class Root(val note: String, @get:Sensitive($DISPLAY) override val secret: String) : Vault
            """,
        ),
        Refusal(
            "R05",
            "a map keyed by a sensitive value type",
            Refused.STATE,
            "keys a map by the sensitive value type",
            """
                $VALUE_CLASS

                data class Root(val note: String, val notesByCode: Map<Code, String>)
            """,
        ),
        // Bounded by the class itself: of an unbounded one the build says first that it does not read back.
        Refusal(
            "R06",
            "a sensitive value type held through a generic value class",
            Refused.STATE,
            "through the type parameter of the generic value class",
            """
                @Sensitive($CONFIDENTIAL)
                data class Secret
                @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
                constructor(@get:JsonValue val text: String)

                @JvmInline
                value class Held<T : Secret>(val value: T)

                data class Root(val note: String, val held: Held<Secret>)
            """,
        ),
        Refusal(
            "R09",
            "a recursive type that holds a sensitive value",
            Refused.STATE,
            "Recursive types that hold a @Sensitive value",
            """
                data class Branch(@field:Sensitive($CONFIDENTIAL) val secret: String, val children: List<Branch>)

                data class Root(val note: String, val tree: Branch)
            """,
        ),
        Refusal(
            "R11",
            "a sensitive value below a type id no query path names",
            Refused.STATE,
            "Sensitive values no query path can name",
            """
                $NAMED_IN_WRAPPER
                sealed interface Shape {
                    data class Pin(@field:Sensitive($CONFIDENTIAL) val secret: String) : Shape

                    data class Bare(val label: String) : Shape
                }

                data class Root(val note: String, val shape: Shape)
            """,
        ),
        Refusal(
            "R15",
            "alternatives that mask one path by two rules",
            Refused.STATE,
            "Sensitive values no read can mask",
            """
                @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, property = "kind")
                sealed interface Shape {
                    data class Loud(@field:Sensitive($CONFIDENTIAL) val code: String) : Shape

                    data class Soft(@field:Sensitive($DISPLAY) val code: String) : Shape
                }

                data class Root(val note: String, val shape: Shape)
            """,
        ),
        Refusal(
            "R19",
            "sensitive values among an any-getter's entries",
            Refused.STATE,
            OPEN_OBJECT,
            """
                data class Card(val holder: String, @field:Sensitive($CONFIDENTIAL) val number: String)

                class Root(val note: String) {
                    @JsonAnyGetter
                    @JsonAnySetter
                    val extras: MutableMap<String, Card> = linkedMapOf()
                }
            """,
        ),
    )

    private val writeOnly: List<Refusal> = listOf(
        Refusal(
            "R07",
            "a write-only property of a state",
            Refused.STATE,
            "States whose classes read a value",
            "data class Root(val note: String, @field:$WRITE_ONLY val secret: String? = null)",
        ),
        Refusal(
            "R08",
            "a write-only property of an event",
            Refused.EVENT,
            "Events whose classes read a value",
            "data class Root(val note: String, @field:$WRITE_ONLY val secret: String? = null)",
        ),
        Refusal(
            "R10",
            "a recursive type that holds a write-only value",
            Refused.COMMAND,
            "hold the tree flat",
            """
                data class Branch(val next: Branch?, @field:$WRITE_ONLY val secret: String)

                data class Root(val note: String, val tree: Branch)
            """,
        ),
        Refusal(
            "R12",
            "a write-only value below a type id no query path names",
            Refused.COMMAND,
            "below a name no query path takes",
            """
                $NAMED_IN_WRAPPER
                sealed interface Shape {
                    data class Pin(@field:$WRITE_ONLY val secret: String) : Shape

                    data class Bare(val label: String) : Shape
                }

                data class Root(val note: String, val shape: Shape)
            """,
        ),
        Refusal(
            "R16",
            "a write-only field below a getter that says otherwise",
            Refused.COMMAND,
            "Write-only marks Wow's JSON does not take",
            """
                class Root(val note: String) {
                    @get:JsonProperty(access = JsonProperty.Access.READ_WRITE)
                    @field:$WRITE_ONLY
                    var secret: String = ""
                }
            """,
        ),
        Refusal(
            "R18",
            "a write-only mark on the parameter of a value class alone",
            Refused.COMMAND,
            "carry a Jackson annotation Jackson does not read",
            """
                @JvmInline
                value class Pin(val digits: String)

                data class Root(val note: String, @param:$WRITE_ONLY val secret: Pin)
            """,
        ),
    )

    private val shapes: List<Refusal> = listOf(
        Refusal(
            "R13",
            "a Kotlin unwrapped member",
            Refused.STATE,
            FLATTENED,
            """
                data class Home(val street: String)

                data class Root(val note: String, @field:JsonUnwrapped val home: Home)
            """,
        ),
        Refusal(
            "R14",
            "a Java unwrapped member",
            Refused.STATE,
            FLATTENED,
            "data class Home(val street: String)",
            java = """
                import com.fasterxml.jackson.annotation.JsonCreator;
                import com.fasterxml.jackson.annotation.JsonProperty;
                import com.fasterxml.jackson.annotation.JsonUnwrapped;

                public final class Root {
                    public final String note;

                    @JsonUnwrapped
                    public final Home home;

                    @JsonCreator
                    public Root(@JsonProperty("note") String note, @JsonProperty("home") Home home) {
                        this.note = note;
                        this.home = home;
                    }
                }
            """,
        ),
        Refusal(
            "R17",
            "a null left out that reads back as another default",
            Refused.STATE,
            "omitted for some values by @JsonInclude",
            """
                class Root(val note: String) {
                    @get:JsonInclude(JsonInclude.Include.NON_NULL)
                    var label: String? = "a default"
                }
            """,
        ),
    )

    val ALL: List<Refusal> = (sensitive + writeOnly + shapes).sortedBy { it.id }
}
