package com.mymarz.type;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mymarz.annotation.MarzType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;

/**
 * Converts raw String values from config sources into target Java types.
 *
 * <p>Handles both explicit {@link MarzType} hints and automatic
 * type inference from the annotated field's declared type.</p>
 *
 * @since 1.0.0
 */
public class TypeCoercer {

    private static final Logger log = LoggerFactory.getLogger(TypeCoercer.class);

    private final ObjectMapper objectMapper;

    public TypeCoercer() {
        this.objectMapper = new ObjectMapper();
    }

    public TypeCoercer(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * Coerce a raw string value to the target type using the Class directly.
     * Used by {@link com.mymarz.core.MarzRegistry#onSourceChange} where
     * only the target Class is available (from FieldBinding record).
     *
     * @param rawValue   the raw string from the config source
     * @param targetType the target Java class
     * @return the coerced value
     * @throws MarzTypeException if coercion fails
     */
    public Object coerce(String rawValue, Class<?> targetType) {
        if (rawValue == null) {
            return null;
        }

        try {
            if (targetType == boolean.class || targetType == Boolean.class) {
                return parseBoolean(rawValue);
            }
            if (targetType == String.class) {
                return rawValue;
            }
            if (targetType == int.class || targetType == Integer.class) {
                return Integer.parseInt(rawValue.trim());
            }
            if (targetType == long.class || targetType == Long.class) {
                return Long.parseLong(rawValue.trim());
            }
            if (targetType == double.class || targetType == Double.class) {
                return Double.parseDouble(rawValue.trim());
            }
            // Complex types — JSON deserialization
            return objectMapper.readValue(rawValue, targetType);
        } catch (Exception e) {
            throw coercionFailure(targetType.getSimpleName(), e);
        }
    }

    /**
     * Coerce a raw string value to the target type.
     *
     * @param rawValue the raw string from the config source
     * @param type     the explicit type hint (or INFERRED)
     * @param field    the target field (used for INFERRED and JSON type resolution)
     * @return the coerced value
     * @throws MarzTypeException if coercion fails
     */
    public Object coerce(String rawValue, MarzType type, Field field) {
        if (rawValue == null) {
            return null;
        }

        MarzType resolvedType = type;
        if (type == MarzType.INFERRED) {
            resolvedType = inferType(field);
        }

        try {
            return doCoerce(rawValue, resolvedType, field);
        } catch (Exception e) {
            throw coercionFailure(resolvedType + " for field "
                    + field.getDeclaringClass().getSimpleName() + "." + field.getName(), e);
        }
    }

    /**
     * Infer the {@link MarzType} from a field's declared Java type.
     *
     * @param field the annotated field
     * @return the inferred MarzType
     */
    public MarzType inferType(Field field) {
        Class<?> fieldType = field.getType();

        if (fieldType == boolean.class || fieldType == Boolean.class) {
            return MarzType.BOOLEAN;
        }
        if (fieldType == String.class) {
            return MarzType.STRING;
        }
        if (fieldType == int.class || fieldType == Integer.class) {
            return MarzType.INTEGER;
        }
        if (fieldType == long.class || fieldType == Long.class) {
            return MarzType.LONG;
        }
        if (fieldType == double.class || fieldType == Double.class) {
            return MarzType.DOUBLE;
        }

        // Complex types default to JSON deserialization
        log.debug("Field {}.{} has complex type {}, defaulting to JSON coercion",
                field.getDeclaringClass().getSimpleName(), field.getName(), fieldType.getSimpleName());
        return MarzType.JSON;
    }

    private Object doCoerce(String rawValue, MarzType type, Field field) throws Exception {
        return switch (type) {
            case BOOLEAN -> parseBoolean(rawValue);
            case STRING -> rawValue;
            case INTEGER -> Integer.parseInt(rawValue.trim());
            case LONG -> Long.parseLong(rawValue.trim());
            case DOUBLE -> Double.parseDouble(rawValue.trim());
            case JSON -> objectMapper.readValue(rawValue, field.getType());
            case RECORD -> throw new IllegalArgumentException("a record needs a whole document");
            case INFERRED -> rawValue; // Fallback — should not reach here
        };
    }

    private Boolean parseBoolean(String value) {
        String trimmed = value.trim().toLowerCase();
        if ("true".equals(trimmed) || "1".equals(trimmed) || "yes".equals(trimmed)) {
            return Boolean.TRUE;
        }
        if ("false".equals(trimmed) || "0".equals(trimmed) || "no".equals(trimmed)) {
            return Boolean.FALSE;
        }
        throw new IllegalArgumentException("not a boolean");
    }

    /**
     * Describe a failure without the value. The converter does not know whether a setting is
     * sensitive, and the underlying exceptions quote their input, so neither the value nor the
     * original exception is attached.
     */
    private static MarzTypeException coercionFailure(String target, Exception cause) {
        return new MarzTypeException(
                "Failed to coerce value to " + target + " (" + cause.getClass().getSimpleName() + ")");
    }
}
