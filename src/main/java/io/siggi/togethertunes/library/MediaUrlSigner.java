package io.siggi.togethertunes.library;

import io.siggi.togethertunes.db.UuidV7;
import io.siggi.togethertunes.secrets.SecretCipher;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Signs and checks the {@code sig} parameter of signed media URLs ({@code docs/api.md},
 * {@code POST /api/items/{id}/media-urls}): a capability for every file of one item version,
 * tied to the session that asked for it and valid until an expiry.
 *
 * <p>{@code sig} is URL-safe base64 without padding of
 * {@code version (1 byte, 0x01) || expiresAt (8 bytes, epoch ms) || session id (16 bytes, a UUID)
 * || MAC (32 bytes)}, where the MAC is HMAC-SHA256 with a key derived from the server key
 * ({@link SecretCipher#deriveKey}, label {@value #LABEL}) over
 * {@code "media-url\n" + sessionId + "\n" + itemId + "\n" + version + "\n" + expiresAt}. The item
 * and version aren't carried: they come from the URL's path, so a {@code sig} moved to another
 * item or version fails the MAC. The MAC is compared in constant time.
 *
 * <p>{@code sig} values are capabilities (invariant 6): never log them. Instances are immutable
 * and thread-safe.
 */
public final class MediaUrlSigner {
    /** The key derivation label. */
    public static final String LABEL = "media-url-signing/v1";

    private static final byte VERSION = 1;
    private static final int MAC_BYTES = 32;
    private static final int RAW_BYTES = 1 + 8 + 16 + MAC_BYTES;
    /** Longest {@code sig} accepted before decoding (the encoded length is fixed). */
    private static final int ENCODED_BYTES = (RAW_BYTES * 8 + 5) / 6;

    private final SecretKeySpec key;

    /** A signer with a key derived from the server key. */
    public static MediaUrlSigner fromServerKey(SecretCipher secrets) {
        byte[] derived = secrets.deriveKey(LABEL);
        try {
            return new MediaUrlSigner(derived);
        } finally {
            Arrays.fill(derived, (byte) 0);
        }
    }

    /** A signer with a random key: its URLs work only in this process (tests). */
    public static MediaUrlSigner random() {
        byte[] key = new byte[32];
        new SecureRandom().nextBytes(key);
        try {
            return new MediaUrlSigner(key);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    /** A signer with this 32-byte key (the array is copied). */
    public MediaUrlSigner(byte[] key) {
        if (key.length != 32) {
            throw new IllegalArgumentException("key must be 32 bytes");
        }
        this.key = new SecretKeySpec(key, "HmacSHA256");
    }

    /** What a valid {@code sig} says: the session it was issued to and when it expires. */
    public record Signed(String sessionId, long expiresAt) {
    }

    /**
     * A {@code sig} for every file of {@code itemId}'s version {@code version}, issued to
     * {@code sessionId} (a UUID), valid until {@code expiresAt} (epoch ms, exclusive).
     */
    public String sign(String sessionId, String itemId, int version, long expiresAt) {
        UUID session = UUID.fromString(sessionId);
        ByteBuffer out = ByteBuffer.allocate(RAW_BYTES);
        out.put(VERSION).putLong(expiresAt)
                .putLong(session.getMostSignificantBits()).putLong(session.getLeastSignificantBits())
                .put(mac(sessionId, itemId, version, expiresAt));
        return Base64.getUrlEncoder().withoutPadding().encodeToString(out.array());
    }

    /**
     * Checks {@code sig} for a request of {@code itemId}'s version {@code version} at {@code now}:
     * its format, its MAC (constant time) and its expiry. The session and the user's access are the
     * caller's to check.
     *
     * @return what it says, or {@code null} if it is malformed, forged, for another item or
     *         version, or expired
     */
    public Signed verify(String sig, String itemId, int version, long now) {
        if (sig == null || sig.length() != ENCODED_BYTES) {
            return null;
        }
        byte[] raw;
        try {
            raw = Base64.getUrlDecoder().decode(sig);
        } catch (IllegalArgumentException e) {
            return null;
        }
        if (raw.length != RAW_BYTES || raw[0] != VERSION) {
            return null;
        }
        ByteBuffer in = ByteBuffer.wrap(raw, 1, RAW_BYTES - 1);
        long expiresAt = in.getLong();
        String sessionId = new UUID(in.getLong(), in.getLong()).toString();
        byte[] given = Arrays.copyOfRange(raw, RAW_BYTES - MAC_BYTES, RAW_BYTES);
        byte[] expected = mac(sessionId, itemId, version, expiresAt);
        if (!MessageDigest.isEqual(expected, given)) {
            return null;
        }
        if (now >= expiresAt || !UuidV7.isValid(sessionId)) {
            return null;
        }
        return new Signed(sessionId, expiresAt);
    }

    private byte[] mac(String sessionId, String itemId, int version, long expiresAt) {
        Objects.requireNonNull(itemId, "itemId");
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(key);
            return mac.doFinal(("media-url\n" + sessionId + "\n" + itemId + "\n" + version + "\n" + expiresAt)
                    .getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 is not available", e);
        }
    }

    @Override
    public String toString() {
        return "MediaUrlSigner[HMAC-SHA256]";
    }
}
