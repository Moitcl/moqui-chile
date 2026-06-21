package contracts

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.moqui.entity.EntityValue
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

import java.sql.Timestamp

/* Data-contract test for `ftd-sii-action-deadline`.
   See runtime/component/MoquiChile/.agent-os/contracts/ftd-sii-action-deadline.yml

   Contract: a received DTE's SII action deadline (fechaLimiteAccionSii) is fechaRecepcionSii
   truncated to LOCAL midnight + 9 calendar days, with null -> null. The single calculator is
   mchile.sii.dte.DteInternalServices.calculate#FechaLimiteAccionSii
   (DteInternalServices.xml:702-737); the run-before EECA `FechaLimiteAccionSii`
   (entity/Dte.eecas.xml) maintains the persisted field on every create/update of
   mchile.dte.FiscalTaxDocumentAttributes.

   This class MUTATES (the EECA test creates rows), so ONLY this class uses a per-test transaction:
   setup() begins, cleanup() rolls back (rollback takes String, Throwable). The two pure-calculator
   tests are tx-safe under that wrapper too.

   Covers the contract invariants:
   - deadline-is-recepcion-plus-9-days   -> deadlineIsRecepcionPlusNineDays
   - null-recepcion-yields-null-deadline -> nullRecepcionYieldsNullDeadline
   - eeca-maintains-attribute-on-write   -> eecaMaintainsAttributeOnWrite

   Mirrors contracts/SiiReceptionEstadoCodesContractTests.groovy:
   - extends spock.lang.Specification; login "john.doe"/"moqui"; disableAuthz(); clearAll() in setup() */

class FtdSiiActionDeadlineContractTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(FtdSiiActionDeadlineContractTests.class)
    @Shared ExecutionContext ec

    static final String CALC = "mchile.sii.dte.DteInternalServices.calculate#FechaLimiteAccionSii"

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        ec.artifactExecution.disableAuthz()
    }

    def cleanupSpec() {
        ec.destroy()
    }

    def setup() {
        ec.message.clearAll()
        ec.transaction.begin(null)
    }

    def cleanup() {
        ec.transaction.rollback("test cleanup", null)
    }

    def "deadlineIsRecepcionPlusNineDays"() {
        when: "the calculator is called with a recepcion timestamp mid-day"
        Map result = ec.service.sync().name(CALC)
                .parameters([fechaRecepcionSii: Timestamp.valueOf('2026-04-02 10:30:00')]).call()

        then: "the deadline is local midnight of the recepcion day + 9 days"
        !ec.message.hasError()
        result.fechaLimiteAccionSii == Timestamp.valueOf('2026-04-11 00:00:00')
    }

    def "nullRecepcionYieldsNullDeadline"() {
        when: "the calculator is called with a null recepcion"
        Map result = ec.service.sync().name(CALC)
                .parameters([fechaRecepcionSii: null]).call()

        then: "no deadline is produced and no error is raised"
        !ec.message.hasError()
        result.fechaLimiteAccionSii == null
    }

    def "eecaMaintainsAttributeOnWrite"() {
        given: "a minimal FiscalTaxDocument (only the not-null fields set) to anchor the attributes PK"
        // FiscalTaxDocument not-null fields (entity/DteEntities.xml): issuerPartyId,
        // issuerPartyIdValue, fiscalTaxDocumentTypeEnumId, fiscalTaxDocumentNumber.
        // issuerPartyIdTypeEnumId + date have defaults. EntityECA disabled for the FTD create only;
        // re-enabled before the attributes create so the FechaLimiteAccionSii EECA can run.
        String ftdId = 'TEST-FTD-DEADLINE-1'
        ec.artifactExecution.disableEntityEca()
        ec.service.sync().name("create#mchile.dte.FiscalTaxDocument")
                .parameters([fiscalTaxDocumentId: ftdId,
                             issuerPartyId: 'TEST-ISSUER-DEADLINE',
                             issuerPartyIdTypeEnumId: 'PtidNationalTaxId',
                             issuerPartyIdValue: '11111111-1',
                             fiscalTaxDocumentTypeEnumId: 'Ftdt-33',
                             fiscalTaxDocumentNumber: 1])
                .disableAuthz().call()
        ec.artifactExecution.enableEntityEca()
        assert !ec.message.hasError() : "FiscalTaxDocument create raised: ${ec.message.errorsString}"

        when: "an attributes row with fechaRecepcionSii is created (the run-before EECA fires)"
        ec.service.sync().name("create#mchile.dte.FiscalTaxDocumentAttributes")
                .parameters([fiscalTaxDocumentId: ftdId,
                             fechaRecepcionSii: Timestamp.valueOf('2026-05-01 14:00:00')])
                .disableAuthz().call()

        then: "no error, and the EECA persisted fechaLimiteAccionSii = recepcion midnight + 9 days"
        !ec.message.hasError()
        EntityValue attrs = ec.entity.find("mchile.dte.FiscalTaxDocumentAttributes")
                .condition("fiscalTaxDocumentId", ftdId).one()
        attrs != null
        attrs.fechaLimiteAccionSii == Timestamp.valueOf('2026-05-10 00:00:00')
    }
}
