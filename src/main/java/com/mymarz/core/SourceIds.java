package com.mymarz.core;

import com.mymarz.source.FileConfigSource;

import java.net.URI;
import java.util.Locale;

/**
 * Turns the different ways of writing one source into a single identity.
 *
 * <p>A setting is owned by its source <em>and</em> its key. {@code file://config/a.yml}
 * and {@code file:///opt/app/config/a.yml} may be the same file, so they must compare
 * equal; two different files that happen to share a key must not.</p>
 *
 * <p>Symbolic links are deliberately not resolved: a Kubernetes ConfigMap update
 * retargets a link, and the identity of the mounted file must survive that.</p>
 *
 * @since 0.1.3
 */
public final class SourceIds {

    /** Identity of the MARZ Platform source. */
    public static final String PLATFORM = "platform://marz";

    private SourceIds() {}

    /**
     * @param uri a source URI as declared, or an identity already returned by this method
     * @return the canonical identity; the input unchanged when it has no known scheme
     */
    public static String canonical(String uri) {
        if (uri == null) return "";
        String scheme = ConfigSourceResolver.extractScheme(uri);
        try {
            return switch (scheme) {
                case "file" -> "file:" + FileConfigSource.resolveFilePath(uri).toAbsolutePath().normalize();
                case "classpath" -> "classpath:" + uri.substring("classpath:".length()).replaceAll("^/+", "");
                case "http", "https" -> canonicalHttp(uri);
                default -> uri;
            };
        } catch (IllegalArgumentException e) {
            return uri; // not a valid path or URI: compare it literally
        }
    }

    /** @return true when the source is the MARZ Platform rather than a file or endpoint */
    public static boolean isPlatform(String uri) {
        return "platform".equals(ConfigSourceResolver.extractScheme(uri));
    }

    private static String canonicalHttp(String uri) {
        URI parsed = URI.create(uri);
        String authority = parsed.getRawAuthority();
        if (authority == null) return uri;
        // Only the scheme and host are case-insensitive; user info, path and query are not.
        int hostStart = authority.lastIndexOf('@') + 1;
        int restStart = uri.indexOf(authority) + authority.length();
        return parsed.getScheme().toLowerCase(Locale.ROOT) + "://"
                + authority.substring(0, hostStart)
                + authority.substring(hostStart).toLowerCase(Locale.ROOT)
                + uri.substring(restStart);
    }
}
