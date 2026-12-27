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

package me.ahoo.wow.spi.json

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import me.ahoo.wow.api.annotation.InternalWowApi
import tools.jackson.databind.cfg.MapperConfig
import tools.jackson.databind.introspect.Annotated
import tools.jackson.databind.introspect.JacksonAnnotationIntrospector
import tools.jackson.databind.json.JsonMapper
import tools.jackson.databind.module.SimpleModule
import java.security.MessageDigest

/**
 * An aggregate's state as JSON, as Wow writes and reads it ([mapper], from [WowJson]'s configuration), and the
 * fingerprint of that JSON's shape ([fingerprint]): what a snapshot carries ([me.ahoo.wow.spi.snapshot.SnapshotRecord],
 * [me.ahoo.wow.spi.state.PublishedState]) and the Manifest records for a state, so a snapshot written under another shape
 * is replayed from the log instead of read back. The kernel's event codec and the Manifest's generator
 * both take them from here, so the two always agree.
 */
@InternalWowApi
object StateJson {
    private val PLATFORM_PACKAGES = listOf("java.", "javax.", "kotlin.")

    /**
     * The mapper of a state's JSON: [WowJson]'s, which reads a `val` with no setter into its field as 9.x's JSON did,
     * with the settings a state's round trip needs besides. A getter of its own (`val items: List<Item> get() =
     * lines`) is not read: a getter that computes an immutable collection of an event or a state reads back, and a
     * state that keeps a collection behind such a getter does not, so its snapshot is refused and its log replayed.
     *
     * It passes over a field a class does not know whatever the class says, so `@JsonIgnoreProperties(ignoreUnknown =
     * true)` changes nothing of what it reads. The mark is not taken, since Jackson would then tell no one of the field,
     * and the kernel has to know that an event held one. The fields an annotation names stay ignored.
     */
    val mapper: JsonMapper = WowJson.builder()
        .annotationIntrospector(
            object : JacksonAnnotationIntrospector() {
                override fun findPropertyIgnoralByName(
                    config: MapperConfig<*>,
                    annotated: Annotated,
                ): JsonIgnoreProperties.Value =
                    super.findPropertyIgnoralByName(config, annotated).withoutIgnoreUnknown()
            },
        )
        // Sets and maps read back in the order of the text, as Kotlin's keep theirs. Jackson would read a `Set` as a
        // HashSet (of enums, an EnumSet) and a `Map` keyed by an enum as an EnumMap, which write back in hash or
        // ordinal order: a state with such a set would not hold its own text, and a state read from a snapshot would
        // not write back as the snapshot holds it. A set's order is so kept; a map's is that of the store's text,
        // whose keys PostgreSQL's `jsonb` puts in an order of its own (#10418), so nothing may go by it.
        .addModule(
            SimpleModule("wow-ordered-collections")
                .addAbstractTypeMapping(Set::class.java, LinkedHashSet::class.java)
                .addAbstractTypeMapping(Map::class.java, LinkedHashMap::class.java),
        )
        .build()

    /**
     * Identifies the shape of [stateType]'s JSON as [mapper] serializes it: the first 64 bits of the SHA-256 hash, as
     * 16 hex characters, of a structural description ([shape]) built from what Jackson itself reports: its format
     * visitor, that is the serializers the mapper would use, after naming strategies, ignored properties and the Kotlin
     * module apply, and its subtypes and type ids:
     * - a bean is `{name:shape,...}` over its serialized properties, sorted by name, each property's declared type
     *   described in turn (type arguments resolved);
     * - an enum is `enum(A,B,...)` over its serialized constants, sorted;
     * - a primitive or a `java.*`, `javax.*` or `kotlin.*` type is its class name with its type arguments described,
     *   `java.util.List<{...}>`, a map's key as its declared type; a domain container written as a container is its
     *   class name with its key and element types described whatever its type arguments (one written otherwise by a
     *   serializer, converter, `@JsonValue` or POJO format is described like any other class); a domain reference
     *   class is what it refers to, and no level of its own; an array is its element's shape followed by `[]`;
     * - a type Jackson writes as a scalar (a custom serializer, `@JsonValue`) is its class name, as is a value class
     *   over a non-enum scalar where the JVM boxes it (`List<Code>`); a boxed value class over an enum is `enum(...)`;
     * - any other value class written as the value it holds ([ValueClasses]) is that value, wherever the JVM keeps its
     *   type (including when boxed in a container), and no level of its own: `List<Tender>` of
     *   `value class Tender(val payment: Payment)` is a list of payments; a value class that is itself a subtype of a
     *   type with a type id stands under its own type id where it is boxed;
     * - a type met again inside itself is a back-reference `^n`, `n` levels up, so recursive states terminate. An
     *   object, a container, an array and a polymorphic value are one level each;
     * - a value written with a type id, or that may be written as another class than its declared one, is
     *   `oneOf(<where>;<id>:shape,...)` over the concrete classes it may be written as, sorted by type id. `<where>` is
     *   how the type id is written: `PROPERTY <name>`, `EXTERNAL_PROPERTY <name>`, `EXISTING_PROPERTY <name>`,
     *   `WRAPPER_OBJECT` or `WRAPPER_ARRAY`; it is absent, as each `<id>:` is, where none is written. A `*` marks the
     *   `defaultImpl`. Without ids that tell them apart (none, or a resolver of the domain's own), the shapes
     *   themselves are sorted, equal ones kept. A `\` stands before a `\`, `,`, `:` or `;` in an id or a `<name>`, and
     *   before a `*` that begins one;
     * - a polymorphic value met again is `#n`, the `n`-th the description began, within itself or beside. Where no ids
     *   tell a value's classes apart, those begun within one class count neither in the next nor after the value.
     *
     * An object, an enum, a subtype or a value class that is what it holds is not named by its class, except where that
     * name is the type id in the JSON, and every list is sorted. So the description does not depend on the JVM run, the
     * order of declarations or of listed subtypes, or map ordering, and moving or renaming such a class keeps it, since
     * the state's JSON does not carry its name; a type written as a scalar or a domain container class is named by its
     * class, so renaming it changes the fingerprint. Adding, removing, renaming or retyping a serialized property, of
     * the state or of any type or subtype it holds, changes it, as does adding or removing an enum constant or a
     * subtype. `Int` and `Int?` differ, as the JVM's `int` and `java.lang.Integer` do; no other nullability, nor
     * required-ness, is part of it.
     *
     * Some of what a state holds is told only in part:
     * - a type whose subtypes nothing lists is its base type;
     * - a container type with subtypes of its own but no type id, a reference type with subtypes or a type id of its
     *   own, a property's type id on a platform type, and a property's type id on a container inside a container are
     *   described by their declared type, not as a union;
     * - a value its property writes by a serializer or converter of its own is its declared type, and so is a
     *   polymorphic value that a class writes for itself by a `@JsonValue` or a converter;
     * - the type ids of a resolver of the domain's own are left out, so one that changes is not seen.
     *
     * A state whose JSON changes there raises its `stateRevision`, as one whose evolution changes does: the fingerprint
     * is a safety net beside the revision, and starts no rebuild.
     *
     * It is computed from the classes, not from the Manifest's schemas, whose corrections would discard every snapshot,
     * and its algorithm is fixed for 10.x: another text for the same classes discards every snapshot of such a state.
     *
     * It is stored with every snapshot and published with every state, so it is short: that two shapes of one type
     * share their 64 bits by accident has a chance of 2⁻⁶⁴. A snapshot of an equal fingerprint whose state does not
     * write back as the same JSON is replayed from the log all the same.
     */
    fun fingerprint(stateType: Class<*>, mapper: JsonMapper = this.mapper): String =
        fingerprintOf(shape(stateType, mapper))

    /**
     * Identifies what a read masks of [stateType]'s JSON as [mapper] serializes it, how, and what it leaves out: a hash,
     * as [fingerprint]'s, of the paths to its `@Sensitive` and write-only values, each with its level and mask
     * ([StateSensitivity.textOf]). Beside [fingerprint], never part of it: one changes with the JSON, the other with
     * what is declared of its values, so a snapshot stays good when a value becomes sensitive, and a masked copy does
     * not.
     *
     * The Manifest's schema of the state gives the same one ([StateSensitivity.fingerprintOf]), since its build writes
     * there what the class declares; a schema that corrects what its class declares does not.
     */
    fun sensitivityFingerprint(stateType: Class<*>, mapper: JsonMapper = this.mapper): String =
        StateSensitivity.fingerprintOf(StatePlaces(mapper).of(stateType))

    /** The first 64 bits of the SHA-256 hash of [text], as 16 hex characters. */
    internal fun fingerprintOf(text: String): String =
        hex(MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))).take(FINGERPRINT_CHARS)

    /** The hex characters of a fingerprint: the hash's first 8 bytes. */
    private const val FINGERPRINT_CHARS = 16

    /** The description [fingerprint] hashes. */
    fun shape(stateType: Class<*>, mapper: JsonMapper = this.mapper): String = StateShape(mapper).of(stateType)

    /** Whether [rawClass] is one of the JDK's or Kotlin's own, not the domain's. */
    fun isPlatform(rawClass: Class<*>): Boolean = PLATFORM_PACKAGES.any { rawClass.name.startsWith(it) }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
