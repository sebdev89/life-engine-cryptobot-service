package io.lifeengine.cryptobot.core.receipts;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The key that signs new receipts and the public half of every key that signed before it (CRYPTO-29). Rotation adds
 * a key and never takes one away: an old receipt is verified under the key its {@code keyId} names. The private half
 * of a retired key is not here and is not needed.
 *
 * <p>The list of retired keys is configuration, reviewed in Git, and not a table: whoever can write the database
 * could otherwise add a key of their own and sign a receipt with it.
 */
public final class ReceiptKeyring {

    /** {@code UNKNOWN}: this service never knew the key, or its public half was lost; the signature cannot be checked. */
    public enum KeyStatus { ACTIVE, RETIRED, UNKNOWN }

    public record PublicKeyEntry(String keyId, String publicKeyHex, KeyStatus status) {}

    private final ReceiptSigningKey active;
    private final Map<String, byte[]> retired = new LinkedHashMap<>();

    /** @param retiredKeys {@code keyId:publicKeyHex} each */
    public ReceiptKeyring(ReceiptSigningKey active, List<String> retiredKeys) {
        this.active = active;
        Set<String> publicKeys = new HashSet<>(Set.of(active.publicKeyHex()));
        for (String entry : retiredKeys) {
            String[] parts = entry.trim().split(":");
            if (parts.length != 2 || parts[0].isBlank() || !parts[1].matches("[0-9a-f]{64}")) {
                throw new IllegalArgumentException("a retired receipt key must be keyId:publicKeyHex (64 lowercase hex), got '" + entry + "'");
            }
            if (parts[0].equals(active.keyId()) || retired.containsKey(parts[0])) {
                throw new IllegalArgumentException("receipt key id " + parts[0] + " names two keys: a key id is never reused");
            }
            if (!publicKeys.add(parts[1])) {
                throw new IllegalArgumentException("receipt key " + parts[0] + " is the same key as another id");
            }
            retired.put(parts[0], HexFormat.of().parseHex(parts[1]));
        }
    }

    public ReceiptSigningKey active() {
        return active;
    }

    public KeyStatus status(String keyId) {
        return active.keyId().equals(keyId) ? KeyStatus.ACTIVE : retired.containsKey(keyId) ? KeyStatus.RETIRED : KeyStatus.UNKNOWN;
    }

    /** False for an unknown key too: {@link #status} tells the two apart. */
    public boolean verify(String keyId, byte[] message, byte[] signature) {
        return switch (status(keyId)) {
            case ACTIVE -> active.verify(message, signature);
            case RETIRED -> ReceiptSigningKey.verify(retired.get(keyId), message, signature);
            case UNKNOWN -> false;
        };
    }

    /** The active key first. */
    public List<PublicKeyEntry> publicKeys() {
        List<PublicKeyEntry> out = new ArrayList<>();
        out.add(new PublicKeyEntry(active.keyId(), active.publicKeyHex(), KeyStatus.ACTIVE));
        retired.forEach((id, pub) -> out.add(new PublicKeyEntry(id, HexFormat.of().formatHex(pub), KeyStatus.RETIRED)));
        return out;
    }
}
