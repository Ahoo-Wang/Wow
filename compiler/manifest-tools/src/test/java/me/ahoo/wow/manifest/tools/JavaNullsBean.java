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
import jakarta.validation.constraints.NotNull;
import org.jspecify.annotations.NonNull;

/**
 * A Java bean whose properties are each marked on one of their members alone (#7706): the field, the getter, the
 * creator's parameter; a primitive the creator takes, which Wow's JSON refuses a body without, and one a setter
 * takes, which a body may leave out; and a computed property, of a getter alone.
 */
public class JavaNullsBean {
    @NotNull
    private final String onField;
    private final String onGetter;
    private final String onParameter;
    private final String none;
    private final long count;
    private int tally;

    @JsonCreator
    public JavaNullsBean(
        @JsonProperty("onField") String onField,
        @JsonProperty("onGetter") String onGetter,
        @JsonProperty("onParameter") @NotNull String onParameter,
        @JsonProperty("none") String none,
        @JsonProperty("count") long count
    ) {
        this.onField = onField;
        this.onGetter = onGetter;
        this.onParameter = onParameter;
        this.none = none;
        this.count = count;
    }

    public String getOnField() {
        return onField;
    }

    public @NonNull String getOnGetter() {
        return onGetter;
    }

    public String getOnParameter() {
        return onParameter;
    }

    public String getNone() {
        return none;
    }

    public long getCount() {
        return count;
    }

    /** A computed property, a getter with no field behind it: a reference, which takes null. */
    public String getSummary() {
        return none;
    }

    public int getTally() {
        return tally;
    }

    public void setTally(int tally) {
        this.tally = tally;
    }

    /** A value Java declares no nullability of: a Kotlin property of its inferred type is of a platform type. */
    public static String source() {
        return null;
    }
}
