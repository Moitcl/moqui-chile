package DocumentStorage

import spock.lang.Specification
import spock.lang.Shared
import spock.lang.Unroll
import org.moqui.Moqui
import org.moqui.context.ExecutionContext

/**
 * Tests for the document storage URL resolution service.
 * Verifies that get#DocumentStorageBaseUrl correctly resolves storage URLs
 * based on environment variables, PartySettings, and tenant hierarchy.
 *
 * COMPLIANCE: Agent OS Testing Guidelines
 * - Per-test setup/cleanup with proper transaction management
 * - Entity auto-services for all data operations
 * - Manual entity deletion in dependency order
 * - Error clearing and proper test isolation
 */
class DocumentStorageUrlSpec extends Specification {

    @Shared ExecutionContext ec
    @Shared String testPartyId
    @Shared String testTenantPartyId
    @Shared String testChildPartyId

    def setupSpec() {
        ec = Moqui.getExecutionContext()

        // Login with existing test user if needed
        if (!ec.user.userId) {
            boolean loginSuccess = ec.user.loginUser("john.doe", "moqui")
            if (!loginSuccess) {
                throw new RuntimeException("Failed to login - ensure test data is loaded with correct data types (moquichile-test)")
            }
        }
    }

    def cleanupSpec() {
        ec.user.logoutUser()
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
        boolean transactionBegun = ec.transaction.begin()
        if (!transactionBegun) {
            ec.logger.warn("Could not begin transaction for test")
        }
        ec.artifactExecution.disableAuthz()
        createTestParties()
    }

    def cleanup() {
        try {
            cleanupTestData()
            if (ec.transaction.isTransactionInPlace()) {
                ec.transaction.commit()
            }
        } catch (Exception e) {
            ec.logger.warn("Error during test cleanup: ${e.message}", e)
            if (ec.transaction.isTransactionInPlace()) {
                ec.transaction.rollback(null, null)
            }
        } finally {
            ec.artifactExecution.enableAuthz()
            ec.message.clearErrors()
        }
    }

    private void createTestParties() {
        // Create a test tenant party
        def tenantResult = ec.service.sync().name("mantle.party.PartyServices.create#Organization")
            .parameters([organizationName: "Test Tenant Org", roleTypeId: "OrgInternal"])
            .call()
        testTenantPartyId = tenantResult.partyId

        // Create a test party
        def partyResult = ec.service.sync().name("mantle.party.PartyServices.create#Organization")
            .parameters([organizationName: "Test Org", roleTypeId: "OrgInternal"])
            .call()
        testPartyId = partyResult.partyId

        // Create party relationship for tenant hierarchy
        ec.service.sync().name("create#mantle.party.PartyRelationship")
            .parameters([
                fromPartyId: testTenantPartyId,
                toPartyId: testPartyId,
                relationshipTypeEnumId: "PrtOrgRollup",
                fromRoleTypeId: "OrgInternal",
                toRoleTypeId: "OrgInternal"
            ]).call()

        // Create a child party
        def childResult = ec.service.sync().name("mantle.party.PartyServices.create#Organization")
            .parameters([organizationName: "Test Child Org", roleTypeId: "OrgInternal"])
            .call()
        testChildPartyId = childResult.partyId

        // Create party relationship for child
        ec.service.sync().name("create#mantle.party.PartyRelationship")
            .parameters([
                fromPartyId: testPartyId,
                toPartyId: testChildPartyId,
                relationshipTypeEnumId: "PrtOrgRollup",
                fromRoleTypeId: "OrgInternal",
                toRoleTypeId: "OrgInternal"
            ]).call()
    }

    private void cleanupTestData() {
        // Delete party settings
        ec.entity.find("mantle.party.PartySettingValue")
            .condition("partyId", "in", [testPartyId, testTenantPartyId, testChildPartyId].findAll())
            .deleteAll()

        // Delete party relationships
        ec.entity.find("mantle.party.PartyRelationship")
            .condition("fromPartyId", "in", [testPartyId, testTenantPartyId].findAll())
            .deleteAll()
        ec.entity.find("mantle.party.PartyRelationship")
            .condition("toPartyId", "in", [testPartyId, testChildPartyId].findAll())
            .deleteAll()

        // Delete parties
        [testChildPartyId, testPartyId, testTenantPartyId].findAll().each { partyId ->
            ec.entity.find("mantle.party.PartyRole").condition("partyId", partyId).deleteAll()
            ec.entity.find("mantle.party.Organization").condition("partyId", partyId).deleteAll()
            ec.entity.find("mantle.party.Party").condition("partyId", partyId).deleteAll()
        }
    }

    def "should return default baseUrl when no party setting exists"() {
        when:
        def result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#DocumentStorageBaseUrl")
            .parameters([partyId: testPartyId])
            .call()

        then:
        result.baseUrl != null
        // Should return the default from environment variable or hardcoded default
        result.baseUrl.startsWith("dbresource://") || result.baseUrl.startsWith("aws3://")
        result.tenantPartyId != null
    }

    def "should return custom baseUrl when party setting is configured"() {
        given:
        def customUrl = "aws3://custom-bucket/dte-docs"
        ec.service.sync().name("create#mantle.party.PartySettingValue")
            .parameters([
                partyId: testPartyId,
                partySettingTypeId: "moit.dte.DocumentStorageBaseUrl",
                settingValue: customUrl
            ]).call()

        when:
        def result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#DocumentStorageBaseUrl")
            .parameters([partyId: testPartyId])
            .call()

        then:
        result.baseUrl == customUrl
    }

    def "should inherit setting from parent party when child has no setting"() {
        given:
        def parentUrl = "aws3://parent-bucket/dte-docs"
        ec.service.sync().name("create#mantle.party.PartySettingValue")
            .parameters([
                partyId: testPartyId,
                partySettingTypeId: "moit.dte.DocumentStorageBaseUrl",
                settingValue: parentUrl
            ]).call()

        when:
        def result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#DocumentStorageBaseUrl")
            .parameters([partyId: testChildPartyId])
            .call()

        then:
        result.baseUrl == parentUrl
    }

    def "should resolve environment variable reference in setting value"() {
        given:
        // The setting references the environment variable
        ec.service.sync().name("create#mantle.party.PartySettingValue")
            .parameters([
                partyId: testPartyId,
                partySettingTypeId: "moit.dte.DocumentStorageBaseUrl",
                settingValue: '${MOIT_DTE_BUCKET_LOCATION}'
            ]).call()

        when:
        def result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#DocumentStorageBaseUrl")
            .parameters([partyId: testPartyId])
            .call()

        then:
        // Should resolve the variable to the actual value (dbresource or aws3 depending on env)
        result.baseUrl != null
        !result.baseUrl.contains('${')
    }

    def "should return tenantPartyId in result"() {
        when:
        def result = ec.service.sync().name("mchile.sii.dte.DteInternalServices.get#DocumentStorageBaseUrl")
            .parameters([partyId: testChildPartyId])
            .call()

        then:
        result.tenantPartyId != null
    }
}
