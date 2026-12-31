package com.mymarz.platform;

import com.mymarz.core.Redaction;

import java.lang.reflect.Array;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Writes platform messages as JSON, without a JSON library.
 *
 * <p>A value of the application is encoded on its own first, with {@link #encode}. One that JSON or UTF-8 cannot
 * represent is refused there, so it cannot make a whole message unreadable. Each value is read once: it can change,
 * or be of a class whose text is different each time.</p>
 */
final class MessageJson {

    /** JSON that is complete and is copied into a message as it is. */
    record Encoded(String json) {}

    /** The value has no representation. The message says why, and never contains any part of the value. */
    static final class UnsupportedValueException extends Exception {
        UnsupportedValueException(String reason) {
            super(reason);
        }
    }

    /** What JSON permits as a number. NaN and the infinities are not among them. */
    private static final Pattern NUMBER = Pattern.compile("-?(0|[1-9]\\d*)(\\.\\d+)?([eE][+-]?\\d+)?");

    /** Many JSON parsers refuse a message that is nested more than 1000 levels deep. */
    private static final int MAX_DEPTH = 500;

    private final StringBuilder out = new StringBuilder();

    private MessageJson() {}

    /**
     * Write a message. Its text is always accepted: half of a surrogate pair, which UTF-8 cannot represent, is
     * replaced. That can make two texts the same, so the key of a setting must be {@linkplain #isWhole whole}.
     *
     * @param message maps, lists, text, numbers, booleans and {@link Encoded} values
     */
    static String write(Map<String, ?> message) {
        MessageJson writer = new MessageJson();
        writer.appendMessage(message);
        return writer.out.toString();
    }

    /**
     * Encode a value of the application. Numbers stay numbers, unless JSON has none for them, such as NaN, which
     * become text. Arrays, lists and maps keep their structure, and a {@code char[]} is text. Any other object is
     * represented by its {@code toString()}.
     *
     * @throws UnsupportedValueException if there is no unambiguous representation, or reading the value failed
     */
    static Encoded encode(Object value) throws UnsupportedValueException {
        MessageJson writer = new MessageJson();
        try {
            writer.appendValue(value, 0);
        } catch (UnsupportedValueException e) {
            throw e;
        } catch (Exception | LinkageError | AssertionError | StackOverflowError e) {
            throw new UnsupportedValueException(Redaction.cause(e)); // from code of the application
        }
        return new Encoded(writer.out.toString());
    }

    /** @return whether UTF-8 can represent the text, which it cannot if there is half of a surrogate pair */
    static boolean isWhole(String text) {
        return replaceHalfPairs(text).equals(text);
    }

    private void appendMessage(Object part) {
        if (part instanceof Encoded encoded) {
            out.append(encoded.json);
        } else if (part instanceof Map<?, ?> map) {
            char separator = '{';
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                out.append(separator);
                appendText(replaceHalfPairs(entry.getKey().toString()));
                out.append(':');
                appendMessage(entry.getValue());
                separator = ',';
            }
            out.append(map.isEmpty() ? "{}" : "}");
        } else if (part instanceof List<?> list) {
            char separator = '[';
            for (Object item : list) {
                out.append(separator);
                appendMessage(item);
                separator = ',';
            }
            out.append(list.isEmpty() ? "[]" : "]");
        } else if (part == null || part instanceof Boolean || part instanceof Integer) {
            out.append(part);
        } else {
            appendText(replaceHalfPairs(part.toString()));
        }
    }

    private void appendValue(Object value, int depth) throws UnsupportedValueException {
        if (depth > MAX_DEPTH) throw new UnsupportedValueException("it is nested too deeply");
        if (value == null || value instanceof Boolean) {
            out.append(value);
        } else if (value instanceof Number) {
            String text = value.toString();
            if (NUMBER.matcher(text).matches()) out.append(text);
            else appendWholeText(text);
        } else if (value instanceof char[] characters) {
            appendWholeText(new String(characters));
        } else if (value instanceof Map<?, ?> map) {
            appendMap(map, depth);
        } else if (value instanceof List<?> list) {
            out.append('[');
            boolean first = true;
            for (Object item : list) {
                if (!first) out.append(',');
                first = false;
                appendValue(item, depth + 1);
            }
            out.append(']');
        } else if (value.getClass().isArray()) {
            out.append('[');
            for (int i = 0; i < Array.getLength(value); i++) {
                if (i > 0) out.append(',');
                appendValue(Array.get(value, i), depth + 1);
            }
            out.append(']');
        } else {
            appendWholeText(value.toString());
        }
    }

    private void appendMap(Map<?, ?> map, int depth) throws UnsupportedValueException {
        Set<String> names = new HashSet<>();
        out.append('{');
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            String name = memberName(entry.getKey());
            if (!names.add(name)) throw new UnsupportedValueException("two keys of a map have the same text");
            if (names.size() > 1) out.append(',');
            appendWholeText(name);
            out.append(':');
            appendValue(entry.getValue(), depth + 1);
        }
        out.append('}');
    }

    private static String memberName(Object key) throws UnsupportedValueException {
        if (key instanceof String || key instanceof Integer || key instanceof Long || key instanceof Short || key instanceof Byte) {
            return key.toString();
        }
        if (key instanceof Enum<?> constant) return constant.name();
        throw new UnsupportedValueException("a key of a map is not text, an integer or an enum constant");
    }

    private void appendWholeText(String text) throws UnsupportedValueException {
        if (text == null) throw new UnsupportedValueException("its text is null");
        if (!isWhole(text)) throw new UnsupportedValueException("it contains half of a surrogate pair");
        appendText(text);
    }

    private static String replaceHalfPairs(String text) {
        if (text.chars().noneMatch(c -> Character.isSurrogate((char) c))) return text;
        StringBuilder whole = new StringBuilder(text.length());
        text.codePoints().forEach(c -> whole.appendCodePoint(c >= Character.MIN_SURROGATE && c <= Character.MAX_SURROGATE ? 0xFFFD : c));
        return whole.toString();
    }

    private void appendText(String text) {
        out.append('"');
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        out.append('"');
    }
}
