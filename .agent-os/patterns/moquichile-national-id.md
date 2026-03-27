# Chilean National ID (RUT/RUN) Handling Patterns

## Overview

Chilean national identifiers (RUT for tax, RUN for personal) are stored in `mantle.party.PartyIdentification` under two types:

| Type | Purpose | Example |
|------|---------|---------|
| `PtidNationalTaxId` | RUT (tax identifier) | `76999111-5` |
| `PtidUniqueNationalId` | RUN (personal identifier) | `12345678-9` |

Both types store the same format: digits + hyphen + verification digit (e.g., `12345678-K`).

## Rule 1: Always Normalize Before Queries

User input may include dots (e.g., `12.345.678-9`) or lowercase `k`. Always normalize before using in entity queries:

```xml
<service-call name="mchile.GeneralServices.normalize#PartyIdentification"
        in-map="[idValue:userInput, partyIdTypeEnumId:'PtidUniqueNationalId']"
        out-map="normalized"/>
<!-- Use normalized.idValue for all subsequent operations -->
```

The `normalize#PartyIdentification` service:
- Strips dots and spaces
- Normalizes the verification digit `k`/`K` to uppercase `K`
- Validates format via `verify#Rut`
- Returns the clean value in `idValue`

**Never query `PartyIdentification.idValue` with raw user input.** The stored format has no dots and uses uppercase `K`.

## Rule 2: Always Check Both Types

When searching for RUT/RUN duplicates or existence, **always check both `PtidNationalTaxId` and `PtidUniqueNationalId`**:

```xml
<!-- WRONG: misses records stored under the other type -->
<entity-find entity-name="mantle.party.PartyIdentification" list="results">
    <econdition field-name="partyIdTypeEnumId" value="PtidUniqueNationalId"/>
    <econdition field-name="idValue" from="normalizedValue"/>
</entity-find>

<!-- CORRECT: checks both types -->
<entity-find entity-name="mantle.party.PartyIdentification" list="results">
    <econdition field-name="partyIdTypeEnumId" operator="in" value="PtidUniqueNationalId,PtidNationalTaxId"/>
    <econdition field-name="idValue" from="normalizedValue"/>
</entity-find>
```

**Why**: A party may have the same number stored under `PtidNationalTaxId` (as a vendor/organization) or `PtidUniqueNationalId` (as a person). The `check#Rut` EECA enforces uniqueness across both types. Pre-validation that only checks one type will miss collisions, allowing the EECA to catch them at create/update time with a technical English error and transaction rollback.

## Rule 3: Use `format#Rut` for Display

For user-facing display, format with dots:

```xml
<service-call name="mchile.GeneralServices.format#Rut" in-map="[rut:idValue]" out-map="formatted"/>
<!-- formatted.rut = "12.345.678-9" -->
```

## Available Services

| Service | Purpose |
|---------|---------|
| `mchile.GeneralServices.normalize#PartyIdentification` | Clean user input → storage format |
| `mchile.GeneralServices.verify#Rut` | Validate RUT format and check digit |
| `mchile.GeneralServices.format#Rut` | Storage format → display format (with dots) |
| `mchile.GeneralServices.check#Rut` | EECA-called uniqueness enforcement |

## See Also

- [check#Rut EECA Behavior](moquichile-rut-eeca.md) — Detailed EECA behavior and failure modes
- `MoquiChile/service/mchile/GeneralServices.xml` — Service definitions
- `MoquiChile/entity/MoquiChile.eecas.xml` — EECA definition
