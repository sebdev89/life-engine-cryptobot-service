-- V20 — CRYPTO-25: the arena. One virtual portfolio per strategy version and market, all started on the same daily candle
-- with the same capital. Simulated fills only: nothing here refers to a wallet, a proposal or an order. The paper window
-- of V16 is separate and untouched.
--
-- Append-only: a season's capital and criteria cannot change once it starts, and a decision cannot be rewritten. The
-- state of a portfolio is its last row, so a restart continues from what is stored.

CREATE TABLE arena_season (
    id              VARCHAR(32)    PRIMARY KEY,
    criteria        VARCHAR(32)    NOT NULL,
    capital_ars     NUMERIC(20, 2) NOT NULL,
    ars_per_usd     NUMERIC(20, 4) NOT NULL,
    fx_source       VARCHAR(64)    NOT NULL,
    initial_usd     NUMERIC(20, 6) NOT NULL,
    fee_bps         INTEGER        NOT NULL,
    slippage_bps    INTEGER        NOT NULL,
    first_bar       TIMESTAMPTZ    NOT NULL,
    created_at      TIMESTAMPTZ    NOT NULL,
    CONSTRAINT chk_arena_season_positive CHECK (capital_ars > 0 AND ars_per_usd > 0 AND initial_usd > 0)
);

CREATE TABLE arena_tick (
    season_id       VARCHAR(32)    NOT NULL REFERENCES arena_season (id),
    strategy_ref    VARCHAR(80)    NOT NULL,
    product         VARCHAR(32)    NOT NULL,
    bar_time        TIMESTAMPTZ    NOT NULL,
    seq             INTEGER        NOT NULL,
    params          VARCHAR(500)   NOT NULL,
    close           NUMERIC(20, 8) NOT NULL,
    signal_usd      NUMERIC(20, 6) NOT NULL,
    traded          BOOLEAN        NOT NULL,
    cost_usd        NUMERIC(20, 6) NOT NULL,
    units           NUMERIC(30, 9) NOT NULL,
    usdc            NUMERIC(20, 6) NOT NULL,
    equity_usd      NUMERIC(20, 6) NOT NULL,
    weight          NUMERIC(12, 10) NOT NULL,
    created_at      TIMESTAMPTZ    NOT NULL DEFAULT NOW(),
    PRIMARY KEY (season_id, strategy_ref, product, bar_time),
    UNIQUE (season_id, strategy_ref, product, seq),
    CONSTRAINT chk_arena_tick_holdings CHECK (units >= 0 AND usdc >= 0)
);

-- Pesos per dollar, the first reading of each UTC day. A day without one stays without one.
CREATE TABLE arena_fx (
    day             DATE           PRIMARY KEY,
    ars_per_usd     NUMERIC(20, 4) NOT NULL,
    source          VARCHAR(64)    NOT NULL,
    observed_at     TIMESTAMPTZ    NOT NULL
);

CREATE TRIGGER trg_arena_season_immutable BEFORE UPDATE OR DELETE ON arena_season
    FOR EACH ROW EXECUTE FUNCTION research_immutable();
CREATE TRIGGER trg_arena_tick_immutable BEFORE UPDATE OR DELETE ON arena_tick
    FOR EACH ROW EXECUTE FUNCTION research_immutable();
CREATE TRIGGER trg_arena_fx_immutable BEFORE UPDATE OR DELETE ON arena_fx
    FOR EACH ROW EXECUTE FUNCTION research_immutable();
