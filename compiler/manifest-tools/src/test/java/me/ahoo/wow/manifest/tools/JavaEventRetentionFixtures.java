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

import com.fasterxml.jackson.annotation.JsonAnyGetter;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.Map;

/** Java event fixtures for replay retention checks (#10175). */
public final class JavaEventRetentionFixtures {
    private JavaEventRetentionFixtures() {
    }

    /** A non-final ignored Java field beside a paired any-setter, lost on replay. */
    public static class JavaOpenIgnoredField extends UsOpen {
        private String sku = "";
        @JsonIgnore
        public String note = "";

        public JavaOpenIgnoredField() {
        }

        public JavaOpenIgnoredField(String sku) {
            this.sku = sku;
        }

        public String getSku() {
            return sku;
        }

        public void setSku(String sku) {
            this.sku = sku;
        }
    }

    /** A read-only final Java field beside a paired any-setter whose creator reads it back under another name. */
    public static class JavaRestoredOpenTotal extends UsOpen {
        private final String sku;
        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        private final Long total;

        public JavaRestoredOpenTotal(String sku, Long total) {
            this.sku = sku;
            this.total = total;
        }

        @JsonCreator
        public static JavaRestoredOpenTotal of(
            @JsonProperty("sku") String sku,
            @JsonProperty("sum") Long sum
        ) {
            return new JavaRestoredOpenTotal(sku, sum);
        }

        public String getSku() {
            return sku;
        }

        public Long getTotal() {
            return total;
        }

        public Long getSum() {
            return total;
        }
    }

    /** A final Java field omitted when null while its creator fills a non-null default. */
    public static class JavaDefaultedNote {
        private final String sku;
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private final String note;

        public JavaDefaultedNote(String sku, String note) {
            this.sku = sku;
            this.note = note;
        }

        @JsonCreator
        public static JavaDefaultedNote of(
            @JsonProperty("sku") String sku,
            @JsonProperty("note") String note
        ) {
            return new JavaDefaultedNote(sku, note == null ? "WELCOME" : note);
        }

        public String getSku() {
            return sku;
        }

        public String getNote() {
            return note;
        }
    }

    /** A primitive final Java field omitted when 0 while its creator fills a non-zero default. */
    public static class JavaPrimitiveDefaultNote {
        private final String sku;
        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        private final int count;

        public JavaPrimitiveDefaultNote(String sku, int count) {
            this.sku = sku;
            this.count = count;
        }

        @JsonCreator
        public static JavaPrimitiveDefaultNote of(
            @JsonProperty("sku") String sku,
            @JsonProperty("count") Integer count
        ) {
            return new JavaPrimitiveDefaultNote(sku, count == null ? 5 : count);
        }

        public String getSku() {
            return sku;
        }

        public int getCount() {
            return count;
        }
    }

    /** A non-final ignored Java field restored through a paired any-getter and any-setter. */
    public static class JavaOpenRestoredField {
        private String sku = "";
        @JsonIgnore
        public String note = "";

        public JavaOpenRestoredField() {
        }

        public JavaOpenRestoredField(String sku) {
            this.sku = sku;
        }

        public String getSku() {
            return sku;
        }

        public void setSku(String sku) {
            this.sku = sku;
        }

        @JsonAnyGetter
        public Map<String, String> entries() {
            return Map.of("written", note);
        }

        @JsonAnySetter
        public void put(String key, String value) {
            if ("written".equals(key)) {
                this.note = value;
            }
        }
    }

    /** A plain bean instantiated by its no-arg constructor during Java constructor probing. */
    public static class PlainBean {
        public String label = "plain";
    }

    /** A Java class with no parameterized constructors. */
    public static class JavaNoParamCtor {
        public final int fixed = 1;
    }

    /** A Java class whose parameterized constructor always throws. */
    public static class JavaThrowingCtor {
        public final String value;

        public JavaThrowingCtor(String value) {
            throw new IllegalStateException("unbuildable " + value);
        }
    }

    /** A Java class whose final field does not depend on any constructor parameter. */
    public static class JavaConstantField {
        private final String sku;
        public final int fixed = 7;

        public JavaConstantField(String sku) {
            this.sku = sku;
        }

        public String getSku() {
            return sku;
        }
    }

    /**
     * A Java class mixing a no-arg bean parameter, an unconstructible non-primitive parameter, a guarded parameter
     * rejecting one probe value, and a transforming parameter whose stored value matches another probe value.
     */
    public static class JavaMixedCtor {
        public final PlainBean bean;
        public final UpCode code;
        public final String mode;
        public final String note;

        public JavaMixedCtor(PlainBean bean, UpCode code, String mode, String note) {
            if (!"probe".equals(mode)) {
                throw new IllegalArgumentException("rejected mode");
            }
            this.bean = bean;
            this.code = code;
            this.mode = mode;
            this.note = "probe".equals(note) ? "probe-2" : "x-" + note;
        }
    }

    /** A Java class whose getter throws on a changed probe value so serialization cannot complete. */
    public static class JavaUnserializableOnChange {
        private final String sku;
        private final Long total;

        public JavaUnserializableOnChange(String sku, Long total) {
            this.sku = sku;
            this.total = total;
        }

        public String getSku() {
            return sku;
        }

        public Long getTotal() {
            if (Long.valueOf(2L).equals(total)) {
                throw new IllegalStateException("boom");
            }
            return total;
        }

        public Long rawTotal() {
            return total;
        }
    }
}
