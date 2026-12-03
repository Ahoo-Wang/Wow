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

package me.ahoo.wow.query.schema

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.ahoo.wow.api.annotation.InternalWowApi
import me.ahoo.wow.api.query.QueryField
import me.ahoo.wow.query.dataset.QueryDatasets
import me.ahoo.wow.query.error.QueryStorageUnavailableException
import me.ahoo.wow.spi.StorageUnavailableException
import me.ahoo.wow.spi.json.query.SnapshotFields
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference
import java.util.function.LongSupplier

/** The schema of one aggregate model, compiled once and kept for the node's life ([QuerySchemaCatalog]). */
@InternalWowApi
interface QueryModelSchemaProvider {
    suspend fun schema(): QueryModelSchema
}

/** A provider of one fixed [schema], for a model whose schema is built in code (tests, tools, the query TCK). */
@InternalWowApi
class FixedQueryModelSchemaProvider(private val schema: QueryModelSchema) : QueryModelSchemaProvider {
    override suspend fun schema(): QueryModelSchema = schema
}

/**
 * The schema provider of an aggregate model that has no query backend: every load fails with [message].
 */
internal class UnavailableQueryModelSchemaProvider(
    private val message: String,
) : QueryModelSchemaProvider {
    override suspend fun schema(): QueryModelSchema = throw QuerySchemaUnavailableException(message)
}

/**
 * The Catalog's compilation of one aggregate model: merges the declarations of [sources] into the
 * logical model, asks the storage [adapter] for its facts about it, and compiles them into the published
 * [QueryModelSchema]. A load is shared by the callers that arrive while it runs. The first schema that compiles is
 * published and kept: the storage is not asked again, so a change to its native structures is seen by the next
 * node's start. A load that fails publishes nothing, and the next caller loads again. A
 * [provisional][QueryModelSchema.provisional] schema is never published: it is answered for `provisionalTtl`, so a
 * storage that is never written is not asked again on every query, and the first load after that compiles the
 * storage again. Once the storage exists its schema is the one published, at most `provisionalTtl` after it does.
 */
@InternalWowApi
class DefaultQueryModelSchemaProvider(
    private val context: QuerySchemaContext,
    sources: List<QuerySchemaSource>,
    private val adapter: QueryStorageAdapter,
    private val provisionalTtl: Duration = DEFAULT_PROVISIONAL_TTL,
    /** The monotonic clock, in nanoseconds, `provisionalTtl` is measured with. */
    private val nanoTime: LongSupplier = LongSupplier(System::nanoTime),
    /** The record layout of the model: a built-in model's, or a dataset's own ([QueryDatasets.profile]). */
    private val profile: QueryModelProfile? = QueryModelProfile.of(context.model),
    /** Which protected values filters and sorts may still compare. */
    private val sensitivity: QuerySensitivityPolicy = QuerySensitivityPolicy.DEFAULT,
) : QueryModelSchemaProvider {
    private val sources = sources.toList()
    private val published = AtomicReference<QueryModelSchema>()
    private val kept = AtomicReference<Provisional?>()
    private val firstLoad = AtomicReference<CompletableDeferred<QueryModelSchema>?>()
    private val merger = QuerySchemaMerger()

    override suspend fun schema(): QueryModelSchema {
        published.get()?.let { return it }
        currentProvisional()?.let { return it }
        return shared(firstLoad) {
            published.get() ?: resolve().also { schema ->
                if (schema.provisional) keepProvisional(schema) else published.compareAndSet(null, schema)
            }
        }
    }

    /**
     * Runs [load] once for every caller that arrives while it runs: the first caller loads, the others await its
     * result, and the next caller after it finished loads again. When the loading caller is cancelled, the others
     * load again instead of failing with its cancellation.
     */
    @Suppress("TooGenericExceptionCaught") // Every failure reaches the waiting callers, then propagates.
    private suspend fun shared(
        inFlight: AtomicReference<CompletableDeferred<QueryModelSchema>?>,
        load: suspend () -> QueryModelSchema,
    ): QueryModelSchema {
        while (true) {
            val running = inFlight.get()
            if (running != null) {
                awaitShared(running)?.let { return it }
                continue
            }
            val candidate = CompletableDeferred<QueryModelSchema>()
            if (!inFlight.compareAndSet(null, candidate)) continue
            try {
                return load().also(candidate::complete)
            } catch (error: Throwable) {
                // Leave the in-flight slot before failing the waiters, so a waiter that loads again finds it free.
                inFlight.compareAndSet(candidate, null)
                candidate.completeExceptionally(error)
                throw error
            } finally {
                inFlight.compareAndSet(candidate, null)
            }
        }
    }

    private fun currentProvisional(): QueryModelSchema? =
        kept.get()?.takeIf { nanoTime.asLong - it.expiresAt < 0 }?.schema

    private fun keepProvisional(schema: QueryModelSchema) {
        kept.set(Provisional(schema, nanoTime.asLong + provisionalTtl.toNanos()))
    }

    private class Provisional(val schema: QueryModelSchema, val expiresAt: Long)

    private suspend fun resolve(): QueryModelSchema {
        val loaded = sources.flatMap { source ->
            source.load(context).map { PrioritizedQuerySchemaDeclaration(source.priority, it) }
        }
        val profile = profile
            ?: throw QuerySchemaValidationException("Unsupported System query model: [${context.model}].")
        // The payload and the access attributes, which a model's Manifest types per aggregate.
        val roots = profile.payloadField?.path?.let { payload ->
            setOfNotNull(payload, SnapshotFields.ACCESS.takeIf { QueryField(it) in profile.systemDeclaration.fields })
        }
        val logicalSchema = merger.merge(profile.systemDeclaration, loaded, sensitivity, roots)
        return factsOf(logicalSchema).compile(context.model, logicalSchema, profile)
            .also { requireRecordKeysUnprotected(it, profile) }
    }

    /**
     * Refuses a model whose record identity or event time its schema protects (#7810): the identity is compared raw in
     * id filters and as the tie-breaker of every list, page and cursor, the event time as the order of FIRST and LAST
     * metrics. A dataset refuses its own declaration of either at start ([QueryDataset][me.ahoo.wow.query.dataset.
     * QueryDataset]); this holds what a schema source of a higher priority adds, a server fault until it is removed.
     */
    private fun requireRecordKeysUnprotected(schema: QueryModelSchema, profile: QueryModelProfile) {
        listOf("identity" to profile.identityField, "eventTime" to profile.eventTimeField).forEach { (role, field) ->
            val level = field?.let(schema::field)?.protection ?: return@forEach
            throw QuerySchemaConflictException(
                "The $role [$field] of the ${context.model} model of ${context.aggregateType} is protected ($level): " +
                    "a model compares its identity and its event time raw, so neither may be protected. Remove the " +
                    "protection a schema source gives it, or name another column as the $role.",
            )
        }
    }

    /**
     * The storage's facts about [logicalSchema]: a storage that cannot be reached (a [StorageUnavailableException],
     * wherever the backend wrapped it) is a retryable 503 ([QueryStorageUnavailableException]), not a broken schema,
     * and the next query asks again.
     */
    @Suppress("TooGenericExceptionCaught") // Whatever the backend threw is classified, then propagates.
    private suspend fun factsOf(logicalSchema: LogicalQuerySchema): QueryStorageFacts = try {
        adapter.facts(logicalSchema)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        val unavailable = generateSequence<Throwable>(failure) { it.cause.takeIf { cause -> cause !== it } }
            .take(MAX_CAUSES)
            .any { it is StorageUnavailableException }
        throw if (unavailable) QueryStorageUnavailableException(failure) else failure
    }

    @InternalWowApi
    companion object {
        private const val MAX_CAUSES = 16

        /** How long a provisional schema is answered before the storage is asked again. */
        @JvmField
        val DEFAULT_PROVISIONAL_TTL: Duration = Duration.ofSeconds(2)
    }
}

/**
 * The result of [running], a load another caller runs; `null` when that caller was cancelled, so this one loads again.
 * This caller's own cancellation still propagates.
 */
internal suspend fun <T> awaitShared(running: Deferred<T>): T? = try {
    running.await()
} catch (error: CancellationException) {
    currentCoroutineContext().ensureActive()
    null
}

/**
 * The fields a query on [this] model can name as written: the system fields and the declarations of [sources], merged
 * into the logical model as [DefaultQueryModelSchemaProvider] merges them, before any storage facts. Fields under a
 * map, whose keys are the caller's, are left out.
 */
@InternalWowApi
suspend fun QuerySchemaContext.declaredFields(
    sources: List<QuerySchemaSource>,
    sensitivity: QuerySensitivityPolicy = QuerySensitivityPolicy.DEFAULT,
): Set<QueryField<*>> {
    val declarations = sources.flatMap { source ->
        source.load(this).map { PrioritizedQuerySchemaDeclaration(source.priority, it) }
    }
    return QuerySchemaMerger().merge(SystemQuerySchemaSource.declaration(model), declarations, sensitivity)
        .staticMatches.keys
}
