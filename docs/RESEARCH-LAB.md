# Research laboratory

Tests trading rules on past prices and tells an edge from luck. Simulation only: an architecture test keeps it away from the signer, proposals, swaps and any chain, and keeps the code that moves funds from reading its results.

`POST /api/cryptobot/research/studies` with `from` and `to` compares every daily strategy over the same candles. `GET …/studies/{id}` reads a study back; `POST …/studies/{id}/replay` runs it again from the stored prices and compares every byte.

## What is stored

Append-only tables; the database refuses updates and deletes.

| Table | Holds |
|---|---|
| `research_dataset` | every close, with source, market, dates and a SHA-256 of all of it |
| `research_strategy` | each version and its parameters, which cannot change |
| `research_experiment` | one result per set of inputs, the losing ones included |
| `research_study` | which experiments were judged together, how many attempts they were discounted for, and the verdicts |

## What is measured

- **Result:** return, CAGR, Sharpe, Sortino, maximum drawdown, profit factor, win rate, exposure and costs, next to holding SOL and holding USDC. Every trade pays 0.30 % fee and 0.20 % slippage.
- **Out of sample:** the last 40 % of the window, with fresh capital.
- **Walk-forward:** six stretches, each traded with the parameters that had done best before it.
- **Overfitting:** how often the best variant of one half falls to the lower half of the ranking in the other (CSCV).
- **Luck:** the same positions moved to other dates, with Holm's correction for every strategy tried on that market.
- **Selection bias:** deflated Sharpe ratio, discounting for every variant tried, failures included.
- **Uncertainty:** 95 % interval from a block bootstrap. Not computed with fewer than 10 round trips.
- **Look-ahead:** the run is repeated with the later prices changed; earlier decisions must not move.

## Verdict (`criteria-1`)

`PAPER_CANDIDATE` needs all of these; otherwise `REJECTED`:

1. no look-ahead and no missing candles
2. beats SOL and USDC in the whole window, out of sample, at double cost and in walk-forward
3. 70 % of its variants beat both too
4. overfitting probability of 0.2 or less
5. deflated Sharpe of 0.95 or more
6. corrected timing p-value of 0.05 or less
7. at least 20 round trips

A candidate is worth watching in paper trading. It never authorizes real money.

## Limits

- Fills happen at the close with fixed costs: no order book, delay or failed trades. Trading one hour later instead moves Donchian from +68 % to +74 % on the same signals, so the moment of execution matters.
- The first five versions were picked after seeing SOL up to 2026-12-14. Their out-of-sample stretch is not unseen data; only later candles are.
- Only closing prices of one asset at a time.

## First study: SOL, 2024-07-04 to 2026-12-14

SOL lost 56 %. 75 attempts and 10 hypotheses counted. Dataset `12cbe2a9…`. **All five rejected.**

| Strategy | Return | Last 40 % | Deflated Sharpe | Corrected p |
|---|---|---|---|---|
| `donchian@1` | +68.4 % | −2.4 % | 0.39 | 0.83 |
| `sma-vol-target@1` | −18.0 % | −18.1 % | 0.05 | 1 |
| `sma-rotation@1` | −33.7 % | +0.3 % | 0.06 | 1 |
| `ema-cross@1` | −34.7 % | −13.4 % | 0.05 | 1 |
| `rsi-reversion@1` | −57.0 % | −62.9 % | 0.02 | 1 |
