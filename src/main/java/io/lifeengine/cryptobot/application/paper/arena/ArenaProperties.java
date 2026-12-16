package io.lifeengine.cryptobot.application.paper.arena;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Whether the arena runs and where it reads the peso from (CRYPTO-25). Nothing else is configurable on purpose: the
 * strategies, the capital and the criteria are in {@link ArenaSeason}, so changing them takes a reviewed change.
 */
@ConfigurationProperties(prefix = "cryptobot.arena")
public record ArenaProperties(boolean enabled, Duration interval, String fxBaseUrl) {

    public ArenaProperties {
        interval = interval == null ? Duration.ofMinutes(5) : interval;
        if (interval.isNegative() || interval.isZero()) {
            throw new IllegalArgumentException("cryptobot.arena.interval must be > 0: " + interval);
        }
        fxBaseUrl = fxBaseUrl == null || fxBaseUrl.isBlank() ? "https://dolarapi.com" : fxBaseUrl.trim();
    }
}
