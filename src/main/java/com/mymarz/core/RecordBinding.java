package com.mymarz.core;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mymarz.annotation.Marz;
import com.mymarz.type.MarzRangeException;
import com.mymarz.type.MarzTypeException;
import com.mymarz.type.NumericRange;
import com.mymarz.type.TypeCoercer;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * How a record is created from the settings of one document. All components are needed: a record is created with a
 * value for each of them, or not at all.
 *
 * <p>No message of this class contains a value, because it does not know which settings are sensitive.</p>
 */
final class RecordBinding {

    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);

    private static final Set<Class<?>> COMPONENT_TYPES = Set.of(String.class, boolean.class, Boolean.class,
            int.class, Integer.class, long.class, Long.class, double.class, Double.class);

    private record Member(String name, String key, Class<?> type, NumericRange range, boolean sensitive) {}

    private final String key;
    private final Class<?> type;
    private final Constructor<?> constructor;
    private final List<Member> members;
    /** Whether a component names its own setting. The record is then more than the map below its key. */
    private final boolean mapped;
    private final TypeCoercer coercer;

    /**
     * @param key    the setting that holds the record. The setting of a component is below it, unless it names another.
     * @param type   the type of the field
     * @param source the source that the field declares
     * @throws IllegalArgumentException if the type is not a record that can be created from settings
     */
    RecordBinding(String key, Class<?> type, String source, TypeCoercer coercer) {
        if (!type.isRecord()) throw new IllegalArgumentException(type.getSimpleName() + " is not a record");
        this.key = key;
        this.type = type;
        this.coercer = coercer;
        this.members = Arrays.stream(type.getRecordComponents()).map(c -> member(c, source)).toList();
        this.mapped = Arrays.stream(type.getRecordComponents()).anyMatch(c -> declaration(c) != null);
        if (members.isEmpty()) throw new IllegalArgumentException(type.getSimpleName() + " has no components");
        try {
            this.constructor = type.getDeclaredConstructor(members.stream().map(Member::type).toArray(Class[]::new));
            constructor.setAccessible(true);
        } catch (NoSuchMethodException | RuntimeException e) {
            throw new IllegalArgumentException("the constructor of " + type.getSimpleName() + " is not accessible");
        }
    }

    /** The annotation of a component is on the field with its name. */
    private Marz declaration(RecordComponent component) {
        try {
            return type.getDeclaredField(component.getName()).getAnnotation(Marz.class);
        } catch (NoSuchFieldException e) {
            throw new IllegalArgumentException(e); // every component has one
        }
    }

    private Member member(RecordComponent component, String source) {
        if (!COMPONENT_TYPES.contains(component.getType())) {
            throw new IllegalArgumentException("component '" + component.getName() + "' of " + type.getSimpleName()
                    + " has the type " + component.getType().getSimpleName()
                    + ". Supported are String, boolean, int, long and double, and their wrappers");
        }
        Marz declared = declaration(component);
        if (declared == null) {
            return new Member(component.getName(), key + "." + component.getName(), component.getType(), NumericRange.NONE, false);
        }
        String name = "component '" + component.getName() + "' of " + type.getSimpleName();
        if (declared.key().isEmpty()) throw new IllegalArgumentException(name + " has an empty key");
        // The source is not shown, because it can contain credentials.
        if (!SourceIds.isPlatform(declared.source()) && !SourceIds.canonical(declared.source()).equals(SourceIds.canonical(source))) {
            throw new IllegalArgumentException(name + " declares another source than the field, "
                    + "but all settings of a record come from one document");
        }
        if (!declared.defaultValue().isEmpty()) {
            throw new IllegalArgumentException(name + " has a defaultValue. Declare one for the whole record at the field");
        }
        NumericRange range;
        try {
            range = NumericRange.of(declared.min(), declared.max(), component.getType(), coercer);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(name + " has an invalid range: " + e.getMessage());
        }
        return new Member(component.getName(), declared.key(), component.getType(), range, declared.sensitive());
    }

    /** @return every setting that can hold a part of the record: its own key, and those of the components */
    List<String> keys() {
        return Stream.concat(Stream.of(key), members.stream().map(Member::key)).toList();
    }

    /** @return the settings that a component declares as sensitive */
    List<String> sensitiveKeys() {
        return members.stream().filter(Member::sensitive).map(Member::key).toList();
    }

    /**
     * Take the values of all components from one document, either from a map or from JSON text.
     *
     * @return the values in the order of the components, or null if the document has nothing for the record.
     *         A record with components that name their own settings is never absent, but incomplete.
     * @throws MarzTypeException  if it has something that is not a complete record
     * @throws MarzRangeException if a value is outside the range of its component
     */
    List<Object> read(SourceDocument document) {
        if (!mapped) {
            if (!document.contains(key)) return null;
            if (document.isAmbiguous(key)) throw ambiguous(key);
            String json = document.settings().get(key);
            if (json != null) return decode(json);
        }
        List<Object> values = new ArrayList<>();
        for (Member member : members) values.add(convert(member, valueOf(member.key, document)));
        return values;
    }

    private static String valueOf(String key, SourceDocument document) {
        if (document.isAmbiguous(key)) throw ambiguous(key);
        String value = document.settings().get(key);
        if (value != null) return value;
        if (document.hasEntriesBelow(key)) throw new MarzTypeException("'" + key + "' is not a single value");
        throw new MarzTypeException("'" + key + "' " + (document.contains(key) ? "has no value" : "is missing"));
    }

    private static MarzTypeException ambiguous(String key) {
        return new MarzTypeException("the document has more than one entry for '" + key + "'");
    }

    /**
     * Take the values of all components from a JSON object. Other members are ignored, as in a document.
     *
     * @throws MarzTypeException  if it is not a JSON object with a value for every component
     * @throws MarzRangeException if a value is outside the range of its component
     */
    List<Object> decode(String json) {
        Map<?, ?> object;
        try {
            object = JSON.readValue(json, LinkedHashMap.class);
        } catch (JsonProcessingException e) {
            throw new MarzTypeException("the text of '" + key + "' is not a JSON object"); // the cause quotes the text
        }
        if (object == null) throw new MarzTypeException("'" + key + "' is null");
        List<Object> values = new ArrayList<>();
        for (Member member : members) {
            Object value = object.get(member.name);
            if (value == null) throw new MarzTypeException("'" + member.name + "' in '" + key + "' is missing or null");
            if (value instanceof Map || value instanceof List) {
                throw new MarzTypeException("'" + member.name + "' in '" + key + "' is not a single value");
            }
            values.add(convert(member, value.toString()));
        }
        return values;
    }

    private Object convert(Member member, String value) {
        Object converted;
        try {
            converted = coercer.coerce(value, member.type);
        } catch (RuntimeException e) {
            converted = null;
        }
        if (converted == null) {
            throw new MarzTypeException("the value of '" + member.key + "' cannot be converted to " + member.type.getSimpleName());
        }
        checkRange(member, converted);
        return converted;
    }

    private static void checkRange(Member member, Object value) {
        if (!member.range.contains(value)) {
            throw new MarzRangeException("the value of '" + member.key + "' is outside the permitted range (" + member.range + ")");
        }
    }

    /**
     * Create the record. This runs code of the application, so no lock may be held.
     *
     * @param values what {@link #read} or {@link #decode} returned
     * @throws MarzTypeException if the constructor does not accept the values
     */
    Object create(List<Object> values) {
        try {
            return constructor.newInstance(values.toArray());
        } catch (InvocationTargetException e) {
            throw rejected(e.getCause());
        } catch (ReflectiveOperationException | RuntimeException | LinkageError | StackOverflowError e) {
            throw rejected(e);
        }
    }

    private MarzTypeException rejected(Throwable cause) {
        // Its message can quote the values, so only its type is told.
        return new MarzTypeException("the constructor of " + type.getSimpleName() + " failed ("
                + cause.getClass().getSimpleName() + ")");
    }

    /**
     * @return what the components of an existing record hold, without calling its methods
     * @throws MarzTypeException  if one of them is null
     * @throws MarzRangeException if a value is outside the range of its component
     */
    List<Object> valuesOf(Object record) throws ReflectiveOperationException {
        Object[] values = new Object[members.size()];
        for (int i = 0; i < values.length; i++) {
            Field field = type.getDeclaredField(members.get(i).name);
            field.setAccessible(true);
            values[i] = field.get(record);
            if (values[i] == null) throw new MarzTypeException("'" + members.get(i).name + "' is null");
            checkRange(members.get(i), values[i]);
        }
        return Arrays.asList(values);
    }
}
