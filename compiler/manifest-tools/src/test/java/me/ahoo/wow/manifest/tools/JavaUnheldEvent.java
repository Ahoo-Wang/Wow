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
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;

/** A Java event whose ignored constructor-set final field is lost on replay (#9188). */
public class JavaUnheldEvent {
    public static final String CONSTANT = "ignored-static";

    public final int level;

    @JsonIgnore
    public final String tier;

    @JsonCreator
    public JavaUnheldEvent(@JsonProperty("level") int level) {
        this(level, "default");
    }

    public JavaUnheldEvent(int level, String tier) {
        this.level = level;
        this.tier = tier;
    }

    /** A Java event with only a no-arg constructor: its final field is fixed, never constructor-supplied. */
    public static class NoArgFixed {
        public int level;

        @JsonIgnore
        public final String fixed = "constant";
    }

    /** A Java event with a no-arg constructor and an ignored mutable field assigned after construction. */
    public static class NoArgMutable {
        public int level;

        @JsonIgnore
        public String note = "default";
    }
}
