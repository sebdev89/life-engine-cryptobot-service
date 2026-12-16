# Since submission

CryptoBot was submitted to Crypto World's Fair on **2026-10-06, 18:56 (UTC-3)**. This page lists what changed
afterwards, so that nobody mistakes it for hackathon work.

- **Submitted code:** service [`3afc25d`](https://github.com/sebdev89/life-engine-cryptobot-service/tree/3afc25d),
  UI [`e3c3f70`](https://github.com/sebdev89/life-engine-cryptobot-ui/tree/e3c3f70).
- **Everything after it:** [service](https://github.com/sebdev89/life-engine-cryptobot-service/compare/3afc25d...23b5456)
  (34 pull requests) · [UI](https://github.com/sebdev89/life-engine-cryptobot-ui/compare/e3c3f70...319edfe) (3 pull requests).

Merged means merged: none of the changes below is running in the public replay, which still shows the run recorded on 3–4 October
2026. No new ValueEvent has been anchored since.

| Date | What changed | Evidence |
|---|---|---|
| 2026-10-21 | **Evidence collector.** Builds a ValueEvent from measured delivery stages and the pull request, instead of stages declared by hand. Records nothing without a credential. | [#75](https://github.com/sebdev89/life-engine-cryptobot-service/pull/75) · [`f3c2791`](https://github.com/sebdev89/life-engine-cryptobot-service/commit/f3c2791) |
| 2026-10-22 | **The signer limits the total, not just each transaction.** A cap on lamports signed in any rolling 24 hours, kept in a ledger written to disk before signing continues. | [#79](https://github.com/sebdev89/life-engine-cryptobot-service/pull/79) · [#80](https://github.com/sebdev89/life-engine-cryptobot-service/pull/80) · [`7360e1c`](https://github.com/sebdev89/life-engine-cryptobot-service/commit/7360e1c) |
| 2026-10-22 | **The validator computes the hash from the transaction bytes**, and the signer refuses an attestation that does not say so. | [#83](https://github.com/sebdev89/life-engine-cryptobot-service/pull/83) · [#84](https://github.com/sebdev89/life-engine-cryptobot-service/pull/84) · [#85](https://github.com/sebdev89/life-engine-cryptobot-service/pull/85) · [`7a03e67`](https://github.com/sebdev89/life-engine-cryptobot-service/commit/7a03e67) |
| 2026-10-23 | **Finality per cluster.** Detects Alpenglow and picks the commitment level accordingly. | [#95](https://github.com/sebdev89/life-engine-cryptobot-service/pull/95) · [`fc67f41`](https://github.com/sebdev89/life-engine-cryptobot-service/commit/fc67f41) |
| 2026-10-24 | **CryptoBot's own permissions**: viewer, operator and admin, separate from the platform's roles. The old roles are still accepted during the transition. | [#97](https://github.com/sebdev89/life-engine-cryptobot-service/pull/97) · [`8af0831`](https://github.com/sebdev89/life-engine-cryptobot-service/commit/8af0831) |

The rest is CI, documentation, operator screens, and two experiments outside Proof of Value: backtesting with paper trading, and
swaps that need a human approval. Swaps are disabled by default, and mainnet stays closed by default.

## Next: work we did not write

Every ValueEvent so far records our own work. Next we want one for a pull request in someone else's repository, accepted by
someone other than its author. [`scripts/pov/pov-github-pr.py`](../scripts/pov/pov-github-pr.py) is a read-only prototype of that check:
it reads a public pull request and says whether the evidence supports a ValueEvent. It does not record, sign or pay.
