package io.lifeengine.cryptobot.domain;

/** There is no usable market price right now; nothing is made up in its place. */
public class PriceUnavailableException extends RuntimeException {

    public static final String UNAVAILABLE = "PRICE_UNAVAILABLE";
    public static final String STALE = "PRICE_STALE";

    private final String code;

    public PriceUnavailableException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
