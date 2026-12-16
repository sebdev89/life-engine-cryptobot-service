package io.lifeengine.cryptobot.application.paper.arena;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

/** Runs {@link ArenaService#tick} on start and every interval. Off by default; with no new candle it reads no prices. */
@Component
public class ArenaJob {

    private static final Logger log = LoggerFactory.getLogger(ArenaJob.class);

    private final ArenaService service;
    private final ArenaProperties props;
    private volatile Disposable loop;

    public ArenaJob(ArenaService service, ArenaProperties props) {
        this.service = service;
        this.props = props;
    }

    @EventListener(ApplicationReadyEvent.class)
    void start() {
        if (!props.enabled()) {
            log.info("arena_job_disabled");
            return;
        }
        loop = Flux.interval(Duration.ZERO, props.interval()).onBackpressureDrop()
                .concatMap(i -> service.tick()
                        .doOnNext(n -> {
                            if (n > 0) {
                                log.info("arena_tick decisions={}", n);
                            }
                        })
                        .onErrorResume(ex -> {
                            log.warn("arena_tick_failed error={}", ex.toString());
                            return Mono.empty();
                        }))
                .subscribeOn(Schedulers.boundedElastic()).subscribe();
    }

    @PreDestroy
    void stop() {
        if (loop != null) {
            loop.dispose();
        }
    }
}
