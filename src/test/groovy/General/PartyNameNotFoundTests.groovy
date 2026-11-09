package General

/*
 * This software is in the public domain under CC0 1.0 Universal plus a
 * Grant of Patent License.
 *
 * To the extent possible under law, the author(s) have dedicated all
 * copyright and related and neighboring rights to this software to the
 * public domain worldwide. This software is distributed without any
 * warranty.
 *
 * You should have received a copy of the CC0 Public Domain Dedication
 * along with this software (see the LICENSE.md file). If not, see
 * <http://creativecommons.org/publicdomain/zero/1.0/>.
 */

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification

/**
 * Ticket 107548: mchile.GeneralServices.get#PartyName NPEs when the entity-find-one for
 * mantle.party.Party returns null (e.g. partyId not found, or not visible under the caller's
 * EntityFilter scope). This regression guard confirms the service returns partyName="" instead
 * of throwing a NullPointerException.
 */
class PartyNameNotFoundTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(PartyNameNotFoundTests.class)
    @Shared ExecutionContext ec

    def setupSpec() {
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
    }

    def cleanupSpec() {
        ec.user.logoutUser()
    }

    def setup() {
        ec.message.clearAll()
        ec.artifactExecution.disableAuthz()
        ec.transaction.begin(null)
    }

    def cleanup() {
        if (ec.message.hasError()) {
            logger.warn("Unexpected errors in test: ${ec.message.getErrorsString()}")
        }
        ec.artifactExecution.enableAuthz()
        ec.transaction.rollback("test cleanup", null)
    }

    def "001 - get#PartyName returns empty string (not an NPE) for a non-existent partyId"() {
        when:
        Map responseMap = ec.service.sync().name("mchile.GeneralServices.get#PartyName")
                .parameters([partyId: "TEST-107548-NONEXISTENT-PARTY"])
                .call()

        then:
        notThrown(Exception)
        !ec.message.hasError()
        responseMap.partyName == ""
    }
}
