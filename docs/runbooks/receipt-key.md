# Receipt signing key: persistence and rotation

Receipts are signed with an Ed25519 key that belongs to the service. It is not a wallet key and it moves no money.

| What | Where | Secret |
|---|---|---|
| Active key (`signing-key`) and its `key-id` | encrypted Secret in GitOps · plain `key-id` | yes · no |
| Salt of the commitments (`salt-secret`) | its own encrypted Secret, created once | yes |
| Public keys that signed before (`retired-keys`, `keyId:publicKeyHex`) | plain config in GitOps | no |

With `require-persistent=true` the service refuses to start without the key or the salt.

## Rotating

In the GitOps repository, `scripts/cryptobot-receipt-key.sh --rotate` does it in one change: a new key under a new id
replaces the encrypted one, and the public half of the old key is added to `retired-keys`. The private half of the old
key is dropped. It needs no private key to run. Merging that change deploys it; reverting it restores the old key.

Rules the service enforces at the start:
- a key id is never reused, and a key never has two ids;
- the newest stored receipt of each key is checked: `receipt_key_unknown` means a public key is missing from
  `retired-keys`; `receipt_key_mismatch` means an id names the wrong key.

A public key is **never** removed from `retired-keys`: its receipts would stop verifying.

The salt is not rotated. Changing it does not affect signatures, but commitments made with the old one could no longer
be re-opened.

## Verifying an old receipt

`POST /api/cryptobot/receipts/{hash}/verify` uses the key the receipt names and answers `keyStatus`: `ACTIVE`,
`RETIRED` or `UNKNOWN`. Offline, take the public key from `GET /api/cryptobot/receipts/signing-keys`.

## If a private key leaks

Rotate at once. A signature by the leaked key no longer proves when a receipt was made, and `created_at` does not
either. Trust the receipts whose Merkle root was anchored on devnet before the leak; the others are only as good as
the database.

## Known loss

Receipts signed with an ephemeral key before this change (key id `ephemeral`) have no public key left anywhere. Their
hash and lineage can still be checked; their signature cannot, and they answer `UNKNOWN`.
