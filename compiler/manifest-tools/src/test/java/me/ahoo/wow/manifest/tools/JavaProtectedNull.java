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

import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;

/**
 * Java class with a protected no-arg constructor leaving a required field null (#10389): its serializer dereferences
 * that field, so synthetic construction warns instead of falsely refusing a valid declared type.
 */
@JsonSerialize(using = JavaProtectedNull.Writer.class)
@JsonDeserialize(using = JavaProtectedNull.Reader.class)
public class JavaProtectedNull {
    private String code;

    protected JavaProtectedNull() {
    }

    public JavaProtectedNull(String code) {
        this.code = code;
    }

    public String getCode() {
        return code;
    }

    public static class Writer extends ValueSerializer<JavaProtectedNull> {
        @Override
        public void serialize(JavaProtectedNull value, JsonGenerator gen, SerializationContext ctxt) {
            gen.writeString(value.code.toUpperCase());
        }
    }

    public static class Reader extends ValueDeserializer<JavaProtectedNull> {
        @Override
        public JavaProtectedNull deserialize(JsonParser p, DeserializationContext ctxt) {
            return new JavaProtectedNull(p.getString());
        }
    }

    /** Java class with only a protected no-arg constructor leaving a required field null (#10389). */
    @JsonSerialize(using = OnlyProtectedWriter.class)
    @JsonDeserialize(using = OnlyProtectedReader.class)
    public static class OnlyProtected {
        private String code;

        protected OnlyProtected() {
        }

        private OnlyProtected(String code) {
            this.code = code;
        }

        public String getCode() {
            return code;
        }
    }

    public static class OnlyProtectedWriter extends ValueSerializer<OnlyProtected> {
        @Override
        public void serialize(OnlyProtected value, JsonGenerator gen, SerializationContext ctxt) {
            gen.writeString(value.code.toUpperCase());
        }
    }

    public static class OnlyProtectedReader extends ValueDeserializer<OnlyProtected> {
        @Override
        public OnlyProtected deserialize(JsonParser p, DeserializationContext ctxt) {
            return new OnlyProtected(p.getString());
        }
    }

    /** Java holder with a final field used to exercise Java-field property probing (#10389). */
    public static class FinalFieldHolder {
        public final String id;
        public final String tag;

        public FinalFieldHolder() {
            this("1", "ok");
        }

        public FinalFieldHolder(String id, String tag) {
            this.id = id;
            this.tag = tag;
        }
    }
}
