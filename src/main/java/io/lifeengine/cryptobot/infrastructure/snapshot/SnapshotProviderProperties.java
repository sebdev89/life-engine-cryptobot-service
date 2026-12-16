package io.lifeengine.cryptobot.infrastructure.snapshot;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param maxAge          oldest price accepted, measured from the time the source gives it
 * @param coinbaseBaseUrl Coinbase Exchange, keyless
 */
@ConfigurationProperties("cryptobot.snapshot")
public record SnapshotProviderProperties(String provider, Duration maxAge, String coinbaseBaseUrl) {

    public SnapshotProviderProperties {
        maxAge = maxAge == null ? Duration.ofMinutes(5) : maxAge;
        if (maxAge.isNegative() || maxAge.isZero()) {
            throw new IllegalArgumentException("cryptobot.snapshot.max-age must be positive");
        }
        coinbaseBaseUrl = coinbaseBaseUrl == null || coinbaseBaseUrl.isBlank() ? "https://api.exchange.coinbase.com" : coinbaseBaseUrl.trim();
    }

    public String providerNormalized() {
        return provider == null || provider.isBlank() ? "deterministic-local" : provider;
    }
}
