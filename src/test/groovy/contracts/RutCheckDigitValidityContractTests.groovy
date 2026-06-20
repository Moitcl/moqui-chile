package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `rut-check-digit-validity`.

   Invariant: every Chilean RUT/RUN stored as a mantle.party.PartyIdentification whose
   partyIdTypeEnumId is a RUT/RUN type (PtidNationalTaxId, PtidUniqueNationalId) has a valid check
   digit (dígito verificador). Correctness is enforced by the check#Rut EECA (run-before, on-create +
   on-update of PartyIdentification), which delegates to mchile.GeneralServices.verify#Rut and rejects
   an invalid DV (transaction rolled back). No component may persist a RUT with an unverified/invalid
   check digit.

   Covers:
   - rejectsInvalidDv  -> with the check#Rut EECA active, a correct-DV RUT is accepted but a wrong-DV
                          RUT is rejected (the create fails / transaction is poisoned)
   - seedRutsAreValid  -> every RUT/RUN PartyIdentification in the loaded data verifies clean through
                          the canonical read (verify#Rut)

   Fixture setup runs with entity-ECA disabled so the check#Rut EECA only fires for the exact write we
   are asserting on; the rejection write runs with the EECA RE-ENABLED. Isolation is a transaction
   begun in setup() and rolled back in cleanup().

   Mirrors contracts/NationalTaxIdentifierLookupContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared moit-test user)
   - disableAuthz() + clearAll() in setup() / enableAuthz() in cleanup()
   - ec.destroy() in cleanupSpec() */

class RutCheckDigitValidityContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(RutCheckDigitValidityContractTests.class)
    @Shared ExecutionContext ec

    static final String OWNER = 'TEST-RCDV-OWNER'
    static final String RUT_PARTY = 'TEST-RCDV-RUT'
    static final String RUT_TYPE = 'PtidNationalTaxId'
    static final String RUN_TYPE = 'PtidUniqueNationalId'
    static final String VALID_RUT = '90100200-2'    // mod-11 DV of 90100200 is 2
    static final String INVALID_RUT = '90100200-3'  // wrong DV (correct is 2)

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.artifactExecution.disableAuthz()
        ec.message.clearAll()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.transaction.rollback("Test isolation rollback", null)
        ec.artifactExecution.enableAuthz()
    }

    def "rejectsInvalidDv"() {
        given: "an owner org and a party to attach the RUT to (EECA suppressed during fixture setup)"
        ec.artifactExecution.disableEntityEca()
        // Owner first: Party.ownerPartyId is a self-FK; the owner's own ownerPartyId defaults to '_NA_'.
        ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: OWNER, partyTypeEnumId: 'PtyOrganization'])
                .disableAuthz().call()
        ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: RUT_PARTY, partyTypeEnumId: 'PtyOrganization', ownerPartyId: OWNER])
                .disableAuthz().call()
        ec.artifactExecution.enableEntityEca()
        ec.message.clearAll()

        when: "a correct-DV RUT identification is created with the check#Rut EECA active"
        ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([partyId: RUT_PARTY, partyIdTypeEnumId: RUT_TYPE, idValue: VALID_RUT])
                .disableAuthz().call()

        then: "the EECA accepts a valid check digit"
        !ec.message.hasError()

        when: "a wrong-DV RUT identification is created with the check#Rut EECA active"
        ec.message.clearAll()
        boolean rejected = false
        try {
            ec.service.sync().name("create#mantle.party.PartyIdentification")
                    .parameters([partyId: RUT_PARTY, partyIdTypeEnumId: RUT_TYPE, idValue: INVALID_RUT])
                    .disableAuthz().call()
            rejected = ec.message.hasError()
        } catch (Exception e) {
            // check#Rut -> verify#Rut returns error="true", aborting the create / poisoning the tx
            rejected = true
        }

        then: "the check#Rut EECA rejects the invalid check digit"
        rejected

        cleanup:
        ec.artifactExecution.enableEntityEca()
    }

    def "seedRutsAreValid"() {
        when: "every loaded RUT/RUN PartyIdentification is recomputed through the canonical read"
        def rutRows = ec.entity.find("mantle.party.PartyIdentification")
                .condition("partyIdTypeEnumId", "in", [RUT_TYPE, RUN_TYPE])
                .disableAuthz().list()
        List<String> invalid = []
        for (def row in rutRows) {
            def res = ec.service.sync().name("mchile.GeneralServices.verify#Rut")
                    .parameters([rut: row.idValue, ignoreErrors: true, showIgnoredErrors: false])
                    .disableAuthz().call()
            if (!res?.valid) invalid << "${row.partyId}:${row.idValue}".toString()
            ec.message.clearErrors()
        }

        then: "there is at least one RUT in the data and none has an invalid check digit"
        !rutRows.isEmpty()
        invalid == []
    }
}
