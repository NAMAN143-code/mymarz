package com.mymarz.source;

import com.mymarz.core.Redaction;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.regex.Pattern;

/**
 * Limits for HTTP(S) config sources, set with {@code marz.http.*}.
 *
 * @param maxResponseBytes  the size of the largest response body that is accepted, in bytes as received
 * @param httpsOnly         whether plain HTTP is refused
 * @param allowLoopbackHttp whether plain HTTP to this machine is accepted although {@code httpsOnly} is set. The
 *                          host must be {@code localhost} or a loopback address; other names are not looked up.
 * @since 0.1.3
 */
public record HttpSourceOptions(int maxResponseBytes, boolean httpsOnly, boolean allowLoopbackHttp) {

    /** 1 MiB. */
    public static final int DEFAULT_MAX_RESPONSE_BYTES = 1024 * 1024;

    /** Accepts HTTP and HTTPS, and responses of up to {@link #DEFAULT_MAX_RESPONSE_BYTES}. */
    public static final HttpSourceOptions DEFAULTS = new HttpSourceOptions(DEFAULT_MAX_RESPONSE_BYTES, false, false);

    private static final Pattern IPV4_LOOPBACK = Pattern.compile("127(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}");

    /** @throws IllegalArgumentException if the size is not positive */
    public HttpSourceOptions {
        if (maxResponseBytes <= 0) {
            throw new IllegalArgumentException("marz.http.max-response-bytes must be greater than 0");
        }
    }

    /**
     * Refuse an endpoint that these options do not permit. Does not use the network.
     *
     * @throws InsecureSourceException if the endpoint uses plain HTTP and may not
     */
    void check(URI endpoint) {
        if (!httpsOnly || "https".equalsIgnoreCase(endpoint.getScheme())) return;
        if (allowLoopbackHttp && isLoopback(endpoint.getHost())) return;
        throw new InsecureSourceException("Config source '" + Redaction.uri(endpoint.toString())
                + "' does not use HTTPS, which marz.http.https-only=true requires. Use an https:// URL"
                + (allowLoopbackHttp
                        ? "; marz.http.allow-loopback-http=true permits only localhost and loopback addresses."
                        : ", or set marz.http.allow-loopback-http=true if this is a local server for development."));
    }

    private static boolean isLoopback(String host) {
        if (host == null) return false;
        if (host.equalsIgnoreCase("localhost") || IPV4_LOOPBACK.matcher(host).matches()) return true;
        if (!host.startsWith("[")) return false;
        try {
            return InetAddress.getByName(host).isLoopbackAddress(); // a literal IPv6 address, so there is no lookup
        } catch (UnknownHostException e) {
            return false;
        }
    }
}
