package io.lifeengine.cryptobot.adapters.marketdata;

import com.fasterxml.jackson.databind.JsonNode;
import io.lifeengine.cryptobot.application.paper.arena.ArenaProperties;
import java.math.BigDecimal;
import java.time.Duration;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Mono;

/**
 * Pesos per dollar bought through crypto ({@code GET /v1/dolares/cripto}, selling side), keyless. A failure is an error:
 * a guessed rate would turn into a result in pesos that never happened.
 */
@Component
public class ArsRateClient {

    public static final String SOURCE = "dolarapi-cripto-venta";

    private final WebClient webClient;

    public ArsRateClient(WebClient.Builder builder, ArenaProperties properties) {
        this.webClient = builder.baseUrl(properties.fxBaseUrl()).build();
    }

    public Mono<BigDecimal> arsPerUsd() {
        return webClient.get().uri("/v1/dolares/cripto").retrieve().bodyToMono(JsonNode.class).timeout(Duration.ofSeconds(8)).map(body -> {
            JsonNode rate = body.path("venta");
            if (!rate.isNumber() || rate.decimalValue().signum() <= 0) {
                throw new IllegalStateException("no usable peso rate in the answer");
            }
            return rate.decimalValue();
        });
    }
}
