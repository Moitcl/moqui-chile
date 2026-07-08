package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/* Data-contract test for `national-tax-identifier-lookup`.

   Invariant: mchile.party.PartyAndIdentification is a view-entity (mantle.party.Party joined to
   mantle.party.PartyIdentification on partyId) exposing Party fields (partyId, ownerPartyId,
   partyTypeEnumId) and PartyIdentification fields (partyIdTypeEnumId, idValue). A Chilean tax
   identifier lookup MUST discriminate by partyIdTypeEnumId:
   - PtidNationalTaxId   = company RUT
   - PtidUniqueNationalId = personal RUN
   An idValue alone is NOT a sufficient key: the same numeric string under a different type id must
   never be matched. The discriminated lookup is also order-independent in an IN clause.

   Covers:
   - companyRutMatchesOnlyNationalTaxId  -> RUT type filter returns only the company party; the RUT
                                            value queried as a RUN type returns zero rows
   - personalRunMatchesOnlyUniqueNationalId -> symmetric for the personal RUN party
   - bothTypesLookupIsOrderIndependent   -> IN [RUT, RUN] and IN [RUN, RUT] yield the same partyId set

   The write-based methods isolate via a transaction begun in setup() and rolled back in cleanup().
   Fixtures are created with authz disabled (already on) AND entity-ECA disabled to skip the check#Rut
   EECA so the test controls exactly which PartyIdentification rows exist.

   Mirrors contracts/DteEnvioFiscalDocumentMembershipContractTests.groovy:
   - extends spock.lang.Specification
   - ec obtained in setupSpec(), login "john.doe"/"moqui" (shared moit-test user)
   - disableAuthz() + clearAll() in setup() / enableAuthz() in cleanup()
   - ec.destroy() in cleanupSpec() */

class NationalTaxIdentifierLookupContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(NationalTaxIdentifierLookupContractTests.class)
    @Shared ExecutionContext ec

    static final String OWNER = 'TEST-NTI-OWNER'
    static final String RUT_PARTY = 'TEST-NTI-RUT'
    static final String RUN_PARTY = 'TEST-NTI-RUN'
    static final String RUT_TYPE = 'PtidNationalTaxId'
    static final String RUN_TYPE = 'PtidUniqueNationalId'
    static final String RUT_VALUE = '90100200-2'
    static final String RUN_VALUE = '15200300-5'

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

    /* Create the company-RUT party and the personal-RUN party, both under OWNER, with their
       PartyIdentification rows. entity-ECA must be disabled here so the check#Rut EECA never fires. */
    private void createFixtures() {
        ec.artifactExecution.disableEntityEca()
        // Owner party first: Party.ownerPartyId is a self-FK to Party, so OWNER must exist before the
        // RUT/RUN parties reference it. The owner's own ownerPartyId defaults to the seeded '_NA_'.
        ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: OWNER, partyTypeEnumId: 'PtyOrganization'])
                .disableAuthz().call()
        ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: RUT_PARTY, partyTypeEnumId: 'PtyOrganization', ownerPartyId: OWNER])
                .disableAuthz().call()
        ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([partyId: RUT_PARTY, partyIdTypeEnumId: RUT_TYPE, idValue: RUT_VALUE])
                .disableAuthz().call()
        ec.service.sync().name("create#mantle.party.Party")
                .parameters([partyId: RUN_PARTY, partyTypeEnumId: 'PtyPerson', ownerPartyId: OWNER])
                .disableAuthz().call()
        ec.service.sync().name("create#mantle.party.PartyIdentification")
                .parameters([partyId: RUN_PARTY, partyIdTypeEnumId: RUN_TYPE, idValue: RUN_VALUE])
                .disableAuthz().call()
    }

    def "companyRutMatchesOnlyNationalTaxId"() {
        given: "a company-RUT party and a personal-RUN party under the same owner"
        createFixtures()

        when: "the view is queried by owner + company-RUT type"
        def rutRows = ec.entity.find("mchile.party.PartyAndIdentification")
                .condition("ownerPartyId", OWNER)
                .condition("partyIdTypeEnumId", RUT_TYPE)
                .disableAuthz().list()

        then: "only the company party is returned, never the RUN party"
        !ec.message.hasError()
        rutRows.every { it.partyIdTypeEnumId == RUT_TYPE }
        (rutRows.collect { it.partyId } as Set) == ([RUT_PARTY] as Set)

        and: "the company RUT value queried as a personal-RUN type returns zero rows"
        def crossRows = ec.entity.find("mchile.party.PartyAndIdentification")
                .condition("ownerPartyId", OWNER)
                .condition("idValue", RUT_VALUE)
                .condition("partyIdTypeEnumId", RUN_TYPE)
                .disableAuthz().list()
        crossRows.size() == 0

        cleanup:
        ec.artifactExecution.enableEntityEca()
    }

    def "personalRunMatchesOnlyUniqueNationalId"() {
        given: "a company-RUT party and a personal-RUN party under the same owner"
        createFixtures()

        when: "the view is queried by owner + personal-RUN type"
        def runRows = ec.entity.find("mchile.party.PartyAndIdentification")
                .condition("ownerPartyId", OWNER)
                .condition("partyIdTypeEnumId", RUN_TYPE)
                .disableAuthz().list()

        then: "only the personal party is returned, never the RUT party"
        !ec.message.hasError()
        runRows.every { it.partyIdTypeEnumId == RUN_TYPE }
        (runRows.collect { it.partyId } as Set) == ([RUN_PARTY] as Set)

        and: "the personal RUN value queried as a company-RUT type returns zero rows"
        def crossRows = ec.entity.find("mchile.party.PartyAndIdentification")
                .condition("ownerPartyId", OWNER)
                .condition("idValue", RUN_VALUE)
                .condition("partyIdTypeEnumId", RUT_TYPE)
                .disableAuthz().list()
        crossRows.size() == 0

        cleanup:
        ec.artifactExecution.enableEntityEca()
    }

    def "bothTypesLookupIsOrderIndependent"() {
        given: "a company-RUT party and a personal-RUN party under the same owner"
        createFixtures()

        when: "the view is queried by owner + type IN [RUT, RUN]"
        def forwardRows = ec.entity.find("mchile.party.PartyAndIdentification")
                .condition("ownerPartyId", OWNER)
                .condition("partyIdTypeEnumId", "in", [RUT_TYPE, RUN_TYPE])
                .disableAuthz().list()
        Set forwardIds = forwardRows.collect { it.partyId } as Set

        and: "the view is queried by owner + type IN [RUN, RUT] (reversed)"
        def reversedRows = ec.entity.find("mchile.party.PartyAndIdentification")
                .condition("ownerPartyId", OWNER)
                .condition("partyIdTypeEnumId", "in", [RUN_TYPE, RUT_TYPE])
                .disableAuthz().list()
        Set reversedIds = reversedRows.collect { it.partyId } as Set

        then: "both orderings return exactly both parties, and the sets are identical"
        !ec.message.hasError()
        forwardIds == ([RUT_PARTY, RUN_PARTY] as Set)
        forwardIds == reversedIds

        cleanup:
        ec.artifactExecution.enableEntityEca()
    }
}
