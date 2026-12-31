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

package me.ahoo.wow.query.tck

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.AccessPredicate.AllOf
import me.ahoo.wow.api.access.AccessPredicate.Allowed
import me.ahoo.wow.api.access.AccessPredicate.AnyOf
import me.ahoo.wow.api.access.AccessPredicate.Comparison
import me.ahoo.wow.api.access.AccessPredicate.Denied
import me.ahoo.wow.api.access.AccessPredicate.Not
import me.ahoo.wow.api.access.AccessPredicate.Unknown
import me.ahoo.wow.api.access.ScopeAccess
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.AndFilter
import me.ahoo.wow.api.query.EqualFilter
import me.ahoo.wow.api.query.ExistsFilter
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.IsNotNullFilter
import me.ahoo.wow.api.query.IsNullFilter
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.NorFilter
import me.ahoo.wow.api.query.NotExistsFilter
import me.ahoo.wow.api.query.OrFilter
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.SnapshotProperties
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.query.admission.QueryAdmission
import me.ahoo.wow.query.backend.QueryBackend
import me.ahoo.wow.query.backend.QueryBackendBinding
import me.ahoo.wow.query.backend.list
import me.ahoo.wow.query.policy.AccessFilters
import me.ahoo.wow.query.schema.BeanQuerySchemaSource
import me.ahoo.wow.query.schema.DefaultQueryModelSchemaProvider
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.schema.QuerySchemaContext
import me.ahoo.wow.query.schema.QuerySchemaDeclaration
import me.ahoo.wow.query.schema.QuerySchemaRegistration
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.query.schema.querySchema
import me.ahoo.wow.spi.access.AccessValues
import me.ahoo.wow.spi.json.WowJson
import me.ahoo.wow.spi.snapshot.SnapshotRecord
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import tools.jackson.databind.JsonNode
import tools.jackson.databind.node.ObjectNode
import java.util.UUID

/**
 * The access filter contract: every snapshot query backend answers an access policy's filter ([AccessFilters]) as the
 * kernel evaluates the policy ([AccessPredicate.allows]), so a policy grants the same aggregates whether a query, a
 * point read or a command asks. A backend's test extends it, stores the records each test gives in [store], and
 * supplies its binding of an aggregate type in [binding]; on the in-memory backend it is the matrix that holds the
 * kernel's evaluator to the point reads', on the others the access attributes' push-down. A snapshot store keeps no
 * record not stamped ([keepsUnstamped]).
 *
 * Each record holds an aggregate's access attributes as its snapshot does: the built-in owner and space as [owner]
 * and [space] (`ownerId` and `spaceId`; an event stream's `access.owner` and `access.space`), each declared attribute
 * under [fieldOf] it, `access.<name>` by default, its value as stored ([accessTree]: a string, an enum by its name, an
 * integer as a long, a boolean, a multiple attribute a sorted array of distinct values, an explicit null for one
 * without a value), and no key for an attribute declared since it was stamped: a record written before the attribute
 * was declared. A record not yet stamped has a null `access`.
 *
 * The rule of a missing key (#7370): a comparison of a declared attribute a record holds no key of holds neither way,
 * `IS_NULL` included, as a comparison with a claim the caller does not hold ([AccessPredicate.Unknown]); the expected
 * rows read each record so ([grants]). A state holds every declared attribute, so the kernel's evaluation of a state
 * ([AccessPredicate.allows]) never meets one. The built-in owner and space have no such case: every stamp holds them,
 * and a missing one is null. On a store that keeps
 * such records ([keepsUnstamped]) every filter is guarded by `IS_NOT_NULL` of [access], as the query assembly guards an
 * events query, so a record not stamped is never read, not even by a check of absence; on a snapshot store, whose
 * records are always stamped, there is no guard, as the assembly sends none for snapshots.
 *
 * The matrix covers each operator of one value and of several, negated or not, on present values, on values a record
 * lacks and on a record not stamped, with claims the caller holds and those it does not: a negation over a missing
 * value never grants (a document store's `$nor` matches a missing field, which the guard of each negation excludes).
 */
@WowSpi
abstract class AccessFilterSpec {
    /** Stores [records], all of [type], where the backend under test reads them. */
    protected abstract suspend fun store(type: AggregateType, records: List<AccessRecord>)

    /** The query backend of [type]'s snapshots, with its storage adapter. */
    protected abstract fun binding(type: AggregateType): QueryBackendBinding<QueryBackend>

    /** The field of the access attributes, null on a record not stamped: `access`. */
    protected open val access: QueryField<*> = QueryField(ACCESS)

    /** The field the attribute [name] is stored under: `access.<name>`. */
    protected open fun fieldOf(name: String): QueryField<*> = QueryField("${access.path}.$name")

    /**
     * Whether the store keeps a record not yet stamped, one whose `access` is null. A snapshot store does not: a
     * snapshot's attributes are always recorded (`SnapshotRecord.access` is never null, and a table's column is
     * `NOT NULL DEFAULT '{}'`), so it stores the matrix's record not stamped as one stamped with no attributes, and the
     * matrix expects for it what the kernel grants that record.
     */
    protected open val keepsUnstamped: Boolean = true

    /** The field of the built-in owner: a snapshot's `ownerId`. */
    protected open val owner: QueryField<*> = SnapshotProperties.OWNER_ID

    /** The field of the built-in space: a snapshot's `spaceId`. */
    protected open val space: QueryField<*> = SnapshotProperties.SPACE_ID

    /** The aggregate type of this test: a fresh context, so each test has its own records. */
    protected val type: AggregateType =
        AggregateType("tck_" + UUID.randomUUID().toString().replace("-", "").take(CONTEXT_SUFFIX), "document")

    /**
     * An aggregate's access attributes: its [id], its [owner] and [space], and the [values] of its declared
     * attributes by name (a multiple one's a collection, an enum's its constant), null for one without a value, no key
     * for one declared since the record was stamped; [stamped] false for a record holding no attribute at all.
     */
    class AccessRecord(
        val id: String,
        val owner: String? = null,
        val space: String? = null,
        val values: Map<String, Any?> = emptyMap(),
        val stamped: Boolean = true,
    )

    /**
     * [record]'s declared attributes as its snapshot's `access` holds them: an integer a long, a multiple attribute
     * its distinct values sorted, one without a value an explicit null, one declared since no key; null for a record
     * not stamped.
     */
    protected fun accessTree(record: AccessRecord): ObjectNode? {
        if (!record.stamped) return null
        val tree = WowJson.mapper.createObjectNode()
        record.values.forEach { (name, value) ->
            if (value == null) tree.putNull(name) else tree.set(name, treeOf(stored(value)))
        }
        return tree
    }

    /**
     * [record] as the snapshot of it a snapshot store writes, in [type]: its owner and space its scope, its declared
     * attributes in their stored form, none on a record not stamped ([keepsUnstamped]).
     */
    protected fun snapshotOf(type: AggregateType, record: AccessRecord): SnapshotRecord = SnapshotRecord(
        ref = type.ref(SNAPSHOT_TENANT, record.id),
        version = 1,
        schemaFingerprint = "tck",
        state = "{}",
        scope = Scope(record.owner, record.space),
        firstEventTime = 0,
        lastEventTime = 0,
        access = AccessValues.of(accessTree(record)).orEmpty(),
        appendId = "append-1",
    )

    @TestFactory
    fun `access filter matrix`(): List<DynamicTest> = matrix(RECORDS)

    /**
     * The matrix over records none of which holds a value of an attribute but its department (#7475): each other one
     * null, the empty set, or missing. A store that maps an attribute as it meets a value of it, as Elasticsearch maps
     * `access`, has met none; each comparison is still answered as the kernel evaluates it, not refused.
     */
    @TestFactory
    fun `access filter matrix over attributes no record holds a value of`(): List<DynamicTest> = matrix(UNHELD)

    /** Stores [given] (a record not stamped stamped with none where the store keeps none) and runs [CASES] on it. */
    private fun matrix(given: List<AccessRecord>): List<DynamicTest> {
        val records = if (keepsUnstamped) {
            given
        } else {
            given.map { if (it.stamped) it else AccessRecord(it.id, it.owner, it.space, it.values) }
        }
        val schema = runBlocking {
            store(type, records)
            schemaOf(binding(type))
        }
        val backend = binding(type).backend
        return CASES.map { (name, predicate) ->
            DynamicTest.dynamicTest(name) {
                val expected = records.filter { record -> grants(predicate, record) }.map { it.id }
                val compiled = AccessFilters.compile(predicate, ::fieldOf)
                val filter = if (keepsUnstamped) AndFilter(listOf(IsNotNullFilter(access), compiled)) else compiled
                val actual = runBlocking {
                    backend.list(QueryAdmission.Trusted.list(ListQuery(filter, limit = records.size + 1), schema))
                        .toList().map { it.path("aggregateId").stringValue() }
                }
                actual.toSet().assert().describedAs("$name as $filter").isEqualTo(expected.toSet())
            }
        }
    }

    /**
     * A caller's `EXISTS` and `NOT_EXISTS` of a declared attribute read whether the record holds its key, null or not
     * (#7370): `level` has a value in `d1` and `d2`, is null in `d3`, and is missing from `d4` and `d6`, written before
     * it was declared; `department` is null in `d3` only. On every backend alike, as the policy's `IS_NULL` relies on.
     */
    @TestFactory
    fun `exists of a declared attribute`(): List<DynamicTest> {
        val records = if (keepsUnstamped) {
            RECORDS
        } else {
            RECORDS.map { if (it.stamped) it else AccessRecord(it.id, it.owner, it.space, it.values) }
        }
        val schema = runBlocking {
            store(type, records)
            schemaOf(binding(type))
        }
        val backend = binding(type).backend
        fun case(name: String, filter: FilterExpression, holds: (AccessRecord) -> Boolean) =
            DynamicTest.dynamicTest(name) {
                val expected = records.filter { it.stamped && holds(it) }.map { it.id }
                val guarded = if (keepsUnstamped) AndFilter(listOf(IsNotNullFilter(access), filter)) else filter
                val actual = runBlocking {
                    backend.list(QueryAdmission.Trusted.list(ListQuery(guarded, limit = records.size + 1), schema))
                        .toList().map { it.path("aggregateId").stringValue() }
                }
                actual.toSet().assert().describedAs("$filter").isEqualTo(expected.toSet())
            }
        val presence = listOf("level", "department").flatMap { name ->
            listOf(true, false).map { exists ->
                val filter = if (exists) ExistsFilter(fieldOf(name)) else NotExistsFilter(fieldOf(name))
                case("${if (exists) "exists" else "not exists"} $name", filter) { (name in it.values) == exists }
            }
        }
        // #7425: the pair a policy's IS_NULL of a declared attribute is, which a backend may answer as one predicate,
        // holds the same alone, under a NOR, inside an OR and beside other operands of its AND.
        val level = fieldOf("level")
        val pair = AndFilter(listOf(ExistsFilter(level), IsNullFilter(level)))
        val nullLevel = { record: AccessRecord -> "level" in record.values && record.values["level"] == null }
        val hr = EqualFilter(fieldOf("department"), "hr")
        val pairs = listOf(
            case("exists and is null", pair, nullLevel),
            case("exists and is null, under a NOR", NorFilter(listOf(pair))) { !nullLevel(it) },
            case("exists and is null, inside an OR", OrFilter(listOf(pair, hr))) {
                nullLevel(it) || it.values["department"] == "hr"
            },
            case(
                "exists and is null, beside another operand of the AND",
                AndFilter(listOf(EqualFilter(owner, "alice"), ExistsFilter(level), IsNullFilter(level))),
            ) { nullLevel(it) && it.owner == "alice" },
            case(
                "exists and is null, beside a non-matching sibling operand of the AND",
                AndFilter(listOf(EqualFilter(owner, "bob"), ExistsFilter(level), IsNullFilter(level))),
            ) { nullLevel(it) && it.owner == "bob" },
        )
        return presence + pairs
    }

    /** The field of [attribute]: the built-ins' system fields, a declared one's [fieldOf]. */
    private fun fieldOf(attribute: AccessAttribute<*, *>): QueryField<*> = when (attribute) {
        AccessAttribute.OWNER -> owner
        AccessAttribute.SPACE -> space
        else -> fieldOf(attribute.name)
    }

    private suspend fun schemaOf(binding: QueryBackendBinding<QueryBackend>): QueryModelSchema {
        val context = QuerySchemaContext(QueryModelRef.Snapshot(type))
        return DefaultQueryModelSchemaProvider(
            context,
            listOf(BeanQuerySchemaSource(listOf(QuerySchemaRegistration(context, declaration())))),
            binding.storage,
        ).schema()
    }

    /**
     * The declared attributes' fields ([DatasetAccessSpec.ATTRIBUTES]), as the Manifest types them: what a backend that
     * maps its fields before it stores a record declares first.
     */
    protected fun declaration(): QuerySchemaDeclaration = querySchema {
        DatasetAccessSpec.ATTRIBUTES.forEach { attribute ->
            val type = when (attribute.type) {
                AccessAttributeManifest.Type.STRING -> QueryValueType.STRING
                AccessAttributeManifest.Type.INTEGER -> QueryValueType.INTEGER
                AccessAttributeManifest.Type.BOOLEAN -> QueryValueType.BOOLEAN
            }
            field(fieldOf(attribute.name).path) {
                if (attribute.multiple) items { types(type) } else types(type)
            }
        }
    }

    /**
     * The values of the `level` attribute of the matrix's documents.
     *
     * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
     */
    enum class Level { LOW, HIGH }

    class Document

    /** The matrix's predicates' attributes: those of [DatasetAccessSpec.ATTRIBUTES], typed. */
    private object Attributes {
        val DEPARTMENT = AccessAttribute.single<Document, String>("department", String::class.java)
        val ORG = AccessAttribute.single<Document, String>("org", String::class.java)
        val LEVEL = AccessAttribute.single<Document, Level>("level", Level::class.java)
        val PAGES = AccessAttribute.single<Document, Int>("pages", Int::class.javaObjectType)
        val PUBLISHED = AccessAttribute.single<Document, Boolean>("published", Boolean::class.javaObjectType)
        val SHARED_WITH = AccessAttribute.multiple<Document, String>("sharedWith", String::class.java)
    }

    internal companion object {
        private const val ACCESS = "access"
        private const val SNAPSHOT_TENANT = "tenant"
        private const val CONTEXT_SUFFIX = 12

        /** The matrix's documents, each with the attributes it holds now. */
        val RECORDS = listOf(
            AccessRecord(
                "d1",
                owner = "alice",
                space = "s1",
                values = mapOf(
                    "department" to "sales",
                    "org" to "/acme/sales/east",
                    "level" to Level.HIGH,
                    "pages" to 3,
                    "published" to true,
                    "sharedWith" to setOf("bob", "carol"),
                ),
            ),
            AccessRecord(
                "d2",
                owner = "bob",
                space = "s2",
                values = mapOf(
                    "department" to "hr",
                    "org" to "/acme/hr",
                    "level" to Level.LOW,
                    "pages" to 10,
                    "published" to false,
                    "sharedWith" to setOf("bob"),
                ),
            ),
            // Its single attributes without a value, explicit nulls, no one shared with.
            AccessRecord(
                "d3",
                owner = "alice",
                values = mapOf(
                    "department" to null,
                    "org" to null,
                    "level" to null,
                    "pages" to null,
                    "published" to null,
                    "sharedWith" to emptySet<String>(),
                ),
            ),
            // Written before its level, pages and published were declared: they are missing.
            AccessRecord(
                "d4",
                space = "s1",
                values = mapOf("department" to "sales", "org" to "/beta", "sharedWith" to setOf("dave"))
            ),
            // Written before the attributes were: its access null.
            AccessRecord("d5", owner = "carol", space = "s2", stamped = false),
            // Written before every attribute but its department was declared: they are missing, the empty set too.
            AccessRecord("d6", owner = "bob", values = mapOf("department" to "hr")),
        )

        /** The documents of the matrix over attributes no record holds a value of: a department alone. */
        val UNHELD = listOf(
            AccessRecord(
                "u1",
                owner = "alice",
                space = "s1",
                values = mapOf(
                    "department" to "sales",
                    "org" to null,
                    "level" to null,
                    "pages" to null,
                    "published" to null,
                    "sharedWith" to emptySet<String>(),
                ),
            ),
            AccessRecord(
                "u2",
                owner = "bob",
                values = mapOf("department" to "hr", "org" to null, "sharedWith" to emptySet<String>()),
            ),
            AccessRecord("u3", space = "s2", values = mapOf("department" to "sales")),
            AccessRecord("u4", owner = "carol", stamped = false),
        )

        private fun eq(attribute: AccessAttribute<*, *>, value: Any) = Comparison(
            attribute,
            AccessOperator.EQUAL,
            listOf(value)
        )

        private fun treeOf(value: Any?): JsonNode = WowJson.mapper.valueToTree(value)

        /**
         * Whether [predicate] grants [record]: a stamped record, each comparison of an attribute it holds no key of
         * read as one that holds neither way ([reading]), every other one as the kernel evaluates it.
         */
        fun grants(predicate: AccessPredicate, record: AccessRecord): Boolean =
            record.stamped && predicate.reading(record).allows { valueOf(record, it) }

        /** This predicate as [record]'s stamp reads it: a comparison of a declared attribute it holds no key of [Unknown]. */
        private fun AccessPredicate.reading(record: AccessRecord): AccessPredicate = when (this) {
            is Comparison ->
                if (attribute.name !in AccessAttribute.BUILT_IN && attribute.name !in record.values) Unknown else this
            is Not -> Not(predicate.reading(record))
            is AllOf -> AllOf(predicates.map { it.reading(record) })
            is AnyOf -> AnyOf(predicates.map { it.reading(record) })
            else -> this
        }

        /** [attribute]'s value in [record], as the kernel derives it: null where the record holds none. */
        private fun valueOf(record: AccessRecord, attribute: AccessAttribute<*, *>): Any? = when (attribute) {
            AccessAttribute.OWNER -> record.owner
            AccessAttribute.SPACE -> record.space
            else -> record.values[attribute.name]
        }

        /** [value] as an access record stores it: an integer a long, several values distinct and sorted. */
        fun stored(value: Any): Any = when (value) {
            is Int -> value.toLong()
            is Collection<*> -> value.map { stored(it!!) }.distinct().sortedBy { it.toString() }
            else -> value
        }

        /** The default rule on the aggregates of [ownership] of a caller acting in [scope] that states no tenant level. */
        private fun defaultRule(ownership: Ownership, scope: Scope): AccessPredicate =
            ScopeAccess.of(Caller.of("acme", scope), ownership)

        private val SALES = eq(Attributes.DEPARTMENT, "sales")
        private val SHARED_WITH_BOB = Comparison(Attributes.SHARED_WITH, AccessOperator.CONTAINS, listOf("bob"))

        /** Each predicate of the matrix, by the name of its case. */
        val CASES: List<Pair<String, AccessPredicate>> = listOf(
            "allowed" to Allowed,
            "denied" to Denied,
            "unknown claim" to Unknown,
            "not unknown claim" to Not(Unknown),
            "eq" to SALES,
            "not eq: absent and unstamped never" to Not(SALES),
            "eq enum" to eq(Attributes.LEVEL, Level.HIGH),
            "not eq enum" to Not(eq(Attributes.LEVEL, Level.HIGH)),
            "eq integer" to eq(Attributes.PAGES, 10),
            "eq boolean" to eq(Attributes.PUBLISHED, true),
            "not eq boolean" to Not(eq(Attributes.PUBLISHED, true)),
            "in" to Comparison(Attributes.DEPARTMENT, AccessOperator.IN, listOf("hr", "legal")),
            "not in" to Not(Comparison(Attributes.DEPARTMENT, AccessOperator.IN, listOf("hr", "legal"))),
            "in enum" to Comparison(Attributes.LEVEL, AccessOperator.IN, listOf(Level.LOW, Level.HIGH)),
            "starts with" to Comparison(Attributes.ORG, AccessOperator.STARTS_WITH, listOf("/acme")),
            "not starts with" to Not(Comparison(Attributes.ORG, AccessOperator.STARTS_WITH, listOf("/acme/sales"))),
            "is null: unstamped never" to Comparison(Attributes.DEPARTMENT, AccessOperator.IS_NULL),
            "is null: a declared null, a missing attribute never" to Comparison(Attributes.ORG, AccessOperator.IS_NULL),
            "is null of an attribute missing from some" to Comparison(Attributes.LEVEL, AccessOperator.IS_NULL),
            "not eq of a missing attribute never" to Not(eq(Attributes.ORG, "/acme/hr")),
            "not is null" to Not(Comparison(Attributes.DEPARTMENT, AccessOperator.IS_NULL)),
            "not is null: a missing attribute never" to Not(Comparison(Attributes.LEVEL, AccessOperator.IS_NULL)),
            "contains" to SHARED_WITH_BOB,
            "not contains: missing and unstamped never" to Not(SHARED_WITH_BOB),
            "contains any" to Comparison(Attributes.SHARED_WITH, AccessOperator.CONTAINS_ANY, listOf("carol", "dave")),
            "not contains any" to Not(Comparison(Attributes.SHARED_WITH, AccessOperator.CONTAINS_ANY, listOf("carol", "dave"))),
            "is empty: missing and unstamped never" to Comparison(Attributes.SHARED_WITH, AccessOperator.IS_EMPTY),
            "not is empty" to Not(Comparison(Attributes.SHARED_WITH, AccessOperator.IS_EMPTY)),
            "owner" to eq(AccessAttribute.OWNER, "alice"),
            "not owner: no owner never" to Not(eq(AccessAttribute.OWNER, "alice")),
            "space in" to Comparison(AccessAttribute.SPACE, AccessOperator.IN, listOf("s1")),
            "space is null" to Comparison(AccessAttribute.SPACE, AccessOperator.IS_NULL),
            // The default rule a policy restates (`ownerAndSpace`), of an owner's aggregate and of a tenant's.
            "owner and space of an owner's aggregate" to defaultRule(Ownership.OWNER, Scope("alice", "s1")),
            "owner and space of a tenant's aggregate: the space alone" to
                defaultRule(Ownership.TENANT, Scope("alice", "s1")),
            "no owner of an owner's aggregate: what records none" to defaultRule(Ownership.OWNER, Scope.NONE),
            "no owner of an owner's aggregate, in a space" to defaultRule(Ownership.OWNER, Scope(spaceId = "s1")),
            "all of" to AllOf(listOf(SALES, SHARED_WITH_BOB)),
            "all of none" to AllOf(emptyList()),
            "any of" to AnyOf(listOf(SALES, SHARED_WITH_BOB, Unknown)),
            "any of none" to AnyOf(emptyList()),
            "not all of" to Not(AllOf(listOf(SALES, SHARED_WITH_BOB))),
            "not any of" to Not(AnyOf(listOf(SALES, SHARED_WITH_BOB))),
            "not any of unknown and denied" to Not(AnyOf(listOf(Unknown, Denied))),
            "nested" to AnyOf(listOf(AllOf(listOf(Not(SALES), eq(AccessAttribute.OWNER, "bob"))), Not(Not(SHARED_WITH_BOB)))),
        )
    }
}
