package io.lifeengine.cryptobot.api;

import io.lifeengine.cryptobot.api.MarketReviewDtos.ApiError;
import io.lifeengine.cryptobot.domain.PriceUnavailableException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** No price, or only a stale one: 503 with the reason, never a number. */
@RestControllerAdvice(assignableTypes = {SnapshotsController.class, MarketReviewController.class})
public class MarketPriceExceptionHandler {

    @ExceptionHandler(PriceUnavailableException.class)
    public ResponseEntity<ApiError> unavailable(PriceUnavailableException ex) {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(new ApiError(ex.code(), ex.getMessage()));
    }
}
