# Data Contracts — MoquiChile

Registry of data contracts for this component. One line per contract.
See `standards/backend/data-contracts.md` for doctrine. Use `/contract-author` (draft → enforced),
`/contract-discover` (find more), `/contract-audit` (health).

MoquiChile is a **shared** component (`Moitcl/moqui-chile`), consumed by multiple projects (moit,
moit-dte, …). Contracts authored here are the single source of truth that travels to every consumer.

Enforcement: the `validateContracts` gradle gate is **not yet wired** for MoquiChile — run
`/contract-bootstrap` here to scaffold the gate before flipping any contract to `enforced`. Runtime
invariants live in `*ContractTests` Spock classes under `src/test/groovy/contracts/`.

Cross-component compliance (MoquiChile as a *consumer* of other components' contracts) is recorded in
`complies-with.yml`.

## Authored

| Contract | Kind | Status | Description |
|----------|------|--------|-------------|
| `dte-sii-event-eligibility` | domain-invariant | documented | Whether a received DTE may take an SII aceptación/reclamo event (doc-type 33/34/43 · not contado/gratuito · within 8-day plazo · not already actioned) and the receiver-response status it produces. Canonical read: `get#DteSiiEventEligibility`. Downstream: moit-dte `DteProcessing` must route through it. |
