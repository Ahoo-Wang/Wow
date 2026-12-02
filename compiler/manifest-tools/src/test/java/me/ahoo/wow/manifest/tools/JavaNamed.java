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
 * A Java class over a Kotlin one whose creator forwards the Kotlin class's non-null property to its constructor, which
 * refuses null, and keeps a reference of its own ([CreatorRequirednessTest], #7728).
 */
public class JavaNamed extends KotlinTitled {
    private final String note;

    @JsonCreator
    public JavaNamed(@JsonProperty("name") String name, @JsonProperty("note") String note) {
        super(name);
        this.note = note;
    }

    public String getNote() {
        return note;
    }
}
