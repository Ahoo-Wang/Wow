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
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonValue;
import tools.jackson.core.JsonGenerator;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.ValueSerializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;

/** Public Java records with custom serializers for {@link DeclaredTypeProbeFidelityTest} (#10389). */
@JsonSerialize(using = JavaDeclaredRecord.Writer.class)
public record JavaDeclaredRecord(String code, int count) {
    public static final class Writer extends ValueSerializer<JavaDeclaredRecord> {
        @Override
        public void serialize(JavaDeclaredRecord value, JsonGenerator gen, SerializationContext ctxt) {
            gen.writeString(value.code + ":" + value.count);
        }
    }

    @JsonSerialize(using = ReadableWriter.class)
    @JsonDeserialize(using = ReadableReader.class)
    public record Readable(String code, int count) {
    }

    public static final class ReadableWriter extends ValueSerializer<Readable> {
        @Override
        public void serialize(Readable value, JsonGenerator gen, SerializationContext ctxt) {
            gen.writeString(value.code + ":" + value.count);
        }
    }

    public static final class ReadableReader extends ValueDeserializer<Readable> {
        @Override
        public Readable deserialize(JsonParser p, DeserializationContext ctxt) {
            String[] parts = p.getString().split(":");
            return new Readable(parts[0], Integer.parseInt(parts[1]));
        }
    }

    /** Lossy Java record whose @JsonValue drops currency (#10389). */
    public record LossyMoney(String currency, long cents) {
        @JsonValue
        public long wire() {
            return cents;
        }

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public static LossyMoney of(long cents) {
            return new LossyMoney("USD", cents);
        }
    }

    public enum Level { LOW, HIGH }

    public static final class LevelWriter extends ValueSerializer<Level> {
        @Override
        public void serialize(Level value, JsonGenerator gen, SerializationContext ctxt) {
            gen.writeString(value.name().toLowerCase());
        }
    }

    public static final class BrokenLevelReader extends ValueDeserializer<Level> {
        @Override
        public Level deserialize(JsonParser p, DeserializationContext ctxt) {
            String raw = p.getString();
            if ("low".equals(raw)) {
                return Level.LOW;
            }
            throw new IllegalStateException("broken level " + raw);
        }
    }

    /** F14: Java record with declared enum property whose reader fails on the second constant. */
    public record EnumOrder(
        String id,
        @JsonSerialize(using = LevelWriter.class)
        @JsonDeserialize(using = BrokenLevelReader.class)
        Level level
    ) {
    }

    @JsonSubTypes({
        @JsonSubTypes.Type(value = FirstLeaf.class, name = "first"),
        @JsonSubTypes.Type(value = SecondLeaf.class, name = "second"),
    })
    public sealed interface SealedKind permits FirstLeaf, SecondLeaf {
    }

    public record FirstLeaf(int a) implements SealedKind {
    }

    public record SecondLeaf(int b) implements SealedKind {
    }

    public static final class SealedWriter extends ValueSerializer<SealedKind> {
        @Override
        public void serialize(SealedKind value, JsonGenerator gen, SerializationContext ctxt) {
            if (value instanceof FirstLeaf f) {
                gen.writeString("first:" + f.a());
            } else if (value instanceof SecondLeaf s) {
                gen.writeString("second:" + s.b());
            }
        }
    }

    public static final class BrokenSealedReader extends ValueDeserializer<SealedKind> {
        @Override
        public SealedKind deserialize(JsonParser p, DeserializationContext ctxt) {
            String raw = p.getString();
            if (raw.startsWith("first:")) {
                return new FirstLeaf(Integer.parseInt(raw.substring(6)));
            }
            throw new IllegalStateException("broken sealed " + raw);
        }
    }

    /** F14: Java record with declared sealed property whose reader fails on the second leaf. */
    public record SealedOrder(
        String id,
        @JsonSerialize(using = SealedWriter.class)
        @JsonDeserialize(using = BrokenSealedReader.class)
        SealedKind kind
    ) {
    }

    /** Non-record Java class with public parameterized constructor and declared enum property. */
    public static final class FinalEnumHolder {
        public final String id;
        @JsonSerialize(using = LevelWriter.class)
        @JsonDeserialize(using = BrokenLevelReader.class)
        public final Level level;

        public FinalEnumHolder(String id, Level level) {
            this.id = id;
            this.level = level;
        }
    }

    /** Non-record Java class with public constructor whose custom codec drops currency. */
    public static final class LossyJavaClass {
        public final String currency;
        public final long cents;

        public LossyJavaClass(String currency, long cents) {
            this.currency = currency;
            this.cents = cents;
        }

        @JsonValue
        public long wire() {
            return cents;
        }

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public static LossyJavaClass of(long cents) {
            return new LossyJavaClass("USD", cents);
        }
    }

    /** Java 1-arg String class whose custom reader accepts only ISO country codes (retried with "US"). */
    @JsonSerialize(using = JavaCountryCodeWriter.class)
    @JsonDeserialize(using = JavaCountryCodeReader.class)
    public static final class JavaCountryCode {
        public final String iso;

        public JavaCountryCode(String iso) {
            this.iso = iso;
        }
    }

    public static final class JavaCountryCodeWriter extends ValueSerializer<JavaCountryCode> {
        @Override
        public void serialize(JavaCountryCode value, JsonGenerator gen, SerializationContext ctxt) {
            gen.writeString(value.iso);
        }
    }

    public static final class JavaCountryCodeReader extends ValueDeserializer<JavaCountryCode> {
        @Override
        public JavaCountryCode deserialize(JsonParser p, DeserializationContext ctxt) {
            String raw = p.getString();
            if (!"US".equals(raw)) {
                throw new IllegalArgumentException("expected US, got " + raw);
            }
            return new JavaCountryCode(raw);
        }
    }

    /** Java class built via public static final constant field with a custom serializer/reader. */
    @JsonSerialize(using = JavaConstantStatusWriter.class)
    @JsonDeserialize(using = JavaConstantStatusReader.class)
    public static final class JavaConstantStatus {
        private static final String HIDDEN = "hidden";
        public static final String TAG = "status";
        public static final JavaConstantStatus INSTANCE = new JavaConstantStatus("ok");
        public static final JavaConstantStatus DEFAULT = INSTANCE;
        public final String code;

        private JavaConstantStatus(String code) {
            this.code = code;
        }
    }

    public static final class JavaConstantStatusWriter extends ValueSerializer<JavaConstantStatus> {
        @Override
        public void serialize(JavaConstantStatus value, JsonGenerator gen, SerializationContext ctxt) {
            gen.writeString(value.code);
        }
    }

    public static final class JavaConstantStatusReader extends ValueDeserializer<JavaConstantStatus> {
        @Override
        public JavaConstantStatus deserialize(JsonParser p, DeserializationContext ctxt) {
            return JavaConstantStatus.DEFAULT;
        }
    }

    /** Java class with non-public ctor whose custom wire representation changes its field. */
    public static final class JavaPrivateChanged {
        public final String code;

        private JavaPrivateChanged(String code) {
            this.code = code;
        }

        @JsonValue
        public String wire() {
            return code.toUpperCase();
        }

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public static JavaPrivateChanged of(String code) {
            return new JavaPrivateChanged(code);
        }
    }

    /** Java class with public ctor invariant rejecting single-arg variation while changing on round trip. */
    public static final class JavaInvariantRange {
        public final int from;
        public final int to;

        public JavaInvariantRange(int from, int to) {
            if (from != to) {
                throw new IllegalArgumentException("from != to");
            }
            this.from = from;
            this.to = to;
        }

        @JsonValue
        public String wire() {
            return Math.max(from, 100) + ":" + Math.max(to, 100);
        }

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public static JavaInvariantRange of(String raw) {
            String[] parts = raw.split(":");
            return new JavaInvariantRange(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
        }
    }

    /** Java class whose custom codec canonicalizes strings to uppercase. */
    public static final class JavaCanonicalString {
        public final String code;

        public JavaCanonicalString(String code) {
            this.code = code;
        }

        @JsonValue
        public String wire() {
            return code.toUpperCase();
        }

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public static JavaCanonicalString of(String raw) {
            return new JavaCanonicalString(raw);
        }
    }

    /** Java class whose ctor ignores a parameter so varying it leaves fields identical. */
    public static final class JavaIgnoredParam {
        public final String code;

        public JavaIgnoredParam(String code, int ignored) {
            this.code = code;
        }

        @JsonValue
        public String wire() {
            return code;
        }

        @JsonCreator(mode = JsonCreator.Mode.DELEGATING)
        public static JavaIgnoredParam of(String raw) {
            return new JavaIgnoredParam(raw, 0);
        }
    }

    /** Non-record Java class with type-matched constructor parameter for declared enum property. */
    public static final class JavaTypedEnumHolder {
        public final String id;
        @JsonSerialize(using = LevelWriter.class)
        @JsonDeserialize(using = BrokenLevelReader.class)
        public final Level severity;

        public JavaTypedEnumHolder(
            @JsonProperty("id") String id,
            @JsonProperty("severity") Level lv
        ) {
            this.id = id;
            this.severity = lv;
        }
    }

    /** Unbuildable Java class (private ctor, no factory) used as an unbuildable constructor parameter. */
    public static final class JavaUnbuildableParam {
        public final String value;

        private JavaUnbuildableParam(String value) {
            this.value = value;
        }
    }

    /** Java class with an unbuildable first ctor and a buildable second ctor. */
    @JsonSerialize(using = JavaMultiCtorWriter.class)
    @JsonDeserialize(using = JavaMultiCtorReader.class)
    public static final class JavaMultiCtor {
        public final String name;

        public JavaMultiCtor(JavaUnbuildableParam unbuildable, int n) {
            throw new IllegalStateException("unbuildable ctor");
        }

        public JavaMultiCtor(String name) {
            this.name = name;
        }
    }

    public static final class JavaMultiCtorWriter extends ValueSerializer<JavaMultiCtor> {
        @Override
        public void serialize(JavaMultiCtor value, JsonGenerator gen, SerializationContext ctxt) {
            gen.writeString(value.name);
        }
    }

    public static final class JavaMultiCtorReader extends ValueDeserializer<JavaMultiCtor> {
        @Override
        public JavaMultiCtor deserialize(JsonParser p, DeserializationContext ctxt) {
            return new JavaMultiCtor(p.getString());
        }
    }

    /** Java class whose constructor rejects HIGH so variant installation fails cleanly. */
    public static final class JavaRestrictedEnumHolder {
        public final String id;
        @JsonSerialize(using = LevelWriter.class)
        @JsonDeserialize(using = BrokenLevelReader.class)
        public final Level severity;

        public JavaRestrictedEnumHolder(
            @JsonProperty("id") String id,
            @JsonProperty("severity") Level severity
        ) {
            if (severity == Level.HIGH) {
                throw new IllegalArgumentException("HIGH disallowed");
            }
            this.id = id;
            this.severity = severity;
        }
    }

    /** Java class with ambiguous first ctor (two Strings) and matching second ctor for declared enum property. */
    public static final class JavaFallbackCtorEnumHolder {
        public final String id;
        @JsonSerialize(using = LevelWriter.class)
        @JsonDeserialize(using = BrokenLevelReader.class)
        public final Level severity;

        public JavaFallbackCtorEnumHolder(String a, String b) {
            this.id = a + b;
            this.severity = Level.LOW;
        }

        public JavaFallbackCtorEnumHolder(
            @JsonProperty("id") String id,
            @JsonProperty("severity") Level lv
        ) {
            this.id = id;
            this.severity = lv;
        }
    }

    /** Java class whose 1-arg ctor lacks the declared property type so rebuild skips it for the 2-arg ctor. */
    public static final class JavaOneArgSkipEnumHolder {
        public final String id;
        @JsonSerialize(using = LevelWriter.class)
        @JsonDeserialize(using = BrokenLevelReader.class)
        public final Level severity;

        public JavaOneArgSkipEnumHolder(String only) {
            this.id = only;
            this.severity = Level.LOW;
        }

        public JavaOneArgSkipEnumHolder(
            @JsonProperty("id") String id,
            @JsonProperty("severity") Level lv
        ) {
            this.id = id;
            this.severity = lv;
        }
    }
}
