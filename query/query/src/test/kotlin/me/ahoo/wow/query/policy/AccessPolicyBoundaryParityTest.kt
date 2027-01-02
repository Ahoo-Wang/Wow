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

package me.ahoo.wow.query.policy

import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.annotation.JsonValue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import me.ahoo.test.asserts.assert
import me.ahoo.wow.api.access.AccessAttribute
import me.ahoo.wow.api.access.AccessOperator
import me.ahoo.wow.api.access.AccessPolicyBuilder
import me.ahoo.wow.api.access.AccessPredicate
import me.ahoo.wow.api.access.AccessRule
import me.ahoo.wow.api.access.AccessValue
import me.ahoo.wow.api.access.AccessValueType
import me.ahoo.wow.api.access.accessPolicy
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Ownership
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.caller.Caller
import me.ahoo.wow.api.query.ListQuery
import me.ahoo.wow.api.query.MatchAllFilter
import me.ahoo.wow.api.query.MatchNoneFilter
import me.ahoo.wow.api.read.DatasetName
import me.ahoo.wow.api.result.FrameworkCodes
import me.ahoo.wow.manifest.AccessAttributeManifest
import me.ahoo.wow.manifest.AggregateManifest
import me.ahoo.wow.manifest.ContextManifest
import me.ahoo.wow.manifest.Manifest
import me.ahoo.wow.manifest.QueryManifest
import me.ahoo.wow.manifest.QueryRoutes
import me.ahoo.wow.manifest.StateManifest
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.backend.QueryBackendStorages
import me.ahoo.wow.query.dataset.DatasetAccess
import me.ahoo.wow.query.dataset.DatasetAccessSourceRole
import me.ahoo.wow.query.dataset.DatasetJoinAccessMode
import me.ahoo.wow.query.dataset.QueryDataset
import me.ahoo.wow.query.dataset.QueryDatasetAccessSource
import me.ahoo.wow.query.dataset.QueryDatasetLineage
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.engine.QueryEngine
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.filter.QueryContext
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.memory.InMemoryDatasetStorage
import me.ahoo.wow.query.schema.QueryModelCompiler
import me.ahoo.wow.query.schema.QueryModelRef
import me.ahoo.wow.query.schema.QuerySchemaCatalog
import me.ahoo.wow.query.schema.QueryValueType
import me.ahoo.wow.spi.auth.Authorization
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Contract tests for access-policy parity across exported rules, remote TENANT sources,
 * ReadAuthorizer export delegation, and same-node ReadAuthorizer enforcement on datasets.
 */
class AccessPolicyBoundaryParityTest {
    enum class RenamedLevel {
        @JsonProperty("open")
        OPEN,

        @JsonProperty("secret")
        SECRET,
    }

    enum class ValueLevel(@get:JsonValue val wire: String) {
        OPEN("lvl_open"),
        SECRET("lvl_secret"),
    }

    private class DocState
    private class NoteState

    private val renamedAttr = AccessAttribute.single<DocState, RenamedLevel>("level", RenamedLevel::class.java)
    private val valueAttr = AccessAttribute.single<NoteState, ValueLevel>("level", ValueLevel::class.java)
    private val docType = AggregateType("shop", "doc")
    private val noteType = AggregateType("shop", "note")
    private val plainType = AggregateType("shop", "plain")

    private val manifest = Manifest(
        contexts = listOf(
            ContextManifest(
                name = "shop",
                aggregates = listOf(
                    AggregateManifest(
                        name = "doc",
                        ownership = Ownership.OWNER,
                        state = StateManifest("#/\$defs/DocState"),
                        queries = listOf(QueryManifest(QueryRoutes.SNAPSHOT)),
                        access = listOf(AccessAttributeManifest("level", AccessAttributeManifest.Type.STRING)),
                    ),
                    AggregateManifest(
                        name = "note",
                        ownership = Ownership.OWNER,
                        state = StateManifest("#/\$defs/NoteState"),
                        queries = listOf(QueryManifest(QueryRoutes.SNAPSHOT)),
                        access = listOf(AccessAttributeManifest("level", AccessAttributeManifest.Type.STRING)),
                    ),
                    AggregateManifest(
                        name = "plain",
                        ownership = Ownership.TENANT,
                        state = StateManifest("#/\$defs/PlainState"),
                        queries = listOf(QueryManifest(QueryRoutes.SNAPSHOT)),
                    ),
                ),
            ),
        ),
        defs = mapOf(
            "DocState" to mapOf("type" to "object", "properties" to mapOf("id" to mapOf("type" to "string"))),
            "NoteState" to mapOf("type" to "object", "properties" to mapOf("id" to mapOf("type" to "string"))),
            "PlainState" to mapOf("type" to "object", "properties" to mapOf("id" to mapOf("type" to "string"))),
        ),
    )

    @Test
    fun `exported declarative rules serialize renamed enums by their JSON name`() {
        val docPolicy = accessPolicy<DocState> {
            read(not(renamedAttr eq RenamedLevel.SECRET))
            write(denyAll())
        }
        val notePolicy = accessPolicy<NoteState> {
            read(valueAttr eq ValueLevel.OPEN)
            write(denyAll())
        }
        val policies = AccessPolicies.of(
            manifest = manifest,
            contexts = setOf("shop"),
            policies = listOf(docPolicy, notePolicy),
            aggregatesOf = { type ->
                when (type) {
                    DocState::class.java -> listOf(docType)
                    NoteState::class.java -> listOf(noteType)
                    else -> emptyList()
                }
            },
        )
        val governed = policies.governedAggregates()
        val docExport = governed.policyOf(docType)!!
        docExport.mode.assert().isEqualTo("declarative")
        docExport.ruleJson.assert().contains("\"secret\"").doesNotContain("\"SECRET\"")

        val noteExport = governed.policyOf(noteType)!!
        noteExport.mode.assert().isEqualTo("declarative")
        noteExport.ruleJson.assert().contains("\"lvl_open\"").doesNotContain("\"OPEN\"")
    }

    enum class NumberLevel(@get:JsonValue val wire: Int) {
        OPEN(1),
        SECRET(2),
    }

    enum class PlainLevel { OPEN, SECRET }

    /** What the node exports of the documents' policy [block] gives. */
    private fun exportOf(block: AccessPolicyBuilder<DocState>.() -> Unit): GovernedAccessPolicy {
        val notePolicy = accessPolicy<NoteState> { readWrite(denyAll()) }
        return AccessPolicies.of(
            manifest = manifest,
            contexts = setOf("shop"),
            policies = listOf(accessPolicy<DocState>(block = block), notePolicy),
            aggregatesOf = { type -> if (type == DocState::class.java) listOf(docType) else listOf(noteType) },
        ).governedAggregates().policyOf(docType)!!
    }

    /** A comparison of the attribute `level` with the caller's claim `level`, as no reference of an enum writes one. */
    private val levelIsClaimed =
        AccessRule.Comparison("level", AccessValueType.STRING, AccessOperator.EQUAL, AccessValue.CallerClaim("level"))

    @Test
    fun `an exported rule names each enum constant as the records hold it, wherever the rule compares it`() {
        val secret = AccessRule.Comparison(
            "level",
            AccessValueType.STRING,
            AccessOperator.EQUAL,
            AccessValue.Literal("secret"),
        )
        val either = AccessRule.Comparison(
            "level",
            AccessValueType.STRING,
            AccessOperator.IN,
            AccessValue.Literals(listOf("open", "secret")),
        )
        val policy = accessPolicy<DocState> {
            read(
                anyOf(
                    renamedAttr eq RenamedLevel.SECRET,
                    allOf(not(renamedAttr eq RenamedLevel.SECRET), ownerAndSpace(), callerHasRole("reader")),
                    renamedAttr isIn listOf(RenamedLevel.OPEN, RenamedLevel.SECRET),
                    not(renamedAttr.isNull()),
                ),
            )
            write(denyAll())
        }
        val exported = AccessPolicies.of(
            manifest = manifest,
            contexts = setOf("shop"),
            policies = listOf(policy, accessPolicy<NoteState> { readWrite(denyAll()) }),
            aggregatesOf = { type -> if (type == DocState::class.java) listOf(docType) else listOf(noteType) },
        ).governedAggregates().policyOf(docType)!!

        exported.mode.assert().isEqualTo("declarative")
        val rule = AccessRuleJson.fromJson(exported.ruleJson)
        rule.assert().isEqualTo(
            AccessRule.AnyOf(
                listOf(
                    secret,
                    AccessRule.AllOf(
                        listOf(AccessRule.Not(secret), AccessRule.OwnerAndSpace, AccessRule.HasRole("reader")),
                    ),
                    either,
                    AccessRule.Not(
                        AccessRule.Comparison("level", AccessValueType.STRING, AccessOperator.IS_NULL),
                    ),
                ),
            ),
        )
        exported.digest.assert().isEqualTo(AccessRuleJson.digest(rule))
        // This node compares the constant itself, which its filter writes by the same name.
        val here = (policy.read(Caller.ANONYMOUS, Ownership.OWNER) as AccessPredicate.AnyOf).predicates.first()
        here.assert().isEqualTo(
            AccessPredicate.Comparison(renamedAttr, AccessOperator.EQUAL, listOf(RenamedLevel.SECRET)),
        )
    }

    @Test
    fun `a rule no other node could evaluate alike is exported as delegated, and one it could stays declarative`() {
        val numbered = AccessAttribute.single<DocState, NumberLevel>("level", NumberLevel::class.java)
        val plain = AccessAttribute.single<DocState, PlainLevel>("level", PlainLevel::class.java)
        val unknown = AccessRule.Comparison(
            "level",
            AccessValueType.STRING,
            AccessOperator.EQUAL,
            AccessValue.Literal("RETIRED"),
        )
        mapOf(
            "a constant written as a number" to exportOf {
                read(not(numbered eq NumberLevel.SECRET))
                write(denyAll())
            },
            "one of several written as numbers" to exportOf {
                read(numbered isIn listOf(NumberLevel.OPEN))
                write(denyAll())
            },
            "a claim compared with renamed constants" to exportOf {
                read(anyOf(renamedAttr eq RenamedLevel.OPEN, not(levelIsClaimed)))
                write(denyAll())
            },
            "a claim compared with plain enum constants" to exportOf {
                read(anyOf(plain eq PlainLevel.OPEN, not(levelIsClaimed)))
                write(denyAll())
            },
            "a literal that is no constant" to exportOf {
                read(allOf(renamedAttr eq RenamedLevel.OPEN, unknown))
                write(denyAll())
            },
        ).forEach { (case, exported) ->
            exported.assert().describedAs(case).isEqualTo(GovernedAccessPolicy(mode = "delegated"))
        }
    }

    @Test
    fun `Command recordedCaller has null roles so negated role read policies match nothing`() = runTest {
        val negatedRoleRule = accessPolicy<DocState> {
            read(not(callerHasRole("contractor")))
            write(denyAll())
        }
        val negatedRoleClosure = accessPolicy<DocState> {
            read { caller -> allowIf(caller.hasRole("contractor")?.not()) }
            write { denyAll() }
        }
        val command = me.ahoo.wow.api.decide.Command(
            id = "c-1",
            requestId = "r-1",
            ref = docType.ref("t1", "doc-1"),
            body = "update",
            scope = Scope("alice"),
            operator = me.ahoo.wow.api.caller.Operator.of("alice", "t1"),
            caller = Caller.of("t1", Scope("alice"), subject = "alice", roles = listOf("contractor")),
        )
        val recorded = command.recordedCaller
        recorded.roles.assert().isNull()
        listOf(negatedRoleRule, negatedRoleClosure).forEach { policy ->
            val predicate = policy.read(recorded, Ownership.OWNER)
            AccessFilters.compile(predicate) { DatasetAccess.fieldOf(it) }.assert().isEqualTo(MatchNoneFilter)
        }
    }

    @Test
    fun `without a read authorizer the declarative export and the default aggregate stay as they are`() {
        val docPolicy = accessPolicy<DocState> { readWrite(ownerAndSpace()) }
        val notePolicy = accessPolicy<NoteState> { readWrite(allowAll()) }
        fun engineUnder(authorizers: List<ReadAuthorizer>) = QueryEngine.Builder(manifest)
            .contexts(setOf("shop"))
            .accessPolicies(
                listOf(docPolicy, notePolicy),
                { type -> if (type == DocState::class.java) listOf(docType) else listOf(noteType) },
            )
            .readAuthorizers(authorizers)
            .build()
        listOf(emptyList<ReadAuthorizer>(), listOf(ReadAuthorizer.ALLOW_ALL)).forEach { authorizers ->
            val governed = engineUnder(authorizers).access.governedAggregates()
            governed.policyOf(docType)!!.mode.assert().isEqualTo("declarative")
            governed.governs(plainType).assert().isFalse()
            governed.policyOf(plainType).assert().isNull()
        }

        // With one, what this node itself reads the default aggregate by does not change.
        val access = engineUnder(listOf(ReadAuthorizer { _, _ -> Authorization.Allowed })).access
        access.governedAggregates().policyOf(plainType).assert().isEqualTo(GovernedAccessPolicy(mode = "delegated"))
        access.governedAggregates().policyOf(AggregateType("crm", "customer")).assert().isNull()
        access.governs(plainType).assert().isFalse()
        val spaced = Caller.of(tenantId = "t1", scope = Scope("alice", "s1"), subject = "alice")
        access.defaultRuleOf(plainType, Ownership.TENANT, spaced).assert()
            .isEqualTo(AccessPredicate.Comparison(AccessAttribute.SPACE, AccessOperator.EQUAL, listOf("s1")))
    }

    @Test
    fun `remote TENANT source treats OWNER isNull and its negation as matching nothing`() = runTest {
        val remoteOrder = AggregateType("remote", "order")
        val ruleIsNull = accessPolicy<DocState> {
            read(AccessAttribute.OWNER.isNull())
            write(denyAll())
        }.readRule!!
        val ruleNotIsNull = accessPolicy<DocState> {
            read(not(AccessAttribute.OWNER.isNull()))
            write(denyAll())
        }.readRule!!

        val alice = QueryCaller.of(Caller.of(subject = "alice", tenantId = "t1", scope = Scope("alice")))
        listOf(ruleIsNull, ruleNotIsNull).forEach { rule ->
            val source = QueryDatasetAccessSource(
                alias = "o",
                aggregate = remoteOrder,
                role = DatasetAccessSourceRole.PRIMARY,
                mode = DatasetJoinAccessMode.RESTRICT,
                accessColumnPrefix = "__access_o_",
                rawAccessColumn = "__access_o__raw",
                ownership = Ownership.TENANT,
                accessRule = rule,
            )
            val ds = QueryDataset.of(DatasetName.of("bi", "orders")) {
                tenant("tenant_id")
                lineage(QueryDatasetLineage.NONE)
                storage(InMemoryDatasetStorage.binding("orders"))
                accessSource(source)
                field("tenant_id") { types(QueryValueType.STRING) }
            }
            val storage = InMemoryDatasetStorage()
            val datasets = QueryDatasets(listOf(ds))
            val catalog = QuerySchemaCatalog(
                storages = QueryBackendStorages(
                    datasetBindings = storage,
                    datasets = datasets,
                ),
                compiler = QueryModelCompiler.of(datasets = datasets),
                datasets = datasets,
            )
            val schema = catalog.schema(QueryModelRef.Dataset(ds.name))
            val ctx = QueryContext(
                ListQuery(MatchAllFilter),
                QueryModelRef.Dataset(ds.name),
                schema,
                QueryType.LIST,
                QueryEntry.HTTP,
            )
            val filter = AccessQueryPolicy(AccessPolicies.NONE).evaluate(alice, ctx)
            DatasetAccess.sourcePredicateOf(filter).assert().isEqualTo("o" to MatchNoneFilter)
        }
    }

    @Test
    fun `non-ALLOW_ALL ReadAuthorizer exports delegated mode for both declarative and default aggregates`() {
        val docPolicy = accessPolicy<DocState> {
            read(ownerAndSpace())
            write(denyAll())
        }
        val notePolicy = accessPolicy<NoteState> {
            read(allowAll())
            write(denyAll())
        }
        val authorizer = ReadAuthorizer { caller, _ ->
            if (caller.hasRole("reader") == true) Authorization.Allowed else Authorization.Denied.of("role required")
        }
        val engine = QueryEngine.Builder(manifest)
            .contexts(setOf("shop"))
            .accessPolicies(
                listOf(docPolicy, notePolicy),
                { type ->
                    when (type) {
                        DocState::class.java -> listOf(docType)
                        NoteState::class.java -> listOf(noteType)
                        else -> emptyList()
                    }
                },
            )
            .readAuthorizers(listOf(authorizer))
            .build()

        val governed = engine.access.governedAggregates()
        governed.governs(docType).assert().isTrue()
        governed.policyOf(docType)!!.mode.assert().isEqualTo("delegated")
        governed.governs(plainType).assert().isTrue()
        governed.policyOf(plainType)!!.mode.assert().isEqualTo("delegated")
    }

    @Test
    fun `same-node ReadAuthorizer enforces aggregate authorization on bound datasets and local sources`() = runTest {
        val docPolicy = accessPolicy<DocState> {
            read(allowAll())
            write(denyAll())
        }
        val notePolicy = accessPolicy<NoteState> {
            read(allowAll())
            write(denyAll())
        }
        val authorizer = ReadAuthorizer { caller, read ->
            if (read.ref == QueryModelRef.Snapshot(docType) && caller.hasRole("doc.reader") != true) {
                Authorization.Denied.of("forbidden")
            } else {
                Authorization.Allowed
            }
        }
        val storage = InMemoryDatasetStorage()
        storage.put(
            "shop_docs",
            listOf(me.ahoo.wow.spi.json.WowJson.mapper.createObjectNode().put("tenant_id", "t1").put("id", "d1")),
        )
        val boundDataset = QueryDataset.of(DatasetName.of("bi", "docs_bound")) {
            tenant("tenant_id")
            identity("id")
            lineage(QueryDatasetLineage.NONE)
            access(docType.toString(), "id")
            storage(InMemoryDatasetStorage.binding("shop_docs"))
            field("tenant_id") { types(QueryValueType.STRING) }
            field("id") { types(QueryValueType.STRING) }
        }
        val engine = QueryEngine.Builder(manifest)
            .contexts(setOf("shop"))
            .datasets(QueryDatasets(listOf(boundDataset)), storage)
            .accessPolicies(
                listOf(docPolicy, notePolicy),
                { type ->
                    when (type) {
                        DocState::class.java -> listOf(docType)
                        NoteState::class.java -> listOf(noteType)
                        else -> emptyList()
                    }
                },
            )
            .readAuthorizers(listOf(authorizer))
            .build()

        val deniedCaller = QueryCaller.of(Caller.of(subject = "bob", tenantId = "t1"), QueryEntry.HTTP)
        val ex = assertThrows<RuntimeException> {
            engine.datasets[boundDataset.name]!!.list(ListQuery(MatchAllFilter, limit = 10), deniedCaller).toList()
        }
        (ex as QueryError).errorCode.assert().isEqualTo(FrameworkCodes.AUTH_FORBIDDEN)
    }
}
