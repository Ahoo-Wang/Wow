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

package me.ahoo.wow.mongo

import com.mongodb.ReadPreference
import com.mongodb.WriteConcern
import com.mongodb.client.MongoClient
import com.mongodb.client.MongoDatabase
import me.ahoo.wow.api.annotation.InternalWowApi
import org.bson.codecs.BsonValueCodecProvider
import org.bson.codecs.CollectionCodecProvider
import org.bson.codecs.DocumentCodecProvider
import org.bson.codecs.IterableCodecProvider
import org.bson.codecs.MapCodecProvider
import org.bson.codecs.configuration.CodecRegistries
import org.bson.codecs.configuration.CodecRegistry
import java.util.concurrent.TimeUnit
import kotlin.time.Duration

/**
 * The database handle every store of Wow reads and writes through: each write acknowledged by a majority of the
 * replica set (`w: majority`) and each read sent to the primary, both set on the handle so that a client whose
 * default is `w: 1` or a secondary read preference cannot weaken them, every stored document and array decoded as
 * plain BSON values without the driver's `DocumentToDBRefTransformer` ([plainDocuments]), and each call bounded by
 * its store's timeout ([MongoTimeouts]). A write the primary acknowledged alone is lost when the primary fails over
 * before it replicates: a reservation (a uniqueness broken), a timer (a command never sent), a checkpoint, a lease,
 * a ledger entry. Snapshots are derivable from the log, but take majority too: one rule for every collection is
 * simpler than an exception that has to stay true. A read from a secondary lags: a state load would read an older
 * version and fail its append as a conflict, and a log, checkpoint, lease or timer read would read behind what this
 * node wrote. The queries' storages take their own read preference (`query-read-preference`).
 */
@InternalWowApi
object MongoDatabases {
    /**
     * Plain BSON container codecs, without the driver's `DocumentToDBRefTransformer`: a stored sub-document holding
     * `$ref` and `$id` (or inside a list/map) decodes back as a `Document`, never a `com.mongodb.DBRef` (which would
     * fail [ExactBson], drop sibling fields, reorder keys, or throw on non-string `$ref`/`$db` or null `$id`).
     * [BsonValueCodecProvider] precedes [CollectionCodecProvider] and [MapCodecProvider] so `BsonDocument` and
     * `BsonArray` keep their own codecs.
     */
    private val PLAIN_DOCUMENTS: CodecRegistry = CodecRegistries.fromProviders(
        BsonValueCodecProvider(),
        DocumentCodecProvider(),
        CollectionCodecProvider(),
        IterableCodecProvider(),
        MapCodecProvider(),
    )

    /**
     * [database] decoding every stored document and array as plain BSON values (no `DocumentToDBRefTransformer`),
     * keeping its write concern, read concern, read preference, timeout and remaining codecs.
     */
    @JvmStatic
    fun plainDocuments(database: MongoDatabase): MongoDatabase =
        database.withCodecRegistry(CodecRegistries.fromRegistries(PLAIN_DOCUMENTS, database.codecRegistry))

    /** [name] on [client] as Wow's stores use it: majority writes, primary reads, plain documents, each call bounded by [timeout]. */
    @JvmStatic
    fun of(client: MongoClient, name: String, timeout: Duration = MongoTimeouts.OPERATION): MongoDatabase =
        plainDocuments(client.getDatabase(name))
            .withWriteConcern(WriteConcern.MAJORITY)
            .withReadPreference(ReadPreference.primary())
            .withTimeout(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS)
}
