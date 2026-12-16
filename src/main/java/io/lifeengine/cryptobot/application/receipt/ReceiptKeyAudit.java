package io.lifeengine.cryptobot.application.receipt;

import io.lifeengine.cryptobot.core.receipts.ReceiptKeyring.KeyStatus;
import io.lifeengine.cryptobot.infrastructure.persistence.controlplane.ReceiptRepository;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * After every start, checks the newest stored receipt of each key id against the keyring. It is what notices a
 * rotation that forgot to keep the old public key, or that reused a key id. It only logs.
 */
@Component
public class ReceiptKeyAudit {

    private static final Logger log = LoggerFactory.getLogger(ReceiptKeyAudit.class);

    public record Finding(String keyId, KeyStatus status, boolean signatureValid) {}

    private final ReceiptRepository repository;
    private final ReceiptService receipts;

    public ReceiptKeyAudit(ReceiptRepository repository, ReceiptService receipts) {
        this.repository = repository;
        this.receipts = receipts;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        run().subscribe(f -> {}, e -> log.warn("receipt_key_audit_failed error={}", e.toString()));
    }

    Mono<List<Finding>> run() {
        return repository.newestPerKey()
                .map(r -> new Finding(r.signature().keyId(), receipts.keyring().status(r.signature().keyId()), receipts.signatureValid(r)))
                .doOnNext(f -> {
                    if (f.status() == KeyStatus.UNKNOWN) {
                        log.warn("receipt_key_unknown keyId={} — stored receipts signed with it cannot be verified; add its public key to"
                                + " cryptobot.receipts.retired-keys if it is still known", f.keyId());
                    } else if (!f.signatureValid()) {
                        log.error("receipt_key_mismatch keyId={} status={} — the key configured under this id did not sign the stored receipts", f.keyId(), f.status());
                    }
                })
                .collectList();
    }
}
