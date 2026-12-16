package io.lifeengine.cryptobot.trading.indicators;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.within;

import java.util.Collections;
import java.util.List;
import java.util.stream.DoubleStream;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

/** The expected values were computed apart, with exact fractions, from Wilder's definition. */
class IndicatorsTest {

    private static final List<Double> CLOSES = DoubleStream.of(44.34, 44.09, 44.15, 43.61, 44.33, 44.83, 45.10, 45.42, 45.84, 46.08,
            45.89, 46.03, 45.61, 46.28, 46.28, 46.00, 46.03, 46.41, 46.22, 45.64).boxed().toList();

    @Test
    void rsiKnownValues() {
        assertThat(Indicators.rsi(CLOSES.subList(0, 15), 14)).isCloseTo(70.46413502, within(1e-6));
        assertThat(Indicators.rsi(CLOSES, 14)).isCloseTo(57.91502067, within(1e-6));
    }

    @Test
    void emaKnownValue() {
        assertThat(Indicators.ema(CLOSES, 9)).isCloseTo(45.91789586, within(1e-6));
    }

    @Test
    void rsiExtremes() {
        List<Double> up = IntStream.range(1, 40).mapToObj(i -> (double) i).toList();
        assertThat(Indicators.rsi(up, 14)).isEqualTo(100);
        assertThat(Indicators.rsi(up.reversed(), 14)).isEqualTo(0);
        assertThat(Indicators.rsi(Collections.nCopies(40, 5.0), 14)).isEqualTo(50);
    }

    @Test
    void aShortSeriesIsRefused() {
        assertThatThrownBy(() -> Indicators.rsi(CLOSES.subList(0, 14), 14)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Indicators.ema(CLOSES.subList(0, 8), 9)).isInstanceOf(IllegalArgumentException.class);
    }
}
