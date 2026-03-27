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

## See Also

- `MoquiChile/service/mchile/GeneralServices.xml` — `check#Rut`, `normalize#PartyIdentification`, `verify#Rut`
- `MoquiChile/entity/MoquiChile.eecas.xml` — EECA definition
