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
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;

/** Java state fixtures for partial-value inclusion and null handling (#9212). */
public final class JavaPartialIncludeState {
    private JavaPartialIncludeState() {
    }

    public static class NonNullWithDefault {
        @JsonInclude(JsonInclude.Include.NON_NULL)
        public String banner = "WELCOME";
    }

    public static class NonNullWithNullDefault {
        @JsonInclude(JsonInclude.Include.NON_NULL)
        public String banner = null;
    }

    public static class SkipNullWithDefault {
        @JsonSetter(nulls = Nulls.SKIP)
        public String banner = "WELCOME";
    }

    /** Java class whose JSON creator requires a parameter, so probing falls back to its private no-arg constructor. */
    public static class PrivateNoArgWithCreator {
        public final String id;

        @JsonInclude(JsonInclude.Include.NON_NULL)
        public String banner = "WELCOME";

        private PrivateNoArgWithCreator() {
            this.id = "fallback";
        }

        @JsonCreator
        public PrivateNoArgWithCreator(@JsonProperty(value = "id", required = true) String id) {
            this.id = id;
        }
    }
}
