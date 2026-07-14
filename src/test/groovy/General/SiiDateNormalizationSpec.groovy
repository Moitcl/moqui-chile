package General

import spock.lang.Specification
import spock.lang.Shared
import spock.lang.Unroll
import org.moqui.Moqui
import org.moqui.context.ExecutionContext

/**
 * Unit tests for mchile.sii.dte.DteInternalServices.normalize#SiiDate (ticket 103301).
 *
 * The service normalizes an SII date string to ISO AAAA-MM-DD, accepting an
 * already-ISO value or a dd-MM-yyyy / dd/MM/yyyy value (single-digit day/month
 * allowed), and marks valid=false for anything it does not recognize. Empty and
 * null inputs are allowed (valid=true, value passed through). Pure logic — no DB
 * fixtures required.
 */
class SiiDateNormalizationSpec extends Specification {

    @Shared ExecutionContext ec

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        if (!ec.user.userId) {
            boolean ok = ec.user.loginUser('john.doe', 'moqui')
            if (!ok) throw new RuntimeException('Login failed; ensure base test data loaded')
        }
    }

    def cleanupSpec() {
        ec.user.logoutUser()
        ec.destroy()
    }

    @Unroll
    def "normalizeSiiDate(#input) -> value=#expectedValue valid=#expectedValid"() {
        when:
        Map r = ec.service.sync().name('mchile.sii.dte.DteInternalServices.normalize#SiiDate')
                .parameter('value', input).disableAuthz().call()

        then:
        r.valid == expectedValid
        r.value == expectedValue

        where:
        input          || expectedValue | expectedValid
        '2026-07-09'   || '2026-07-09'  | true   // already ISO
        '03-08-2006'   || '2006-08-03'  | true   // dd-MM-yyyy
        '3-8-2006'     || '2006-08-03'  | true   // single-digit d/m
        '03/08/2006'   || '2006-08-03'  | true   // dd/MM/yyyy
        ''             || ''            | true   // empty allowed
        null           || null          | true   // null allowed
        'agosto 2006'  || 'agosto 2006' | false  // unrecognized text
        '2006/13/40'   || '2006/13/40'  | false  // not dd/MM/yyyy, not ISO
    }
}
