# check#Rut EECA Behavior

## Overview

The `check#Rut` EECA (defined in `MoquiChile/entity/MoquiChile.eecas.xml`) runs on every `PartyIdentification` create and update. It enforces RUT uniqueness within the organization hierarchy.

## Critical Detail: Dual Type Check

The EECA checks for duplicates across **both** identification types:

- `PtidUniqueNationalId` (RUN — personal ID)
- `PtidNationalTaxId` (RUT — tax ID)

```xml
<econdition field-name="partyIdTypeEnumId" operator="in" value="PtidUniqueNationalId,PtidNationalTaxId"/>
```

**Any pre-validation that checks for RUT/RUN duplicates MUST also check both types**, or the EECA will catch the collision at create/update time, marking the transaction rollback-only with a technical English error message.

## Scope

The EECA scopes the uniqueness check to the organization hierarchy (parent + child orgs via `expand#ParentOrganizationList` and `expand#ChildOrganizationList`).

## Config toggle (inverted default — read it carefully)

Enforcement is gated on the property `moquichile.rut.allowDuplicatesForSameOwner`, and the check reads
**inverted**: `check#Rut` enforces uniqueness **only when the value equals the string `'false'`**; any
other value (including unset) **skips** the check and allows duplicates:

```xml
<if condition="org.moqui.util.SystemBinding.getPropOrEnv('moquichile.rut.allowDuplicatesForSameOwner') != 'false'">
    <return/>   <!-- not 'false' -> allow duplicates, skip the guard -->
</if>
```

The two components ship **opposite** defaults via `default-property` in their `MoquiConf.xml`:

| Component | Default | Effect |
|-----------|---------|--------|
| `moit-dte` | `false` | uniqueness **enforced** (guard on) |
| `MoquiChile` | `true` | duplicates **allowed** (guard off) |

So the effective value depends on which components a running instance loads (a moit-dte instance
enforces; a bare MoquiChile instance does not). Do not assume the guard is active — derive it from the
instance's effective property, not from the code.

## Failure Mode

When the EECA detects a duplicate:
1. Calls `return error="true"` with message `"Duplicated Rut X for Y, owner Z, existing: W, owner V"`
2. Marks the transaction rollback-only
3. `ec.service.sync().call()` returns `null` for the calling service
4. Any subsequent operations in the same transaction fail with `"Cannot enlist: no transaction manager or transaction not active"`

## Pattern: Pre-validation

To provide user-friendly error messages, always pre-validate before creating/updating `PartyIdentification`:

```xml
<entity-find entity-name="mantle.party.PartyIdentification" list="duplicateList">
    <econdition field-name="partyIdTypeEnumId" operator="in" value="PtidUniqueNationalId,PtidNationalTaxId"/>
    <econdition field-name="idValue" from="normalizedIdValue"/>
    <econdition field-name="partyId" operator="not-equals" from="targetPartyId"/>
</entity-find>
```

## Read-side counterpart: reads must tolerate duplicates

The `check#Rut` EECA is a **write-side** guard only. Because (a) an instance may run with the guard off
(config toggle above), and (b) EECA-bypassing paths create duplicates anyway — a data load, a
`disableEntityEca()` write, or a direct entity insert — the **same RUT can legitimately exist on more
than one party** in a given owner scope. Any read that resolves a party by RUT must therefore NOT assume
uniqueness.

The canonical RUT→party resolver `mchile.GeneralServices.get#PartyIdByRut` handles this: when the
same-RUT candidates form a `PrtOrgRollup` hierarchy, it resolves **deterministically to the top ancestor**
(the tenant that owns the RUT identity) *before* raising the duplicate error — a unique common ancestor is
not genuine ambiguity, so this runs regardless of `failOnDuplicate`. Genuine ambiguity (same RUT on two
parties with **no** common ancestor between them, e.g. two siblings) still fails. This is what keeps a
stray same-RUT sibling `PartyIdentification` from breaking DTE issuer resolution (`loadDteFromDom` calls
the resolver with the default `failOnDuplicate=true`).

Rule of thumb: the write guard **reduces** duplicates; it does not **guarantee** their absence. Treat
uniqueness as a soft invariant on reads and disambiguate by rollup ancestry, not by assuming one row.

## See Also

- `MoquiChile/service/mchile/GeneralServices.xml` — `check#Rut`, `normalize#PartyIdentification`, `verify#Rut`, `get#PartyIdByRut` (read-side hierarchy disambiguation)
- `MoquiChile/entity/MoquiChile.eecas.xml` — EECA definition
- `MoquiChile/src/test/groovy/contracts/PartyIdByRutHierarchyResolutionTests.groovy` — read-side resolution test (shared-RUT hierarchy → top ancestor; no-common-ancestor → still fails)
- `MoquiChile/.agent-os/contracts/national-tax-identifier-lookup.yml` — RUT lookup contract (ownerPartyId scoping)
