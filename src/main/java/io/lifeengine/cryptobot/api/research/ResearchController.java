package io.lifeengine.cryptobot.api.research;

import io.lifeengine.cryptobot.api.controlplane.ControlPlaneDtos.ApiError;
import io.lifeengine.cryptobot.application.research.ResearchRepository;
import io.lifeengine.cryptobot.application.research.ResearchService;
import io.lifeengine.cryptobot.security.CryptobotPrincipal;
import java.time.Instant;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ServerWebInputException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * {@code /api/cryptobot/research/studies} (CRYPTO-24): run a study, read it, and replay it from its stored prices. Simulation
 * only; same authority as the rest of {@code /api/cryptobot/**}.
 */
@RestController
@RequestMapping("/api/cryptobot/research/studies")
public class ResearchController {

    private static final Logger log = LoggerFactory.getLogger(ResearchController.class);

    private final ResearchService service;

    public ResearchController(ResearchService service) {
        this.service = service;
    }

    public record Summary(UUID id, Instant createdAt, UUID requestedBy, String criteria, int trials, int hypotheses, List<String> experimentIds) {

        static Summary of(ResearchRepository.StudyRow s) {
            return new Summary(s.id(), s.createdAt(), s.requestedBy(), s.criteria(), s.trials(), s.hypotheses(), s.experimentIds());
        }
    }

    @PostMapping(consumes = "application/json", produces = "application/json")
    public Mono<ResearchService.Study> run(@RequestBody ResearchService.Request request, @AuthenticationPrincipal CryptobotPrincipal principal) {
        if (principal == null || principal.userId() == null) {
            return Mono.error(new AuthenticationCredentialsNotFoundException("a study needs an authenticated author"));
        }
        return service.run(request, principal.userId());
    }

    @GetMapping(produces = "application/json")
    public Flux<Summary> list(@RequestParam(defaultValue = "20") int limit) {
        return service.studies(limit).map(Summary::of);
    }

    @GetMapping(path = "/{id}", produces = "application/json")
    public Mono<ResearchService.Study> get(@PathVariable UUID id) {
        return service.study(id);
    }

    @PostMapping(path = "/{id}/replay", produces = "application/json")
    public Mono<ResearchService.Replay> replay(@PathVariable UUID id) {
        return service.replay(id);
    }

    @ExceptionHandler({IllegalArgumentException.class, ServerWebInputException.class})
    ResponseEntity<ApiError> invalid(Exception ex) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST).body(new ApiError("INVALID_STUDY", ex.getMessage()));
    }

    @ExceptionHandler(AuthenticationCredentialsNotFoundException.class)
    ResponseEntity<ApiError> anonymous(AuthenticationCredentialsNotFoundException ex) {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED).body(new ApiError("UNAUTHENTICATED", ex.getMessage()));
    }

    @ExceptionHandler(NoSuchElementException.class)
    ResponseEntity<ApiError> missing(Exception ex) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new ApiError("STUDY_NOT_FOUND", ex.getMessage()));
    }

    @ExceptionHandler(Exception.class)
    ResponseEntity<ApiError> failed(Exception ex) {
        log.warn("research_study_failed error={}", ex.toString());
        return ResponseEntity.status(HttpStatus.BAD_GATEWAY).body(new ApiError("STUDY_FAILED", "the study could not be completed"));
    }
}
