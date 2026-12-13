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

@file:Suppress("VariableNaming", "PropertyName", "ConstructorParameterNaming", "UnusedPrivateProperty")

package me.ahoo.wow.manifest.tools

import com.fasterxml.jackson.annotation.JsonAlias
import com.fasterxml.jackson.annotation.JsonAnyGetter
import com.fasterxml.jackson.annotation.JsonAnySetter
import com.fasterxml.jackson.annotation.JsonIgnore
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonIgnoreType
import com.fasterxml.jackson.annotation.JsonIncludeProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonUnwrapped
import kotlin.properties.Delegates

// The states of the round-trip matrix ([UnheldMatrixTest]): one minimal class for each way a state's member is
// written, each member a sourcing function can assign set by the test to a value its class does not give it.

/** A value object a state holds, written and read as a whole. */
data class MxLine(val sku: String = "")

@JvmInline
value class MxDept(val code: String)

// Names: Boolean `is`/`has` prefixes, `get` prefixes, acronyms, digits and underscores.
class MxIsFlags {
    var isActive: Boolean = false
    var isDeleted: Boolean = false
    var isOpen: Boolean = false
    var isA: Boolean = false
}

class MxPrefixed {
    var hasItems: Boolean = false
    var getaway: String = ""
    var getName: String = ""
}

class MxAcronyms {
    var URL: String = ""
    var aB: String = ""
    var x1y2: String = ""
    var snake_case: String = ""
    var _under: String = ""
    var a: Int = 0
}

// Annotations and their sites.
class MxRenamed {
    @JsonProperty("n1")
    var named: String = ""

    @get:JsonProperty("g1")
    var gotRenamed: String = ""

    @field:JsonProperty("f1")
    var fieldRenamed: String = ""

    @set:JsonProperty("s1")
    var setRenamed: String = ""

    @JsonAlias("old")
    var aliased: String = ""
}

class MxParamRenamed(@param:JsonProperty("p1") var paramRenamed: String = "")

class MxIgnoredSites {
    @JsonIgnore
    var ign1: Int = 0

    @get:JsonIgnore
    var ign2: Int = 0

    @set:JsonIgnore
    var ign3: Int = 0

    @field:JsonIgnore
    var ign4: Int = 0
}

// Visibility of a setter and of a whole property.
open class MxSetVisibility {
    var priv: Int = 0
        private set

    var intl: Int = 0
        internal set

    var prot: Int = 0
        protected set
}

open class MxWholeVisibility {
    private var whole: Int = 0
    internal var intlWhole: Int = 0
    protected var protWhole: Int = 0
}

// Kinds of members.
class MxKinds {
    lateinit var late: String
    var nullable: String? = null

    @JvmField
    var jvmField: Int = 0

    @get:JvmName("getPinCode")
    @set:JvmName("setPinCode")
    var pin: String = ""

    var delegated: Int by Delegates.observable(0) { _, _, _ -> }

    @Transient
    var transientVar: Int = 0

    var dept: MxDept = MxDept("d")
}

class MxCtor(var ctorVar: Int = 1, var ctorNullable: String? = null) {
    var body: Int = 0
}

// Inheritance.
open class MxBase {
    var baseVar: Int = 0
}

class MxSub : MxBase() {
    var subVar: Int = 0
}

open class MxOpenBase {
    open var overridden: Int = 0
}

class MxOverrider : MxOpenBase() {
    override var overridden: Int = 1
}

interface MxFace {
    var faceName: String
}

class MxFaceImpl : MxFace {
    override var faceName: String = ""
}

abstract class MxTallied {
    var count: Int
        get() = load()
        set(value) {
            store(value)
        }

    protected abstract fun load(): Int

    protected abstract fun store(value: Int)
}

class MxTally : MxTallied() {
    private var stored: Int = 0

    override fun load(): Int = stored

    override fun store(value: Int) {
        stored = value
    }
}

open class MxHiddenBase {
    private var shadowed: Int = 0
}

class MxHider : MxHiddenBase() {
    var shadowed: Int = 0
}

// Backing properties.
class MxBackedSetter {
    private var backing: Int = 0
    var viaSetter: Int
        get() = backing
        set(value) {
            backing = value
        }
}

class MxBackedCreator(viaCreator: Int = 0) {
    private var backingC: Int = viaCreator
    val viaCreator: Int get() = backingC
}

/** The creator may set any member: an ignored one beside it is taken, though its snapshot loses it. */
class MxBackedCreatorBeside(viaCreator: Int = 0) {
    private var backingC: Int = viaCreator
    val viaCreator: Int get() = backingC

    @JsonIgnore
    var ignoredBeside: Int = 0
}

class MxBackedList {
    private var lines: MutableList<MxLine> = mutableListOf()
    val linesView: List<MxLine> get() = lines
}

class MxBackedMap {
    private var tags: MutableMap<String, Int> = linkedMapOf()
    val tagsView: Map<String, Int> get() = tags
}

class MxBackedCount {
    private var counted: Int = 0
    val countedView: Int get() = counted
}

class MxPrivateSetList {
    var lines: List<MxLine> = emptyList()
        private set
}

// Values a state holds: a value object, an unwrapped member, a list's element.
class MxBoxed {
    var inner: Int = 0

    @JsonIgnore
    var boxIgnored: Int = 0
}

class MxBox(val box: MxBoxed = MxBoxed())

class MxPart {
    var partVar: Int = 0
}

class MxUnwrapping(@field:JsonUnwrapped val part: MxPart = MxPart())

class MxEntry {
    var entryVar: Int = 0
}

class MxListing(val entries: List<MxEntry> = listOf(MxEntry()))

// Explicitly marked members a snapshot holds all the same.
/** An ignored field whose getter and setter are named: Jackson writes and reads it through them. */
class MxMarkedButHeld {
    @field:JsonIgnore
    @get:JsonProperty
    @set:JsonProperty
    var kept: Int = 0
}

/** An ignored backing var behind a computed property with a setter, which sets it. */
class MxIgnoredBacking {
    @JsonIgnore
    private var backing: Int = 0

    var exposed: Int
        get() = backing
        set(value) {
            backing = value
        }
}

/** An ignored map behind an any-getter and an any-setter, which write and read its entries. */
class MxIgnoredEntries {
    @JsonIgnore
    private var entries: MutableMap<String, Int> = linkedMapOf()

    @JsonAnyGetter
    fun any(): Map<String, Int> = entries

    @JsonAnySetter
    fun set(key: String, value: Int) {
        entries[key] = value
    }
}

// #9213 shapes: READ_ONLY, allowGetters, @JsonIgnoreType, @JsonIncludeProperties, and EXTERNAL_PROPERTY type id.
class MxReadOnlyVar {
    var id: String = "i"

    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    var seen: Int = 0
}

@JsonIgnoreProperties(value = ["seen"], allowGetters = true)
class MxAllowGettersVar {
    var id: String = "i"
    var seen: Int = 0
}

@JsonIgnoreType
data class MxIgnoredValue(val text: String = "h")

class MxIgnoredTypeVar {
    var id: String = "i"
    var hidden: MxIgnoredValue = MxIgnoredValue()
}

@JsonIncludeProperties("id")
class MxIncludePropertiesOnly {
    var id: String = "i"
    var dropped: Int = 0
}

sealed interface MxExternalPayload {
    data class Text(val body: String = "a") : MxExternalPayload
}

/** Valid shape (#9213 round 4): EXTERNAL_PROPERTY type id beside mutable state members. */
class MxExternalTypeId {
    var kind: String = "text"

    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXTERNAL_PROPERTY, property = "kind")
    @JsonSubTypes(JsonSubTypes.Type(value = MxExternalPayload.Text::class, name = "text"))
    var payload: MxExternalPayload = MxExternalPayload.Text()
}
