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

package me.ahoo.wow.query.observe

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.annotation.WowSpi
import me.ahoo.wow.api.query.CrossTenant
import me.ahoo.wow.api.query.FieldPredicate
import me.ahoo.wow.api.query.FilterExpression
import me.ahoo.wow.api.query.Projection
import me.ahoo.wow.api.query.ProjectionCapable
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.api.query.childFilters
import me.ahoo.wow.query.QueryCaller
import me.ahoo.wow.query.QueryEntry
import me.ahoo.wow.query.error.QueryError
import me.ahoo.wow.query.filter.QueryType
import me.ahoo.wow.query.mask.MaskedPaths
import me.ahoo.wow.query.policy.QueryPolicy
import me.ahoo.wow.query.schema.QueryModel
import me.ahoo.wow.query.schema.QueryModelProfile
import me.ahoo.wow.query.schema.QueryModelSchema
import me.ahoo.wow.query.spec.SystemField
import me.ahoo.wow.query.spec.spec
import me.ahoo.wow.query.state.StateNotFoundException
import java.time.Duration

/**
 * One query as an audit trail sees it: who asked ([caller]; Wow does not own identity), what shape of query on which
 * model version, under which restrictions, and what came back. It never carries a filter value, so no personal data
 * from the query reaches the audit log.
 *
 * @property aggregateType the aggregate type queried.
 * @property queryType the gateway operation.
 * @property entry the query's entry, as the caller stated it.
 * @property model the queried model, or `null` when the query was rejected before its schema loaded, and for a state
 * read ([QueryType.STATE], [QueryType.TRACE]), which reads no query model.
 * @property modelVersion the content hash of the model's schema ([QueryModelSchema.version]).
 * @param fingerprinter computes [fingerprint] on first read.
 * @property scopeFields the fields the caller's scope restricts (`tenantId`, `ownerId`, ...), not their values.
 * @property policies the [QueryPolicy] classes that restricted the query (those that returned anything but match-all).
 * @property rows the records or aggregation rows delivered; a count delivers one.
 * @property maskedFields the fields of the model the response carries masked, read from the admitted (canonical)
 * projection so an alias cannot hide one. A dataset query's also name the columns the dataset's policy
 * ([DatasetPolicyResolver][me.ahoo.wow.query.policy.DatasetPolicyResolver]) keeps from the caller: those it masks or
 * redacts, and those it denies, which the response leaves out. A state read's are its state's (`state.<path>`), and
 * a trace's those of its states and of every event's body of its aggregate (`events.body.<path>`, as the `events` model
 * names them), each named from the schema the read masked it by: the type's snapshot query or policy gateway's when it
 * has one, else the Manifest's. An `events` query's and a trace's also name the fields of each scheduled command they
 * return (`events.body.command.<path>`), from the schema of the command type its schedule names. Empty for a count, an
 * aggregation or a query rejected before admission. A query that reveals `DISPLAY` values
 * ([QueryCaller.revealsDisplay]) masks its `CONFIDENTIAL` fields alone.
 * @property revealedFields the `DISPLAY` fields the response carries raw: those of [maskedFields]' kind that a query
 * revealing them returns as they are; empty for any other query. A non-empty list is the record of a revealing read,
 * with [caller] for who read it (no caller for trusted code, the service itself).
 * @property outcome how the query ended.
 * @property errorCode the error code of a failed query ([QueryError.errorCode] and, when it states one, the rule code
 * of its first binding error); for a state read answered as not found, `wow.aggregate.not-found:<reason>`
 * ([StateNotFoundException.Reason]).
 * @property caller who ran the query, for the principal and its attributes.
 * @property elapsed the time from the start of the query to its end.
 */
@WowSpi
class QueryAudit internal constructor(
    val aggregateType: AggregateType,
    val queryType: QueryType,
    val entry: QueryEntry,
    val model: QueryModel?,
    val modelVersion: String?,
    fingerprinter: () -> String,
    val scopeFields: List<String>,
    val policies: List<String>,
    val rows: Long,
    val maskedFields: List<String>,
    val revealedFields: List<String>,
    val outcome: Outcome,
    val errorCode: String?,
    val caller: QueryCaller,
    val elapsed: Duration,
) {
    /**
     * How the query ended: it completed, failed or was cancelled.
     *
     * Cases may be added in a minor release, so a `when` over it keeps an `else` branch.
     */
    enum class Outcome { COMPLETE, ERROR, CANCEL }

    companion object {
        /**
         * The logger every cross-tenant query's audit goes to at INFO, whether or not a
         * [QueryObserver] audits.
         */
        const val CROSS_TENANT_LOGGER: String = "me.ahoo.wow.query.CrossTenantAudit"
    }

    /**
     * A hash of the submitted query's shape ([queryShapeOf]: operators, fields, value counts, sort, projection, groups,
     * metrics and the paging kind and size), with every value, search text, alias and cursor left out, so equal shapes
     * group together. Computed on first read, so an observer that never reads it (a metrics observer, say) does not pay
     * for it.
     */
    val fingerprint: String by lazy(fingerprinter)

    /**
     * The tenants a cross-tenant query read, the [caller]'s; null for any other. Every such audit is
     * logged at INFO ([CROSS_TENANT_LOGGER]).
     */
    val crossTenant: CrossTenant? get() = caller.crossTenant

    /** Leaves [caller] out: it holds scope values and principal attributes that must not reach a log line. */
    override fun toString(): String =
        "QueryAudit(aggregateType=$aggregateType, queryType=$queryType, entry=$entry, model=$model, " +
            "modelVersion=$modelVersion, fingerprint=$fingerprint, scopeFields=$scopeFields, policies=$policies, " +
            "rows=$rows, maskedFields=$maskedFields, revealedFields=$revealedFields, outcome=$outcome, " +
            "errorCode=$errorCode, elapsed=$elapsed" +
            crossTenant?.let { ", crossTenant=${it.tenantIds ?: "*"}" }.orEmpty() + ")"
}

/** Collects one query's [QueryAudit]. */
internal class QueryAuditTrail(
    private val aggregateType: AggregateType,
    private val queryType: QueryType,
    private val query: Any,
    private val caller: QueryCaller,
) {
    private val startedAt = System.nanoTime()

    @Volatile
    private var schema: QueryModelSchema? = null
    private val policies = mutableListOf<String>()

    @Volatile
    private var rows = 0L

    @Volatile
    private var projection: Projection? = null

    /** The masked fields of the response, whatever the projection: a query's once it is admitted, a state read's. */
    @Volatile
    private var fields: MaskedPaths = MaskedPaths.NONE

    @Volatile
    private var error: Throwable? = null

    fun schema(schema: QueryModelSchema) {
        this.schema = schema
    }

    /**
     * The masked fields of a state read's or a trace's response, named from the schemas it is masked by: its masked
     * and revealed fields, while [QueryAudit.model] stays null, as for every state read. A state of the aggregate's
     * history is masked as its latest state is for the same caller, so it reveals what the latest state does.
     */
    fun read(fields: MaskedPaths) {
        this.fields = fields
    }

    /**
     * The masked fields of what the response held beside its model's or its state's schema, as the read met it: a
     * scheduled command's, by the command type each schedule named.
     */
    private var met: MaskedPaths = MaskedPaths.NONE

    fun met(fields: MaskedPaths) {
        if (fields.masked.isEmpty()) return
        synchronized(this) { met += fields }
    }

    fun policy(policy: QueryPolicy) {
        synchronized(policies) { policies += policy::class.java.name }
    }

    /**
     * Records the query admission produced, whose projection names canonical fields only, and the masked [fields] of a
     * response to its caller.
     */
    fun admitted(query: Any, fields: MaskedPaths) {
        projection = (query as? ProjectionCapable<*>)?.projection
        this.fields = fields
    }

    fun rows(count: Long) {
        rows += count
    }

    fun error(error: Throwable) {
        this.error = error
    }

    fun audit(outcome: QueryAudit.Outcome): QueryAudit {
        val schema = schema
        val met = synchronized(this) { met }
        val masked = (fieldsOf(fields.masked) + met.masked).distinct()
        val revealed = if (caller.revealsDisplay) {
            (fieldsOf(fields.display) + met.display).distinct()
        } else {
            emptyList()
        }
        return QueryAudit(
            aggregateType = aggregateType,
            queryType = queryType,
            entry = caller.entry,
            model = schema?.model,
            modelVersion = schema?.version,
            fingerprinter = { fingerprintOf(queryType, query) },
            scopeFields = scopeFieldsOf(caller.scope.filter, schema?.profile),
            policies = synchronized(policies) { policies.toList() },
            rows = rows,
            maskedFields = masked - revealed.toSet(),
            revealedFields = revealed,
            outcome = outcome,
            errorCode = error?.let(::errorCodeOf),
            caller = caller,
            elapsed = Duration.ofNanos(System.nanoTime() - startedAt),
        )
    }

    /**
     * Those of [paths], masked paths of the response, it carries: all of a state read's or a trace's, which has no
     * query schema and no projection.
     */
    private fun fieldsOf(paths: List<String>): List<String> {
        if (schema == null) return paths
        if (queryType == QueryType.COUNT || queryType == QueryType.AGGREGATION) return emptyList()
        val projection = projection ?: return emptyList()
        return paths.filter { path ->
            val masked = path.split('.')
            (projection.include.isEmpty() || projection.include.any { it.reads(masked) }) &&
                projection.exclude.none { it.removes(masked) }
        }
    }

    /**
     * Whether including this field reads some of [masked], a masked path whose `{key}` segments stand for any map
     * key: the field is an ancestor of it, or a path inside it.
     */
    private fun QueryField<*>.reads(masked: List<String>): Boolean {
        val segments = path.split('.')
        return segments.zip(masked).all { (field, template) -> template == KEY_SEGMENT || field == template }
    }

    /** Whether excluding this field removes all of [masked]: it is [masked] or an ancestor, a `{key}` matched literally. */
    private fun QueryField<*>.removes(masked: List<String>): Boolean {
        val segments = path.split('.')
        return segments.size <= masked.size && segments.indices.all { segments[it] == masked[it] }
    }

    private companion object {
        const val KEY_SEGMENT = "{key}"
    }
}

/**
 * The fields [scope] restricts: the field of each field predicate and the logical field of each system-field filter,
 * the model's own identity when [profile] names it. An `ELEMENT_MATCH` restricts its collection, not the fields of its
 * element predicate.
 */
private fun scopeFieldsOf(scope: FilterExpression, profile: QueryModelProfile?): List<String> {
    val fields = linkedSetOf<String>()
    fun visit(filter: FilterExpression) {
        if (filter is FieldPredicate) {
            fields += filter.field.path
            return
        }
        filter.spec.systemField?.let { it.scopeField(profile)?.let { field -> fields += field.path } }
        filter.childFilters().forEach(::visit)
    }
    visit(scope)
    return fields.toList()
}

private fun SystemField.scopeField(profile: QueryModelProfile?): QueryField<*>? =
    profile?.systemField(this) ?: takeIf { it != SystemField.IDENTITY }?.let(QueryModelProfile::metadataField)

private fun errorCodeOf(error: Throwable): String {
    // A state read answered as not found records why: the reason reaches the audit only.
    if (error is StateNotFoundException) return "${error.errorCode}:${error.reason}"
    val info = error as? QueryError ?: return error.javaClass.simpleName
    val rule = info.violations.firstOrNull()?.code
    return if (rule == null) info.errorCode else "${info.errorCode}:$rule"
}
