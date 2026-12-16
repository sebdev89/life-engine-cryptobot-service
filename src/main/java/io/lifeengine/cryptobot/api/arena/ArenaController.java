package io.lifeengine.cryptobot.api.arena;

import io.lifeengine.cryptobot.application.paper.arena.ArenaRepository.Tick;
import io.lifeengine.cryptobot.application.paper.arena.ArenaService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** The arena (CRYPTO-25), read-only: how each virtual portfolio is doing, and every decision behind it. */
@RestController
@RequestMapping("/api/cryptobot/arena")
public class ArenaController {

    private final ArenaService service;

    public ArenaController(ArenaService service) {
        this.service = service;
    }

    @GetMapping
    public Mono<ArenaService.Report> report() {
        return service.report();
    }

    /** {@code ?strategy=donchian@1&product=SOL-USD}: signals, positions, costs and balance, candle by candle. */
    @GetMapping("/decisions")
    public Flux<Tick> decisions(@RequestParam String strategy, @RequestParam String product) {
        return service.decisions(strategy, product);
    }
}
