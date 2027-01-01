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

package me.ahoo.wow.mongo.timer

import com.mongodb.client.model.Updates
import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.api.schedule.ScheduleRule
import me.ahoo.wow.api.wire.WireNames
import me.ahoo.wow.mongo.MongoOperators
import me.ahoo.wow.mongo.MongoRules
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.ATTEMPTS
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.BODY
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.CAUSATION_ID
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.COMMAND_TYPE
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.CORRELATION_ID
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.DUE_AT
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.EXPIRE_FROM
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.HEADERS
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.ID
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.KEY
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.OPERATOR
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.OUTCOME
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.OWNER
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.OWNER_ID
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.PARTITION
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.RULE
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.SKIPPED
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.SLOT
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.SLOT_DUE_AT
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.SOURCE_APPEND_ID
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.SOURCE_REQUEST_ID
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.SPACE_ID
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.STATUS
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.TARGET_AGGREGATE
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.TARGET_CONTEXT
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.TARGET_ID
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.TARGET_TENANT_ID
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.TENANT_ID
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.TIMER_ID
import me.ahoo.wow.mongo.timer.MongoTimerStore.Companion.VERSION
import me.ahoo.wow.spi.timer.Timer
import me.ahoo.wow.spi.timer.TimerStatus
import me.ahoo.wow.spi.timer.Timers
import org.bson.Document
import org.bson.conversions.Bson

/**
 * The documents of a [context]'s timers on MongoDB: what a put sets of one ([putOf]), and the timer one holds
 * ([timerOf]). The request and the append of the commit that set the schedule are of every timer: a document without one
 * of them, or with one that is no text, is refused by that field's name, never read as a timer of another identity.
 */
internal class MongoTimerDocuments(private val context: String) {
    /** The fields [timer] is put with, over whatever timer of its key was there: PENDING, with no attempt or outcome. */
    fun putOf(timer: Timer): Bson = Updates.combine(
        Updates.set(TIMER_ID, timer.id),
        Updates.set(VERSION, timer.version),
        Updates.set(RULE, MongoRules.document(timer.rule)),
        Updates.set(SLOT, timer.slot),
        Updates.set(DUE_AT, timer.dueAt),
        Updates.set(SLOT_DUE_AT, timer.slotDueAt),
        Updates.set(SKIPPED, timer.skipped),
        Updates.set(TARGET_CONTEXT, timer.target.type.context),
        Updates.set(TARGET_AGGREGATE, timer.target.type.name),
        Updates.set(TARGET_TENANT_ID, timer.target.tenantId),
        Updates.set(TARGET_ID, timer.target.id),
        Updates.set(COMMAND_TYPE, timer.commandType),
        Updates.set(BODY, timer.body),
        Updates.set(SOURCE_REQUEST_ID, timer.sourceRequestId),
        Updates.set(SOURCE_APPEND_ID, timer.sourceAppendId),
        Updates.set(CORRELATION_ID, timer.causation?.correlationId),
        Updates.set(CAUSATION_ID, timer.causation?.causationId),
        Updates.set(HEADERS, Document(timer.headers)),
        Updates.set(STATUS, WireNames.of(TimerStatus.PENDING)),
        Updates.set(ATTEMPTS, 0),
        Updates.set(OUTCOME, null),
        // The operator, the owner and the space are left out when null; the causation's ids and the outcome
        // above are stored as null.
        setOrUnset(OPERATOR, MongoOperators.document(timer.operator)),
        setOrUnset(OWNER_ID, timer.scope.ownerId),
        setOrUnset(SPACE_ID, timer.scope.spaceId),
        setOrUnset(EXPIRE_FROM, timer.expireFrom),
    )

    /** The timer of [document], in [aggregate]'s collection, its [rule] and [status] read already. */
    fun timerOf(document: Document, aggregate: String, rule: ScheduleRule, status: TimerStatus) = Timer(
        id = document.getString(TIMER_ID),
        owner = document.get(OWNER, Document::class.java).let { owner ->
            AggregateType(context, aggregate).ref(owner.getString(TENANT_ID), owner.getString(ID))
        },
        key = document.getString(KEY),
        version = document.getInteger(VERSION),
        partition = document.getInteger(PARTITION),
        rule = rule,
        slot = document.getLong(SLOT),
        dueAt = document.getLong(DUE_AT),
        target = AggregateType(document.getString(TARGET_CONTEXT), document.getString(TARGET_AGGREGATE))
            .ref(document.getString(TARGET_TENANT_ID), document.getString(TARGET_ID)),
        commandType = document.getString(COMMAND_TYPE),
        body = document.getString(BODY),
        sourceRequestId = source(document, aggregate, SOURCE_REQUEST_ID),
        sourceAppendId = source(document, aggregate, SOURCE_APPEND_ID),
        causation = document.getString(CORRELATION_ID)?.let { Causation(it, document.getString(CAUSATION_ID)) },
        headers = document.get(HEADERS, Document::class.java).let { headers ->
            headers.keys.associateWith { headers.getString(it) }
        },
        status = status,
        attempts = document.getInteger(ATTEMPTS),
        outcome = document.getString(OUTCOME),
        operator = MongoOperators.of(document.get(OPERATOR, Document::class.java)),
        scope = Scope(document.getString(OWNER_ID), document.getString(SPACE_ID)),
        slotDueAt = document.getLong(SLOT_DUE_AT),
        skipped = document.getLong(SKIPPED),
        expireFrom = document.getLong(EXPIRE_FROM),
    )

    private fun source(document: Document, aggregate: String, field: String): String =
        Timers.stored(document[field], field) { "The timer ${document[TIMER_ID]} of $context.$aggregate" }
}

/** Sets [field] to [value], or leaves it out of the document when it is null. */
internal fun setOrUnset(field: String, value: Any?): Bson =
    value?.let { Updates.set(field, it) } ?: Updates.unset(field)
