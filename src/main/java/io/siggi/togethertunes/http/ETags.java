package io.siggi.togethertunes.http;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Revalidation of JSON API responses with strong {@code ETag}s ({@code docs/api.md}, the offline
 * sync of {@code docs/apps.md#offline-sync}): {@code Cache-Control: no-cache, private} (a client
 * may keep the body but must revalidate it, and no shared cache may), {@code 304 Not Modified}
 * when {@code If-None-Match} names the current tag.
 */
public final class ETags {
    /** The {@code Cache-Control} of a revalidated API response. */
    public static final String CACHE_CONTROL = "no-cache, private";

    private ETags() {
    }

    /** A strong tag (quoted) from a prefix and a value, e.g. {@code "p42"}. */
    public static String of(String prefix, long value) {
        return "\"" + prefix + value + "\"";
    }

    /** A strong tag (quoted) from a prefix and the SHA-256 of {@code body} (128 bits, hex). */
    public static String ofBody(String prefix, String body) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(body.getBytes(StandardCharsets.UTF_8));
            return "\"" + prefix + HexFormat.of().formatHex(hash, 0, 16) + "\"";
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    /**
     * Whether the request's {@code If-None-Match} names {@code etag} (one of a comma-separated
     * list, or {@code *}; a weak {@code W/} tag matches too, as RFC 9110's weak comparison for
     * {@code If-None-Match} says).
     */
    public static boolean matches(Request request, String etag) {
        String header = request.header("If-None-Match");
        if (header == null) {
            return false;
        }
        for (String part : header.split(",")) {
            String tag = part.trim();
            if (tag.equals("*")) {
                return true;
            }
            if (tag.startsWith("W/")) {
                tag = tag.substring(2);
            }
            if (tag.equals(etag)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Answers {@code 304} with the tag and the cache headers when the request already has
     * {@code etag}; otherwise sets them for the {@code 200} the caller sends.
     *
     * @return whether the {@code 304} was sent (the caller sends nothing more)
     */
    public static boolean notModified(Request request, Response response, String etag) throws IOException {
        response.header("ETag", etag);
        response.header("Cache-Control", CACHE_CONTROL);
        if (matches(request, etag)) {
            response.empty(304);
            return true;
        }
        return false;
    }

    /**
     * Sends {@code body} as JSON with an {@code ETag} over its bytes, or {@code 304} when the
     * request already has it.
     */
    public static void json(Request request, Response response, String prefix, Object body) throws IOException {
        String json = Json.GSON.toJson(body);
        if (!notModified(request, response, ofBody(prefix, json))) {
            response.send(200, Response.JSON, json);
        }
    }
}
