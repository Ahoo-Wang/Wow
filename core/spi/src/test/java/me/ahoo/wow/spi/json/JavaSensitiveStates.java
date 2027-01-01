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

package me.ahoo.wow.spi.json;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonValue;
import me.ahoo.wow.api.query.annotation.Mask;
import me.ahoo.wow.api.query.annotation.Sensitive;
import me.ahoo.wow.api.query.annotation.SensitivityLevel;
import tools.jackson.core.JsonGenerator;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.SerializationContext;
import tools.jackson.databind.annotation.JsonSerialize;
import tools.jackson.databind.jsonFormatVisitors.JsonFormatVisitorWrapper;
import tools.jackson.databind.ser.std.StdSerializer;
import tools.jackson.databind.util.StdConverter;

/** Java state fixtures whose sensitive fields are exposed through JavaBean getters. */
public final class JavaSensitiveStates {
    private JavaSensitiveStates() {
    }

    /** A private boolean field marked sensitive, written by an {@code is} getter. */
    public static class FlagByField {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        private boolean active;

        public boolean isActive() {
            return active;
        }
    }

    /** Control: the same property with {@link Sensitive} declared on the {@code is} getter itself. */
    public static class FlagByGetter {
        private boolean active;

        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        public boolean isActive() {
            return active;
        }
    }

    /** Base class declaring the sensitive boolean field behind an {@code is} getter. */
    public static class InheritedFlagBase {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        private boolean active;

        public boolean isActive() {
            return active;
        }
    }

    /** Subclass overriding the {@code is} getter whose sensitive field lives in its superclass. */
    public static class InheritedFlagOverride extends InheritedFlagBase {
        @Override
        public boolean isActive() {
            return super.isActive();
        }
    }

    /** An {@code is} getter of a boxed boolean, written under another name than its field's. */
    public static class RenamedFlag {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        private Boolean active;

        @JsonProperty("renamed")
        public Boolean isActive() {
            return active;
        }
    }

    /** A method that starts with {@code is} and returns no boolean: no getter by its name, which is its field's. */
    public static class TextByField {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        private String isLabel;

        @JsonProperty
        public String isLabel() {
            return isLabel;
        }
    }

    /** A field named as Jackson names its getter, which keeps the capitals it starts with. */
    public static class CapitalsByField {
        @Sensitive(level = SensitivityLevel.DISPLAY, mask = @Mask(keepPrefix = 3, keepSuffix = 4))
        private String URL;

        public String getURL() {
            return URL;
        }
    }

    /** A field whose second letter is a capital: Jackson joins it to a getter it would by itself name otherwise. */
    public static class SecondCapitalByField {
        @Sensitive(level = SensitivityLevel.DISPLAY, mask = @Mask(keepPrefix = 3, keepSuffix = 4))
        private String iPhone;

        public String getIPhone() {
            return iPhone;
        }
    }

    /** A value written by its {@code is} getter alone, which is then the getter of no property. */
    public static class FlagValue {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        private boolean active;

        @JsonValue
        public boolean isActive() {
            return active;
        }
    }

    /** Holds a {@link FlagValue}. */
    public static class FlagByValue {
        private FlagValue flag;

        public FlagValue getFlag() {
            return flag;
        }
    }

    /** A Java class exposing a sensitive value directly through a public field without a getter. */
    public static class PublicField {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        public String secret;
    }

    /** A Java class mixing a public field and an {@code is} getter so both property shapes are inspected. */
    public static class MixedFieldAndGetter {
        public String name;

        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        private boolean active;

        public boolean isActive() {
            return active;
        }
    }

    /** A Java value written by a regular {@code get} {@link JsonValue} getter. */
    public static class UrlValue {
        @Sensitive(level = SensitivityLevel.DISPLAY, mask = @Mask(keepPrefix = 3, keepSuffix = 4))
        private String URL;

        @JsonValue
        public String getURL() {
            return URL;
        }
    }

    /** Holds a {@link UrlValue}. */
    public static class UrlByValue {
        private UrlValue url;

        public UrlValue getUrl() {
            return url;
        }
    }

    /** A Java record written by a non-prefixed {@link JsonValue} accessor. */
    public record SecretRecord(@Sensitive(level = SensitivityLevel.CONFIDENTIAL) String code) {
        @JsonValue
        @Override
        public String code() {
            return code;
        }
    }

    /** Holds a {@link SecretRecord}. */
    public static class SecretByRecord {
        private SecretRecord secret;

        public SecretRecord getSecret() {
            return secret;
        }
    }

    /** A Java value written by a non-prefixed {@link JsonValue} method. */
    public static class RawValue {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        private String raw;

        @JsonValue
        public String raw() {
            return raw;
        }
    }

    /** Holds a {@link RawValue}. */
    public static class RawByValue {
        private RawValue value;

        public RawValue getValue() {
            return value;
        }
    }

    /** A Java value written by a {@link JsonValue} method that only a mapper's own introspector names as its field. */
    public static class ImplicitValue {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        private String secret;

        @JsonValue
        public String export() {
            return secret;
        }
    }

    /** Holds an {@link ImplicitValue}. */
    public static class ImplicitByValue {
        private ImplicitValue value;

        public ImplicitValue getValue() {
            return value;
        }
    }

    /** An ignored property of two getters, of which Jackson takes the {@code get} one, beside a sensitive getter. */
    @JsonIgnoreProperties("dup")
    public static class ConflictingIgnoredGetter {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        private boolean active;

        public boolean isActive() {
            return active;
        }

        public boolean isDup() {
            return false;
        }

        public boolean getDup() {
            return false;
        }
    }

    /**
     * Two getters of one property between which Jackson refuses to choose, ignored or not: only a class written by its
     * {@link JsonValue} getter, whose properties Jackson never asks for, may have them.
     */
    public static class ConflictingGettersValue {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        private boolean active;

        @JsonProperty("aDup")
        public boolean firstDup() {
            return false;
        }

        @JsonProperty("aDup")
        public boolean secondDup() {
            return false;
        }

        @JsonValue
        public boolean isActive() {
            return active;
        }
    }

    /** Holds a {@link ConflictingGettersValue}. */
    public static class ConflictingGettersByValue {
        private ConflictingGettersValue value;

        public ConflictingGettersValue getValue() {
            return value;
        }
    }

    /** Sensitive fields that only a subclass has getters for. */
    public abstract static class FieldsWithoutGetters {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        protected boolean active;

        @Sensitive(level = SensitivityLevel.DISPLAY, mask = @Mask(keepPrefix = 3, keepSuffix = 4))
        protected String URL;
    }

    /** The getters of the fields its superclass declares. */
    public static class GettersOfSuperFields extends FieldsWithoutGetters {
        public boolean isActive() {
            return active;
        }

        public String getURL() {
            return URL;
        }
    }

    /** The top of three classes: a sensitive field without a getter. */
    public abstract static class GrandFieldBase {
        @Sensitive(level = SensitivityLevel.DISPLAY)
        protected boolean active;
    }

    /** The first getter of the field above it. */
    public static class MidGetterBase extends GrandFieldBase {
        public boolean isActive() {
            return active;
        }
    }

    /** Overrides a getter whose own class does not declare the field. */
    public static class LeafGetterOverride extends MidGetterBase {
        @Override
        public boolean isActive() {
            return super.isActive();
        }
    }

    /** The first getter of the confidential field above it, at a lower level of its own. */
    public static class MidSensitiveGetterBase extends FieldsWithoutGetters {
        @Sensitive(level = SensitivityLevel.DISPLAY)
        public boolean isActive() {
            return active;
        }
    }

    /** Overrides a getter that is sensitive itself, its field further up at a higher level. */
    public static class LeafSensitiveOverride extends MidSensitiveGetterBase {
        @Override
        public boolean isActive() {
            return super.isActive();
        }
    }

    /** A sensitive getter without a body. */
    public interface HasPhone {
        @Sensitive(level = SensitivityLevel.DISPLAY)
        String getPhone();
    }

    /** The field of that property at a higher level, without a getter. */
    public abstract static class Contact {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        protected String phone;
    }

    /** Implements the getter of {@link HasPhone} by the field of {@link Contact}. */
    public static class Customer extends Contact implements HasPhone {
        @Override
        public String getPhone() {
            return phone;
        }
    }

    /** A sensitive getter without a body, of a name with capitals. */
    public interface Readable {
        @Sensitive(level = SensitivityLevel.DISPLAY)
        String getURL();
    }

    /** The field of that property at a higher level, without a getter. */
    public abstract static class Holder {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        protected String URL;
    }

    /** Implements the getter of {@link Readable} by the field of {@link Holder}. */
    public static class State extends Holder implements Readable {
        @Override
        public String getURL() {
            return URL;
        }
    }

    /** An {@code is} method that Jackson joins to the field only where {@code T} is a boolean. */
    public static class GenericBox<T> {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        private T active;

        @JsonProperty("x")
        public T isActive() {
            return active;
        }
    }

    /** Holds a {@link GenericBox} of a text before one of a boolean, in the order of their names. */
    public static class TwoBoxes {
        public GenericBox<String> aText;
        public GenericBox<Boolean> bFlag;
    }

    /** Holds a {@link GenericBox} of a boolean before one of a text, in the order of their names. */
    public static class TwoBoxesReversed {
        public GenericBox<Boolean> aFlag;
        public GenericBox<String> bText;
    }

    /** A getter with a body, which knows of no field. */
    public interface Activatable {
        default boolean isActive() {
            return false;
        }
    }

    /** Inherits the getter of an interface, its own field of that property sensitive. */
    public static class SensitiveActivatable implements Activatable {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        private boolean active;
    }

    /** Inherits the same getter, its own field not sensitive. */
    public static class PlainActivatable implements Activatable {
        private boolean active;
    }

    /** Holds both classes that inherit the getter of {@link Activatable}. */
    public static class BothActivatables {
        public PlainActivatable plain;
        public SensitiveActivatable sensitive;
    }

    /** A getter with a body and a JSON name of its own. */
    public interface Joinable {
        @JsonProperty("joined")
        default boolean isActive() {
            return false;
        }
    }

    /** A sensitive field joined to an inherited getter of another name by their JSON name alone. */
    public static class JoinedByJsonName implements Joinable {
        @JsonProperty("joined")
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        private boolean flag;
    }

    /** A Java value whose {@link JsonValue} {@code is} getter exposes a sensitive field from its superclass. */
    public static class SuperFieldJsonValue extends GrandFieldBase {
        @JsonValue
        public boolean isActive() {
            return active;
        }
    }

    /** Holds a {@link SuperFieldJsonValue}. */
    public static class SuperFieldByValue {
        private SuperFieldJsonValue flag;

        public SuperFieldJsonValue getFlag() {
            return flag;
        }
    }

    /** Converts {@link ConvertedFlag} to {@link FlagByField} so Jackson writes another class's getter. */
    public static class FlagConverter extends StdConverter<ConvertedFlag, FlagByField> {
        @Override
        public FlagByField convert(ConvertedFlag value) {
            return new FlagByField();
        }
    }

    /** Written through {@link FlagConverter} as {@link FlagByField}. */
    @JsonSerialize(converter = FlagConverter.class)
    public static class ConvertedFlag {
    }

    /** A getter with a body, which knows of no field, of a name with capitals. */
    public interface HasUrl {
        default String getURL() {
            return "";
        }
    }

    /** Inherits the getter of {@link HasUrl}, its own field of that property sensitive. */
    public static class Output implements HasUrl {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        private String URL;
    }

    /** Converts {@link Input} to {@link Output}, whose getter is an interface's. */
    public static class OutputConverter extends StdConverter<Input, Output> {
        @Override
        public Output convert(Input value) {
            return new Output();
        }
    }

    /** Written through {@link OutputConverter} as {@link Output}. */
    @JsonSerialize(converter = OutputConverter.class)
    public static class Input {
    }

    /** Converts {@link InputWithUrl} to {@link Output}, both with the getter of {@link HasUrl}. */
    public static class OutputWithUrlConverter extends StdConverter<InputWithUrl, Output> {
        @Override
        public Output convert(InputWithUrl value) {
            return new Output();
        }
    }

    /** Written through {@link OutputWithUrlConverter} as {@link Output}, its own field not sensitive. */
    @JsonSerialize(converter = OutputWithUrlConverter.class)
    public static class InputWithUrl implements HasUrl {
        private String URL;
    }

    /** Written as its superclass, whose getter it overrides. */
    @JsonSerialize(as = CapitalsByField.class)
    public static class WrittenAsSuperclass extends CapitalsByField {
        @Override
        public String getURL() {
            return super.getURL();
        }
    }

    /** Written as its subclass, which alone has the getter. */
    @JsonSerialize(as = SubclassFlag.class)
    public abstract static class WrittenAsSubclass {
    }

    /** What a {@link WrittenAsSubclass} is written as. */
    public static class SubclassFlag extends WrittenAsSubclass {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        private boolean active;

        public boolean isActive() {
            return active;
        }
    }

    /** Written as its subclass, whose getter is an interface's. */
    @JsonSerialize(as = SubclassWithUrl.class)
    public abstract static class WrittenAsSubclassWithUrl implements HasUrl {
    }

    /** What a {@link WrittenAsSubclassWithUrl} is written as, its own field of that property sensitive. */
    public static class SubclassWithUrl extends WrittenAsSubclassWithUrl {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        private String URL;
    }

    /** Written as its generic superclass, whose getter it overrides: a boolean's only by the type argument. */
    @JsonSerialize(as = GenericBox.class)
    public static class SubBooleanBox extends GenericBox<Boolean> {
        @Override
        public Boolean isActive() {
            return super.isActive();
        }
    }

    /** The top of three classes: a sensitive field of a name with capitals, without a getter. */
    public abstract static class GrandUrlBase {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        protected String URL;
    }

    /** The getter of the field above it. */
    public static class MidUrlBase extends GrandUrlBase {
        public String getURL() {
            return URL;
        }
    }

    /** Written as its superclass, whose getter does not read the field of that name here, which is not sensitive. */
    @JsonSerialize(as = MidUrlBase.class)
    public static class SubShadowingUrl extends MidUrlBase {
        private String URL;
    }

    /** A computed {@code is} getter with no backing field on its class. */
    public static class ComputedFlag {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        public boolean isComputed() {
            return true;
        }
    }

    /** Subclass inheriting its superclass's {@link JsonValue} {@code is} getter. */
    public static class SubFlagValue extends FlagValue {
    }

    /** Holds a {@link SubFlagValue}. */
    public static class SubFlagByValue {
        private SubFlagValue flag;

        public SubFlagValue getFlag() {
            return flag;
        }
    }

    /** Two fields joined to one property beside its getter, so Jackson refuses to pick one field. */
    public static class ConflictingFields {
        @JsonProperty("dup")
        private boolean first;

        @JsonProperty("dup")
        private boolean second;

        @JsonProperty("dup")
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        public boolean isActive() {
            return first || second;
        }
    }

    /** Delegates both writing and format visiting to {@link Output}, passing {@link Output}'s {@link JavaType}. */
    public static class OutputSerializer extends StdSerializer<SerializedInput> {
        public OutputSerializer() {
            super(SerializedInput.class);
        }

        @Override
        public void serialize(SerializedInput value, JsonGenerator gen, SerializationContext provider) {
            gen.writePOJO(new Output());
        }

        @Override
        public void acceptJsonFormatVisitor(JsonFormatVisitorWrapper visitor, JavaType typeHint) {
            JavaType outputType = visitor.getContext().constructType(Output.class);
            visitor.getContext().findValueSerializer(outputType).acceptJsonFormatVisitor(visitor, outputType);
        }
    }

    /** Written through {@link OutputSerializer} as {@link Output}, whose getter is an interface's. */
    @JsonSerialize(using = OutputSerializer.class)
    public static class SerializedInput {
    }

    /** Delegates writing and format visiting to {@link Output} while forwarding the input {@code typeHint}. */
    public static class OutputSerializerByTypeHint extends StdSerializer<SerializedInputByTypeHint> {
        public OutputSerializerByTypeHint() {
            super(SerializedInputByTypeHint.class);
        }

        @Override
        public void serialize(SerializedInputByTypeHint value, JsonGenerator gen, SerializationContext provider) {
            gen.writePOJO(new Output());
        }

        @Override
        public void acceptJsonFormatVisitor(JsonFormatVisitorWrapper visitor, JavaType typeHint) {
            visitor.getContext().findValueSerializer(Output.class).acceptJsonFormatVisitor(visitor, typeHint);
        }
    }

    /** Written through {@link OutputSerializerByTypeHint} as {@link Output}, forwarding the input {@code typeHint}. */
    @JsonSerialize(using = OutputSerializerByTypeHint.class)
    public static class SerializedInputByTypeHint {
    }

    /** Delegates to {@link Output} with input {@code typeHint} even when the input also implements {@link HasUrl}. */
    public static class SameInterfaceOutputSerializer extends StdSerializer<SerializedSameInterfaceInput> {
        public SameInterfaceOutputSerializer() {
            super(SerializedSameInterfaceInput.class);
        }

        @Override
        public void serialize(SerializedSameInterfaceInput value, JsonGenerator gen, SerializationContext provider) {
            gen.writePOJO(new Output());
        }

        @Override
        public void acceptJsonFormatVisitor(JsonFormatVisitorWrapper visitor, JavaType typeHint) {
            visitor.getContext().findValueSerializer(Output.class).acceptJsonFormatVisitor(visitor, typeHint);
        }
    }

    /** Implements {@link HasUrl} with a different sensitivity than {@link Output}, written via custom serializer. */
    @JsonSerialize(using = SameInterfaceOutputSerializer.class)
    public static class SerializedSameInterfaceInput implements HasUrl {
        @Sensitive(level = SensitivityLevel.DISPLAY)
        private String URL;
    }

    /** Implements {@link HasUrl} with an unannotated {@code URL} field. */
    public static class PlainOutput implements HasUrl {
        private String URL;
    }

    /** Delegates to {@link PlainOutput} while forwarding the input {@code typeHint}. */
    public static class PlainOutputSerializer extends StdSerializer<SerializedToPlainOutput> {
        public PlainOutputSerializer() {
            super(SerializedToPlainOutput.class);
        }

        @Override
        public void serialize(SerializedToPlainOutput value, JsonGenerator gen, SerializationContext provider) {
            gen.writePOJO(new PlainOutput());
        }

        @Override
        public void acceptJsonFormatVisitor(JsonFormatVisitorWrapper visitor, JavaType typeHint) {
            visitor.getContext().findValueSerializer(PlainOutput.class).acceptJsonFormatVisitor(visitor, typeHint);
        }
    }

    /** Sensitive input field ignored when a custom serializer writes {@link PlainOutput}. */
    @JsonSerialize(using = PlainOutputSerializer.class)
    public static class SerializedToPlainOutput implements HasUrl {
        @Sensitive(level = SensitivityLevel.DISPLAY)
        private String URL;
    }

    /** A fluent boolean accessor starting with {@code is} followed by a lowercase letter: no {@code is} getter. */
    public static class FluentIssued {
        @Sensitive(level = SensitivityLevel.CONFIDENTIAL)
        private boolean issued;

        @JsonProperty("issued")
        public boolean issued() {
            return issued;
        }
    }
}
