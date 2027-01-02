---
title: Schema Introspection and Serialization Rules
description: Authoritative rules for how Wow's compiler and Gradle plugin derive JSON Schemas from Kotlin and Java domain models, validate round-trip serialization, generate query fields, and key Manifest definitions.
outline: deep
---

# Schema Introspection and Serialization Rules

This reference documents the exact build-time contract enforced by the Wow compiler (KSP) and `generateWowManifestFragment` when turning Kotlin and Java domain models into JSON Schemas, `<State>Properties` query constants, and `$defs` entries in the Manifest.

For the day-to-day workflow, see [The Manifest and Compatibility](../guide/manifest) and [What the Compiler Generates](../guide/generated-code). For wire representations of built-in scalar types, see [JSON Values](./json-values).

## Nullability and requiredness

`generateWowManifestFragment` inspects compiled bytecode through Jackson 3 (`WowJson`) so the Manifest describes what Wow actually reads and writes on the wire. It runs on the module's Java toolchain (`kotlin { jvmToolchain(25) }`), not the JVM running Gradle.

### Bean Validation constraints

Jakarta Bean Validation constraints on commands, events, states, and nested types become JSON Schema validation keywords so clients see them before sending:

- `@Positive` → `exclusiveMinimum: 0`
- `@NotBlank` → `minLength: 1`
- `@Size` → length or item bounds (`minLength`/`maxLength`, `minItems`/`maxItems`)
- `@Pattern` → `pattern`
- `@Email` → `format: "email"`

### Nullability

Whether a field may be `null` follows what Wow's JSON reads:

- **Kotlin properties:** follow their Kotlin nullability, including type arguments (`List<Long?>` has nullable elements). A platform type inferred from Java (`String!`) may be `null`.
- **Java references:** may be `null` regardless of `@NotNull`, JSpecify `@NonNull`, or `@NullMarked`. Wow's JSON reads omitted or `null` values as `null` and writes them back as `null`. Only Jackson's own marks (`@JsonSetter(nulls = FAIL)` or `required = true` on a creator parameter) or a Bean Validation provider (for Jakarta `@NotNull` on a command's field or getter) reject `null`. Use a non-null Kotlin property when a value is never `null`.
- **Java primitives:** never `null`.
- **Java list elements:** described as non-null even when an element can be `null`, because the plugin reads no nullability from Java type arguments.

### Requiredness

Requiredness follows the creator Jackson uses to deserialize the class: a Kotlin primary constructor, a secondary constructor or factory marked `@JsonCreator`, a Java record's canonical constructor, or a Java `@JsonCreator`.

- **Required:** a creator parameter whose absence causes Wow's JSON to refuse the body — a non-null Kotlin parameter without a default, a Java primitive, a Kotlin non-null property forwarded by a Java creator, or a parameter with `required = true`.
- **Optional references:** a reference type accepted by a Kotlin creator (`Optional<X>`, `AtomicReference<X>`, `OptionalInt`, or any Jackson reference type) is not required, even if marked `required = true`: Wow reads absence as empty, though it always writes empty as `null`. A Java reference taken by a non-null Kotlin constructor parameter is never `null`.
- **Non-creator properties:** set only when present in JSON, so not required (including superclass constructor parameters fixed by a subclass, e.g. `class Sub : Base("x")`), **except** a non-null Kotlin class-body property (`var name: String = ""`), which Wow always writes — unless `@JsonInclude` on it or on its class leaves some values out, a write-only property's out of a command's body.
- `required = true` on a field or setter has no effect; Jackson honors it on creator parameters only.

## Round-trip serialization checks

### Commands and events

A command body is re-serialized from its object on every hop (forward, command topic, peer relay, saga/timer command, schedule); an event is stored as Wow's JSON writes it. Any value read by the class but omitted by its writer would be silently lost (or fail to read if required). `generateWowManifestFragment` therefore fails, naming payload, property, and reader location, on:

- a constructor parameter not backed by a written property;
- a Kotlin `private val` that is not write-only;
- a setter with no getter, or a builder property with no getter on the built class;
- a `@JsonAnySetter` without a `@JsonAnyGetter` (on the class or any held value);
- a `@JsonAnySetter` on an event or decided command (aggregate or context job command; not mounted/system commands, states, or route payloads) whose entry value type is anything other than `JsonNode` or nullable `Any?` (an `ObjectNode` or `JsonNode` field/creator parameter is accepted because Jackson reads each entry as `JsonNode`), whose key type is not `String`/`Any?`, or that carries a custom deserializer, converter, type id, or `@JsonIncludeProperties`/`@JsonIgnoreProperties` key filter (even with `schemaOverrides`): because the Manifest writes `additionalProperties: true` for open classes, the compatibility check cannot see a dropped or newly computed field on an entry's class, a narrowed entry type (e.g. `String` to `Int?`, `JsonNode` to `ObjectNode`, `Any?` to `Any`), a changed enum, or silent loss from `Set`, `Double`, `Date`, `Instant`, `Duration`, or custom codecs. Either read entries as `JsonNode` (or as `Any?` only when every entry is already a plain JSON primitive, list, or map — never a domain object, because `Map` covariance lets in-memory objects diverge from decoded maps on replay; same JSON and schema, no new revision), or hold them in an ordinary `Map<String, V>` property whose value schema the compatibility check compares (changes the JSON: raise `@Revision` + `@Upgrade` on an event, or add a new command for a scheduled command);
- a value of a type Wow's JSON has no reader for (e.g. a Kotlin function type, written as `{}` and unconstructible);
- an inner class (Kotlin `inner class`, non-`static` Java nested class) at any depth — make it a static/nested class instead.

**Event-specific rules:**
- Write-only properties (`@JsonProperty(access = WRITE_ONLY)`) are refused on events (allowed on commands, where the node's written command body preserves them).
- Because the committing node evolves from the in-memory decided event while every replay reads the decoded JSON, events also refuse any constructor-given or post-construction-assigned member that Wow neither writes nor reads (`@JsonIgnore`, `@JsonIgnoreProperties`, `@JvmField @Transient`), or writes without reading back (`@JsonProperty(access = READ_ONLY)` including on constructor parameters, names in `@JsonIgnoreProperties(allowGetters = true)`, or `@JsonAnyGetter` without `@JsonAnySetter`), as well as lazy/cached mutable fields (`private var`, Java `transient`). Use a computed getter, a `by lazy` `val`, or a `val` computed from constructor arguments. A Java `final` field computed by the constructor without exclusion annotations is accepted.
- Classes read by a custom deserializer or converter are probed by a JSON round trip on states and events to verify that carried members are not lost (warning when no trustworthy instance can be built); delegating creators are read whole, and the `@JsonAnySetter` value-type check still follows deserialization converters and delegating creators. What a value class or a `@JsonValue` class is written as is checked as if held directly when its class reads that value back (unless a custom deserializer or converter reads it); so are the entries of a `@JsonAnyGetter` when `@JsonAnySetter` reads them back as that type.

### States and snapshot round-trip probing

Wow writes a state into snapshots, shared cluster states, and published state events. Generating the Manifest refuses any state (or nested value) that loses data across a snapshot round trip:

- **Unwritten readers:** write-only properties, Kotlin `private val` or `internal` properties (Kotlin mangles `internal` names like `region$module` while reading `region`), unbacked constructor parameters/setters, builder properties without getters, and `@JsonAnySetter` without `@JsonAnyGetter`. Store secrets in a written property marked `@Sensitive` instead of `WRITE_ONLY` ([Masking and Visibility](./masking-and-visibility)). Kotlin-mangled setters (value classes, `setOpen` for `isOpen`) are accepted because Jackson uses the property name. If a previously unwritten field is later made written, existing snapshots lack it until rebuilt ([Rebuild and Replay](../operate/replay#snapshots-rebuild-some-on-request)).
- **Mutable members not round-tripped:** any Kotlin `var` with a backing field or non-static non-final Java field in a state (or held value) that Wow's JSON does not both write and read back — via `@JsonIgnore` (including bundles/mix-ins), conflicting access marks (`WRITE_ONLY` getter + `READ_ONLY` field), `@JsonIgnoreProperties`, `@JvmField @Transient`, `@JsonIgnoreType`, `@JsonIncludeProperties`, `READ_ONLY` `var`, `@JsonIgnoreProperties(allowGetters = true)`, getter-only Java `transient`, `@JsonAnyGetter` without `@JsonAnySetter`, or invisible members (`private var`, private backing var behind getter-only `val items get() = _items`).
- **Lossy `@JsonInclude` / `@JsonSetter`:** refused when a mutable member's omitted or `null` value round-trips back as a different construction default or empty value (e.g. `NON_NULL` or `@JsonSetter(nulls = SKIP / AS_EMPTY)`). Harmless matches (`var banner: String? = null` with `NON_NULL`; `var tags: List<String> = emptyList()` with `NON_EMPTY`) pass.
- **Sample-instance probing:** the build instantiates states and held values with sample values (invoking constructors, `init` blocks, initializers, getters, and setters — avoid reading clocks, registries, or system properties in initializers). When an instance cannot be constructed (e.g. strict constructor validation), Jackson-invisible members with no reaching accessor/creator/`@JsonAnySetter` and getter-only `transient` fields are still refused; other unprobable members emit a single build warning per class (shown when `generateWowManifestFragment` runs, not on Gradle cache hits).
- **Mutable collections in `val`:** for a `val` holding a `MutableSet`, `ArrayList`, `LongArray`, etc., the probe inserts an element and fails if the serialized JSON does not change (e.g. private or `@JsonIgnore` `val`). Use a public `val`, a `var` with `private set`, a read-only type (`Set<String>`, `List`) for constants, or `by lazy` for derived caches. A public getter exposing the collection (`val items: List<Item> get() = lines`) builds, but its snapshot does not match on reload so the kernel falls back to log replay; a getter exposing only a derived count (`val open get() = reserved.size - released.size`) cannot protect the collection. Unprobable cases (Java `final` fields, collections inside `AtomicReference` / `by lazy` / non-written objects, platform-inferred `Collections.synchronizedSet(…)`, or unconstructible classes) emit a warning and risk snapshot loss.

### Values a filter or a nested container loses

- **`@JsonInclude(CUSTOM)` filters** (`valueFilter`, `contentFilter`): refused at build time on states, events, and commands (`schemaOverrides` does not excuse them; service route payloads remain exempt). Write the property always or use a standard `@JsonInclude` mode (`NON_NULL`, `NON_EMPTY`, `NON_DEFAULT`).
- **Fail-fast serialization guard:** `StateJson`, `CommandBodyJson`, and the kernel's event/schedule mappers fail fast if a type carrying `@JsonInclude(CUSTOM)` or a single-pass iterable/stream is serialized outside build time, without constructing or invoking custom filters or draining iterators. Stored history is read normally (falling back from unreadable snapshots to log replay); only serializing a refused type fails.
- **Nested nullable containers:** a constructor parameter whose container holds another with nullable contents (`List<List<String?>>`, `Map<String, List<Int?>>`), and a generic container given a nullable argument (`Page<String?>` of `class Page<T>(val items: List<T>)`), stop the build in states, events, commands, and route requests: Jackson refuses a `null` at every level when the first takes none, so a value holding one is written and never read again. Make the nested type non-null, or hold the inner container in a class of its own (`List<Row>` of `Row(val cells: List<String?>)`). A `List<String?>`, a `var` of the class body, and a property with a deserializer of its own read their nulls back and build. `schemaOverrides` lets none through.

## Custom serializers, value types, and unsupported shapes

### Shapes only a service route may hold

A state, an event, or a command that holds one of these, at any depth, stops the build. Each has a plain equivalent:

| Shape | Write instead |
| --- | --- |
| A flattened member: `@JsonUnwrapped` | A nested object, or its fields in the class that holds it |
| An open object: `@JsonAnyGetter`, `@JsonAnySetter`, `@JsonAppend` | A `Map` property |
| A reference wrapper: `Optional`, `OptionalInt`, `OptionalLong`, `OptionalDouble`, `AtomicReference`, and their subclasses | A nullable value, `T?` |
| A custom inclusion filter: `@JsonInclude(CUSTOM)` (`valueFilter` or `contentFilter`) | Always written, or a standard `@JsonInclude` mode (`NON_NULL`, `NON_EMPTY`, `NON_DEFAULT`) |
| A single-pass or non-collection iterable/stream: raw `Iterable`, `Sequence`, `Iterator`, `Stream` (`BaseStream`) | A standard `Collection`, `List`, or `Set` |

- A service route's own request and response may hold them.
- A schema declared of the class or the property that holds a shape excuses it, except `@JsonInclude(CUSTOM)` (which runtime serialization unconditionally refuses). A flattened member is its owner's shape: a schema of the member, or of its class, excuses nothing.
- The plain equivalent moves the value in the JSON: an event already stored needs a new `@Revision` with an `@Upgrade`, a state a raised `stateRevision`.
- The rules of this page on any-setters, references, and unwrapped members hold for a route's payload, and for a class so excused.

### Custom serializers and `@JsonValue` {#custom-serializers-and-jsonvalue}

The plugin does not guess what a custom serializer writes. `generateWowManifestFragment` stops and requires a `wow { schemaOverrides }` entry for:

- any class, interface, abstract class, or enum with `@JsonSerialize(using = …)` or `converter` (own or inherited);
- any property with `@JsonSerialize(using / converter / contentUsing / contentConverter)` or `@JsonRawValue` (e.g. a `Long` written as a string with `ToStringSerializer`);
- any **value type** that is not written as a scalar the build can name: a class or an enum whose `@JsonValue` member (own, superclass, interface getter, or value-class function) returns a non-scalar, an abstract class with such a member whatever it returns, or a Kotlin `value class` with none used as a collection/array element, map value, type argument (`Page<Holder>`), `Optional` referent, or any-getter value. A value class that is itself a collection (`value class Lines(val all: List<Line>) : List<Line> by all`) is described as the list it holds there.

A `@JsonValue` alone does not stop the build. A concrete class whose member returns a scalar of [JSON Values](./json-values) is described as that scalar (`class OrderNo(@get:JsonValue val value: String)` as a `string`), an enum by the values its member gives, and `@JsonValue(false)` restores bean handling. A schema declared for such a class still wins.

A Kotlin `value class` held directly as a property (nullable or computed) is described as its underlying member type, or as the scalar its `@JsonValue` function gives, except in two refused shapes:
1. a value class written by a `@JsonValue` function that gives another type than its property, and no scalar;
2. an unbounded generic value class (`value class Box<T>(val value: T)`) whose type argument can hold an application object (`Box<Card>`, `Box<List<Card>>`), where sensitive fields could hide below any-value. A scalar that JSON tells apart (`Box<String>`) and a star projection (`Box<*>`) become any-value; bounded parameters (`Box<T : Card>`) are described by their bound.

A declared schema answers for what is written alone, a computed property's value: a value class that does not read back as itself is refused whatever is declared ([below](#a-value-class-that-does-not-read-back)).

An unwrapped (`@JsonUnwrapped`) value type is also refused — drop `@JsonUnwrapped` or unwrap the underlying class directly.

### Declaring `schemaOverrides`

Keys use the JVM binary class name (`Outer$Inner` for nested classes), or `<binaryName>#<propertyName>` for a property (named by the class declaring the accessor Jackson writes it by, using the declared property name regardless of JSON rename):

<!-- sample: fragment -->

```kotlin
wow {
    // Whole type with a custom serializer
    schemaOverrides.put(
        "com.example.ledger.Ledger",
        """{"type":"object","properties":{"owner":{"type":"string"},"lines":{"type":"array","items":{"type":"integer","format":"int64"}}},"required":["owner","lines"]}""",
    )
    // Single property with a custom serializer (e.g. ToStringSerializer on a Long)
    schemaOverrides.put("com.example.ledger.Order#id", """{"type":"string"}""")
}
```

- A property key wins over a type key. A `<class>#<property>` key of the module whose class is on the classpath and declares no such property (misspelled, ignored, inherited from a supertype, `@JsonUnwrapped`, or written by its JSON name) fails the build by name, printing the right key when one exists; any other explicit key of the module that applies to nothing warns by name. Package shared overrides in an api module (`me.ahoo.wow.api`, `META-INF/wow/schema-overrides.json`) rather than a convention plugin: valid unused keys from api jars stay silent, while an invalid `<class>#<property>` key from an api jar warns naming the jar.
- A declared type or property becomes a query leaf (`<State>Properties` stops at it).
- For a declared property, the generator still adds `null` (when nullable) and query annotations.
- Declared schemas are used by snapshot/event queries, OpenAPI, generated clients, and the compatibility check, **and must mark every `@Sensitive` field with `x-wow-sensitive`**. Nothing verifies that the serializer's runtime output still matches the declared schema — update both in the same commit.
- **Matching reader required on states, events, and commands:** a declared schema describes what is written, not how Wow's JSON reads it back. For states, events, and commands, values without a reader (`AbstractDeserializer` or uninstantiable containers) are refused regardless of `schemaOverrides`, and every declared type or readable property is probed by writing and reading back sample instances (refused on structural/missing-reader failures, non-synthetic codec failures, or value/member loss; warned when no trustworthy instance can be constructed or a custom codec rejects synthetic probe text). Service route payloads remain exempt. Classes with a custom reader (`@JsonDeserialize(using = …)` or `converter`) are also probed on states and events so members whose values the reader drops are refused (or warned when no instance or distinct member sample can be built).
- **Closed schema dialect:** declared schemas, completed fragments, build merges, and node startups accept only Wow's closed JSON Schema 2020-12 dialect (`$ref` matching `#/$defs/...`, `type`, `enum`, `const`, `properties`, `items` as a schema object or `false`, `additionalProperties` as a schema object or boolean, `propertyNames`, `prefixItems`, `allOf`, `anyOf`, `oneOf`, `required`, `$comment`, `title`, `description`, `default`, `examples`, `deprecated`, `readOnly`, `writeOnly`, `minLength`/`maxLength`/`minItems`/`maxItems`/`minProperties`/`maxProperties`, `minimum`/`maximum`/`exclusiveMinimum`/`exclusiveMaximum`, `pattern`, `multipleOf`, `format`, `uniqueItems`, and Wow's `x-wow-*` keywords). Unknown plain keywords (such as `not`, `patternProperties`, `if`/`then`, `contentSchema`, `$defs`, or misspelled keys) and invalid values (such as `"type": "text"` or boolean schemas inside `properties`/`allOf`/`anyOf`/`oneOf`/`prefixItems`) are refused everywhere: write `{}` for `true` and leave a property or list entry out instead of `false` or `{"not": {}}`. Peer contracts and fetched Manifests warn and accept unknown `x-wow-*` keywords and forward-compatible `x-wow-*` enum values, members, or variants across 10.x minors, while refusing unknown plain keywords and wrong primitive types.
- **Hand-written `allOf` and `const` stay allowed:** the generator writes no `allOf`, and `const` only for a type id, but a declared schema may use both anywhere the dialect takes a schema: `allOf` for a value that is all of its parts, `const` for any fixed value (`{"allOf":[{"type":"string"},{"const":"FIXED"}]}`). The Manifest keeps what they say; an `allOf` whose parts agree is written as the one schema that says it.

### Platform types, references, trees, and unsigned value classes

- **Built-in scalars described automatically:** `Year` (integer), `YearMonth`, `MonthDay`, `ZoneOffset`, `TimeZone`, `Locale`, `Currency`, `URL` (strings), `ByteArray` (Base64), `kotlin.time.Duration` and `java.time.Duration` (ISO-8601), standard dates/times/numbers/UUIDs, and `Month` (enum). See [JSON Values](./json-values).
- **Other non-object platform types** (`Charset`, `Path`, `AtomicLong`, value class over `kotlin.time.Duration`) stop the build — declare a `schemaOverrides` entry or store them as `String`.
- **References:** in a service route's payload ([elsewhere refused](#shapes-only-a-service-route-may-hold)), `Optional<X>`, `AtomicReference<X>`, `Ref<T> : AtomicReference<T>`, and primitive optionals (`OptionalInt`, `OptionalLong`, `OptionalDouble`) are described as their referent (nullable). Fixed/wrapped references (`class CardRef : AtomicReference<Card>()`), references with non-referent type parameters, nested references, payloads that are themselves references, references as map keys, and `@JsonUnwrapped` references stop the build.
- **Jackson trees:** Jackson 3 `tools.jackson.databind` `ObjectNode` (`{"type":"object"}`), `ArrayNode`, and `JsonNode` (`{}`) need no declaration. Jackson 2 `com.fasterxml.jackson.databind.JsonNode` is refused (even with an override) because Jackson 3 serializes it as a bean of its getters.
- **Unsigned value classes and raw `@JsonValue` members:** a Kotlin `value class` over `UInt`, `ULong`, `UShort`, or `UByte` (nullable forms do not round-trip either), and any `@JsonValue` member returning non-null `UInt`, `ULong`, `UShort`, `UByte`, or `kotlin.time.Duration` — or a value class over one (nullable or not) — are **always refused** (even with `schemaOverrides`), because Jackson writes their raw JVM value (`UInt.MAX_VALUE` as `-1`, a duration as Kotlin's internal `Long`) which Wow's JSON refuses to read back as those types. Use the unsigned/duration type directly, return one of the five types as nullable (`UInt?`, `ULong?`, `UShort?`, `UByte?`, or `kotlin.time.Duration?`, which Kotlin boxes and writes properly — not a value class over one), or wrap `Long`/`String`.
- **Dashed Kotlin property names** (`` val `card-id` ``): refused in states, events, commands, and service route responses unless annotated `@get:JsonProperty("card-id")` (or renamed without a dash using `@JsonProperty("card-id")`, or `@JvmField`), because `jackson-module-kotlin` cuts getter names at the first dash.
- **Module-mangled `internal` properties:** when a Kotlin `internal` property (or, on a service route payload, a setter-only `internal set` not already refused as an unwritten reader on states, events, and commands) on a payload or any nested/wrapped object it reaches is written or read by Jackson under its `$<module>`-mangled JVM accessor name (for example `limit$my_module`), `generateWowManifestFragment` logs a build warning naming the property, its mangled wire name, and the ways out (make it public / `private set`, bind a stable wire name with `@get:JsonProperty` / `@set:JsonProperty`, or — outside persisted state `var`s — ignore the accessor with `@get:JsonIgnore` / `@set:JsonIgnore`). Author-written `$` names (such as a public property named with `$`, an explicit `@get:JsonProperty("Shape$Pin")`, `@get:JvmName("getShape$Pin")`, or a `WRAPPER_OBJECT` type id) and `@JsonUnwrapped` holder properties do not warn.

### A value class that does not read back

Wow's JSON writes and reads a Kotlin value class as the value it holds, with the type id and the fields of a polymorphic one ([JSON Values](./json-values#kotlin-value-classes)). In the shapes below nothing at run time tells the type of that value, or its type id has no place to stand, so the value would read back as another one or not at all. `generateWowManifestFragment` refuses each on every state, event, command, and service route request or response that reaches it. `schemaOverrides` does not let it through: a schema says what is written and changes nothing of what is read.

**A type argument the JVM does not keep:**

- **Generic value class held as a property:** a property of `value class Box<T>(val value: T)` is held as an `Object`, so a `Box<Item>` reads back as a map, a `Box<Long>` as an `Int`, and a `Box<UUID>` as a `String`. A constructor's `Values<Item>` of `value class Values<T>(val values: List<T>)` reads back as a list of maps.
  - _Builds:_ an argument JSON itself tells apart (`String`, `Int`, `Boolean`, `Any`, `*`, and a `List` or a `Map` with `String` keys of these); an argument that is the parameter's bound, or a subtype of it that a type id names (`Bounded<Card>` of `value class Bounded<T : Payment>(val value: T)`); a value class held as a list's element, a map's value or an `Optional`'s, which keeps its argument (`List<Box<Long>>`); and one over a container that a property of the class body holds (`var lines: Values<Line>`), unless its argument has a type id.
- **Computed property whose argument has a type id, or holds a value that has one:** `val tender: Box<Payment> get() = …` would be written without it.
- **Type arguments that grow at each level:** `value class Nest<T>(val all: List<Nest<List<T>>>)` would have Jackson build ever deeper types, and so would any other class. One whose arguments stay the same builds (`value class Tree<T>(val children: List<Tree<T>>)`).

**A type id with no place to stand:**

- **Value class with a type id of its own:** one that declares `@JsonTypeInfo` itself; a property declared as a value class that is a subtype, where it should be declared as the polymorphic type; and a subtype of a polymorphic type that
  - holds a scalar, a value with a type id of its own, or one that may be written as `null` (an `Item?`, an `Optional`, or a value class over either);
  - has a type id told by its properties (`DEDUCTION`, `EXISTING_PROPERTY`);
  - is written as a `@JsonValue` function says, its own or that of a value class it holds as its type argument.

  A property that gives the type id itself (`@JsonTypeInfo` on the property) holds to the same a value class that is a subtype of the type it is declared as. One that holds an `Optional` is refused there as well where Wow reads it, a list's element or a constructor's `Maybe` of `value class Maybe(val payment: Optional<Payment>)`: an empty one is written as `null`, which no value class over an `Optional` is read from.
- **Value class that the `@JsonValue` member of a class with a type id gives:** the class is written as that value, under its own type id alone. Such are `data class Done<T>(@get:JsonValue val value: T) : Res<T>` and `data class Paid(@get:JsonValue val tender: Tender) : Settled`, where `Res` and `Settled` declare a type id. Refused is a value class that
  - is a subtype itself, or holds a value with a type id of its own (`Paid`, `Res<Tender>`);
  - may be written as `null`, an empty `Optional` around it included (`Res<Optional<Lines>>`);
  - as a type argument, holds a `String`, an `Int`, a `Double`, a `Boolean`, or a supertype of one such as `Any`, `Number` or `CharSequence` (`Res<Box<Number>>`), which Jackson writes without the type id, or has a `@JsonValue` function. A `Number` or a `CharSequence` that the value class itself declares (`Res<Amount>` of `value class Amount(val number: Number)`) is written with it, and builds.

  Any other builds (`Res<Lines>`). What the member gives is followed through an `Optional`, another value class, and another class with a `@JsonValue` member, to the value that is written; the same holds for what a value class that is a subtype holds. Give a class that has the value class as a property.
- **`@JsonValue` function that leaves out a type id:** Jackson writes what a function gives by its class alone, so one that gives a list, a map, an `Optional` or another generic class of a polymorphic type (`fun json(): List<Payment>`) is refused. One that gives the type itself, an array of it, or a class that has the list as a property builds. A value class with any `@JsonValue` function is refused as a property too where what it holds has a type id of its own (`value class Tender(val payment: Payment)`), since that fails as it is written.

**A collection or a map that is not written as what it holds:** Jackson writes a value class that is itself one as what it contains. It builds where it holds another of its kind, never `null`, as one that delegates to it does. It is refused where it holds anything else (`value class Words(val text: String) : Collection<String>`), or has a `@JsonValue` function, which would not be asked.

**Written in one form and read in another,** which is refused in what Wow reads, every payload but a response:

- **`@JsonValue` function with no `@JsonCreator` or `@JsonDeserialize`:** written as the function says and read as what the value class holds.
- **`@JsonCreator` that does not read what is written:** two of them; one that takes other than one value, or a type parameter of its own (`<U> of(values: List<U>)`); and, with no `@JsonValue` function, one that does not read every value the value class holds (a `Long` taken as a `String` or an `Int`).
- **`@JsonCreator(mode = DELEGATING)` of a class with a `@JsonValue` member that takes a value class** (`constructor(@get:JsonValue val lines: Lines)`): the JVM has it take what the value class holds and Jackson gives it the value class, so the call fails. Let a factory function take what that holds, a `List<Line>`. One over a `String`, an `Int` or a `Long` builds, and so does a type parameter (`Done<Lines>`). With a default value (`val lines: Lines = Lines(emptyList())`), or on a constructor beside the primary one, a `@JsonCreator` that takes any value class, one of Kotlin's own such as a `Duration` included, is refused unless a factory function is marked as well: Kotlin puts the constructor's mark where Jackson does not look.
- **Type id beside the value** (`EXTERNAL_PROPERTY` on a property that a constructor takes): nothing that reads the value class is told of it, a `@JsonDeserialize` of your own on the value class or on the property included, and the body of a command or of a request, which takes no unknown property, does not read.
- **Property of the class body** (`var dept: Dept`) whose value class has a `@JsonValue` function, a `@JsonCreator` or a `@JsonDeserialize`: a setter or a field reads it as what it holds and asks none of them. Take that property by the constructor. A `@JsonCreator` on the primary constructor builds there, since it reads what the value class holds.

Hold the wrapped type itself, or a value class that names the type: `value class Boxed(val value: Item)`, not `Box<Item>`. A `@JsonSerialize` and a `@JsonDeserialize` of your own on the value class stand in place of Wow's, but beside an `EXTERNAL_PROPERTY`. A value class held directly by another one is taken for what it holds, since nothing it says of its own JSON is asked there.

```text
Value classes that Wow's JSON writes and does not read back as the same value, or writes without the type id of what they hold: com.example.ledger.Ledger#line, a com.example.ledger.Box<com.example.ledger.Line>, of whose com.example.ledger.Line in com.example.ledger.Box the JVM keeps a java.lang.Object. Hold the wrapped type itself instead of the value class, or a value class that names the type (value class Boxed(val value: Item), not Box<Item>); no schema override lets it through.
```

Some value classes build and still lose a `null` or an empty `Optional` they hold, since JSON has one `null`. Those values are not supported, and the build does not see them: [JSON Values](./json-values#a-null-within-a-value-class) lists each, and how to hold it instead.

### `@JsonUnwrapped` rules {#jsonunwrapped-rules}

A state, an event, or a command may not hold an unwrapped member ([above](#shapes-only-a-service-route-may-hold)) unless a schema is declared of the class that holds it. Where one may stand, its properties are flattened directly into the enclosing object's `properties` (with `prefix`/`suffix`, without `allOf`):

- **Wire-name collisions:** if an unwrapped member writes a wire property name already declared by the enclosing object or another unwrapped member, the build stops — rename one of them or add `prefix`/`suffix`.
- **Declared schema of an unwrapped class:** a `schemaOverrides` entry of the member's class must be a flat object schema: its `properties` and `required`, directly or through a `$ref` to a class or an `allOf` of such schemas, which are written into the enclosing object. One that uses `anyOf` or `oneOf`, or refers to no class of the build or to itself, stops the build naming the member and the entry.
- **Nested prefix/suffix:** an unwrapped member with a `prefix`/`suffix` whose type unwraps another member is refused (except route requests) because Jackson writes inner properties without the outer prefix/suffix and reads them with it.
- **Nullable unwrapped members** (`Home?`, any Java member, or a type parameter `T` given a nullable argument by a Kotlin subclass/holder (`Base<Home?>`) or any type argument by a Java subclass (`class Sub extends Base<Home>`, which Kotlin sees as a platform type and counts as nullable)): refused in states, events, and commands read by Jackson's default readers (even with `schemaOverrides`), because Jackson omits all keys for `null` and cannot distinguish missing from empty on read. Make the member non-null, provide a custom `@JsonDeserialize(using = …)` (not delegating via `readTreeAsValue` and not a converter), or make it a regular nested property (raising event `@Revision` + `@Upgrade` / state revision if already stored). Computed properties and non-unwrapped types (maps) may be nullable.
- **Asymmetric read/write unwrapped members:** refused in states, events, and commands (`@param:JsonUnwrapped` only, mismatched param prefix, constructor param without backing property, property-level serializer or non-unwrapping deserializer, scalar/collection/map unwrapped on constructor, write-only unwrapped in state/event, `Optional`, or command property-level deserializer/converter).
- State unwrapped properties become flat fields on `<State>View` and `<Context>Contract` query constants.

### Polymorphism, abstract types, and Jackson features

- **Polymorphic types (`@JsonTypeInfo`):** described by `@JsonSubTypes`, or by all subclasses of a Kotlin/Java `sealed` class/interface (preserving type arguments). Refused when: an open/abstract class or interface with `@JsonTypeInfo` lists no subtypes; a sealed type has a non-final non-sealed subclass; `use` is neither `NAME` nor `CLASS`; `include = EXTERNAL_PROPERTY`; or a property declares `@JsonTypeInfo` without subtypes. A subtype that Wow's JSON reads under more than one type id (`@JsonSubTypes.Type(names = …)`, listing the same class under two names, or conflicting `@JsonSubTypes` `name` and `@JsonTypeName` when Jackson reads both, such as on a Kotlin sealed type) or whose written type id differs from what the schema describes is also refused — give each subtype one `name` in `@JsonSubTypes.Type` (or `@JsonTypeName` on the class), and for stored events or state handle retired type ids with `@Revision` + `@Upgrade` (or a state revision) rather than `names`. Two distinct subtypes sharing the same `NAME` or `SIMPLE_NAME` type id in states, events, or commands — or a leaf sharing its type id with an intermediate sealed type — are also refused even with `schemaOverrides` (unless read by an enclosing custom deserializer, a deserializer overriding `deserializeWithType`, or a base custom deserializer inherited by the subtypes), because Jackson maps a type id to only one class on read — give each subtype a name of its own. A polymorphic subtype whose `@JsonValue` member returns another polymorphic type (type-id collision) or a nullable, reference (`Optional`, `AtomicReference`), or null-valued enum value (writing bare `null` without a type id) is refused across all payloads — including route responses — even when `schemaOverrides` is declared; wrap the value as a named property on the subtype or make the `@JsonValue` return type non-nullable and non-polymorphic.
- **Type-id include styles and canonical union spelling:** every polymorphic union is written as `anyOf` of `$ref`s (even with one subtype) carrying `x-wow-type-id` (`{"property": "<name>"}` or `{"wrapper": "object"|"array"}`, plus optional `"default"` when `defaultImpl` is one of the subtypes). `PROPERTY` / `EXISTING_PROPERTY` merge the discriminator `const` directly into each subtype's `$defs` object (no `allOf` wrapper); `WRAPPER_OBJECT` writes a single-key object; `WRAPPER_ARRAY` writes a `prefixItems` tuple. The one alternative written in place is the own object of an open class that lists itself among its `@JsonSubTypes`: the class's key names the union, so its object stands in the `anyOf`. A property-level `@JsonTypeInfo` that says what the class's own does (or `Id.NONE` on a class without a type id) refers to the class's definition as any property does; one that writes another type id, or none where the class has one, writes the object in place. A class that reaches itself only through such in-place positions stops the build — move `@JsonTypeInfo` onto the class or break the cycle with a plain typed property. If a payload holds `@Sensitive` under a non-query-path name (e.g. `$` in a nested class `WRAPPER_OBJECT` id, dots from `use = CLASS`, or non-identifier `@JsonProperty`), the build stops — use `@JsonTypeName` or `include = PROPERTY`.
- **Unmarked abstract/interface/sealed application types:** any application interface, abstract class, or sealed type without `@JsonTypeInfo` (or `@JsonSerialize(as = …)` / `@JsonDeserialize(as = …)`) stops the build unless given a `schemaOverrides` entry and a reader, a type id + subtypes, or replaced with a concrete class. Platform types (`CharSequence`, `Number`, `Any`, collections, maps, references), Jackson trees, and `me.ahoo.wow.api.query` (on commands only) are exempt; open concrete classes are described by their own properties.
- **Refused Jackson annotations:** `@JsonView`, `@JsonFilter`, `@JsonIdentityInfo`, `@JsonIdentityReference`, `@JsonManagedReference`, `@JsonBackReference` stop the build (remodel or declare `schemaOverrides`). Classes that cannot round-trip (delegating creator on an object, enum written as object, `@JsonAnyGetter` without `@JsonAnySetter`, map key without key deserializer, or a `@JsonValue` class writing a JSON object—a bean or map—whose creator cannot read an object back) are refused even with `schemaOverrides`, whether held directly, in a value class, behind `@JsonValue` when read back as that value, or as a `@JsonAnyGetter` entry read back as that type.
- **`@JsonFormat`:** refused when `shape` changes the JSON type (e.g. `Instant` as number, `BigDecimal`/`Long` as string, enum as index, bean as array) or `pattern` changes the serialized string representation away from Wow's JSON format — remove `@JsonFormat` or declare `schemaOverrides`.
- **Map keys:** must be a Wow scalar, enum, scalar value type, `@JsonKey` class, or property with `@JsonSerialize(keyUsing = …)`. Any other key (data class, interface, `Any`, value type over a class) serializes via `toString()` and is refused even with `schemaOverrides`. In states, events, commands, and route requests, a `@JsonKey` map key class is accepted only when its key reader (`@JsonDeserialize(keyUsing = …)`, single-`String` `@JsonCreator`, `valueOf`/`fromString`, or implicit single-`String` constructor) round-trips the wire text written by `@JsonKey` (write-only route responses are exempt); normalize or validate in the constructor when a public constructor exists, or keep the constructor private behind a normalizing `@JsonCreator` factory. When a `@JsonKey` key type cannot be sampled or its explicit key reader rejects all synthetic probe inputs, the build emits a warning. Sensitive value types or `@Sensitive` `@JsonKey` members are always refused as map keys.

## Swagger `@Schema` fallback for field documentation {#swagger-schema-fallback-for-field-documentation}

When a class or property has no `@Summary` or `@Description`, Wow falls back to `io.swagger.v3.oas.annotations.media.Schema`:

- `@Schema(title = …)` supplies the summary (behind `@Summary`).
- `@Schema(description = …)` supplies the description (behind `@Description`, ahead of KDoc).
- Blank values are ignored; Wow needs no Swagger dependency on the classpath when `@Schema` is absent.
- **Nothing else on `@Schema` is read:** `name`, `hidden`, `requiredMode`, `nullable`, `type`, `format`, bounds, `defaultValue`, examples, and `deprecated` have zero effect. No other Swagger annotation is read.
- **Recognized targets:** `@get:Schema`, `@field:Schema`, bare `@Schema` on Kotlin constructor parameters or body properties, `@get:Schema` on computed properties and inherited interface/superclass properties (not `@set:` or `@setparam:`), and Java fields, getters, and record components.

## Query-field (`<State>Properties`) generation and `queryLeaves` {#query-field-stateproperties-generation-and-queryleaves}

With `wow-query-api` on the domain module's classpath, KSP generates `<State>Properties` constants before bytecode exists. Paths descend only into classes KSP can verify Jackson writes as plain beans; everywhere else, traversal stops at the property (keeping its own constant so queries can still use string paths `"state.…"` without broken constants):

- **Plain bean:** an application class or interface that is not an enum, object, abstract/sealed/value class, sealed interface, or `@JsonSubTypes` type with ≥ 2 subtypes, whose supertypes are none of collection/map/`CharSequence`/number/date/`JsonNode`, and carrying no `@JsonValue`, `@JsonFormat`, `@JsonSerialize`, or wrapping type id.
- **Collections:** lists, sets, `SortedSet`, `Deque`, arrays, and `Iterable` generate element fields for `elementMatch { }`. A `Sequence` of a class is a **compile error** (Jackson decodes elements as maps — use `List` or `Set`).
- **No constants generated for:** `@JsonUnwrapped` properties and their inner fields, state classes with ≥ 2 `@JsonSubTypes`, properties with Jackson-opaque renaming/hiding (`@get:JvmName`, `@get:JvmSynthetic`, `@get:java.beans.Transient`, setter renames, ambiguous constructor-param annotations), `WRITE_ONLY` properties, `@JsonIgnoreType` properties, and `@Transient` / Java `transient` fields.
- **Custom query leaves:** if Jackson writes a bean via a module serializer as a scalar/opaque value, stop traversal with `wow { queryLeaves.add("com.example.Audience") }` or `"com.example.Order#extra"` (escape nested `$` as `\$` in Kotlin/Groovy strings). Every `schemaOverrides` key is automatically a query leaf.
- **Schema cross-check:** `generateWowManifestFragment` validates every generated constant against the compiled state schema and fails if a constant's path does not exist in the schema. For `@JsonAnyGetter`, place the annotation directly on the property getter (`@get:JsonAnyGetter`) or a non-property method so KSP and Jackson agree.

## Manifest names, codes, `$defs` keys, and `requires` {#manifest-names-codes-defs-keys-and-requires}

### Identifier grammars

Both the compiler and Manifest readers (`META-INF/wow/manifest.schema.json`, contract generator, TypeScript generator) enforce ASCII grammars because names appear in Kafka topics, URL paths, and `Wow-Wait` hops:

| Entry | Grammar | Example |
| --- | --- | --- |
| Context name | `[a-z][a-z0-9]*(?:-[a-z0-9]+)*` (no dots, no `--`; unique in Manifest) | `eshop-catalog` |
| Aggregate name | `[A-Za-z](?:[_-]?[A-Za-z0-9])*[_-]?` (no dots, no consecutive `_`/`-`; unique after lowercasing & folding `-` to `_`; `schedule` and `snapshot` reserved) | `order-item` |
| Command or event name | `[A-Za-z][A-Za-z0-9_-]*` or `wow(?:\.[A-Za-z][A-Za-z0-9_-]*)+` | `PlaceOrder`, `wow.lifecycle.DeleteAggregate` |
| Subscription name | `<Processor>.<HandlerOrSharedName>` | `OrderProcessSaga.onOrderSubmitted` |
| Error code | Dot-separated segments `[A-Za-z0-9][A-Za-z0-9_-]*` (cannot start with `wow.`) | `shop.cart.out-of-stock`, `404` |

`manifest.schema.json` also rejects non-32-bit integers, `stateRevision`/`retryAfter < 1`, non-required path variables, mismatched `retry`/`retryAfter`, access attributes named `owner` or `space`, and any `$defs` or inline service-route schema outside Wow's closed schema dialect (accepting unknown `x-wow-*` keywords and any string `format` for forward compatibility).

### `$defs` schema keys {#defs-schema-keys}

`$defs` keys are independent of JVM package names and call sites:

| Definition | Key | Example |
| --- | --- | --- |
| Aggregate state | `<context>.<aggregate>` | `shop.cart` |
| Command (mounted or not) or event | `<context>.<aggregate>.<name>` | `shop.cart.AddItem` |
| System command | System name | `wow.lifecycle.TransferOwner` |
| `me.ahoo.wow.api` model type | `wow.<subpath>` | `wow.result.CommandResult` |
| Value, enum, polymorphic type/subtype, route payload | `<context>.<name>` (`@Name`, else enclosing + simple name) | `shop.CartItem`, `shop.Payment.Card` |
| Parameterized type | `<key>(<arg1>,<arg2>?)` (platform args use simple name) | `shop.Page(shop.CartItem?)`, `shop.Box(String)` |

- Every non-scalar type (class, enum, polymorphic union or subtype, parameterized instantiation, and class-level `schemaOverrides` type) has a single canonical definition in `$defs` and is referenced via `$ref` regardless of whether it is used once or many times. Platform scalars, `Any`, `CharSequence`, Jackson trees, collections, and maps stay inline. Every class object emits `"properties"` (including `{}` when empty), and `const` is used solely for polymorphic type ids (single-value enums and `@AssertTrue`/`@AssertFalse` use `enum`).
- Two classes in one context colliding on a key stop the build (rename one with `@Name` or wrap it).
- JVM binary names live only in `x-wow-class` (kept in internal/contract Manifests, omitted on the public port), alongside Jackson-reader metadata keywords used by compatibility checks: `x-wow-given-up` (`@JsonIgnoreProperties`), `x-wow-json-alias` (`@JsonAlias`), and `x-wow-json-reader` (`own` / `partial` / `unwrapped`).
- Nullable references use `"anyOf": [{"type": "null"}, {"$ref": "#/$defs/<key>"}]` (nullable primitives use `"type": ["string", "null"]`). Hand-written `schemaOverrides` may also use `oneOf` or reverse order.
- Subscription command references (`derives`, `calls`, `rejected`, `committed`, `schedules`) resolve to wire names (`<context>.<aggregate>.<Command>` or `wow.*`) when known on the classpath, falling back to `#/$defs/<key>` otherwise (similarly for `source.eventSchemas`).

### `requires` feature markers

A Manifest (or a specific context/aggregate within it) may declare `requires` markers when semantics change. Every compliant reader (JVM host/build/peer contract, `@ahoo-wang/wow-client`'s `checkManifest`/`fetchManifest`, and `wow-generator`) refuses the entire Manifest on any unknown marker, naming the level, node, and marker. Adding a marker at any level is a **breaking** change; removing one is **additive**. Format 1 defines no markers yet.
