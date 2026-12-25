package com.mymarz.core;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Keeps credentials and configuration values out of logs, events and reports.
 *
 * @since 0.1.3
 */
public final class Redaction {

    /** Shown in place of a sensitive value. */
    public static final String MASK = "***";

    private static final Pattern NETWORK_URI =
            Pattern.compile("^((?:https?|wss?)://)([^/?#]*)([^?#]*)(.*)$",
                    Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    private Redaction() {}

    /**
     * Remove user info, query and fragment from an HTTP or WebSocket URI, which are the
     * parts that carry credentials. Other URIs are returned unchanged.
     */
    public static String uri(String uri) {
        if (uri == null) return null;
        Matcher m = NETWORK_URI.matcher(uri);
        if (!m.matches()) return uri;
        String authority = m.group(2);
        String host = authority.substring(authority.lastIndexOf('@') + 1);
        return m.group(1) + host + m.group(3) + (m.group(4).isEmpty() ? "" : "?" + MASK);
    }

    /**
     * Name the root cause of a failure without its message. Parser, converter and network
     * exceptions quote their input, so the message is not safe to log.
     */
    public static String cause(Throwable t) {
        if (t == null) return "unknown";
        Throwable root = t;
        for (int depth = 0; root.getCause() != null && depth < 20; depth++) {
            root = root.getCause();
        }
        return root.getClass().getSimpleName();
    }
}
