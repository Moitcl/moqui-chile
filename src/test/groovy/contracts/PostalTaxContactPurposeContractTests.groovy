package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.sql.Timestamp

/* Data-contract test for `postal-tax-contact-purpose`.

   Invariant: a DTE party's tributary (tax/billing) postal address is the PartyContactMech whose
   contactMechPurposeId = 'PostalTax'. The DTE receiver-info path (get#ReceiverInfo) resolves
   direccion/comuna/ciudad ONLY from the active PostalTax address, and REQUIRES one to exist when
   requireTaxAddress is true — i.e. fiscalTaxDocumentTypeEnumId is NOT in
   [Ftdt-39, Ftdt-41, Ftdt-56, Ftdt-61]. Any writer recording a party's billing address for DTE
   purposes must store it under purpose 'PostalTax'.

   Three invariants from .agent-os/contracts/postal-tax-contact-purpose.yml are enforced:

   1. requireTaxAddressDocTypes (id: require-tax-address-doc-types)
      requireTaxAddress is false EXACTLY for Ftdt-39/41/56/61 and true for every other doc type.
      For a receiver with NO PostalTax address, an included (require) type surfaces the missing-tax
      -address error; the four excluded types do not.

   2. receiverInfoReadsPostalTaxOnly (id: receiver-info-reads-postaltax-only)
      With two addresses of different purposes, get#ReceiverInfo derives
      direccionReceptor/ciudadReceptor/comunaReceptor from the PostalTax address only.

   3. unknownOrgWritesPostalTax (id: unknown-org-writes-postaltax)
      create#UnknownOrganization stores the supplied address under contactMechPurposeId 'PostalTax'.

   How get#ReceiverInfo surfaces the missing-address error (verified, DteGenerationServices.xml:507-632):
   `errorMessages` is an out-param List. With failOnError=true (the default) a non-empty errorMessages
   makes the service `return error="true"` (line 627-629) — so the missing-address condition would
   throw rather than return the list. To assert on the list directly we call with failOnError:false,
   which populates errorMessages WITHOUT raising a service error. The missing-tax-address message is
   "Receptor no tiene dirección postal tributaria activa" (line 589); we match the stable substring
   "dirección postal tributaria" against the returned errorMessages.

   create#UnknownOrganization rollback (verified, GeneralServices.xml:405-452): the service is
   semaphore="wait" but does NOT use transaction="force-new" — it participates in the caller's
   transaction, so the row it creates is rolled back with the per-test transaction. We additionally
   capture the created partyId and delete it defensively in cleanupSpec.

   UNIQUE RUTs for THIS class (valid mod-11 DVs; distinct from the sibling contract classes
   55555555-5 / 81000007-4 / 77667788-4 / 76543210-3 / 99887766-0):
     receiver (no tax address)  78901234-2  (mod-11 DV 2)
     receiver (two addresses)   73456789-2  (mod-11 DV 2)
     owner-party for method 3   70123456-1  (mod-11 DV 1)
     created-org RUT (method 3) 79012345-K  (mod-11 DV K)
   Comuna geoId: CHL_13123 = "Providencia" (MoquiChile/data/AACGeoChileData.xml:491); a plain comuna
   resolvable both by name (find#Comuna) and by geoId (get#ComunaFromGeoId).

   Login "john.doe"/"moqui" (shared moit-test user); disableAuthz() + clearAll() in setup();
   per-test transaction begin/rollback so created parties/addresses do not leak into the suite. */

class PostalTaxContactPurposeContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(PostalTaxContactPurposeContractTests.class)
    @Shared ExecutionContext ec
    @Shared long startTime = System.currentTimeMillis()

    @Shared String noTaxAddrReceiverPartyId
    @Shared String twoAddrReceiverPartyId
    @Shared String ownerPartyId
    @Shared List<String> createdPartyIds = []

    // Unique RUTs for this class (valid mod-11 DVs); distinct from sibling contract classes.
    static final String NO_TAX_ADDR_RUT = "78901234-2"
    static final String TWO_ADDR_RUT = "73456789-2"
    static final String OWNER_RUT = "70123456-1"
    static final String CREATED_ORG_RUT = "79012345-K"

    // Providencia (CHL_13123): the PostalTax comuna for the two-address fixture and the
    // name handed to create#UnknownOrganization in method 3.
    static final String TAX_COMUNA_GEO_ID = "CHL_13123"
    static final String TAX_COMUNA_NAME = "Providencia"

    // Doc types for which requireTaxAddress must be FALSE (no tax address required).
    static final List<String> EXCLUDED_TYPES = ["Ftdt-39", "Ftdt-41", "Ftdt-56", "Ftdt-61"]
    // A couple of types for which requireTaxAddress must be TRUE (tax address required).
    static final List<String> INCLUDED_TYPES = ["Ftdt-33", "Ftdt-34", "Ftdt-52"]

    static final String MISSING_TAX_ADDR_FRAGMENT = "dirección postal tributaria"

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.user.setEffectiveTime(new Timestamp(startTime))

        ec.entity.tempSetSequencedIdPrimary("mantle.party.Party", 96000, 10)

        initializeTestData()
    }

    def cleanupSpec() {
        cleanupTestData()
        ec.entity.tempResetSequencedIdPrimary("mantle.party.Party")
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
        // Roll back: keeps method-3's create#UnknownOrganization row (which participates in this
        // transaction) and any incidental writes out of the suite DB.
        ec.transaction.rollback("test cleanup", null)
    }

    // ==================== Contract invariants ====================

    def "requireTaxAddressDocTypes"() {
        // require-tax-address-doc-types: requireTaxAddress is false EXACTLY for Ftdt-39/41/56/61.
        // The receiver here has NO PostalTax address, so the INCLUDED types must report the missing
        // -tax-address error and the EXCLUDED types must NOT.

        when: "An INCLUDED type (Ftdt-33) is requested for a receiver with no PostalTax address"
        Map factura = callReceiverInfo(noTaxAddrReceiverPartyId, "Ftdt-33")

        then: "The missing-tax-address error is reported (requireTaxAddress true)"
        !ec.message.hasError()
        hasMissingTaxAddr(factura.errorMessages)

        when: "Each EXCLUDED type is requested for the same no-tax-address receiver"
        Map excludedResults = [:]
        for (String t in EXCLUDED_TYPES) {
            ec.message.clearAll()
            excludedResults.put(t, callReceiverInfo(noTaxAddrReceiverPartyId, t))
        }

        then: "No excluded type reports a missing-tax-address error (requireTaxAddress false)"
        !ec.message.hasError()
        EXCLUDED_TYPES.every { String t -> !hasMissingTaxAddr(excludedResults.get(t).errorMessages) }

        when: "Additional INCLUDED types (Ftdt-34, Ftdt-52) are requested"
        Map includedResults = [:]
        for (String t in INCLUDED_TYPES) {
            ec.message.clearAll()
            includedResults.put(t, callReceiverInfo(noTaxAddrReceiverPartyId, t))
        }

        then: "Every included type reports the missing-tax-address error (requireTaxAddress true)"
        !ec.message.hasError()
        INCLUDED_TYPES.every { String t -> hasMissingTaxAddr(includedResults.get(t).errorMessages) }
    }

    def "receiverInfoReadsPostalTaxOnly"() {
        // receiver-info-reads-postaltax-only: with a PostalTax address AND a different-purpose
        // address carrying clearly different values, get#ReceiverInfo derives
        // direccionReceptor/ciudadReceptor/comunaReceptor from the PostalTax address only.

        when: "get#ReceiverInfo is called for an INCLUDED (require-tax-address) type"
        Map info = callReceiverInfo(twoAddrReceiverPartyId, "Ftdt-33")

        then: "No missing-tax-address error: the PostalTax address satisfied requireTaxAddress"
        !ec.message.hasError()
        !hasMissingTaxAddr(info.errorMessages)

        and: "Address fields derive from the PostalTax address, NOT the other-purpose address"
        info.direccionReceptor == "Calle Tributaria 100"
        info.ciudadReceptor == "Santiago"
        // get#ComunaFromGeoId returns Geo.geoName for the PostalTax stateProvinceGeoId (CHL_13123).
        info.comunaReceptor == TAX_COMUNA_NAME

        and: "None of the distinctive other-purpose values leaked into the receiver info"
        info.direccionReceptor != "Avenida Otra 999"
        info.ciudadReceptor != "Valparaíso"
        info.comunaReceptor != "Santiago"   // other-purpose used CHL_13101 == Santiago
    }

    def "unknownOrgWritesPostalTax"() {
        // unknown-org-writes-postaltax: create#UnknownOrganization stores the supplied address under
        // contactMechPurposeId 'PostalTax'.

        when: "create#UnknownOrganization is called with address inputs"
        // Clear any non-fatal messages left by fixture setup so the success gate below reflects only this call.
        // CREATED_ORG_RUT carries a VALID mod-11 DV ('K'): the check#Rut EECA on PartyIdentification create
        // validates the DV and marks the transaction rollback-only on an invalid one, which would otherwise
        // surface here as ec.message.hasError() == true.
        ec.message.clearAll()
        Map result = ec.service.sync().name("mchile.GeneralServices.create#UnknownOrganization")
            .parameters([
                ownerPartyId: ownerPartyId,
                organizationName: "Org Desconocida PostalTax",
                taxOrganizationName: "Org Desconocida PostalTax",
                idValue: CREATED_ORG_RUT,
                comuna: TAX_COMUNA_NAME,
                ciudad: "Santiago",
                direccion: "Calle Generada 200",
                semaphorePartyId: ownerPartyId
            ]).call()
        String createdPartyId = result?.partyId
        if (createdPartyId) createdPartyIds.add(createdPartyId)

        then: "An organization party was created without error"
        !ec.message.hasError()
        createdPartyId != null

        when: "The party's PostalTax address is queried via PartyContactMech"
        List<EntityValue> postalTaxMechs = ec.entity.find("mantle.party.contact.PartyContactMech")
            .condition("partyId", createdPartyId)
            .condition("contactMechPurposeId", "PostalTax")
            .conditionDate("fromDate", "thruDate", ec.user.nowTimestamp)
            .list()

        then: "Exactly one active PostalTax PartyContactMech exists"
        postalTaxMechs.size() == 1

        and: "The stored PostalAddress carries the supplied address/comuna data"
        EntityValue postalAddr = ec.entity.find("mantle.party.contact.PostalAddress")
            .condition("contactMechId", postalTaxMechs[0].contactMechId).one()
        postalAddr != null
        postalAddr.address1 == "Calle Generada 200"
        postalAddr.city == "Santiago"
        postalAddr.stateProvinceGeoId == TAX_COMUNA_GEO_ID   // resolved from comuna name "Providencia"
        postalAddr.countryGeoId == "CHL"
    }

    // ==================== Helper methods ====================

    /** Call get#ReceiverInfo with failOnError=false so errorMessages is returned instead of thrown. */
    private Map callReceiverInfo(String receiverPartyId, String fiscalTaxDocumentTypeEnumId) {
        return ec.service.sync().name("mchile.sii.dte.DteGenerationServices.get#ReceiverInfo")
            .parameters([receiverPartyId: receiverPartyId,
                fiscalTaxDocumentTypeEnumId: fiscalTaxDocumentTypeEnumId, failOnError: false]).call()
    }

    private static boolean hasMissingTaxAddr(Object errorMessages) {
        if (!(errorMessages instanceof List)) return false
        return errorMessages.any { it?.toString()?.contains(MISSING_TAX_ADDR_FRAGMENT) }
    }

    // ==================== Fixture infrastructure ====================

    private void initializeTestData() {
        ec.artifactExecution.disableAuthz()
        try {
            long stamp = System.currentTimeMillis()

            // ---- Owner party (referenced as ownerPartyId / semaphorePartyId by create#UnknownOrganization) ----
            ownerPartyId = "TEST_POSTALTAX_OWNER_${stamp}"
            createOrganization(ownerPartyId, "Test PostalTax Owner Organization", OWNER_RUT, "OrgInternal")

            // ---- Receiver WITH NO PostalTax address (method 1) ----
            noTaxAddrReceiverPartyId = "TEST_POSTALTAX_NOADDR_${stamp}"
            createOrganization(noTaxAddrReceiverPartyId, "Test PostalTax No-Address Receiver",
                NO_TAX_ADDR_RUT, "Customer")
            // Receiver giro (requireGiro types call get#GiroPrimario; failOnError is false in tests
            // anyway, but a primary giro keeps the focus on the address invariant).
            ec.service.sync().name("create#mchile.dte.PartyGiro")
                .parameters([giroId: noTaxAddrReceiverPartyId + "-GIRO", partyId: noTaxAddrReceiverPartyId,
                    isPrimary: "Primario", description: "Giro Receptor sin direccion"]).call()
            if (ec.message.hasError()) ec.message.clearErrors()

            // ---- Receiver WITH a PostalTax address AND a different-purpose address (method 2) ----
            twoAddrReceiverPartyId = "TEST_POSTALTAX_TWOADDR_${stamp}"
            createOrganization(twoAddrReceiverPartyId, "Test PostalTax Two-Address Receiver",
                TWO_ADDR_RUT, "Customer")
            ec.service.sync().name("create#mchile.dte.PartyGiro")
                .parameters([giroId: twoAddrReceiverPartyId + "-GIRO", partyId: twoAddrReceiverPartyId,
                    isPrimary: "Primario", description: "Giro Receptor dos direcciones"]).call()
            if (ec.message.hasError()) ec.message.clearErrors()

            // PostalTax (tributary) address — this is what get#ReceiverInfo MUST read.
            ec.service.sync().name("mantle.party.ContactServices.create#PostalAddress")
                .parameters([
                    partyId: twoAddrReceiverPartyId,
                    contactMechPurposeId: "PostalTax",
                    address1: "Calle Tributaria 100",
                    city: "Santiago",
                    stateProvinceGeoId: TAX_COMUNA_GEO_ID,   // Providencia
                    countryGeoId: "CHL",
                    postalCode: "7500000"
                ]).call()
            if (ec.message.hasError()) ec.message.clearErrors()

            // Other-purpose (NON-tax) address with deliberately DIFFERENT values — must NOT be read.
            // PostalShippingDest is a proven-valid postal purpose in this codebase (CRM tests); the
            // point is only that it is NOT 'PostalTax', so get#ReceiverInfo must ignore it.
            ec.service.sync().name("mantle.party.ContactServices.create#PostalAddress")
                .parameters([
                    partyId: twoAddrReceiverPartyId,
                    contactMechPurposeId: "PostalShippingDest",
                    address1: "Avenida Otra 999",
                    city: "Valparaíso",
                    stateProvinceGeoId: "CHL_13101",         // Santiago — distinct from the tax comuna
                    countryGeoId: "CHL",
                    postalCode: "2340000"
                ]).call()
            if (ec.message.hasError()) ec.message.clearErrors()

            logger.info("PostalTax contract test data initialized: owner=${ownerPartyId}, " +
                "noAddr=${noTaxAddrReceiverPartyId}, twoAddr=${twoAddrReceiverPartyId}")
        } finally {
            ec.artifactExecution.enableAuthz()
        }
    }

    private void createOrganization(String partyId, String organizationName, String rut, String roleTypeId) {
        ec.service.sync().name("create#mantle.party.Party")
            .parameters([partyId: partyId, partyTypeEnumId: "PtyOrganization", disabled: "N"]).call()
        ec.service.sync().name("create#mantle.party.Organization")
            .parameters([partyId: partyId, organizationName: organizationName]).call()
        if (ec.message.hasError()) {
            ec.message.clearErrors()
            throw new Exception("Could not create test party ${partyId}")
        }
        createdPartyIds.add(partyId)

        ec.service.sync().name("create#mantle.party.PartyRole")
            .parameters([partyId: partyId, roleTypeId: roleTypeId]).call()

        ec.service.sync().name("create#mantle.party.PartyIdentification")
            .parameters([partyId: partyId, partyIdTypeEnumId: "PtidNationalTaxId", idValue: rut]).call()
        if (ec.message.hasError()) ec.message.clearErrors()
    }

    private void cleanupTestData() {
        ec.transaction.begin(null)
        ec.artifactExecution.disableAuthz()
        try {
            for (String partyId in createdPartyIds) cleanupPartyDependencies(partyId)
            ec.transaction.commit()
        } catch (Exception e) {
            logger.error("Error during cleanup: ${e.message}", e)
            if (ec.transaction.isTransactionInPlace()) ec.transaction.rollback("Cleanup error", e)
        } finally {
            ec.artifactExecution.enableAuthz()
            ec.message.clearErrors()
        }
    }

    private void cleanupPartyDependencies(String partyId) {
        // Capture this party's contactMechIds up front, then delete dependents -> mech -> base.
        List<String> contactMechIds = ec.entity.find("mantle.party.contact.PartyContactMech")
            .condition("partyId", partyId).list()*.contactMechId
        if (contactMechIds) {
            ec.entity.find("mantle.party.contact.PostalAddress")
                .condition("contactMechId", "in", contactMechIds).deleteAll()
            ec.entity.find("mantle.party.contact.PartyContactMech")
                .condition("partyId", partyId).deleteAll()
            ec.entity.find("mantle.party.contact.ContactMech")
                .condition("contactMechId", "in", contactMechIds).deleteAll()
        }
        ec.entity.find("mchile.dte.PartyGiro").condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.PartyIdentification").condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.PartyRole").condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.Organization").condition("partyId", partyId).deleteAll()
        ec.entity.find("mantle.party.Party").condition("partyId", partyId).deleteAll()
    }
}
