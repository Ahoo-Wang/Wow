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

package me.ahoo.wow.elasticsearch

/**
 * An index, or the alias it is behind, is not what this version declares: read from the cluster and compared
 * ([ElasticsearchIndices]), so no retry changes it, only the operator who mends the index the message names. Any other
 * failure of the same request, the cluster out of reach or a read not granted, is thrown as it is and says nothing of
 * the index.
 */
internal class ElasticsearchIndexRefusedException(message: String) : IllegalStateException(message)
