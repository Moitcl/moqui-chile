package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.sql.Timestamp

/**
 * Contract: caf-folio-rollup-owner-rebind
 *
 * A CAF (Código de Asignación de Folios) held by an ANCESTOR party (the tenant)
 * supplies folios to a PrtOrgRollup DESCENDANT (a sibling issuer) that shares the
 * ancestor's RUT. The descendant has NO PartyIdentification of its own — it inherits
 * the RUT through the rollup (mchile.GeneralServices.get#RutForParty walks the chain).
 *
 * Two services are the load-bearing halves of this contract:
 *
 *   mchile.sii.dte.DteFolioServices.get#Folio
 *     - Walks PrtOrgRollup (child -> parent) to resolve the CAF owner.
 *     - Returns the resolved owner in the out-param `cafOwnerPartyId`.
 *     - Consumes the lowest Ftd-NotIssued placeholder owned by the ancestor.
 *     - IFF (cafOwnerPartyId != requesting partyId) REBINDS that placeholder's
 *       issuerPartyId to the requesting descendant, so downstream issuance/status/
 *       delete lookups can find it. It leaves statusId == 'Ftd-NotIssued' (it does
 *       NOT issue the DTE).
 *
 *   mchile.sii.dte.DteGenerationServices.delete#Dte
 *     - REVERSES the rebind: restores issuerPartyId back to the CAF owner.
 *     - It matches the CAF whose [desde,hasta] range contains the FTD's
 *       fiscalTaxDocumentNumber AND whose `rut` equals the FTD's issuerPartyIdValue,
 *       then sets issuerPartyId back to that CAF's owner.
 *     - It enters the revert branch ONLY when the FTD's issuerPartyId currently has
 *       the OrgInternal PartyRole (otherwise the DTE is treated as third-party and
 *       deleted outright).
 *
 * The four invariants enforced here:
 *   1. resolvesRollupAncestorAsCafOwner  — get#Folio reports cafOwnerPartyId == ancestor
 *      and the consumed placeholder was seeded owned by the ancestor.
 *   2. rebindsPlaceholderIssuerToRequester — after get#Folio the placeholder's
 *      issuerPartyId == descendant (still Ftd-NotIssued).
 *   3. deleteDteRestoresCafOwner — delete#Dte on an issued+rebound placeholder restores
 *      issuerPartyId to the ancestor and statusId to Ftd-NotIssued.
 *   4. rebindRevertRoundTrip — full inverse: get#Folio rebinds to descendant, simulated
 *      issuance, delete#Dte reverts to ancestor; the folio is never left bound to a
 *      party that is neither the CAF owner (when NotIssued) nor the descendant
 *      (when Issued).
 *
 * NOTE ON SIMULATED ISSUANCE (invariants 3 & 4):
 *   delete#Dte does NOT require a fully generated DTE. It reads only statusId,
 *   issuerPartyId, issuerPartyIdValue, fiscalTaxDocumentNumber and
 *   fiscalTaxDocumentTypeEnumId off the FiscalTaxDocument (plus optional
 *   Invoice/Attributes/Content/ReferenciaDte/DteEnvio, none of which we create).
 *   So instead of generating a real DTE we set statusId manually to 'Ftd-Issued'
 *   (with sentRec/sentAuth kept OUT of the SII-accepted/sent sets) to exercise the
 *   revert branch. This keeps the test focused on the rebind/revert contract.
 *
 * CAF CREATION:
 *   The ancestor's CAF is created via DTE.TestCafHelper.ensureTestCaf, which goes
 *   through generate#TestCaf -> load#CafInternal. That path populates Caf.rut with
 *   the ancestor's RUT (get#RutForParty.rutSinFormato == the PartyIdentification
 *   idValue, i.e. "77777777-7") and creates Ftd-NotIssued placeholders owned by the
 *   ancestor with issuerPartyIdValue == that same RUT. A non-null Caf.rut is essential:
 *   delete#Dte matches the CAF for the revert by `rut == FTD.issuerPartyIdValue`.
 */
class CafFolioRollupOwnerRebindContractTests extends Specification {

    @Shared protected final static Logger logger = LoggerFactory.getLogger(CafFolioRollupOwnerRebindContractTests.class)
    @Shared ExecutionContext ec

    // Unique RUT for THIS class (distinct from DteFolioParentChildScopingTests' 70707070-6
    // AND from CafCryptoIdentityPayloadContractTests' 77777777-7 to avoid cross-class RUT reuse).
    // Body 78901234, weights 2,3,4,5,6,7,2,3 from rightmost digit:
    //   4*2 + 3*3 + 2*4 + 1*5 + 0*6 + 9*7 + 8*2 + 7*3 = 130; 130 mod 11 = 9; DV = 11-9 = 2.
    @Shared String testRut = "78901234-2"
    @Shared String ancestorPartyId = "TEST_CFR_ANCESTOR_${System.currentTimeMillis()}"
    @Shared String descendantPartyId = "TEST_CFR_DESCENDANT_${System.currentTimeMillis()}"
    @Shared String testFtdtEnum = "Ftdt-39" // Boleta Electrónica
    @Shared String cafId

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 77100, 100)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.Caf", 77200, 100)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.FiscalTaxDocument", 77300, 200)

        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
        try {
            // ANCESTOR (CAF holder) — RUT registered HERE only.
            ec.service.sync().name("create#mantle.party.Party")
                    .parameters([partyId: ancestorPartyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.PartyRole")
                    .parameters([partyId: ancestorPartyId, roleTypeId: "OrgInternal"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                    .parameters([partyId: ancestorPartyId, organizationName: "Ancestor Tenant Test CFR"]).call()
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                    .parameters([partyId: ancestorPartyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: testRut]).call()

            // DESCENDANT (issuer) — no RUT of its own; inherits via PrtOrgRollup → ancestor.
            ec.service.sync().name("create#mantle.party.Party")
                    .parameters([partyId: descendantPartyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.PartyRole")
                    .parameters([partyId: descendantPartyId, roleTypeId: "OrgInternal"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                    .parameters([partyId: descendantPartyId, organizationName: "Descendant Sibling Test CFR"]).call()

            // PrtOrgRollup: descendant (child) → ancestor (parent).
            // partyRelationshipId omitted on purpose: "<descendant>-<ancestor>" exceeds the 40-char
            // PK column, so let Moqui auto-sequence the id.
            ec.service.sync().name("create#mantle.party.PartyRelationship").parameters([
                    relationshipTypeEnumId: "PrtOrgRollup",
                    fromPartyId           : descendantPartyId, fromRoleTypeId: "OrgInternal",
                    toPartyId             : ancestorPartyId, toRoleTypeId: "OrgInternal",
                    fromDate              : new Timestamp(System.currentTimeMillis() - 86400000L)
            ]).call()

            if (ec.message.hasError()) {
                String err = ec.message.errorsString
                ec.message.clearErrors()
                ec.transaction.rollback("setup failed", null)
                throw new IllegalStateException("Test setup failed: ${err}")
            }
            ec.transaction.commit()
        } catch (Throwable t) {
            if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("setup exception", t)
            throw t
        }

        // CAF on ANCESTOR. ensureTestCaf -> generate#TestCaf -> load#CafInternal sets
        // Caf.rut = ancestor RUT and registers Ftd-NotIssued placeholders with
        // issuerPartyId = ancestorPartyId and issuerPartyIdValue = ancestor RUT.
        cafId = DTE.TestCafHelper.ensureTestCaf(ec, ancestorPartyId, testFtdtEnum, 20)
        assert cafId != null

        // Sanity: Caf.rut must be non-null and equal the ancestor RUT — delete#Dte's
        // revert matches the CAF by rut == FTD.issuerPartyIdValue. A null rut would
        // silently break invariants 3 & 4.
        EntityValue cafCheck = ec.entity.find("mchile.dte.Caf").condition("cafId", cafId).disableAuthz().one()
        assert cafCheck.rut == testRut
        assert cafCheck.issuerPartyId == ancestorPartyId
    }

    def cleanupSpec() {
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
        try {
            // FK-safe order: FiscalTaxDocument and Caf first (reference RUT/owner),
            // then the rollup relationship, then party-scoped child rows, then Party.
            ec.entity.find("mchile.dte.FiscalTaxDocument")
                    .condition("issuerPartyIdValue", testRut).deleteAll()
            ec.entity.find("mchile.dte.Caf")
                    .condition("rut", testRut).deleteAll()
            ec.entity.find("mantle.party.PartyRelationship")
                    .condition("fromPartyId", descendantPartyId).deleteAll()
            for (String pid : [descendantPartyId, ancestorPartyId]) {
                ec.entity.find("mantle.party.PartyIdentification").condition("partyId", pid).deleteAll()
                ec.entity.find("mantle.party.PartyRole").condition("partyId", pid).deleteAll()
                ec.entity.find("mantle.party.Organization").condition("partyId", pid).deleteAll()
                ec.entity.find("mantle.party.Party").condition("partyId", pid).deleteAll()
            }
            ec.transaction.commit()
        } catch (Throwable t) {
            if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("cleanup exception", t)
        }
        ec.entity.tempResetSequencedIdPrimary("mantle.party.Party")
        ec.entity.tempResetSequencedIdPrimary("mchile.dte.Caf")
        ec.entity.tempResetSequencedIdPrimary("mchile.dte.FiscalTaxDocument")
        ec.message.clearAll()
        ec.user.logoutUser()
    }

    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
        // Roll back per-test mutations (folio rebinds / simulated issuance) so each
        // method sees the ancestor-owned, NotIssued placeholders from setupSpec.
        if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("test cleanup", null)
        ec.message.clearAll()
    }

    /**
     * Helper: locate the FiscalTaxDocument placeholder for a folio within this CAF's
     * range. The placeholder is identified by the stable triple
     * (fiscalTaxDocumentTypeEnumId, issuerPartyIdValue == RUT, fiscalTaxDocumentNumber).
     * issuerPartyId is intentionally NOT used here because it is exactly the field that
     * get#Folio rebinds — using it would make the lookup ambiguous.
     */
    private EntityValue findPlaceholder(Integer folio) {
        return ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("fiscalTaxDocumentTypeEnumId", testFtdtEnum)
                .condition("issuerPartyIdValue", testRut)
                .condition("fiscalTaxDocumentNumber", folio)
                .disableAuthz().one()
    }

    def "resolvesRollupAncestorAsCafOwner"() {
        when: "the descendant requests a folio (its CAF lives on the ancestor)"
        Map result = ec.service.sync().name("mchile.sii.dte.DteFolioServices.get#Folio")
                .parameters([fiscalTaxDocumentTypeEnumId: testFtdtEnum, partyId: descendantPartyId]).call()

        then: "the service returns a folio via the parent-chain fallback"
        !ec.message.hasError()
        result?.folio != null
        Integer folio = result.folio as Integer
        folio > 0

        and: "get#Folio resolved the CAF owner as the ancestor (the rollup parent)"
        result.cafOwnerPartyId == ancestorPartyId

        and: "the consumed placeholder was SEEDED owned by the ancestor"
        // ensureTestCaf created all placeholders with issuerPartyId == ancestor; verify
        // the rest of the range (NotIssued, not the one we just consumed) is still
        // ancestor-owned, confirming the seed ownership the contract depends on.
        long ancestorOwnedNotIssued = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("fiscalTaxDocumentTypeEnumId", testFtdtEnum)
                .condition("issuerPartyIdValue", testRut)
                .condition("issuerPartyId", ancestorPartyId)
                .condition("statusId", "Ftd-NotIssued")
                .disableAuthz().count()
        ancestorOwnedNotIssued >= 1L
    }

    def "rebindsPlaceholderIssuerToRequester"() {
        given: "the descendant requests a folio"
        Map result = ec.service.sync().name("mchile.sii.dte.DteFolioServices.get#Folio")
                .parameters([fiscalTaxDocumentTypeEnumId: testFtdtEnum, partyId: descendantPartyId]).call()
        !ec.message.hasError()
        Integer folio = result.folio as Integer
        folio > 0

        when: "we re-read the placeholder for the returned folio"
        EntityValue ftd = findPlaceholder(folio)

        then: "its issuerPartyId was rebound from the ancestor (CAF owner) to the descendant"
        ftd != null
        ftd.issuerPartyId == descendantPartyId

        and: "it remains Ftd-NotIssued (get#Folio allocates but does not issue)"
        ftd.statusId == "Ftd-NotIssued"
    }

    def "deleteDteRestoresCafOwner"() {
        given: "a placeholder simulated into the post-issuance, rebound state"
        // Pick any folio in the CAF range that is still ancestor-owned + NotIssued.
        EntityValue ftd = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("fiscalTaxDocumentTypeEnumId", testFtdtEnum)
                .condition("issuerPartyIdValue", testRut)
                .condition("issuerPartyId", ancestorPartyId)
                .condition("statusId", "Ftd-NotIssued")
                .orderBy("fiscalTaxDocumentNumber")
                .disableAuthz().list().first()
        ftd != null
        String ftdId = ftd.fiscalTaxDocumentId

        // Simulate get#Folio's rebind (ancestor -> descendant) plus issuance.
        // delete#Dte only reads statusId/issuerPartyId/issuerPartyIdValue/number/type;
        // it does NOT need a real DTE (no Content/ReferenciaDte/DteEnvio created).
        ftd.statusId = "Ftd-Issued"
        ftd.issuerPartyId = descendantPartyId            // rebound to the descendant
        ftd.issuerPartyIdValue = testRut                 // shared RUT, normalized "<digits>-<dv>"
        ftd.sentRecStatusId = "Ftd-NotSentRec"           // NOT 'Ftd-SentRec'
        ftd.sentAuthStatusId = "Ftd-NotSentAuth"         // NOT in the SII-accepted/sent set
        ftd.update()

        when: "delete#Dte is invoked ('Eliminar DTE')"
        ec.service.sync().name("mchile.sii.dte.DteGenerationServices.delete#Dte")
                .parameters([fiscalTaxDocumentId: ftdId]).call()

        then: "the service does not error"
        !ec.message.hasError()

        and: "the placeholder is reverted: back to NotIssued AND restored to the CAF owner"
        EntityValue reverted = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("fiscalTaxDocumentId", ftdId).disableAuthz().one()
        reverted.statusId == "Ftd-NotIssued"
        reverted.issuerPartyId == ancestorPartyId
    }

    def "rebindRevertRoundTrip"() {
        given: "the descendant requests a folio (rebinds a placeholder ancestor -> descendant)"
        Map result = ec.service.sync().name("mchile.sii.dte.DteFolioServices.get#Folio")
                .parameters([fiscalTaxDocumentTypeEnumId: testFtdtEnum, partyId: descendantPartyId]).call()
        !ec.message.hasError()
        Integer folio = result.folio as Integer
        folio > 0

        and: "the placeholder is now bound to the descendant (NotIssued)"
        EntityValue afterFolio = findPlaceholder(folio)
        afterFolio.issuerPartyId == descendantPartyId
        afterFolio.statusId == "Ftd-NotIssued"

        when: "issuance is simulated on that SAME placeholder"
        // issuerPartyId is already == descendant from the rebind above.
        afterFolio.statusId = "Ftd-Issued"
        afterFolio.issuerPartyIdValue = testRut          // shared RUT used by the CAF-match in revert
        afterFolio.sentRecStatusId = "Ftd-NotSentRec"
        afterFolio.sentAuthStatusId = "Ftd-NotSentAuth"
        afterFolio.update()
        String ftdId = afterFolio.fiscalTaxDocumentId

        and: "delete#Dte reverses the round-trip"
        ec.service.sync().name("mchile.sii.dte.DteGenerationServices.delete#Dte")
                .parameters([fiscalTaxDocumentId: ftdId]).call()

        then: "no error"
        !ec.message.hasError()

        and: "the placeholder is restored to the CAF owner and NotIssued"
        EntityValue reverted = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("fiscalTaxDocumentId", ftdId).disableAuthz().one()
        reverted.issuerPartyId == ancestorPartyId
        reverted.statusId == "Ftd-NotIssued"

        and: "the folio is reachable again by get#Folio (re-rebound to the descendant)"
        // The end state (NotIssued + ancestor-owned) is exactly what makes it
        // reachable; a second get#Folio re-allocates and re-rebinds it.
        Map redo = ec.service.sync().name("mchile.sii.dte.DteFolioServices.get#Folio")
                .parameters([fiscalTaxDocumentTypeEnumId: testFtdtEnum, partyId: descendantPartyId]).call()
        !ec.message.hasError()
        redo.folio != null

        and: "the invariant holds: the folio is never bound to a party that is neither"
        and: "the CAF owner (while NotIssued) nor the descendant (once Issued/rebound)"
        EntityValue redoFtd = findPlaceholder(redo.folio as Integer)
        redoFtd.issuerPartyId in [ancestorPartyId, descendantPartyId]
    }
}
