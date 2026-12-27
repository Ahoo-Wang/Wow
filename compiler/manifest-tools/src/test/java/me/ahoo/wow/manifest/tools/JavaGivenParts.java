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
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.PropertyNamingStrategies;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonNaming;

/**
 * Java classes whose members are all given at construction, for {@link UnprobedEventClassesTest} (#10389): each has no
 * constructor without arguments and is read from no <code>{}</code>, so only its own constructor builds an instance.
 */
public final class JavaGivenParts {
    private JavaGivenParts() {
    }

    /** Written in an object of its type id: Wow's JSON reads no subtype from <code>{}</code>. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    @JsonSubTypes({
        @JsonSubTypes.Type(value = Part.class, name = "held"),
        @JsonSubTypes.Type(value = Other.class, name = "other"),
    })
    public interface Choice {
    }

    public record Other(String label) implements Choice {
    }

    /** The part of the generated corpus' case c06, whose values are left out when null. */
    @JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)
    public record Part(
        String tag,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<GivenDisplayText> displayValue,
        @JsonInclude(JsonInclude.Include.NON_NULL) List<GivenConfidentialText> confidentialValue
    ) implements Choice {
    }

    public record Parts(String note, Map<String, Choice> parts) {
    }

    /** Builds without its code, of which the build makes no value: no probe gives it another. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    public record CodedPart(String tag, @JsonInclude(JsonInclude.Include.NON_NULL) UpCode code) {
    }

    public record CodedParts(String note, Map<String, CodedPart> parts) {
    }

    /** Refuses to be built without its code, of which the build makes no value: no probe of any member runs. */
    @JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.WRAPPER_OBJECT)
    public record CheckedPart(UpCode code, @JsonInclude(JsonInclude.Include.NON_NULL) List<String> notes) {
        public CheckedPart {
            Objects.requireNonNull(code);
        }
    }

    public record CheckedParts(String note, Map<String, CheckedPart> parts) {
    }

    /** Read by a reader of its own that keeps each member, and refuses a body without them. */
    @JsonDeserialize(using = KeptReader.class)
    public record Kept(String tag, long total) {
    }

    public record KeptHolder(String note, Kept kept) {
    }

    public static final class KeptReader extends ValueDeserializer<Kept> {
        @Override
        public Kept deserialize(JsonParser p, DeserializationContext ctxt) {
            JsonNode node = ctxt.readTree(p);
            return new Kept(node.required("tag").asString(), node.required("total").asLong());
        }
    }

    /** Read the same way, beside a code of which the build makes no value. */
    @JsonDeserialize(using = CodedKeptReader.class)
    public record CodedKept(String tag, UpCode code) {
    }

    public record CodedKeptHolder(String note, CodedKept kept) {
    }

    public static final class CodedKeptReader extends ValueDeserializer<CodedKept> {
        @Override
        public CodedKept deserialize(JsonParser p, DeserializationContext ctxt) {
            JsonNode node = ctxt.readTree(p);
            JsonNode code = node.required("code");
            return new CodedKept(
                node.required("tag").asString(),
                code.isNull() ? null : new UpCode(code.required("value").asString())
            );
        }
    }

    /** A read-only total its creator reads back by another name, refusing a body without its sku. */
    public static final class RestoredTotal {
        private final String sku;
        @JsonProperty(access = JsonProperty.Access.READ_ONLY)
        private final Long total;

        public RestoredTotal(String sku, Long total) {
            this.sku = sku;
            this.total = total;
        }

        @JsonCreator
        public static RestoredTotal of(@JsonProperty("sku") String sku, @JsonProperty("sum") Long sum) {
            return new RestoredTotal(Objects.requireNonNull(sku), sum);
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
}
