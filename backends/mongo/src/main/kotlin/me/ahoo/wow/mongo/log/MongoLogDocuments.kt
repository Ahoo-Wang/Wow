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

package me.ahoo.wow.mongo.log

import me.ahoo.wow.api.aggregate.AggregateType
import me.ahoo.wow.api.aggregate.Scope
import me.ahoo.wow.api.decide.Causation
import me.ahoo.wow.mongo.ExactBson
import me.ahoo.wow.mongo.MongoAccess
import me.ahoo.wow.mongo.MongoOperators
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ACCESS
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ACCESS_AS_OF_EPOCH
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ACCESS_KEY
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.ACCESS_VERSION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.AGGREGATE_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.BODY
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.CAUSATION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.CAUSATION_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.COMMAND_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.COMMAND_TYPE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.COMMIT_TIME
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.CORRELATION_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.EVENTS
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.HEADERS
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.KEY_CHANGES
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.NAME
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.OPERATOR
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.OWNER_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.PARTITION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.REQUEST_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.REVISION
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SEQUENCE
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.SPACE_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.TENANT_ID
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.TRANSPORT
import me.ahoo.wow.mongo.log.MongoEventLog.Companion.VERSION
import me.ahoo.wow.mongo.mongo
import me.ahoo.wow.spi.log.AppendIds
import me.ahoo.wow.spi.log.EventRecord
import me.ahoo.wow.spi.log.EventStreamRecord
import me.ahoo.wow.spi.log.KeyChanges
import me.ahoo.wow.spi.log.LogEntry
import me.ahoo.wow.spi.log.LogPosition
import me.ahoo.wow.spi.log.RequestLookup
import org.bson.Document
import org.bson.types.Binary

/**
 * The documents of a context's log on MongoDB: a stream's, as appended, and the entry or stream a read gives back. A
 * field without a value is left out rather than written as null (the owner, the space, the causation, as the built-in
 * access attributes are, [MongoAccess.log]): a read gives it back as null, and a match on null matches its absence.
 */
internal class MongoLogDocuments(private val context: String) {
    /** [stream]'s document, its sequence set when it is inserted. */
    fun documentOf(partition: Int, stream: EventStreamRecord, transport: ByteArray?) = Document()
        .append(PARTITION, partition)
        .append(SEQUENCE, 0L)
        .append(TENANT_ID, stream.ref.tenantId)
        .append(AGGREGATE_ID, stream.ref.id)
        .append(VERSION, stream.version)
        .append(COMMAND_ID, stream.commandId)
        .append(REQUEST_ID, stream.requestId)
        .append(COMMAND_TYPE, stream.commandType)
        .append(COMMIT_TIME, stream.commitTime)
        .append(APPEND_ID, stream.appendId)
        .apply { stream.sourceAppendId?.let { append(SOURCE_APPEND_ID, it) } }
        .append(
            EVENTS,
            stream.events.map {
                Document(NAME, it.name).append(REVISION, it.revision).append(BODY, ExactBson.document(it.body))
            },
        )
        .apply {
            stream.scope.ownerId?.let { append(OWNER_ID, it) }
            stream.scope.spaceId?.let { append(SPACE_ID, it) }
            stream.causation?.let {
                append(CAUSATION, Document(CORRELATION_ID, it.correlationId).append(CAUSATION_ID, it.causationId))
            }
        }
        .append(HEADERS, Document(stream.headers))
        .apply { stream.keyChanges?.let { append(KEY_CHANGES, it.text) } }
        .apply { MongoOperators.document(stream.operator)?.let { append(OPERATOR, it) } }
        .apply { stamp(stream) }
        .apply { transport?.let { append(TRANSPORT, Binary(it)) } }

    /** Adds [stream]'s access attributes, version, and claim epoch: absent when unstamped at epoch 0. */
    private fun Document.stamp(stream: EventStreamRecord) {
        stream.access?.let { access ->
            append(ACCESS, MongoAccess.log(access))
            MongoAccess.keys(stream.ref.tenantId, access).takeUnless { it.isEmpty() }?.let { append(ACCESS_KEY, it) }
        }
        stream.accessVersion?.let { append(ACCESS_VERSION, it) }
        if (stream.accessVersion != null || stream.accessEpoch > 0) {
            append(ACCESS_AS_OF_EPOCH, stream.accessEpoch)
        }
    }

    /** The transport bytes as stored: the driver reads generic binary data as a byte array, other subtypes as [Binary]. */
    fun transportOf(document: Document): ByteArray? = when (val stored = document[TRANSPORT]) {
        null -> null
        is ByteArray -> stored
        is Binary -> stored.data
        else -> error("The transport of a stream is binary data, not ${stored::class.java.name}.")
    }

    private fun strings(document: Document): Map<String, String> = document.keys.associateWith {
        document.getString(
            it
        )
    }

    fun entryOf(aggregate: String, document: Document) = LogEntry(
        LogPosition(document.getInteger(PARTITION), document.getLong(SEQUENCE)),
        streamOf(aggregate, document),
        transportOf(document),
    )

    fun streamOf(aggregate: String, document: Document) = EventStreamRecord(
        ref = AggregateType(context, aggregate)
            .ref(document.getString(TENANT_ID), document.getString(AGGREGATE_ID)),
        version = document.getInteger(VERSION),
        commandId = document.getString(COMMAND_ID),
        requestId = document.getString(REQUEST_ID),
        commandType = document.getString(COMMAND_TYPE),
        commitTime = document.getLong(COMMIT_TIME),
        events = document.getList(EVENTS, Document::class.java).map {
            EventRecord(
                it.getString(NAME),
                it.getInteger(REVISION),
                ExactBson.json(it.get(BODY, Document::class.java)),
            )
        },
        scope = Scope(document.getString(OWNER_ID), document.getString(SPACE_ID)),
        causation = document.get(CAUSATION, Document::class.java)?.let {
            Causation(it.getString(CORRELATION_ID), it.getString(CAUSATION_ID))
        },
        headers = strings(document.get(HEADERS, Document::class.java)),
        operator = MongoOperators.of(document.get(OPERATOR, Document::class.java)),
        access = MongoAccess.ofLog(document.get(ACCESS, Document::class.java)),
        accessVersion = document.getInteger(ACCESS_VERSION),
        keyChanges = document.getString(KEY_CHANGES)?.let(KeyChanges::ofText),
        accessEpoch = (document[ACCESS_AS_OF_EPOCH] as Number?)?.toInt() ?: 0,
        appendId = AppendIds.stored(document[APPEND_ID] as? String, APPEND_ID) {
            "The stream of $context.$aggregate/${document[TENANT_ID]}/${document[AGGREGATE_ID]}@${document[VERSION]}"
        },
        sourceAppendId = AppendIds.storedSource(document[SOURCE_APPEND_ID], SOURCE_APPEND_ID) {
            "The stream of $context.$aggregate/${document[TENANT_ID]}/${document[AGGREGATE_ID]}@${document[VERSION]}"
        },
    )

    /** What [document], a void of [aggregate]'s log, answers: voided, with the source of the command it was written for. */
    fun voidOf(aggregate: String, document: Document): RequestLookup.Voided = RequestLookup.Voided.of(
        AppendIds.storedSource(document[SOURCE_APPEND_ID], SOURCE_APPEND_ID) {
            "The void of request ${document[REQUEST_ID]} in $context.$aggregate"
        },
    )

    companion object {
        /** The append that wrote a stream ([EventStreamRecord.appendId]): every stream has it, no placeholder does. */
        const val APPEND_ID = "append_id"

        /**
         * The source commit of the command a stream or a void was written for ([EventStreamRecord.sourceAppendId]): left
         * out when it has none.
         */
        const val SOURCE_APPEND_ID = "source_append_id"
    }
}
