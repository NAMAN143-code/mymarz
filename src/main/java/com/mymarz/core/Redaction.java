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
            Pattern.compile("^((?:https?|wss?|platform):)(?://([^/?#]*)([^?#]*)(.*)|.*)$",
                    Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    /** A host name or bracketed IPv6 address, with an optional numeric port. */
    private static final Pattern HOST = Pattern.compile("(?:[\\w.~-]*|\\[[\\w:.%]*])(?::\\d*)?");

    private Redaction() {}

    /**
     * Remove user info, query and fragment from an HTTP, WebSocket or platform URI, which are
     * the parts that carry credentials. When such a URI is malformed, those parts cannot be told
     * apart, so only its scheme is kept. Other URIs are returned unchanged.
     */
    public static String uri(String uri) {
        if (uri == null) return null;
        Matcher m = NETWORK_URI.matcher(uri);
        if (!m.matches()) return uri;
        String authority = m.group(2);
        if (authority == null) return m.group(1) + MASK;
        String host = authority.substring(authority.lastIndexOf('@') + 1);
        // An unescaped '/', '?' or '#' in a password ends the authority early: "user:pa" is no host.
        if (!HOST.matcher(host).matches()) return m.group(1) + "//" + MASK;
        return m.group(1) + "//" + host + m.group(3) + (m.group(4).isEmpty() ? "" : "?" + MASK);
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
