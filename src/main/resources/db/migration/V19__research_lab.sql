-- V19 — CRYPTO-24: the research laboratory. Every experiment is kept, the losing ones too, with the exact data it read:
-- what makes a result reproducible and the number of attempts countable. Simulation only: nothing here refers to a
-- wallet, a proposal or an order, and no execution table refers to this.
--
-- Append-only. A strategy version cannot change its parameters, and a stored result cannot be edited or deleted.

CREATE TABLE research_dataset (
    hash                CHAR(64)     PRIMARY KEY,
    source              VARCHAR(64)  NOT NULL,
    product             VARCHAR(32)  NOT NULL,
    granularity_seconds INTEGER      NOT NULL,
    first_bar           TIMESTAMPTZ  NOT NULL,
    last_bar            TIMESTAMPTZ  NOT NULL,
    bars                INTEGER      NOT NULL,
    closes              TEXT         NOT NULL,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

CREATE TABLE research_strategy (
    ref                 VARCHAR(80)  PRIMARY KEY,
    params              VARCHAR(500) NOT NULL,
    hypothesis          VARCHAR(500) NOT NULL,
    variants            INTEGER      NOT NULL,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

-- id = SHA-256 of the inputs: the same experiment is one row however many times it runs.
CREATE TABLE research_experiment (
    id                  CHAR(64)     PRIMARY KEY,
    dataset_hash        CHAR(64)     NOT NULL REFERENCES research_dataset (hash),
    strategy_ref        VARCHAR(80)  NOT NULL REFERENCES research_strategy (ref),
    traded_from         TIMESTAMPTZ  NOT NULL,
    fee_bps             INTEGER      NOT NULL,
    slippage_bps        INTEGER      NOT NULL,
    engine              VARCHAR(32)  NOT NULL,
    seed                BIGINT       NOT NULL,
    result              TEXT         NOT NULL,
    result_hash         CHAR(64)     NOT NULL,
    created_at          TIMESTAMPTZ  NOT NULL DEFAULT NOW()
);

-- A study judges several experiments together, discounting for everything tried on that market until then.
CREATE TABLE research_study (
    id                  UUID         PRIMARY KEY,
    experiment_ids      TEXT         NOT NULL,
    criteria            VARCHAR(32)  NOT NULL,
    trials              INTEGER      NOT NULL,
    hypotheses          INTEGER      NOT NULL,
    verdicts            TEXT         NOT NULL,
    created_at          TIMESTAMPTZ  NOT NULL
);

CREATE FUNCTION research_immutable() RETURNS trigger AS $$
BEGIN
    RAISE EXCEPTION '% is append-only (% refused)', TG_TABLE_NAME, TG_OP;
END;
$$ LANGUAGE plpgsql;

CREATE TRIGGER trg_research_dataset_immutable BEFORE UPDATE OR DELETE ON research_dataset
    FOR EACH ROW EXECUTE FUNCTION research_immutable();
CREATE TRIGGER trg_research_strategy_immutable BEFORE UPDATE OR DELETE ON research_strategy
    FOR EACH ROW EXECUTE FUNCTION research_immutable();
CREATE TRIGGER trg_research_experiment_immutable BEFORE UPDATE OR DELETE ON research_experiment
    FOR EACH ROW EXECUTE FUNCTION research_immutable();
CREATE TRIGGER trg_research_study_immutable BEFORE UPDATE OR DELETE ON research_study
    FOR EACH ROW EXECUTE FUNCTION research_immutable();
