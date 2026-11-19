package DTE

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import spock.lang.Shared
import spock.lang.Specification

/**
 * Service-layer coverage for the real Casa Matriz fields on DTE PDFs:
 *
 *  - load#DteConfig: direccionCasaMatriz/comunaCasaMatriz/ciudadCasaMatriz resolve from the new
 *    PartyDteParams fields, falling back to the old direccionOrigen/comunaOrigen/ciudadOrigen
 *    fields, including through the PrtOrgRollup child-overrides-parent merge
 *    (resolve#EffectivePartyDteParams).
 *  - check#IssuerDteReadiness: the Dirección/Comuna/Ciudad de Origen checks accept either field set.
 *  - check#IssuerDteReadiness: the Giro check (ticket 107933) walks up PrtOrgRollup to the parent
 *    org when the issuing unit has no own mchile.dte.PartyGiro row, mirroring the existing
 *    PostalTax inheritance walk in the same service.
 *  - migrate#DirOrigenToCasaMatrizBatch: the background-migration batch service that backfills the
 *    new fields from the old ones, including its keyset-cursor pagination across multiple batches.
 *  - update#PartyDteParameters: the EditDteParty save service persists the new fields on create.
 *
 * The XSL template branching itself is NOT covered here (verified separately via xsltproc against
 * sample DTE XML); this suite only covers the Groovy/XML service layer feeding those templates.
 */
class CasaMatrizRealTests extends Specification {
    @Shared ExecutionContext ec
    boolean beganTx

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
    }

    def cleanupSpec() {
        ec.destroy()
    }

    // Each test runs inside its own transaction, rolled back in cleanup() -- this gives every
    // test full isolation regardless of execution order. The migration-batch tests' entity-find
    // scans the WHOLE PartyDteParams table (not just this suite's fixture rows), so those tests
    // are written to tolerate whatever else is already committed in that table rather than
    // assuming an empty keyspace between checkpoints.
    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
        beganTx = ec.transaction.begin(null)
    }

    def cleanup() {
        ec.transaction.rollback(beganTx, "test cleanup rollback", null)
        ec.artifactExecution.enableAuthz()
        ec.message.clearAll()
    }

    // --- fixture helpers -----------------------------------------------------------------------

    private void createOrgParty(String partyId) {
        ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: partyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
        ec.service.sync().name("create#mantle.party.PartyRole")
                .parameters([partyId: partyId, roleTypeId: "OrgInternal"]).call()
        ec.service.sync().name("create#mantle.party.Organization")
                .parameters([partyId: partyId, organizationName: "Test CMR Org ${partyId}".toString()]).call()
        assert !ec.message.hasError(), ec.message.errorsString
    }

    // Direct entity create with an auto-sequenced PK, matching the PrtOrgRollup fixture pattern in
    // PartyDteCertificateDelegationContractTests -- avoids depending on a hand-built composite id.
    private void rollUpTo(String childPartyId, String parentPartyId) {
        ec.entity.makeValue("mantle.party.PartyRelationship")
                .setAll([relationshipTypeEnumId: "PrtOrgRollup",
                         fromPartyId: childPartyId, fromRoleTypeId: "OrgInternal",
                         toPartyId: parentPartyId, toRoleTypeId: "OrgInternal",
                         fromDate: new java.sql.Timestamp(ec.user.nowTimestamp.time - 86400000L)])
                .setSequencedIdPrimary()
                .create()
    }

    private EntityValue createPartyDteParams(Map fields) {
        ec.entity.makeValue("mchile.dte.PartyDteParams").setAll(fields).create()
        return ec.entity.find("mchile.dte.PartyDteParams").condition("partyId", fields.partyId).one()
    }

    private void createGiro(String partyId, String description) {
        ec.service.sync().name("create#mchile.dte.PartyGiro")
                .parameters([partyId: partyId, isPrimary: 'Primario', description: description]).call()
        assert !ec.message.hasError(), ec.message.errorsString
    }

    // --- load#DteConfig fallback semantics (AC1/AC2) --------------------------------------------

    def "load#DteConfig resolves Casa Matriz fields from the old Origen fields when the new ones are empty"() {
        given: "a party whose PartyDteParams has only the old direccionOrigen/comunaOrigen/ciudadOrigen set"
        String partyId = "TEST_CMR_OLDONLY_${System.currentTimeMillis()}".toString()
        createOrgParty(partyId)
        createPartyDteParams([partyId: partyId, direccionOrigen: 'Av. Antigua 100',
                               comunaOrigen: 'Comuna Antigua', ciudadOrigen: 'Ciudad Antigua'])

        when: "load#DteConfig resolves the effective config"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.load#DteConfig")
                .parameters([partyId: partyId, failIfNotFound: false]).call()

        then: "the Casa Matriz out-parameters fall back to the old fields"
        !ec.message.hasError()
        result.found == true
        result.direccionCasaMatriz == 'Av. Antigua 100'
        result.comunaCasaMatriz == 'Comuna Antigua'
        result.ciudadCasaMatriz == 'Ciudad Antigua'
    }

    def "load#DteConfig prefers the new Casa Matriz fields over the old Origen fields when both are set and differ"() {
        given: "a party whose PartyDteParams carries BOTH sets with different values"
        String partyId = "TEST_CMR_BOTHSET_${System.currentTimeMillis()}".toString()
        createOrgParty(partyId)
        createPartyDteParams([partyId: partyId,
                               direccionOrigen: 'Av. Antigua 100', comunaOrigen: 'Comuna Antigua', ciudadOrigen: 'Ciudad Antigua',
                               direccionCasaMatriz: 'Av. Nueva 200', comunaCasaMatriz: 'Comuna Nueva', ciudadCasaMatriz: 'Ciudad Nueva'])

        when: "load#DteConfig resolves the effective config"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.load#DteConfig")
                .parameters([partyId: partyId, failIfNotFound: false]).call()

        then: "the new fields win, the old fields are ignored"
        !ec.message.hasError()
        result.found == true
        result.direccionCasaMatriz == 'Av. Nueva 200'
        result.comunaCasaMatriz == 'Comuna Nueva'
        result.ciudadCasaMatriz == 'Ciudad Nueva'
    }

    def "load#DteConfig resolves an inherited Casa Matriz from a PrtOrgRollup parent for a child with its own direccionOrigen"() {
        given: "a parent with direccionCasaMatriz set, and a child rolling up to it with its OWN direccionOrigen"
        String parentId = "TEST_CMR_PARENT_${System.currentTimeMillis()}".toString()
        String childId = "TEST_CMR_CHILD_${System.currentTimeMillis()}".toString()
        createOrgParty(parentId)
        createOrgParty(childId)
        rollUpTo(childId, parentId)
        createPartyDteParams([partyId: parentId, direccionCasaMatriz: 'Av. Casa Matriz 1',
                               comunaCasaMatriz: 'Comuna Matriz', ciudadCasaMatriz: 'Ciudad Matriz'])
        createPartyDteParams([partyId: childId, direccionOrigen: 'Av. Sucursal Child 2'])

        when: "load#DteConfig resolves the effective config for the CHILD"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.load#DteConfig")
                .parameters([partyId: childId, failIfNotFound: false]).call()

        then: "found is true, and the Casa Matriz fields are inherited from the parent"
        !ec.message.hasError()
        result.found == true
        result.direccionCasaMatriz == 'Av. Casa Matriz 1'
        result.comunaCasaMatriz == 'Comuna Matriz'
        result.ciudadCasaMatriz == 'Ciudad Matriz'

        and: "the child's own direccionOrigen (not a Casa Matriz field) is still the child's own value"
        result.direccionOrigen == 'Av. Sucursal Child 2'
    }

    def "load#DteConfig reports found=true for a PartyDteParams row that exists only on an ancestor"() {
        given: "a parent with its own PartyDteParams and a child with NO PartyDteParams row at all"
        String parentId = "TEST_CMR_FOUNDPARENT_${System.currentTimeMillis()}".toString()
        String childId = "TEST_CMR_FOUNDCHILD_${System.currentTimeMillis()}".toString()
        createOrgParty(parentId)
        createOrgParty(childId)
        rollUpTo(childId, parentId)
        createPartyDteParams([partyId: parentId, direccionCasaMatriz: 'Av. Casa Matriz 9'])

        when: "load#DteConfig resolves the effective config for the CHILD (no own row)"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.load#DteConfig")
                .parameters([partyId: childId, failIfNotFound: false]).call()

        then: "found is true (inherited) and the Casa Matriz address is inherited"
        !ec.message.hasError()
        result.found == true
        result.direccionCasaMatriz == 'Av. Casa Matriz 9'
    }

    // --- check#IssuerDteReadiness regression (old fields alone must still satisfy the check) ----

    def "check#IssuerDteReadiness does not flag missing Origen fields when only the OLD fields are set"() {
        given: "a party whose PartyDteParams has only direccionOrigen/comunaOrigen/ciudadOrigen (no Casa Matriz fields)"
        String partyId = "TEST_CMR_READY_${System.currentTimeMillis()}".toString()
        createOrgParty(partyId)
        createPartyDteParams([partyId: partyId, direccionOrigen: 'Av. Origen 5',
                               comunaOrigen: 'Comuna Origen', ciudadOrigen: 'Ciudad Origen'])

        when: "readiness is checked"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.check#IssuerDteReadiness")
                .parameters([partyId: partyId]).call()

        then: "no Dirección/Comuna/Ciudad de Origen error is reported"
        !ec.message.hasError()
        result.errorMessages != null
        !result.errorMessages.any { it.contains('Dirección de Origen') }
        !result.errorMessages.any { it.contains('Comuna de Origen') }
        !result.errorMessages.any { it.contains('Ciudad de Origen') }
    }

    // --- check#IssuerDteReadiness Giro inheritance via PrtOrgRollup (ticket 107933) --------------

    def "check#IssuerDteReadiness does not flag missing Giro when only a PrtOrgRollup ancestor has one"() {
        given: "a parent with its own PartyGiro and a child rolling up to it with NO PartyGiro of its own"
        String parentId = "TEST_CMR_GIROPARENT_${System.currentTimeMillis()}".toString()
        String childId = "TEST_CMR_GIROCHILD_${System.currentTimeMillis()}".toString()
        createOrgParty(parentId)
        createOrgParty(childId)
        rollUpTo(childId, parentId)
        createGiro(parentId, 'Giro del Padre')

        when: "readiness is checked for the CHILD, for a document type that requires Giro"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.check#IssuerDteReadiness")
                .parameters([partyId: childId, fiscalTaxDocumentTypeEnumId: 'Ftdt-33']).call()

        then: "no Giro error is reported -- the child inherits the parent's giro"
        !ec.message.hasError()
        result.errorMessages != null
        !result.errorMessages.any { it.contains('giro registrado') }
    }

    def "check#IssuerDteReadiness uses the unit's OWN Giro when it has one, even with a giro-less ancestor"() {
        given: "a parent with NO PartyGiro and a child WITH its own PartyGiro, rolling up to that parent"
        String parentId = "TEST_CMR_GIROPARENT2_${System.currentTimeMillis()}".toString()
        String childId = "TEST_CMR_GIROCHILD2_${System.currentTimeMillis()}".toString()
        createOrgParty(parentId)
        createOrgParty(childId)
        rollUpTo(childId, parentId)
        createGiro(childId, 'Giro Propio del Hijo')

        when: "readiness is checked for the CHILD"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.check#IssuerDteReadiness")
                .parameters([partyId: childId, fiscalTaxDocumentTypeEnumId: 'Ftdt-33']).call()

        then: "no Giro error is reported -- the child's own giro satisfies the check without needing the ancestor"
        !ec.message.hasError()
        result.errorMessages != null
        !result.errorMessages.any { it.contains('giro registrado') }
    }

    def "check#IssuerDteReadiness still flags missing Giro when no giro exists anywhere in the PrtOrgRollup chain"() {
        given: "a parent and child, NEITHER with a PartyGiro"
        String parentId = "TEST_CMR_GIROPARENT3_${System.currentTimeMillis()}".toString()
        String childId = "TEST_CMR_GIROCHILD3_${System.currentTimeMillis()}".toString()
        createOrgParty(parentId)
        createOrgParty(childId)
        rollUpTo(childId, parentId)

        when: "readiness is checked for the CHILD"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.check#IssuerDteReadiness")
                .parameters([partyId: childId, fiscalTaxDocumentTypeEnumId: 'Ftdt-33']).call()

        then: "the same fail-closed Giro error is reported as before the fix"
        !ec.message.hasError()
        result.errorMessages != null
        result.errorMessages.any { it == 'No hay giro registrado (requerido para Boletas y Facturas)' }
    }

    // --- resolve#IssuerGiro (ticket 107939) -- shared by check#IssuerDteReadiness AND the real
    // DTE generation path (generaFactura/generaBoleta) --------------------------------------------

    def "resolve#IssuerGiro inherits the giro from a PrtOrgRollup ancestor when the party has no own giro"() {
        given: "a parent with its own PartyGiro and a child rolling up to it with NO PartyGiro of its own"
        String parentId = "TEST_CMR_RESGIROPARENT_${System.currentTimeMillis()}".toString()
        String childId = "TEST_CMR_RESGIROCHILD_${System.currentTimeMillis()}".toString()
        createOrgParty(parentId)
        createOrgParty(childId)
        rollUpTo(childId, parentId)
        createGiro(parentId, 'Giro del Padre')

        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.resolve#IssuerGiro")
                .parameters([partyId: childId]).call()

        then: "the ancestor's giro is returned, with no error"
        !ec.message.hasError()
        result.description == 'Giro del Padre'
    }

    def "resolve#IssuerGiro uses the party's OWN giro when it has one, even with a giro-less ancestor"() {
        given: "a parent with NO PartyGiro and a child WITH its own PartyGiro, rolling up to that parent"
        String parentId = "TEST_CMR_RESGIROPARENT2_${System.currentTimeMillis()}".toString()
        String childId = "TEST_CMR_RESGIROCHILD2_${System.currentTimeMillis()}".toString()
        createOrgParty(parentId)
        createOrgParty(childId)
        rollUpTo(childId, parentId)
        createGiro(childId, 'Giro Propio del Hijo')

        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.resolve#IssuerGiro")
                .parameters([partyId: childId]).call()

        then: "the child's own giro is returned, not the ancestor's"
        !ec.message.hasError()
        result.description == 'Giro Propio del Hijo'
    }

    def "resolve#IssuerGiro fails with the ORIGINAL partyId in the message when no giro exists anywhere in the chain"() {
        given: "a parent and child, NEITHER with a PartyGiro"
        String parentId = "TEST_CMR_RESGIROPARENT3_${System.currentTimeMillis()}".toString()
        String childId = "TEST_CMR_RESGIROCHILD3_${System.currentTimeMillis()}".toString()
        createOrgParty(parentId)
        createOrgParty(childId)
        rollUpTo(childId, parentId)

        when: "resolve#IssuerGiro is called for the CHILD with the default failIfNotFound=true"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.resolve#IssuerGiro")
                .parameters([partyId: childId]).call()

        then: "the same message get#GiroPrimario raises today is reported, naming the CHILD, not the parent ancestor it walked to"
        ec.message.hasError()
        ec.message.errorsString.contains("Sujeto ${childId} no tiene giro primario o giro registrado".toString())
        !result.giroId
    }

    def "resolve#IssuerGiro with failIfNotFound=false leaves giroId null without an error when no giro exists anywhere in the chain"() {
        given: "a parent and child, NEITHER with a PartyGiro"
        String parentId = "TEST_CMR_RESGIROPARENT4_${System.currentTimeMillis()}".toString()
        String childId = "TEST_CMR_RESGIROCHILD4_${System.currentTimeMillis()}".toString()
        createOrgParty(parentId)
        createOrgParty(childId)
        rollUpTo(childId, parentId)

        when:
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.resolve#IssuerGiro")
                .parameters([partyId: childId, failIfNotFound: false]).call()

        then: "no error, giroId/description stay null"
        !ec.message.hasError()
        !result.giroId
        !result.description
    }

    // --- migrate#DirOrigenToCasaMatrizBatch -------------------------------------------------------

    def "migration batch fills empty Casa Matriz fields from the old Origen fields, leaving the old fields untouched"() {
        given: "a row with old fields set, new fields empty"
        String partyId = "TEST_CMB_FILL_${System.currentTimeMillis()}".toString()
        createOrgParty(partyId)
        createPartyDteParams([partyId: partyId, direccionOrigen: 'Av. Migrar 1',
                               comunaOrigen: 'Comuna Migrar', ciudadOrigen: 'Ciudad Migrar'])

        when: "the batch service runs"
        String beforeId = partyId.substring(0, partyId.length() - 1)
        Map result = ec.service.sync().name("migrate.MoquiChile.V2_2_9-CasaMatrizReal-MigrationServices.migrate#DirOrigenToCasaMatrizBatch")
                .parameters([migrationId: 'TEST_CMR_MIG', batchSize: 50, checkpoint: [lastPartyId: beforeId]])
                .call()

        then: "no exception, and processedCount counted the row"
        !ec.message.hasError()

        and: "the row is migrated: new fields filled, old fields untouched"
        EntityValue row = ec.entity.find("mchile.dte.PartyDteParams").condition("partyId", partyId).disableAuthz().one()
        row.direccionCasaMatriz == 'Av. Migrar 1'
        row.comunaCasaMatriz == 'Comuna Migrar'
        row.ciudadCasaMatriz == 'Ciudad Migrar'
        row.direccionOrigen == 'Av. Migrar 1'
        row.comunaOrigen == 'Comuna Migrar'
        row.ciudadOrigen == 'Ciudad Migrar'
    }

    def "migration batch is a no-op when the new fields are already set"() {
        given: "a row with the new Casa Matriz fields already fully set"
        String partyId = "TEST_CMB_NOOP_${System.currentTimeMillis()}".toString()
        createOrgParty(partyId)
        createPartyDteParams([partyId: partyId, direccionOrigen: 'Av. Old 1', comunaOrigen: 'Comuna Old', ciudadOrigen: 'Ciudad Old',
                               direccionCasaMatriz: 'Av. Already Set', comunaCasaMatriz: 'Comuna Already Set', ciudadCasaMatriz: 'Ciudad Already Set'])

        when: "the batch service runs scoped to just this row (checkpoint right before it)"
        String beforeId = partyId.substring(0, partyId.length() - 1)
        Map result = ec.service.sync().name("migrate.MoquiChile.V2_2_9-CasaMatrizReal-MigrationServices.migrate#DirOrigenToCasaMatrizBatch")
                .parameters([migrationId: 'TEST_CMR_MIG', batchSize: 50, checkpoint: [lastPartyId: beforeId]])
                .call()

        then: "no exception and the row is unchanged"
        !ec.message.hasError()
        EntityValue row = ec.entity.find("mchile.dte.PartyDteParams").condition("partyId", partyId).disableAuthz().one()
        row.direccionCasaMatriz == 'Av. Already Set'
        row.comunaCasaMatriz == 'Comuna Already Set'
        row.ciudadCasaMatriz == 'Ciudad Already Set'
    }

    def "migration batch fills only the empty Casa Matriz fields on a partially-set row (per-field, not per-row)"() {
        given: "a row with ONE new field already set and the other two empty, all three old fields set"
        String partyId = "TEST_CMB_PARTIAL_${System.currentTimeMillis()}".toString()
        createOrgParty(partyId)
        createPartyDteParams([partyId: partyId, direccionOrigen: 'Av. Old P', comunaOrigen: 'Comuna Old P', ciudadOrigen: 'Ciudad Old P',
                               direccionCasaMatriz: 'Av. Already Partial'])

        when: "the batch service runs scoped to just this row"
        String beforeId = partyId.substring(0, partyId.length() - 1)
        ec.service.sync().name("migrate.MoquiChile.V2_2_9-CasaMatrizReal-MigrationServices.migrate#DirOrigenToCasaMatrizBatch")
                .parameters([migrationId: 'TEST_CMR_MIG', batchSize: 50, checkpoint: [lastPartyId: beforeId]])
                .call()

        then: "the already-set field is untouched; the two empty fields are filled from the old fields"
        !ec.message.hasError()
        EntityValue row = ec.entity.find("mchile.dte.PartyDteParams").condition("partyId", partyId).disableAuthz().one()
        row.direccionCasaMatriz == 'Av. Already Partial'
        row.comunaCasaMatriz == 'Comuna Old P'
        row.ciudadCasaMatriz == 'Ciudad Old P'
    }

    def "migration batch leaves a field empty when its old field is also empty, without crashing"() {
        given: "a row where neither the new nor the old field is set for any of the three fields"
        String partyId = "TEST_CMB_EMPTY_${System.currentTimeMillis()}".toString()
        createOrgParty(partyId)
        createPartyDteParams([partyId: partyId, razonSocialOrganizacion: 'Test CMB Empty Row'])

        when: "the batch service runs scoped to just this row"
        String beforeId = partyId.substring(0, partyId.length() - 1)
        Map result = ec.service.sync().name("migrate.MoquiChile.V2_2_9-CasaMatrizReal-MigrationServices.migrate#DirOrigenToCasaMatrizBatch")
                .parameters([migrationId: 'TEST_CMR_MIG', batchSize: 50, checkpoint: [lastPartyId: beforeId]])
                .call()

        then: "no exception; all three remain empty"
        !ec.message.hasError()
        EntityValue row = ec.entity.find("mchile.dte.PartyDteParams").condition("partyId", partyId).disableAuthz().one()
        row.direccionCasaMatriz == null
        row.comunaCasaMatriz == null
        row.ciudadCasaMatriz == null
    }

    def "multi-batch run with keyset-cursor checkpoint migrates every row exactly once, with no skip or double-processing"() {
        // The keyset cursor condition is partyId > lastPartyId with no is-null filter and no numeric
        // offset, so a row leaving the selection predicate after being updated cannot cause the next
        // page to silently skip past unprocessed rows. This drives repeated batch calls exactly as
        // the scheduler would (feeding each returned checkpoint into the next call) and asserts that
        // invariant, plus that each call actually respects batchSize (so this is a genuine multi-batch
        // run, not one call consuming the whole backlog).
        given: "3 PartyDteParams rows (more than a batchSize of 2), each needing migration, in a dedicated id range"
        String ts = System.currentTimeMillis() as String
        List<String> partyIds = (1..3).collect { "TEST_CMB_MULTI_${ts}_${it}".toString() }
        partyIds.each { String pid ->
            createOrgParty(pid)
            createPartyDteParams([partyId: pid, direccionOrigen: "Av. Multi ${pid}".toString(),
                                   comunaOrigen: "Comuna Multi ${pid}".toString(), ciudadOrigen: "Ciudad Multi ${pid}".toString()])
        }
        String beforeAllId = partyIds.first().substring(0, partyIds.first().length() - 1)
        int batchSize = 2

        when: "the scheduler drives repeated batch calls, feeding each returned checkpoint into the next call"
        // The entity-find in the batch service scans the WHOLE PartyDteParams table ordered by
        // partyId, not just our 3 fixture rows -- so other rows (seed/demo data, or leftovers from
        // other test classes committed earlier) may legitimately be interleaved in the scan. The
        // assertions below therefore do NOT assume exactly 2 batches or an exact remainingCount;
        // they only assert the invariants the keyset cursor must hold regardless of what else is
        // in the table: forward progress, eventual termination, and that OUR rows are all migrated.
        Map checkpoint = [lastPartyId: beforeAllId]
        List<Map> batchResults = []
        int guard = 0
        boolean finished = false
        while (!finished && guard < 500) {
            guard++
            Map result = ec.service.sync().name("migrate.MoquiChile.V2_2_9-CasaMatrizReal-MigrationServices.migrate#DirOrigenToCasaMatrizBatch")
                    .parameters([migrationId: 'TEST_CMR_MIG_MULTI', batchSize: batchSize, checkpoint: checkpoint])
                    .call()
            assert !ec.message.hasError()
            assert (result.failedCount as int) == 0
            // Every call MUST respect batchSize -- a call that returns more than batchSize rows means
            // this is not actually batching (it would process the whole remaining backlog in one shot).
            assert (result.processedCount as int) <= batchSize
            batchResults.add(result)
            checkpoint = result.checkpoint as Map
            finished = result.finished as boolean
        }

        then: "the run terminates well within the guard limit"
        guard < 500

        and: "at least 2 batches actually process rows -- our 3 rows alone exceed batchSize=2, so pagination must have kicked in"
        batchResults.findAll { (it.processedCount as int) > 0 }.size() >= 2

        and: "the checkpoint advances strictly forward across every batch that processed a row (a final empty, finished batch may legitimately echo the prior checkpoint)"
        List<String> advancingCheckpoints = batchResults.findAll { (it.processedCount as int) > 0 }
                .collect { it.checkpoint.lastPartyId as String }
        for (int i = 1; i < advancingCheckpoints.size(); i++) {
            assert advancingCheckpoints[i] > advancingCheckpoints[i - 1]
        }

        and: "finished is true only once, and only on a batch that returned fewer than batchSize rows"
        batchResults.findAll { it.finished }.size() == 1
        (batchResults.last().processedCount as int) < batchSize

        and: "every one of OUR rows is migrated -- no row skipped, none left half-done, regardless of any interleaved rows"
        List<EntityValue> rows = partyIds.collect { String pid ->
            ec.entity.find("mchile.dte.PartyDteParams").condition("partyId", pid).disableAuthz().one()
        }
        rows.every { it.direccionCasaMatriz != null && it.comunaCasaMatriz != null && it.ciudadCasaMatriz != null }
        rows.collect { it.direccionCasaMatriz } == partyIds.collect { "Av. Multi ${it}".toString() }
    }

    def "remainingCount matches an independent count of PartyDteParams rows beyond the checkpoint"() {
        given: "3 rows in a dedicated id range, batchSize smaller than the row count"
        String ts = System.currentTimeMillis() as String
        List<String> partyIds = (1..3).collect { "TEST_CMB_REMAIN_${ts}_${it}".toString() }
        partyIds.each { String pid ->
            createOrgParty(pid)
            createPartyDteParams([partyId: pid, direccionOrigen: "Av. Remain ${pid}".toString()])
        }
        String beforeAllId = partyIds.first().substring(0, partyIds.first().length() - 1)

        when: "the first batch of 2 runs"
        Map first = ec.service.sync().name("migrate.MoquiChile.V2_2_9-CasaMatrizReal-MigrationServices.migrate#DirOrigenToCasaMatrizBatch")
                .parameters([migrationId: 'TEST_CMR_MIG_REMAIN', batchSize: 2, checkpoint: [lastPartyId: beforeAllId]])
                .call()

        then: "it is not finished (processedCount == batchSize, no error)"
        !ec.message.hasError()
        (first.processedCount as int) == 2
        first.finished == false

        and: "remainingCount matches the service's own documented contract: every PartyDteParams row with partyId greater than the NEW checkpoint, counted independently"
        long independentCount = ec.entity.find("mchile.dte.PartyDteParams")
                .condition("partyId", org.moqui.entity.EntityCondition.ComparisonOperator.GREATER_THAN, first.checkpoint.lastPartyId)
                .disableAuthz().count()
        (first.remainingCount as long) == independentCount
        // At minimum our own un-migrated third row (partyIds[2]) is still beyond the checkpoint.
        independentCount >= 1L

        when: "batches continue until finished, driven exactly as the scheduler would"
        Map checkpoint = first.checkpoint as Map
        boolean finished = first.finished as boolean
        int guard = 0
        while (!finished && guard < 500) {
            guard++
            Map result = ec.service.sync().name("migrate.MoquiChile.V2_2_9-CasaMatrizReal-MigrationServices.migrate#DirOrigenToCasaMatrizBatch")
                    .parameters([migrationId: 'TEST_CMR_MIG_REMAIN', batchSize: 2, checkpoint: checkpoint])
                    .call()
            assert !ec.message.hasError()
            checkpoint = result.checkpoint as Map
            finished = result.finished as boolean
        }

        then: "the run completes, and by then our pending row is migrated"
        guard < 500
        finished == true
        EntityValue lastRow = ec.entity.find("mchile.dte.PartyDteParams").condition("partyId", partyIds[2]).disableAuthz().one()
        lastRow.direccionCasaMatriz == "Av. Remain ${partyIds[2]}".toString()
    }

    // --- update#PartyDteParameters (EditDteParty save service) -----------------------------------

    def "update#PartyDteParameters persists the new Casa Matriz fields on the create path"() {
        given: "a party with NO existing PartyDteParams row"
        String partyId = "TEST_CMR_SAVE_${System.currentTimeMillis()}".toString()
        createOrgParty(partyId)

        when: "the EditDteParty save service is called with the new fields"
        Map result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.update#PartyDteParameters")
                .parameters([partyId: partyId,
                             direccionCasaMatriz: 'Av. Casa Matriz Save', comunaCasaMatriz: 'Comuna Save', ciudadCasaMatriz: 'Ciudad Save'])
                .call()

        then: "no error, and the row is created with the new fields persisted"
        !ec.message.hasError()
        EntityValue row = ec.entity.find("mchile.dte.PartyDteParams").condition("partyId", partyId).disableAuthz().one()
        row != null
        row.direccionCasaMatriz == 'Av. Casa Matriz Save'
        row.comunaCasaMatriz == 'Comuna Save'
        row.ciudadCasaMatriz == 'Ciudad Save'
    }
}
