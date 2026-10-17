package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.sql.Timestamp

/* Data-contract test for `ftd-modification-status`.
   See runtime/component/MoquiChile/.agent-os/contracts/ftd-modification-status.yml

   Contract: the cumulative NC/ND modified state of a referenced DTE, carried on
   mchile.dte.FiscalTaxDocumentAttributes.modificationStatusId (StatusType
   FiscalTaxDocumentModificationStatus: FtdmsUnmodified / FtdmsModified / FtdmsRevoked,
   seeded in entity/DteEntities.xml:656-661) plus the signed aggregate modificationAmount.

   - Sole writer: mchile.sii.dte.DteModificationRegistrationServices.process#ModificationReferencesForDte
     (DteModificationRegistrationServices.xml:100, reached via check#DteModificationReferences:166).
   - Canonical read: mchile.sii.dte.DteInfoServices.get#FiscalTaxDocumentModificationState
     (DteInfoServices.xml:154-175): in fiscalTaxDocumentId; out modificationStatusId,
     modificationAmount, isModified (Boolean), isRevoked (Boolean).
   - Anulación guard: mchile.sii.dte.DteGenerationServices.cancel#Dte (guard at
     DteGenerationServices.xml:1707-1711) routes through that finder and rejects cancellation
     when isRevoked ("El DTE ya ha sido anulado previamente") or modificationStatusId=='FtdmsModified'
     ("El DTE ya ha sido modificado y no puede ser anulado directamente").

   Covers the contract invariants:
   - modification-status-defined   -> allWrittenStatusesAreDefined
   - modification-amount-consistent -> statusMatchesAggregateAmount
   - revoked-is-terminal           -> revokedOrModifiedDteCannotBeAnulled
   - reference-target-type-match   -> referenceTargetTypeMustMatch

   This class MUTATES (creates FiscalTaxDocument / FiscalTaxDocumentAttributes / ReferenciaDte /
   Invoice rows), so it uses a per-test transaction: setup() begins, cleanup() rolls back
   (rollback takes String, Throwable). Fixture ids are prefixed TEST-FTDMS- to avoid collisions;
   the issuer/receiver RUTs (63456789-5 / 63456790-9) are fresh valid mod-11 RUTs distinct from
   the cascade tests' 76514104-4 / 66666666-6.

   Mirrors DteModificationCascadeTests (createTestDte / createDteReference /
   callProcessModificationReferences helpers) and contracts/FtdSiiActionDeadlineContractTests
   (package contracts; login "john.doe"/"moqui"; disableAuthz(); clearAll() in setup()). */

class FtdModificationStatusContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(FtdModificationStatusContractTests.class)
    @Shared ExecutionContext ec

    static final String STATUS_TYPE = "FiscalTaxDocumentModificationStatus"
    static final String WRITER = "mchile.sii.dte.DteModificationRegistrationServices.process#ModificationReferencesForDte"
    static final String FINDER = "mchile.sii.dte.DteInfoServices.get#FiscalTaxDocumentModificationState"
    static final String CANCEL = "mchile.sii.dte.DteGenerationServices.cancel#Dte"

    // Fresh valid mod-11 RUTs, distinct from other test classes
    static final String ISSUER_RUT = "63456789-5"
    static final String RECEIVER_RUT = "63456790-9"

    @Shared String issuerPartyId
    @Shared String receiverPartyId

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()

        // Parties are created once for the whole spec. Each service call auto-commits (no enclosing
        // per-test transaction here), so the parties survive the per-test rollback in cleanup().
        // They are removed again in cleanupSpec(). Mirrors DteModificationCascadeTests.initializeTestData().
        issuerPartyId = createParty("Test FTDMS Issuer", ISSUER_RUT)
        receiverPartyId = createParty("Test FTDMS Receiver", RECEIVER_RUT)
    }

    def cleanupSpec() {
        cleanupParties()
        ec.destroy()
    }

    private void cleanupParties() {
        ec.artifactExecution.disableAuthz()
        [issuerPartyId, receiverPartyId].each { partyId ->
            if (!partyId) return
            try {
                ec.entity.find("mantle.party.PartyIdentification").condition("partyId", partyId)
                    .disableAuthz().deleteAll()
                ec.entity.find("mantle.party.Organization").condition("partyId", partyId)
                    .disableAuthz().deleteAll()
                ec.entity.find("mantle.party.Party").condition("partyId", partyId)
                    .disableAuthz().deleteAll()
            } catch (Exception e) {
                logger.warn("Cleanup warning for party ${partyId}: ${e.message}")
            }
        }
    }

    def setup() {
        ec.message.clearAll()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.transaction.rollback("test cleanup", null)
    }

    // ---- fixture helpers (mirror DteModificationCascadeTests) ----

    private String createParty(String name, String rut) {
        String partyId = ec.service.sync().name("create#mantle.party.Party")
            .parameters([partyTypeEnumId: "PtyOrganization", disabled: "N"])
            .disableAuthz().call()?.partyId
        ec.service.sync().name("create#mantle.party.Organization")
            .parameters([partyId: partyId, organizationName: name]).disableAuthz().call()
        ec.service.sync().name("create#mantle.party.PartyIdentification")
            .parameters([partyId: partyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: rut])
            .disableAuthz().call()
        return partyId
    }

    /** Create a FiscalTaxDocument + FiscalTaxDocumentAttributes for a referenced DTE. */
    private String createTestDte(String dteType, Integer folio, BigDecimal amount) {
        def dteResult = ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
            .parameters([
                issuerPartyId: issuerPartyId,
                issuerPartyIdValue: ISSUER_RUT,
                issuerPartyIdTypeEnumId: "PtidNationalTaxId",
                fiscalTaxDocumentTypeEnumId: dteType,
                fiscalTaxDocumentNumber: folio,
                receiverPartyId: receiverPartyId,
                receiverPartyIdValue: RECEIVER_RUT,
                receiverPartyIdTypeEnumId: "PtidNationalTaxId",
                statusId: "Ftd-Issued",
                date: new Timestamp(System.currentTimeMillis())
            ]).disableAuthz().call()
        String fiscalTaxDocumentId = dteResult?.fiscalTaxDocumentId
        assert fiscalTaxDocumentId != null

        ec.service.sync().name("create#mchile.dte.FiscalTaxDocumentAttributes")
            .parameters([
                fiscalTaxDocumentId: fiscalTaxDocumentId,
                amount: amount,
                modificationStatusId: "FtdmsUnmodified",
                modificationAmount: 0.0
            ]).disableAuthz().call()
        return fiscalTaxDocumentId
    }

    /** Create an NC/ND reference from fromDteId pointing at a referenced DTE (toType/toFolio). */
    private void createDteReference(String fromDteId, String toType, Integer toFolio) {
        ec.service.sync().name("create#mchile.dte.ReferenciaDte")
            .parameters([
                fiscalTaxDocumentId: fromDteId,
                referenciaTypeEnumId: "RefDteTypeFiscalTaxDocument",
                fiscalTaxDocumentTypeEnumId: toType,
                rutEmisorFolio: ISSUER_RUT,
                folio: toFolio.toString(),
                codigoReferenciaEnumId: "MCHRefDteCodeCorrigeMonto"
            ]).disableAuthz().call()
    }

    /** Create an NC/ND reference declaring a target type (may differ from the referenced DTE's actual type). */
    private void createDteReferenceWithDeclaredType(String fromDteId, String declaredTargetType, Integer toFolio) {
        ec.service.sync().name("create#mchile.dte.ReferenciaDte")
            .parameters([
                fiscalTaxDocumentId: fromDteId,
                referenciaTypeEnumId: "RefDteTypeFiscalTaxDocument",
                fiscalTaxDocumentTypeEnumId: declaredTargetType,
                rutEmisorFolio: ISSUER_RUT,
                folio: toFolio.toString(),
                codigoReferenciaEnumId: "MCHRefDteCodeCorrigeMonto"
            ]).disableAuthz().call()
    }

    /** Drive the canonical writer for the referencing (NC) document. */
    private void callProcessModificationReferences(String fiscalTaxDocumentId) {
        ec.service.sync().name(WRITER)
            .parameters([fiscalTaxDocumentId: fiscalTaxDocumentId]).call()
    }

    private Map getModState(String fiscalTaxDocumentId) {
        return ec.service.sync().name(FINDER)
            .parameters([fiscalTaxDocumentId: fiscalTaxDocumentId]).call()
    }

    /** Force a FiscalTaxDocumentAttributes row into a given modification status directly (no writer). */
    private void setModificationStatus(String fiscalTaxDocumentId, String statusId, BigDecimal modAmount) {
        ec.service.sync().name("update#mchile.dte.FiscalTaxDocumentAttributes")
            .parameters([fiscalTaxDocumentId: fiscalTaxDocumentId,
                         modificationStatusId: statusId, modificationAmount: modAmount])
            .disableAuthz().call()
    }

    /** Build a minimal issued+accepted DTE with an associated Invoice so cancel#Dte reaches its guard. */
    private String createCancellableDte(Integer folio, String modStatusId, BigDecimal modAmount) {
        // Minimal Invoice so the pre-guard checks (invoiceId present + Invoice exists) pass.
        String invoiceId = ec.service.sync().name("create#mantle.account.invoice.Invoice")
            .parameters([
                invoiceTypeEnumId: "InvoiceSales",
                fromPartyId: issuerPartyId,
                toPartyId: receiverPartyId,
                statusId: "InvoiceFinalized",
                currencyUomId: "CLP",
                invoiceDate: new Timestamp(System.currentTimeMillis())
            ]).disableAuthz().call()?.invoiceId
        assert invoiceId != null

        def dteResult = ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
            .parameters([
                issuerPartyId: issuerPartyId,
                issuerPartyIdValue: ISSUER_RUT,
                issuerPartyIdTypeEnumId: "PtidNationalTaxId",
                fiscalTaxDocumentTypeEnumId: "Ftdt-33",
                fiscalTaxDocumentNumber: folio,
                receiverPartyId: receiverPartyId,
                receiverPartyIdValue: RECEIVER_RUT,
                receiverPartyIdTypeEnumId: "PtidNationalTaxId",
                statusId: "Ftd-Issued",
                sentAuthStatusId: "Ftd-SentAuthAccepted",
                invoiceId: invoiceId,
                date: new Timestamp(System.currentTimeMillis())
            ]).disableAuthz().call()
        String fiscalTaxDocumentId = dteResult?.fiscalTaxDocumentId
        assert fiscalTaxDocumentId != null

        ec.service.sync().name("create#mchile.dte.FiscalTaxDocumentAttributes")
            .parameters([
                fiscalTaxDocumentId: fiscalTaxDocumentId,
                amount: 100000.0,
                modificationStatusId: modStatusId,
                modificationAmount: modAmount
            ]).disableAuthz().call()
        return fiscalTaxDocumentId
    }

    // ---- invariant: modification-status-defined ----

    def "allWrittenStatusesAreDefined"() {
        expect: "each Ftdms* value is a defined StatusItem of the FiscalTaxDocumentModificationStatus type"
        EntityValue si = ec.entity.find("moqui.basic.StatusItem")
            .condition("statusTypeId", STATUS_TYPE)
            .condition("statusId", statusId)
            .one()
        si != null
        si.statusTypeId == STATUS_TYPE

        where:
        statusId << ["FtdmsUnmodified", "FtdmsModified", "FtdmsRevoked"]
    }

    // ---- invariant: modification-amount-consistent ----

    def "statusMatchesAggregateAmount"() {
        given: "an Invoice (Ftdt-33) of 100000 with no modifications"
        String invoiceDteId = createTestDte("Ftdt-33", 41001, 100000.0)

        and: "an NC (Ftdt-61) of 50000 referencing it (partial -> net 50000 > 0)"
        String ncDteId = createTestDte("Ftdt-61", 42001, 50000.0)
        createDteReference(ncDteId, "Ftdt-33", 41001)

        when: "the canonical writer processes the NC's references"
        callProcessModificationReferences(ncDteId)

        then: "the canonical read agrees: aggregate net > 0 => FtdmsModified (isModified, not isRevoked)"
        def modAfterPartial = getModState(invoiceDteId)
        modAfterPartial.modificationStatusId == "FtdmsModified"
        modAfterPartial.isModified == true
        modAfterPartial.isRevoked == false

        when: "a second NC fully revokes the remaining balance (net <= 0)"
        String ncFullId = createTestDte("Ftdt-61", 42002, 50000.0)
        createDteReference(ncFullId, "Ftdt-33", 41001)
        callProcessModificationReferences(ncFullId)

        then: "the canonical read agrees: aggregate net <= 0 => FtdmsRevoked (isRevoked)"
        def modAfterFull = getModState(invoiceDteId)
        modAfterFull.modificationStatusId == "FtdmsRevoked"
        modAfterFull.isModified == true
        modAfterFull.isRevoked == true
    }

    // ---- invariant: reference-target-type-match ----

    def "referenceTargetTypeMustMatch"() {
        given: "an Invoice (Ftdt-33) of 100000 fully revoked by an NC referencing it"
        String invoiceDteId = createTestDte("Ftdt-33", 44001, 100000.0)
        String ncDteId = createTestDte("Ftdt-61", 45001, 100000.0)
        createDteReference(ncDteId, "Ftdt-33", 44001)
        callProcessModificationReferences(ncDteId)

        expect:
        getModState(invoiceDteId).modificationStatusId == "FtdmsRevoked"

        when: "an unrelated ND shares the same folio but declares a different target type"
        String ndOtherDteId = createTestDte("Ftdt-56", 46001, 50000.0)
        createDteReferenceWithDeclaredType(ndOtherDteId, "Ftdt-39", 44001)
        callProcessModificationReferences(invoiceDteId)

        then: "the Invoice's state is unaffected by the mismatched-type reference"
        getModState(invoiceDteId).modificationStatusId == "FtdmsRevoked"
    }

    // ---- invariant: revoked-is-terminal ----

    @spock.lang.Unroll
    def "revokedOrModifiedDteCannotBeAnulled"() {
        // Each iteration runs in its own per-test transaction (setup/cleanup), so the
        // rollback-only marking caused by the guard's return error="true" does not leak
        // between the revoked and modified cases.
        given: "an issued+accepted DTE already in the given terminal/modified state"
        String dteId = createCancellableDte(folio, modStatusId, modAmount)

        and: "the canonical read reports the state the guard relies on"
        def modState = getModState(dteId)
        assert modState.modificationStatusId == modStatusId

        when: "cancel#Dte is invoked end-to-end"
        ec.message.clearAll()
        ec.service.sync().name(CANCEL).parameters([fiscalTaxDocumentId: dteId]).call()

        then: "the guard rejects it with the expected Spanish message"
        ec.message.hasError()
        ec.message.getErrorsString().contains(expectedMessage)

        where:
        modStatusId    | modAmount  | folio || expectedMessage
        "FtdmsRevoked" | -100000.0  | 43001 || "ya ha sido anulado previamente"
        "FtdmsModified"| -50000.0   | 43002 || "ya ha sido modificado"
    }
}
