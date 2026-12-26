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

package me.ahoo.wow.manifest.tools.schema

import com.fasterxml.jackson.annotation.JsonTypeInfo
import me.ahoo.wow.manifest.tools.model.DescribedClass
import me.ahoo.wow.manifest.tools.model.ValueClassJson
import me.ahoo.wow.manifest.tools.model.ValueClassTypes
import me.ahoo.wow.manifest.tools.model.ValueClassTypes.InPlace
import me.ahoo.wow.manifest.tools.model.WrittenModel
import me.ahoo.wow.manifest.tools.model.WrittenModels
import me.ahoo.wow.manifest.tools.model.WrittenNode
import me.ahoo.wow.manifest.tools.probe.GrowingWalk
import me.ahoo.wow.spi.json.StateJson
import me.ahoo.wow.spi.json.WowJson
import tools.jackson.databind.JavaType
import tools.jackson.databind.JsonNode
import tools.jackson.databind.annotation.JsonDeserialize
import tools.jackson.databind.annotation.JsonSerialize
import tools.jackson.databind.json.JsonMapper
import java.lang.reflect.Method
import java.util.IdentityHashMap

/**
 * The build's check of a value class that Wow's JSON writes and does not read back as the same value, or writes without
 * the type id that names what it holds (#11049). Wow's JSON writes and reads a value class as the value it holds, by
 * the type that value is declared as; these are the shapes in which nothing at run time tells that type:
 *
 * - a type argument that is not kept, of a generic value class that a property holds unboxed, and that JSON does not
 *   tell either ([ValueClassTypes]): a `Box<Item>` or a `Box<Long>` reads back as a map or an `Int`, a `Box<String>` as
 *   itself. Of a value that is only written, a computed property's, the argument matters where a type id would be left
 *   out: a `Box<Payment>`;
 * - a type id that has no place to stand: of a value class that declares one itself (`@JsonTypeInfo`), or that is a
 *   subtype of a type that does, or that a property gives one, and holds a scalar, a value with a type id of its own or
 *   one that may be written as `null`, or whose type id is deduced or is one of its properties, or that a property is
 *   declared as, so that the JVM holds only the value within. A value class that this one holds boxed is such a value too;
 * - what the `@JsonValue` member of a class with a type id gives, where that is a value class, as the member is declared
 *   or through a reference or another such member ([ValueClassTypes.inPlaceOf]): it is written with the class's type id
 *   alone, which a value with one of its own there is not read by, and without any where it may be `null` or where a
 *   boxed one has a `@JsonValue` function or holds a scalar;
 * - a value class that is itself a collection or a map, which Jackson writes as what it contains, and that holds none of
 *   its kind or has a `@JsonValue` function;
 * - a `@JsonValue` function, which the Kotlin module asks and writes what it gives by its class alone: a type id within
 *   the container it gives is left out, and one around the value class fails as it is written, that of a subtype or of
 *   the type the JVM holds a property as;
 * - of what is read, a value class with a `@JsonValue` function and no `@JsonCreator` or `@JsonDeserialize`, one a
 *   constructor takes whose property puts a type id beside it (`EXTERNAL_PROPERTY`), and one whose `@JsonCreator` does
 *   not read what is written: it takes other than one value, a type parameter of its own or another kind of JSON
 *   ([CreatorArguments]), or stands beside another; one that the `@JsonCreator` of a class with a `@JsonValue` member
 *   takes, which the JVM has it take as what it holds, or by a constructor whose mark Jackson does not see
 *   ([DelegatingCreators]); and one over an `Optional` that its property gives a type id, whose empty one is a `null`;
 * - of what a setter, a field or a `@JsonAnySetter` function reads, a property assigned in its class's body, a value
 *   class with any of these, and of such a function's one with a type id: the JVM types that member as what the value
 *   class holds, and Jackson asks nothing that the value class says;
 * - a type argument that grows at each level, which nothing here could follow to an end ([GrowingWalk]).
 *
 * A value class that another holds is held by the JVM as its own value, unless it is boxed there: nothing it says of its
 * JSON is asked, in writing or in reading, so it is taken for what it holds.
 *
 * What a class writes and reads beside its properties, by a `@JsonAnyGetter` and a `@JsonAnySetter`, is held to the same.
 *
 * The generation refuses such a value class on every class a command, an event, a state, a route's request or its
 * response reaches, before any schema override is consulted, since an override says what is written and does not change
 * what is read. A `@JsonSerialize` and a `@JsonDeserialize` of its author's, on the property or the value class, stand,
 * but for the latter where a property puts a type id beside the value class, of which it is not told.
 */
internal class UnreadValueClasses private constructor(
    private val reader: JsonMapper,
    private val models: WrittenModels,
) {
    /**
     * What becomes of a value: Wow reads it back; is to, and Jackson makes no reader for the class that holds it
     * ([UNREADABLE]); a caller of a route reads it; or it is only written.
     */
    private enum class Use { READ, UNREADABLE, ANSWERED, WRITTEN }

    private val types = ValueClassTypes(reader.typeFactory)
    private val held = HeldValueClasses(reader, types)
    private val arguments = CreatorArguments(reader, models)
    private val creators = DelegatingCreators(reader, types)
    private val problems = LinkedHashSet<String>()
    private val walkedTypes = HashSet<Triple<JavaType, Use, GivenTypeId?>>()
    private val walkedObjects = IdentityHashMap<WrittenNode.Object, MutableSet<Use>>()

    /**
     * Finds the problems of what a value of [type], held at [place], is written as; [given] is the type id that a
     * property's own annotation gives the value, or what it contains, null for none.
     */
    private fun walk(type: JavaType, use: Use, place: String, given: GivenTypeId? = null) {
        if (!walkedTypes.add(Triple(type, use, given))) return
        val model = models.of(type, StateJson.mapper, reader)
        walk(model, model.root, use, place, given)
    }

    private fun walk(model: WrittenModel, node: WrittenNode, use: Use, place: String, given: GivenTypeId? = null) {
        // A value class met as itself: its type id is of what it holds.
        if (ValueClassTypes.isValueClass(node.type)) {
            return walkValueClass(held.asItself(node.type, given = given), use, place)
        }
        when (node) {
            is WrittenNode.Bean -> walkObject(model, model.objectOf(node), use)
            is WrittenNode.Object -> walkObject(model, node, use)
            is WrittenNode.Array -> walk(model, node.element, use, place, given)
            is WrittenNode.Map -> walk(model, node.value, use, place, given)
            is WrittenNode.Reference -> walk(model, node.content, use, place, given)
            is WrittenNode.Union -> walkUnion(model, node, use, place, given)
            // Written by a member or a serializer of its own: the `@JsonValue` of a class.
            is WrittenNode.Declared -> walkMember(node.type, use, place, isTyped = given != null)
            is WrittenNode.Unknown -> when {
                node.isGrowing -> problems += "$place, a ${node.type.toCanonical()}, $GROWS"
                else -> walkMember(node.type, use, place)
            }
            is WrittenNode.Scalar, is WrittenNode.Enum, is WrittenNode.Tree -> Unit
        }
    }

    /** Each subtype of [union], a value class among them written with the type id that the union is. */
    private fun walkUnion(model: WrittenModel, union: WrittenNode.Union, use: Use, place: String, given: GivenTypeId?) {
        val family = union.type.rawClass.name
        val typeId = given?.copy(family = family) ?: union.typeId?.let { GivenTypeId(family, isToldByProperties(it)) }
        union.branches.forEach { branch ->
            val type = branch.node.type
            if (ValueClassTypes.isValueClass(type)) {
                walkValueClass(held.asItself(type, typeId), use, place)
            } else {
                // What a `@JsonValue` member gives is written in the branch's place, under the branch's type id.
                walk(model, branch.node, use, place, typeId.takeIf { branch.node is WrittenNode.Declared })
            }
        }
    }

    private fun isToldByProperties(typeId: WrittenNode.TypeId): Boolean =
        typeId.id == WrittenNode.TypeIdKind.DEDUCTION ||
            typeId.inclusion == WrittenNode.TypeIdInclusion.EXISTING_PROPERTY

    private fun walkObject(model: WrittenModel, owner: WrittenNode.Object, use: Use) {
        if (!walkedObjects.computeIfAbsent(owner) { HashSet() }.add(use)) return
        for (property in owner.properties) {
            val place = "${owner.type.rawClass.name}#${property.internalName}"
            val valueClass = held.by(owner.type, property)
            val read = if (property.read != null && owner.readsProperties) use else unreadIn(owner, use)
            // A reader of the property's own answers for all that it reads, which a type id beside that is no part of.
            val isTypedBeside = read == Use.READ && valueClass?.property?.isTypedOutside == true
            val propertyUse = if (property.readWhole && !isTypedBeside) Use.WRITTEN else read
            if (valueClass == null) {
                walk(model, property.node, propertyUse, place, held.givenBy(owner.type.rawClass, property))
            } else {
                walkValueClass(valueClass, propertyUse, place)
            }
            property.convertedFrom?.let { walk(it, use, place) }
        }
        walkAnyValues(owner, use)
        owner.convertedFrom?.let { walk(it, use, owner.type.rawClass.name) }
    }

    /** What becomes of a value that [owner], of which it is [use], writes and does not read. */
    private fun unreadIn(owner: WrittenNode.Object, use: Use): Use =
        if (owner.readerKind == WrittenNode.ReaderKind.UNREADABLE && use == Use.READ) Use.UNREADABLE else Use.WRITTEN

    /**
     * What [owner] writes beside its properties, the values of its `@JsonAnyGetter`'s map, and what its `@JsonAnySetter`
     * reads. They are one value where both are of one type, else one that is only written and one that is read.
     */
    private fun walkAnyValues(owner: WrittenNode.Object, use: Use) {
        val getter = owner.open?.anyGetter?.let {
            DescribedClass(owner.type.rawClass, StateJson.mapper).writing.findAnyGetter()
        }
        val setter = owner.anySetter?.takeIf { owner.readsProperties }
            ?.let { DescribedClass(it, reader).reading.findAnySetterAccessor() }
            ?.takeUnless { ValueClassJson.isReaderOfContent(it.getAnnotation(JsonDeserialize::class.java)) }
        val written = getter?.let { held.valuesOf(it, owner.type) }
        val read = setter?.let { held.valuesReadBy(it, owner.type) }
        val place = "${owner.type.rawClass.name}#${owner.open?.anyGetter ?: setter?.name}"
        if (written != null && written != read?.declared) {
            walk(written, unreadIn(owner, use), place, GivenTypeId.of(getter.getAnnotation(JsonTypeInfo::class.java)))
        }
        if (read != null) {
            if (read.property == null) walk(read.declared, use, place, read.given) else walkValueClass(read, use, place)
        }
    }

    private fun walkValueClass(held: HeldValueClass, use: Use, place: String) {
        val valueClass = held.valueClass
        val isWrittenByItself = held.property?.isWrittenByItself == true ||
            ValueClassJson.isWriter(valueClass.getAnnotation(JsonSerialize::class.java))
        val isReadByItself = held.property?.isReadUnboxed != true && isReadByItself(valueClass)
        val valueUse = if (isReadByItself) Use.WRITTEN else use
        // First that its type arguments end: the others follow them.
        val lost = growthProblem(held).takeUnless { isWrittenByItself && valueUse == Use.WRITTEN }
            ?: writeProblem(held).takeUnless { isWrittenByItself }
            ?: besideProblem(held, use)
            ?: creatorProblem(held, use, isWrittenByItself)
            ?: readProblem(held, use)
            ?: argumentProblem(held, valueUse, isWrittenByItself)
        if (lost != null) {
            problems += "$place, a ${held.declared.toCanonical()}, $lost"
            return
        }
        walkWithin(held, valueUse, place, isWrittenByItself)
        // What its `@JsonCreator` takes is read in its place.
        if (isReadByItself && !ValueClassJson.isReader(valueClass.getAnnotation(JsonDeserialize::class.java))) {
            ValueClassJson.creatorOf(valueClass)?.genericParameterTypes?.forEach {
                walk(reader.typeFactory.constructType(it), use, place)
            }
        }
    }

    /** What a value class is written as. */
    private fun walkWithin(held: HeldValueClass, use: Use, place: String, isWrittenByItself: Boolean) {
        when {
            isWrittenByItself -> Unit
            ValueClassJson.functionOf(held.valueClass) != null -> walkMember(held.declared, use, place)
            else -> walk(types.innermostHeldBy(held.declared), use, place, held.given)
        }
    }

    /** What a class with a `@JsonValue` member is written as, under a type id where the class has one or [isTyped]. */
    private fun walkMember(type: JavaType, use: Use, place: String, isTyped: Boolean = false) {
        val member = types.memberOf(type) ?: return
        val hasTypeId = isTyped || PolymorphicTypes.hasTypeId(type.rawClass)
        val lost = (if (hasTypeId) placeProblem(type) else null) ?: if (use == Use.READ) takenProblem(type) else null
        if (lost == null) walk(member, use, place) else problems += "$place, $lost"
    }

    /**
     * Why nothing here could follow the type arguments of a value class to an end, itself or in what its `@JsonValue`
     * function gives; null where it can. Of what no type argument hides, the refusals before this one tell
     * (`requireEarly`).
     */
    private fun growthProblem(held: HeldValueClass): String? =
        listOfNotNull(held.declared.takeIf { it.hasGenericTypes() }, types.memberOf(held.declared))
            .firstNotNullOfOrNull { type -> GrowingWalk(models).also { it.walk(type, "it") }.found.firstOrNull() }
            ?.let { "$GROWS: $it" }

    /** Why a value class is not written as a value that is read back as itself; null for one that is. */
    private fun writeProblem(held: HeldValueClass): String? =
        typeIdProblem(held) ?: containerProblem(held) ?: functionProblem(held)

    /**
     * What is written in the place of a [type], itself the first ([ValueClassTypes.inPlaceOf]), to one whose type
     * arguments grow: the walk of what [type] holds tells of that one.
     */
    private fun placesOf(type: JavaType): List<InPlace> = types.inPlaceOf(type).takeWhile { place ->
        (models.of(place.type, StateJson.mapper, reader).root as? WrittenNode.Unknown)?.isGrowing != true
    }.toList()

    /** What is written in the place of the first of [places] and has a type id, which the first's is written instead of. */
    private fun typedIn(places: List<InPlace>): JavaType? =
        places.drop(1).firstOrNull { PolymorphicTypes.hasTypeId(it.type.rawClass) }?.type

    /** The value class among [places] that its `@JsonValue` function is asked of, by which no type id is written. */
    private fun askedIn(places: List<InPlace>): JavaType? = places.firstOrNull { types.isAsked(it.type) }?.type

    private fun nullIn(places: List<InPlace>): JavaType? = places.firstOrNull { it.mayBeNull }?.type

    /**
     * What a value class among [places] holds and may be a scalar that Jackson writes without the type id it is given
     * ([WRITTEN_BARE]). One that a member gives has the type id written around it, and so has a number or a text that
     * the JVM holds as one of any class ([WRITTEN_BY_BOUND]).
     */
    private fun bareIn(places: List<InPlace>): JavaType? = places.zipWithNext().firstOrNull { (holder, value) ->
        val held = value.type.rawClass
        ValueClassTypes.isValueClass(holder.type) && WRITTEN_BARE.any { held.isAssignableFrom(it) } &&
            !(held in WRITTEN_BY_BOUND && types.keptUnboxed(holder.type).rawClass == held)
    }?.second?.type

    /**
     * Why a value class that the `@JsonValue` member of [type] gives, a class written with a type id, is not written
     * beside that one, or takes the place of a type id that is read; null for one that is written whole, and where no
     * value class is given.
     */
    private fun placeProblem(type: JavaType): String? {
        val places = placesOf(type)
        val given = places.firstNotNullOfOrNull { it.unboxed ?: it.type.takeIf(ValueClassTypes::isValueClass) }
            ?: return null
        val typed = typedIn(places)
        val asked = askedIn(places)
        val nullable = nullIn(places)
        val bare = bareIn(places)
        val reason = when {
            typed != null -> "a ${typed.toCanonical()} is read by one of its own, which Jackson does not write beside it"
            asked != null ->
                "the @JsonValue function ${functionNameOf(asked)} of ${asked.rawClass.name} says what is written, " +
                    "beside which Jackson writes no type id"
            nullable != null ->
                "a ${nullable.toCanonical()} there may be written as null, beside which no type id can stand"
            bare != null -> "Jackson writes the ${bare.toCanonical()} it holds without one"
            else -> return null
        }
        return "a ${given.toCanonical()}, is given by the @JsonValue member of ${type.rawClass.name}, which has a type " +
            "id, and $reason: give a class that has it as a property"
    }

    /**
     * Why the `@JsonCreator` by which [type], a class with a `@JsonValue` member, is read from what that gives does not
     * read it: it takes a value class, and the JVM has it take what that one holds, or Kotlin marks it where Jackson
     * does not look ([DelegatingCreators]). Null where it does.
     */
    private fun takenProblem(type: JavaType): String? = creators.unboxedBy(type)?.let { taken ->
        "a ${taken.toCanonical()}, is taken by the @JsonCreator of ${type.rawClass.name} as what it holds, and Jackson " +
            "gives that the value class: let it take a ${types.innermostHeldBy(taken).toCanonical()}"
    } ?: creators.unseenBy(type)?.let { taken ->
        "a ${taken.toCanonical()}, is taken by a @JsonCreator constructor of ${type.rawClass.name} whose mark Jackson " +
            "does not see, as of any that takes a value class and has a default value or stands beside the primary one: " +
            "mark a function of its companion that takes what is written"
    }

    /** Why the type id of a value class that has one is not written, or not where it is read; null for any other. */
    private fun typeIdProblem(held: HeldValueClass): String? {
        val own = GivenTypeId.ownOf(held.valueClass)
        val typeId = held.typeId ?: own ?: return null
        val places = placesOf(held.declared)
        val asked = askedIn(places)
        val nullable = nullIn(places)
        val scalar = places.firstOrNull { !ValueClassTypes.isValueClass(it.type) }?.type?.takeIf(::isScalar)
        // One held boxed, or the value itself: its type id is asked, and this one is written in its place.
        val untold = typedIn(places) ?: scalar ?: bareIn(places)
        return when {
            own?.family == held.valueClass.name ->
                "declares a type id (@JsonTypeInfo) itself, which is not written of a property"
            held.property?.isUnboxed == true ->
                "is held as itself, which is written without the type id that ${typeId.family} reads it by: hold a " +
                    typeId.family
            typeId.isToldByProperties ->
                "is a subtype of ${typeId.family}, whose type id is told by a subtype's own properties, and a value " +
                    "class writes those of what it holds"
            asked != null ->
                "is a subtype of ${typeId.family} and is written as the @JsonValue function " +
                    "${functionNameOf(asked)} of ${asked.rawClass.name} says, beside which Jackson writes no type id"
            untold != null ->
                "is a subtype of ${typeId.family} and holds a ${untold.toCanonical()}, beside which its type id is " +
                    "not read"
            nullable != null ->
                "is a subtype of ${typeId.family} and holds a ${nullable.toCanonical()} that may be written as null, " +
                    "beside which its type id cannot stand"
            else -> null
        }
    }

    /** The name of the `@JsonValue` function that [type], a value class, has. */
    private fun functionNameOf(type: JavaType): String =
        ValueClassJson.nameOf(checkNotNull(ValueClassJson.functionOf(type.rawClass)))

    /**
     * Why what the `@JsonValue` function of a value class gives is written without a type id, or not at all; null for one
     * written whole, and for a value class of no such function.
     */
    private fun functionProblem(held: HeldValueClass): String? {
        val function = ValueClassJson.functionOf(held.valueClass) ?: return null
        val given = checkNotNull(types.memberOf(held.declared))
        val name = ValueClassJson.nameOf(function)
        return when {
            held.property?.isTyped ?: (held.given != null) ->
                "is written as its @JsonValue function $name says, beside which Jackson writes no type id, where " +
                    "what it holds has one"
            !types.isWrittenByClass(given) ->
                "is written as its @JsonValue function $name says, by the class alone of what that gives, a " +
                    "${given.toCanonical()}, and so without the type id of what it contains: give a class that has " +
                    "it as a property"
            else -> null
        }
    }

    /**
     * Why the `@JsonCreator` of a value class does not read what Wow's JSON writes of it; null where it does, and where
     * none is asked.
     */
    private fun creatorProblem(held: HeldValueClass, use: Use, isWrittenByItself: Boolean): String? {
        val valueClass = held.valueClass
        val isRead = use == Use.READ || use == Use.UNREADABLE
        val isAsked = held.property?.isReadUnboxed != true &&
            !ValueClassJson.isReader(valueClass.getAnnotation(JsonDeserialize::class.java))
        if (!isRead || !isAsked) return null
        val creators = ValueClassJson.creatorsOf(valueClass)
        return when {
            creators.any { it.parameterCount != 1 } ->
                "has a @JsonCreator of other than one parameter, by which no value class is read"
            use == Use.UNREADABLE || creators.isEmpty() -> null
            creators.size > 1 ->
                "has ${creators.size} @JsonCreators, ${creators.joinToString { ValueClassJson.nameOf(it) }}, neither " +
                    "of which is the one to read it by: keep one"
            else -> argumentProblem(held, creators.single(), isWrittenByItself)
        }
    }

    /** Why [creator], the one of a value class, does not take what is written; null where it does. */
    private fun argumentProblem(held: HeldValueClass, creator: Method, isWrittenByItself: Boolean): String? {
        val name = ValueClassJson.nameOf(creator)
        ValueClassJson.unknownParameterOf(creator)?.let {
            return "is read by its @JsonCreator $name, whose type parameter $it Jackson knows nothing of: name it as " +
                "the value class's own and give a value class of it, or take a type without one"
        }
        if (isWrittenByItself || ValueClassJson.functionOf(held.valueClass) != null) return null
        val written = types.innermostHeldBy(held.declared)
        val taken = reader.typeFactory.resolveMemberType(creator.genericParameterTypes.single(), held.declared.bindings)
        if (arguments.reads(written, taken)) return null
        return "is written as the ${written.toCanonical()} it holds and read by its @JsonCreator $name, which takes a " +
            "${taken.toCanonical()} and does not read every such value: take what is written, or write what it takes " +
            "by a @JsonValue function"
    }

    /**
     * Why a value class that is itself a collection or a map is not written as what it holds; null for any other, and
     * for one that holds another of its kind, which Wow's JSON writes and reads in its place.
     */
    private fun containerProblem(held: HeldValueClass): String? {
        val type = held.declared
        if (!type.isContainerType) return null
        val kept = types.keptBy(type)
        val isOfItsKind = if (type.isMapLikeType) kept.isMapLikeType else kept.isCollectionLikeType
        val kind = if (type.isMapLikeType) "a map" else "a collection"
        val function = ValueClassJson.functionOf(held.valueClass)
        return when {
            function != null ->
                "is itself $kind, which is written as what it contains, and its @JsonValue function " +
                    "${ValueClassJson.nameOf(function)} is not asked"
            !isOfItsKind || types.mayHoldNull(type) ->
                "is itself $kind, which is written as what it contains, and holds a " +
                    "${types.heldBy(type).toCanonical()} that is not always $kind, by which it would be read"
            else -> null
        }
    }

    /** Whether Wow's JSON writes a value of [type], which is no reference, as no object and no array. */
    private fun isScalar(type: JavaType): Boolean = when {
        type.isContainerType || JsonNode::class.java.isAssignableFrom(type.rawClass) -> false
        else -> type.isPrimitive || type.isEnumType || !type.hasGenericTypes() && StateJson.isPlatform(type.rawClass)
    }

    /** Why Wow's JSON does not read what it wrote of a value class that it is to read; null for one it does. */
    private fun readProblem(held: HeldValueClass, use: Use): String? {
        val function = ValueClassJson.functionOf(held.valueClass)
        val isAnySetter = held.property?.isAnySetter == true
        val saysHowItIsRead = ValueClassJson.saysHowItIsRead(held.valueClass)
        return when {
            use != Use.READ -> null
            // Its getter writes the type id. A property's is not written at all, and is refused before.
            isAnySetter && (saysHowItIsRead || PolymorphicTypes.hasTypeId(held.valueClass)) ->
                "is a parameter of the @JsonAnySetter function of its class, which takes what it holds, a " +
                    "${held.read.toCanonical()}, and none of its own type id, @JsonValue, @JsonCreator and " +
                    "@JsonDeserialize is asked: put the @JsonAnySetter on a map of it"
            held.property?.isReadUnboxed == true && saysHowItIsRead ->
                "is assigned in the body of its class, where a setter or a field reads what it holds, a " +
                    "${held.read.toCanonical()}, and none of its own @JsonValue, @JsonCreator and " +
                    "@JsonDeserialize is asked: take it by the constructor"
            ValueClassJson.isReader(held.valueClass.getAnnotation(JsonDeserialize::class.java)) -> null
            function != null && ValueClassJson.creatorsOf(held.valueClass).isEmpty() ->
                "is written as its @JsonValue function ${ValueClassJson.nameOf(function)} says and read as what " +
                    "it holds, since it has no @JsonCreator and no @JsonDeserialize"
            function == null -> emptyProblem(held)
            else -> null
        }
    }

    /**
     * Why the type id that a property puts beside a value class is read by nothing; null where it puts none there. No
     * deserializer of its author's is told of it either, of the value class or of the property.
     */
    private fun besideProblem(held: HeldValueClass, use: Use): String? =
        if (use != Use.READ || held.property?.isTypedOutside != true) {
            null
        } else {
            "is taken by the constructor and has its type id beside it (EXTERNAL_PROPERTY), where the value class is " +
                "read without it"
        }

    /**
     * Why a value class that holds a reference to what a property gives a type id does not read back where that is empty;
     * null for any other, and where a setter reads the reference itself.
     */
    private fun emptyProblem(held: HeldValueClass): String? {
        if (held.given == null || held.property?.isReadUnboxed == true) return null
        val reference = types.innermostHeldBy(held.declared).takeIf { it.isReferenceType } ?: return null
        return "holds a ${reference.toCanonical()}, which is written as null where it is empty, without the type id that " +
            "its property gives and as no value class is read: hold the value itself, and make the property nullable"
    }

    /** Why the argument of a generic value class is not kept, for what [use] makes of it; null where it is. */
    private fun argumentProblem(held: HeldValueClass, use: Use, isWrittenByItself: Boolean): String? {
        val isWrittenByWow = !isWrittenByItself && ValueClassJson.functionOf(held.valueClass) == null
        val isRead = use == Use.READ || use == Use.ANSWERED
        val loss = (if (isRead) types.readLoss(held.declared, held.read) else null)
            ?: (if (isWrittenByWow) types.typeIdLoss(held.declared, held.written) else null)
            ?: return null
        return "of whose ${loss.declared.toCanonical()} in ${loss.wrapper.rawClass.name} the JVM keeps a " +
            loss.kept.toCanonical()
    }

    /** Whether the value class [type] says itself how it is read, whatever its type arguments are. */
    private fun isReadByItself(type: Class<*>): Boolean =
        ValueClassJson.isReader(type.getAnnotation(JsonDeserialize::class.java)) ||
            ValueClassJson.creatorOf(type)?.genericParameterTypes?.all { ValueClassJson.typeVariablesOf(it).isEmpty() } == true

    companion object {
        private const val GROWS = "holds a type whose arguments grow at each level"

        /**
         * The scalars that Jackson writes without the type id it is given, as JSON tells their types. A value held as a
         * supertype of one, a `Number`, may be one.
         */
        private val WRITTEN_BARE: Set<Class<*>> = setOf(
            String::class.java,
            Int::class.javaObjectType,
            Boolean::class.javaObjectType,
            Double::class.javaObjectType,
        )

        /**
         * The supertypes of those by whose own serializer Jackson writes a value class that the JVM has hold one
         * (`value class Amount(val number: Number)`), and the type id with it. Held as a type argument (`Box<Number>`),
         * a value is written by its own class.
         */
        private val WRITTEN_BY_BOUND: Set<Class<*>> = setOf(Number::class.java, CharSequence::class.java)

        /**
         * Fails with [problem] when any value class is so held by what the classes given reach: [stored], the states and
         * the events, [sent], the commands and the requests, and [responses].
         */
        fun refuse(
            stored: Collection<Class<*>>,
            sent: Collection<Class<*>>,
            responses: Collection<Class<*>>,
            models: WrittenModels,
        ) {
            val found = problems(stored, StateJson.mapper, Use.READ, models) +
                problems(sent, WowJson.mapper, Use.READ, models) +
                problems(responses, StateJson.mapper, Use.ANSWERED, models)
            check(found.isEmpty()) { problem(found) }
        }

        private fun problems(
            roots: Collection<Class<*>>,
            reader: JsonMapper,
            use: Use,
            models: WrittenModels,
        ): Set<String> {
            val walk = UnreadValueClasses(reader, models)
            roots.distinct().forEach { walk.walk(reader.constructType(it), use, it.name) }
            return walk.problems
        }

        /** The failure of [problems]: each value class, why, and the way out. */
        private fun problem(problems: Set<String>): String =
            "Value classes that Wow's JSON writes and does not read back as the same value, or writes without the type " +
                "id of what they hold: ${problems.joinToString("; ")}. Hold the wrapped type itself instead of the " +
                "value class, or a value class that names the type (value class Boxed(val value: Item), not " +
                "Box<Item>); no schema override lets it through."
    }
}
