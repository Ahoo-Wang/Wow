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
 * A Java class that extends a Kotlin one whose property has a default: its own creator takes the primitive, so Wow's
 * JSON refuses a body without it, whatever the Kotlin constructor says.
 */
public class JavaOfKotlin extends KotlinCounted {
    private final String label;

    @JsonCreator
    public JavaOfKotlin(@JsonProperty("count") int count, @JsonProperty("label") String label) {
        super(count);
        this.label = label;
    }

    public String getLabel() {
        return label;
    }
}
