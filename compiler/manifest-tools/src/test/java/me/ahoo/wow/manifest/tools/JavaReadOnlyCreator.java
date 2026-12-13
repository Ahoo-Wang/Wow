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

package me.ahoo.wow.manifest.tools;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * A Java class whose creator takes one property and whose other one Jackson writes and never reads
 * ([CreatorRequirednessTest], #7728).
 */
public class JavaReadOnlyCreator {
    private final int count;
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    private final int total;

    @JsonCreator
    public JavaReadOnlyCreator(@JsonProperty("count") int count) {
        this.count = count;
        this.total = count * 2;
    }

    public int getCount() {
        return count;
    }

    public int getTotal() {
        return total;
    }
}
