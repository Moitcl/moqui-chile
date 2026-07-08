package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll

/* Data-contract test for `fiscal-tax-document-term-extension`.
   See runtime/component/MoquiChile/.agent-os/contracts/fiscal-tax-document-term-extension.yml

   Payload contract: DTE key/value extensions (exchange-rate, export, transport, customs/aduana,
   commercial) are carried as mantle.account.invoice.SettlementTerm rows linked to an Invoice via
   InvoiceTerm, then snapshotted onto a DTE as mchile.dte.FiscalTaxDocumentTerm
   (PK fiscalTaxDocumentId + settlementTermId). Each term's SettlementTerm.termTypeEnumId is a
   TermType-typed moqui.basic.Enumeration leaf whose enumCode is the SII field key, under a
   FiscalTaxDocumentTermTypeGroup-typed parent Enumeration whose enumCode is the SII group-map name.

   The enum hierarchy is seeded inline in entity/DteEntities.xml (seed-data block of the
   FiscalTaxDocumentTerm entity, lines 671-723). Writers (context): the MoquiChile override of
   create#EntireOrderPartInvoice (service/mchile/InvoiceServices.xml:53,57 writes SettlementTerm
   FtddttomTipoCambio + InvoiceTerm) and the snapshot at DteGenerationServices.xml:465-467
   (create#FiscalTaxDocumentTerm). Enforcement is TEST-ONLY: the grouping loop in
   generate#DteFromInvoice mutates ec.context and must stay inline, so there is no extracted finder.

   Covers the contract invariants:
   - termRowsResolveBothParents  -> every FiscalTaxDocumentTerm resolves a FiscalTaxDocument + SettlementTerm
   - termTypeIsLeafUnderGroup    -> each FiscalTaxDocumentTermTypeGroup's children are TermType leaves
   - enumCodeDrivesSiiMapKeys    -> leaf enumCode + group enumCode are the SII map keys

   Method 1 asserts invariant-1 over the EXISTING persisted FiscalTaxDocumentTerm rows only (no
   FiscalTaxDocument fixture is created — that entity's not-null create-only columns/EECAs cannot be
   satisfied from a minimal auto-service param map, and a failed create poisons the transaction).
   Zero rows is acceptable. Methods 2 and 3 are read-only structural assertions over seed enums.

   To run these tests make sure moqui, mantle and the DTE components are in place and run:
    "gradle cleanAll load runtime/component/MoquiChile:test"

   Mirrors the established pattern of contracts/FiscalTaxDocumentTypeSiiCodeContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared test user from moit-test data type)
   - disableAuthz() in setupSpec(); clearAll() in setup(); ec.destroy() in cleanupSpec() */

class FiscalTaxDocumentTermContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(FiscalTaxDocumentTermContractTests.class)
    @Shared ExecutionContext ec

    def setupSpec() {
        // init the framework, get the ec
        ec = Moqui.getExecutionContext()
        // Shared test user loaded by the moit-test data type (john.doe/EX_JOHN_DOE); jhp is a
        // dev-only account not present in the test DB. Authorization is disabled below.
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
    }

    @Unroll
    def "termRowsResolveBothParents"() {
        // Invariant-1 (every FiscalTaxDocumentTerm resolves a FiscalTaxDocument + SettlementTerm parent) is
        // asserted over the EXISTING persisted rows only. We deliberately do NOT create a FiscalTaxDocument
        // fixture: that entity has additional not-null create-only columns (e.g. issuerPartyIdTypeEnumId) and
        // EECAs that an auto-service create cannot satisfy from a minimal param map — a failed create marks the
        // transaction rollback-only and the subsequent entity-find then throws "transaction not in operable
        // status". Zero persisted rows is acceptable here (the structural invariants in methods 2 and 3 carry
        // the contract); the boleta/CRM suites create FiscalTaxDocumentTerm rows when they run alongside.

        given: "every already-persisted FiscalTaxDocumentTerm row"
        List existing = ec.entity.find("mchile.dte.FiscalTaxDocumentTerm").list()

        when: "each persisted row is resolved against both of its declared parents"
        List<String> persistedOrphans = []
        existing.each { term ->
            def parentFtd = ec.entity.find("mchile.dte.FiscalTaxDocument")
                    .condition("fiscalTaxDocumentId", term.fiscalTaxDocumentId).one()
            def parentSterm = ec.entity.find("mantle.account.invoice.SettlementTerm")
                    .condition("settlementTermId", term.settlementTermId).one()
            if (parentFtd == null || parentSterm == null) {
                persistedOrphans.add("${term.fiscalTaxDocumentId}/${term.settlementTermId}".toString())
            }
        }

        and: "the canonical read (FiscalTaxDocumentTermDetail view-entity) is queryable and exposes the SII keys"
        // inner-join view: a row surfaces only when SettlementTerm + leaf Enumeration + group Enumeration all
        // resolve, so every returned row proves both parents AND the leaf-under-group hierarchy in one read.
        List viewRows = ec.entity.find("mchile.dte.FiscalTaxDocumentTermDetail").disableAuthz().list()
        List<String> viewRowsMissingKeys = viewRows
                .findAll { !it.leafEnumCode || !it.groupEnumCode }
                .collect { "${it.fiscalTaxDocumentId}/${it.settlementTermId}".toString() }

        then: "no persisted FiscalTaxDocumentTerm is orphaned (both parents resolve, or there are no rows)"
        persistedOrphans.isEmpty()

        and: "every canonical-read row carries a non-null leaf (SII field) key and group (SII map) key"
        viewRowsMissingKeys.isEmpty()
    }

    @Unroll
    def "termTypeIsLeafUnderGroup"() {
        given: "every FiscalTaxDocumentTermTypeGroup-typed Enumeration"
        List groups = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumTypeId", "FiscalTaxDocumentTermTypeGroup").list()

        when: "the child Enumerations of each group are inspected"
        List<String> nonTermTypeChildren = []
        int groupsWithChildren = 0
        groups.each { group ->
            List children = ec.entity.find("moqui.basic.Enumeration")
                    .condition("parentEnumId", group.enumId).list()
            if (!children.isEmpty()) groupsWithChildren++
            children.each { child ->
                if (child.enumTypeId != "TermType") {
                    nonTermTypeChildren.add("${group.enumId} -> ${child.enumId}(${child.enumTypeId})".toString())
                }
            }
        }

        then: "there is at least one group with children and every group's children are TermType leaves"
        groups.size() > 0
        groupsWithChildren > 0
        nonTermTypeChildren.isEmpty()
    }

    @Unroll
    def "enumCodeDrivesSiiMapKeys"() {
        given: "the seeded group->leaf enumCode expectations (the stable SII map keys)"
        Map<String, List<String>> expected = [
                "totalesOtraMonedaMap"              : ["tipoCambio"],
                "guiaExportacionMap"                : ["codigoTraslado"],
                "transporteMap"                     : ["patente"],
                "aduanaMap"                         : ["codigoModalidadVenta"],
                "condicionesComercialesExportacionMap": ["formaPagoExportacion"]
        ]

        when: "the {groupEnumCode -> [leafEnumCodes]} map is built from Enumeration rows"
        List groups = ec.entity.find("moqui.basic.Enumeration")
                .condition("enumTypeId", "FiscalTaxDocumentTermTypeGroup").list()
        Map<String, List<String>> groupToLeafCodes = [:]
        groups.each { group ->
            if (!group.enumCode) return
            List leaves = ec.entity.find("moqui.basic.Enumeration")
                    .condition("parentEnumId", group.enumId)
                    .condition("enumTypeId", "TermType").list()
            groupToLeafCodes.put(group.enumCode, leaves.collect { it.enumCode })
        }

        then: "each expected group enumCode exists and contains its expected leaf enumCodes"
        expected.every { groupCode, leafCodes ->
            groupToLeafCodes.containsKey(groupCode) &&
                    leafCodes.every { leafCode -> groupToLeafCodes.get(groupCode).contains(leafCode) }
        }
    }
}
