package io.lifeengine.cryptobot.api;

import io.lifeengine.cryptobot.api.ObservabilityDtos.IndicatorSnapshotResponse;
import io.lifeengine.cryptobot.application.IndicatorsService;
import io.lifeengine.cryptobot.application.MarketPrices;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

@RestController
@RequestMapping("/api/cryptobot/indicators")
public class IndicatorsController {

    private final IndicatorsService service;
    private final MarketPrices prices;

    public IndicatorsController(IndicatorsService service, MarketPrices prices) {
        this.service = service;
        this.prices = prices;
    }

    @GetMapping(produces = "application/json")
    public Flux<IndicatorSnapshotResponse> list(
            @RequestParam("symbol") String symbol,
            @RequestParam(name = "limit", required = false) Integer limit) {
        return service.findRecentBySymbol(symbol, limit).filter(r -> prices.mayShow(r.id())).map(IndicatorSnapshotResponse::from);
    }
}
