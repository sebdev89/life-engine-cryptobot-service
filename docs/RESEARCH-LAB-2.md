# Laboratory 2: many assets

`lab-1` (one asset, closes only) is frozen so its stored studies keep replaying. `lab-2` lives in `trading/research/panel`,
reuses `Statistics` and has no network, clock, wallet or order. Real money is out of its reach.

## Execution, the part another engine can reproduce

Input: `asset,epochSecond,open,high,low,close,quoteVolume` daily candles (UTC). Day `t` is an index in the calendar from the
first to the last candle of the file. `first` is the first day of an asset with a candle and `last` is **7 days after** its last
one: until then a silence may be a suspension, and nobody can know. A day without a candle between `first` and `last` repeats the
last close, has no open and no volume.

**Universe.** Set on the first day `t` of each month and kept until the next. Eligible: a candle with volume on each of the 200
days before `t`, and a median quote volume of the 30 days before `t` of at least 1,000,000. The 20 with the highest median, highest
first; ties by name. Nothing of day `t` itself is read.

**Window.** Starts at `start`, the first day whose universe has 10 assets or more; `end` is the last day. For each `t` from `start`
to `end - 1`, in this order:

1. If `(t - start) % rebalanceDays == 0`, the rule decides target weights with closes up to and including `t`.
2. At day `t + 1`: a held asset whose `last` is before `t + 1` is given up for dead and sold at its last close, losing 10 % + 0.5 % of the value; it
   counts as a closed position. Then `equity_open` = cash + units x open of `t + 1` (the close when there is no open).
3. Only on decision days, orders at the open of `t + 1`, all sells and then all buys, each in alphabetical order of the assets:
   - `wanted = weight * equity_open - units * open`. Assets without an open or without volume on day `t + 1`, or ended, are skipped.
   - If the weight is not 0 and `|wanted| < max(10, 0.2 * weight * equity_open)`, nothing is done.
   - `daily` = sum of the quote volume of days `t-29..t` / 30. Size = `min(|wanted|, position value when selling, cash when buying)`,
     and at most 1 % of `daily`. A size under 10 is skipped unless the weight is 0.
   - `rate = 0.003 + 0.002 + 0.05 * sqrt(size / daily)`. A sale gives `size * (1 - rate)`; a buy of `size` cash gives
     `size * (1 - rate) / open` units.
4. `equity` = cash + units x close of `t + 1`. The return of the day is `equity / previous equity - 1`. The first previous equity is 1000.

**Rules.** `n = min(universeTop, size of the universe)`; the candidates are the first `n` of the universe of day `t`. `L` =
`lookbackDays`, `S` = `secondDays`. Daily return `r(i) = close(i) / close(i-1) - 1`. An asset is off unless it is alive at `t` and
`first <= t - L`. "On" is the state after the previous decision; leaving the candidates turns an asset off.

| kind | on when |
|---|---|
| return_sign | `100 * (close(t)/close(t-L) - 1) > enter`, and the same with `S` if `S > 0` |
| above_average | close above the mean of the last `L` closes, `t` included |
| average_cross | mean of `L` closes above mean of `S` closes (`first <= t - S`) |
| channel_breakout | off → on: close above the highest of the `L` closes before `t`. On → stays while close >= the lowest of the `S` closes before `t` |
| relative_strength | the `hold` highest returns over `L`, only positive ones |
| risk_adjusted_strength | the same, ranked by that return divided by the population deviation (at least 0.0001) of the last `L` daily returns |
| rsi | `100 * gains / (gains + losses)` over the last `L` daily returns (plain sums; 50 when nothing moved). Off → on below `enter`; on → stays while <= `exit` |
| pullback_in_trend | off → on: close above the mean of `S` closes and RSI(`L`) < `enter` (`first <= t - S`); on → stays while RSI <= `exit` |
| ratio_zscore | `z` of `ln(close A / close B)` against its last `L` values (population deviation, `t` included); A and B are the first two of the universe, whatever `universeTop`. A on when `z < -enter`, or already on and `z < -exit`; B the same with `z > enter`, `z > exit`. If either asset is not alive or lacks history, both off |
| volatility_squeeze | off → on: close above the highest of the `S` closes before `t`, and at most `enter` % of the volatilities of the previous 200 days (each the population deviation of `L` daily returns ending that day, only days `i` with `i - L >= first`, 60 at least) are strictly below today's; needs `first <= t - S`. On → stays while close >= the lowest of the `S` closes before `t` |

**Weights.** `slots` = `n`; `hold` for relative_strength and risk_adjusted_strength; 1 for ratio_zscore. `equal`: `1 / slots` each. `inverse_volatility`:
`min(1, (n / slots) * (1/v) / sum over the n candidates of 1/v)`, with `v` the population deviation of the last 30 daily returns, at
least 0.0001. If the weights add more than 1 they are divided by their sum. The rest is cash and earns nothing.

**Blend.** `{"parts": [rule, rule, ...]}`: every rule decides every day with its own memory, and the target weight of an asset is the
plain mean of the weights the rules give it. Orders, costs and fills are those of one portfolio.

**Preserve.** `{"preserve": {"volatility": V, "filterDays": F}, ...}` around any of the above. The strategy inside keeps its own rhythm (`rebalanceDays`,
counted from `start`) and what it wanted on its last decision is remembered as `w`. Orders are set every day, with weights `s * w`: `s = 0` if `F > 0`
and the first asset of the universe of day `t` is not alive, has less than `F` days of history or closes at or under the mean of its last `F` closes;
otherwise `s = min(1, V / v)`, with `v` = 100 · √365 · population deviation of `sum(w(a) · r(a, i))` over the days `i = t-29..t` (an asset
without a candle on both sides of a day counts 0 that day).

**Models.** `{"model": {...}}`; see `Learned` (ranking of seven features; plain average, ridge or boosted trees; fitted each quarter with results already
known; weekly decisions) and `Experts` (money moves between rules and cash by their discounted net results). The reference engine does not reproduce them:
they are covered by tests on planted patterns and by the look-ahead check.

## Criteria of campaign 3 (`criteria-3`)

The nine of `criteria-2`, unchanged, and besides: never falls more than 20 %, volatility of 15 % a year at most, at least half a point of yearly return
for each point of the worst fall and, for a model, t ≥ 1.645 for what it adds to its simple twin.

**Reading a p-value.** It is the chance of seeing, *if no strategy had any edge*, a best result at least this good after all the attempts made. It is not the
chance that the strategy is luck, nor one minus the chance that it works. A high one means that the data does not tell the result from luck; it does
not prove that there is no edge.
