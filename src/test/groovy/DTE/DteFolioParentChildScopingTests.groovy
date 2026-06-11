package DTE

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Stepwise

import java.sql.Timestamp

/**
 * Tests for the parent-CAF / child-issuer scenario introduced by the Vitacura
 * multi-issuer split (V1_5_0-VitacuraSiblings-*):
 *
 *   - CAFs are registered to a tenant party (parent).
 *   - DTEs are issued under a sibling party (child of parent via PrtOrgRollup).
 *   - The siblings share a single RUT registered on the parent.
 *
 * Covered behaviors (all must hold for the topology to be usable):
 *   1. get#Folio walks the parent chain and returns a folio when the child has
 *      no CAFs but the parent does.
 *   2. The Ftd-NotIssued placeholder consumed at issuance is rebound to the
 *      descendant's issuerPartyId so downstream lookups (status updates, PDF
 *      regen, delete) can find it.
 *   3. delete#Dte ("Eliminar DTE") restores the placeholder's issuerPartyId
 *      back to the CAF owner (parent), so it can be reissued via the same
 *      parent-chain fallback.
 *   4. Regression: when placeholders live under the parent, get#Folio must
 *      NOT falsely deactivate the CAF (the bug observed 2026-06-09 where 3
 *      CAFs were marked "utilizado completo" in a single Boleta request).
 */
@Stepwise
class DteFolioParentChildScopingTests extends Specification {

    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteFolioParentChildScopingTests.class)
    @Shared ExecutionContext ec

    // Unique RUT to avoid collisions with other DTE test classes.
    // 70707070: weighted sum = 7*(3+5+7+3) = 126; 126 mod 11 = 5; DV = 11-5 = 6.
    @Shared String testRut = "70707070-6"
    @Shared String parentPartyId = "TEST_PCS_PARENT_${System.currentTimeMillis()}"
    @Shared String childPartyId = "TEST_PCS_CHILD_${System.currentTimeMillis()}"
    @Shared String testFtdtEnum = "Ftdt-39" // Boleta Electrónica
    @Shared String cafId
    @Shared Integer firstFolio
    @Shared Integer secondFolio

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 70100, 100)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.Caf", 70200, 100)
        ec.entity.tempSetSequencedIdPrimary("mchile.dte.FiscalTaxDocument", 70300, 200)

        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
        try {
            // Parent (CAF holder) — RUT registered HERE only.
            ec.service.sync().name("create#mantle.party.Party")
                    .parameters([partyId: parentPartyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.PartyRole")
                    .parameters([partyId: parentPartyId, roleTypeId: "OrgInternal"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                    .parameters([partyId: parentPartyId, organizationName: "Parent Tenant Test PCS"]).call()
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                    .parameters([partyId: parentPartyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: testRut]).call()

            // Child (issuer) — no RUT of its own; inherits via PrtOrgRollup → parent.
            ec.service.sync().name("create#mantle.party.Party")
                    .parameters([partyId: childPartyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
            ec.service.sync().name("create#mantle.party.PartyRole")
                    .parameters([partyId: childPartyId, roleTypeId: "OrgInternal"]).call()
            ec.service.sync().name("create#mantle.party.Organization")
                    .parameters([partyId: childPartyId, organizationName: "Child Sibling Test PCS"]).call()

            ec.service.sync().name("create#mantle.party.PartyRelationship").parameters([
                    partyRelationshipId   : "${childPartyId}-${parentPartyId}".toString(),
                    relationshipTypeEnumId: "PrtOrgRollup",
                    fromPartyId           : childPartyId, fromRoleTypeId: "OrgInternal",
                    toPartyId             : parentPartyId, toRoleTypeId: "OrgInternal",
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

        // CAF on PARENT. TestCafHelper picks a non-colliding desde and registers
        // Ftd-NotIssued placeholders with issuerPartyId = parentPartyId.
        cafId = TestCafHelper.ensureTestCaf(ec, parentPartyId, testFtdtEnum, 20)
        assert cafId != null
    }

    def cleanupSpec() {
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
        try {
            ec.entity.find("mchile.dte.FiscalTaxDocument")
                    .condition("issuerPartyIdValue", testRut).deleteAll()
            ec.entity.find("mchile.dte.Caf")
                    .condition("rut", testRut).deleteAll()
            ec.entity.find("mantle.party.PartyRelationship")
                    .condition("fromPartyId", childPartyId).deleteAll()
            for (String pid : [childPartyId, parentPartyId]) {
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

    def "Behavior 1+2: get#Folio walks parent chain and rebinds placeholder to descendant"() {
        when: "child requests a folio while CAFs and placeholders live under parent"
        Map result = ec.service.sync().name("mchile.sii.dte.DteFolioServices.get#Folio")
                .parameters([fiscalTaxDocumentTypeEnumId: testFtdtEnum, partyId: childPartyId]).call()

        then: "the service returns a folio (parent-chain fallback succeeded)"
        !ec.message.hasError()
        result?.folio != null
        result.cafFragment != null
        result.privateKey != null
        (firstFolio = result.folio as Integer) > 0

        when: "we re-read the consumed placeholder"
        EntityValue ftd = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("fiscalTaxDocumentTypeEnumId", testFtdtEnum)
                .condition("issuerPartyIdValue", testRut)
                .condition("fiscalTaxDocumentNumber", firstFolio)
                .disableAuthz().one()

        then: "its issuerPartyId was rebound from parent (CAF owner) to the requesting child"
        ftd != null
        ftd.issuerPartyId == childPartyId
        ftd.statusId == "Ftd-NotIssued"

        and: "the CAF row is still active (NOT falsely deactivated as 'utilizado completo')"
        EntityValue cafAfter = ec.entity.find("mchile.dte.Caf").condition("cafId", cafId).disableAuthz().one()
        cafAfter.activo == "true"
        cafAfter.issuerPartyId == parentPartyId
    }

    def "Behavior 3: subsequent get#Folio returns the NEXT available folio, not a duplicate"() {
        when: "child requests a second folio"
        Map result = ec.service.sync().name("mchile.sii.dte.DteFolioServices.get#Folio")
                .parameters([fiscalTaxDocumentTypeEnumId: testFtdtEnum, partyId: childPartyId]).call()

        then: "a different (next) folio is returned"
        !ec.message.hasError()
        (secondFolio = result.folio as Integer) > 0
        secondFolio != firstFolio

        and: "both placeholders are now bound to the child"
        long childCount = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("issuerPartyIdValue", testRut)
                .condition("issuerPartyId", childPartyId)
                .disableAuthz().count()
        childCount == 2L

        and: "the remaining placeholders still belong to the parent"
        long parentCount = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("issuerPartyIdValue", testRut)
                .condition("issuerPartyId", parentPartyId)
                .condition("statusId", "Ftd-NotIssued")
                .disableAuthz().count()
        parentCount >= 1L
    }

    def "Behavior 4: delete#Dte restores placeholder.issuerPartyId to CAF owner"() {
        given: "the first allocated placeholder is marked as if a DTE had been issued against it"
        ec.artifactExecution.disableAuthz()
        EntityValue ftd = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("fiscalTaxDocumentTypeEnumId", testFtdtEnum)
                .condition("issuerPartyIdValue", testRut)
                .condition("fiscalTaxDocumentNumber", firstFolio)
                .disableAuthz().one()
        ftd.statusId = "Ftd-Issued"
        ftd.sentAuthStatusId = "Ftd-NotSentAuth"
        ftd.sentRecStatusId = "Ftd-NotSentRec"
        ftd.update()
        String ftdId = ftd.fiscalTaxDocumentId

        when: "delete#Dte is invoked ('Eliminar DTE' button)"
        ec.service.sync().name("mchile.sii.dte.DteGenerationServices.delete#Dte")
                .parameters([fiscalTaxDocumentId: ftdId]).call()

        then: "the service does not error"
        !ec.message.hasError()

        and: "the placeholder is back to NotIssued AND issuerPartyId returned to the CAF owner"
        EntityValue reverted = ec.entity.find("mchile.dte.FiscalTaxDocument")
                .condition("fiscalTaxDocumentId", ftdId).disableAuthz().one()
        reverted.statusId == "Ftd-NotIssued"
        reverted.issuerPartyId == parentPartyId

        and: "a subsequent get#Folio can rediscover this folio via the parent chain"
        Map redo = ec.service.sync().name("mchile.sii.dte.DteFolioServices.get#Folio")
                .parameters([fiscalTaxDocumentTypeEnumId: testFtdtEnum, partyId: childPartyId]).call()
        !ec.message.hasError()
        redo.folio != null
    }

    def "Behavior 5 regression: CAF is not deactivated just because placeholders live under parent"() {
        // This is the bug observed on 2026-06-09 where get#Folio looked up
        // placeholders by cafEntry.issuerPartyId only — when migration -003
        // had over-rebound NotIssued placeholders to the descendant, the
        // parent-chain iteration found 0 matches and deactivated the CAF.
        // Here we verify the converse: with placeholders correctly under
        // parent, the CAF stays active across multiple folio requests.
        given:
        EntityValue cafBefore = ec.entity.find("mchile.dte.Caf").condition("cafId", cafId).disableAuthz().one()
        assert cafBefore.activo == "true"

        when: "we request several folios in sequence as the child"
        3.times {
            ec.service.sync().name("mchile.sii.dte.DteFolioServices.get#Folio")
                    .parameters([fiscalTaxDocumentTypeEnumId: testFtdtEnum, partyId: childPartyId]).call()
            if (ec.message.hasError()) {
                logger.warn("get#Folio errors: ${ec.message.errorsString}")
                ec.message.clearErrors()
            }
        }

        then: "the CAF is still active — it was NOT marked 'utilizado completo'"
        EntityValue cafAfter = ec.entity.find("mchile.dte.Caf").condition("cafId", cafId).disableAuthz().one()
        cafAfter.activo == "true"
    }
}
