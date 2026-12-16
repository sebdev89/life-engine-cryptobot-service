package io.lifeengine.cryptobot.application.receipt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.lifeengine.cryptobot.application.receipt.ReceiptKeyAudit.Finding;
import io.lifeengine.cryptobot.core.receipts.IntelligenceReceipt;
import io.lifeengine.cryptobot.core.receipts.ReceiptKeyring;
import io.lifeengine.cryptobot.core.receipts.ReceiptKeyring.KeyStatus;
import io.lifeengine.cryptobot.core.receipts.ReceiptKind;
import io.lifeengine.cryptobot.core.receipts.ReceiptSigningKey;
import io.lifeengine.cryptobot.observability.CryptobotMetrics;
import io.lifeengine.cryptobot.testsupport.InMemoryControlPlaneRepositories;
import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** A restart and two rotations, with the configuration each one would have. */
class ReceiptKeyRotationTest {

    private final ReceiptSigningKey k1 = ReceiptSigningKey.generate("uat-1");
    private final ReceiptSigningKey k2 = ReceiptSigningKey.generate("uat-2");
    private final ReceiptSigningKey k3 = ReceiptSigningKey.generate("uat-3");

    @BeforeEach
    void reset() {
        InMemoryControlPlaneRepositories.reset();
    }

    private static String pub(ReceiptSigningKey k) {
        return k.keyId() + ":" + k.publicKeyHex();
    }

    /** The service as it starts from configuration, secret included. */
    private static ReceiptService started(ReceiptSigningKey active, String... retired) {
        ReceiptProperties props = new ReceiptProperties(active.keyId(), Base64.getEncoder().encodeToString(active.secretKey()), "salt", null, null,
                List.of(retired), true);
        ReceiptKeyConfig config = new ReceiptKeyConfig();
        return new ReceiptService(InMemoryControlPlaneRepositories.receipts(), config.receiptKeyring(config.receiptSigningKey(props), props),
                new DeterministicReproducer(), CryptobotMetrics.noop());
    }

    private static IntelligenceReceipt issue(ReceiptService s, String nonce) {
        return s.issue(ReceiptDraft.of(ReceiptServiceTest.body(ReceiptKind.WALLET_SNAPSHOT, nonce, List.of()))).block();
    }

    private static List<Finding> audit(ReceiptService s) {
        return new ReceiptKeyAudit(InMemoryControlPlaneRepositories.receipts(), s).run().block();
    }

    @Test
    @DisplayName("a receipt verifies after a restart and after two rotations, and each says which kind of key signed it")
    void historyStaysVerifiable() {
        IntelligenceReceipt first = issue(started(k1), "n1");
        assertThat(started(k1).verify(first).block().valid()).as("after a restart").isTrue();
        IntelligenceReceipt second = issue(started(k2, pub(k1)), "n2");
        ReceiptService now = started(k3, pub(k1), pub(k2));
        IntelligenceReceipt third = issue(now, "n3");
        for (IntelligenceReceipt r : List.of(first, second, third)) {
            assertThat(now.verify(r).block().valid()).as(r.signature().keyId()).isTrue();
        }
        assertThat(now.verify(first).block().keyStatus()).isEqualTo(KeyStatus.RETIRED);
        assertThat(now.verify(third).block().keyStatus()).isEqualTo(KeyStatus.ACTIVE);
        assertThat(now.keyring().publicKeys()).extracting(ReceiptKeyring.PublicKeyEntry::keyId).containsExactly("uat-3", "uat-1", "uat-2");
        assertThat(audit(now)).allMatch(Finding::signatureValid).hasSize(3);
    }

    @Test
    @DisplayName("a retired key does not weaken the check: another key's signature under its id is refused")
    void aRetiredKeyStillHasToMatch() {
        IntelligenceReceipt r = issue(started(k1), "n1");
        IntelligenceReceipt forged = new IntelligenceReceipt(r.receiptHash(), r.domain(), r.body(), r.canonicalJson(),
                new IntelligenceReceipt.Signature("ed25519", "uat-1", issueWith(k3, r)), null, r.createdAt());
        ReceiptService.Verification v = started(k2, pub(k1)).verify(forged).block();
        assertThat(v.keyStatus()).isEqualTo(KeyStatus.RETIRED);
        assertThat(v.signatureValid()).isFalse();
        assertThat(v.valid()).isFalse();
    }

    private static String issueWith(ReceiptSigningKey k, IntelligenceReceipt r) {
        return new ReceiptService(InMemoryControlPlaneRepositories.receipts(), k).seal(r.body()).signature().signatureBase64();
    }

    @Test
    @DisplayName("a rotation that forgot the old public key, or reused its id, is noticed at the start")
    void theAuditNoticesABadRotation() {
        IntelligenceReceipt r = issue(started(k1), "n1");
        assertThat(audit(started(k2))).containsExactly(new Finding("uat-1", KeyStatus.UNKNOWN, false));
        assertThat(started(k2).verify(r).block().keyStatus()).isEqualTo(KeyStatus.UNKNOWN);
        assertThat(audit(started(ReceiptSigningKey.generate("uat-1")))).containsExactly(new Finding("uat-1", KeyStatus.ACTIVE, false));
    }

    @Test
    @DisplayName("the keyring refuses a reused id, a repeated key and a malformed entry")
    void refusesAnAmbiguousKeyring() {
        assertThatThrownBy(() -> started(k2, "uat-2:" + k1.publicKeyHex())).hasMessageContaining("never reused");
        assertThatThrownBy(() -> started(k3, pub(k1), "uat-1:" + k2.publicKeyHex())).hasMessageContaining("never reused");
        assertThatThrownBy(() -> started(k2, "old:" + k2.publicKeyHex())).hasMessageContaining("same key");
        assertThatThrownBy(() -> started(k2, "uat-1")).hasMessageContaining("keyId:publicKeyHex");
    }

    @Test
    @DisplayName("where persistence is required, a missing key or salt stops the start; elsewhere each process names its own key")
    void requiresPersistentSecrets() {
        ReceiptKeyConfig config = new ReceiptKeyConfig();
        ReceiptProperties strict = new ReceiptProperties(null, null, null, null, null, null, true);
        assertThatThrownBy(() -> config.receiptSigningKey(strict)).hasMessageContaining("signing-key is required");
        assertThatThrownBy(() -> config.tenantSalts(strict)).hasMessageContaining("salt-secret is required");
        ReceiptProperties local = new ReceiptProperties(null, null, null, null, null, null, false);
        assertThat(config.receiptSigningKey(local).keyId()).startsWith("ephemeral-").isNotEqualTo(config.receiptSigningKey(local).keyId());
    }
}
