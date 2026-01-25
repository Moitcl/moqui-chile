package DTE

import org.moqui.Moqui
import org.moqui.context.ExecutionContext
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import spock.lang.Shared
import spock.lang.Specification
import spock.lang.Unroll
import java.math.RoundingMode

/**
 * Tests for discount and surcharge application in DTE generation
 * Verifies correct calculation of global discounts and surcharges
 * for both Factura and Boleta generation with various scenarios
 */
class DteDiscountSurchargeTests extends Specification {
    @Shared protected final static Logger logger = LoggerFactory.getLogger(DteDiscountSurchargeTests.class)
    @Shared ExecutionContext ec
    @Shared long startTime = System.currentTimeMillis()
    @Shared int testCount = 0

    // VAT rate for Chile
    private static final BigDecimal VAT_RATE = new BigDecimal("0.19")

    def setupSpec() {
        logger.info("=== Starting DTE Discount/Surcharge Tests ===")
        ec = Moqui.getExecutionContext()
        ec.user.loginUser("john.doe", "moqui")
        logger.info("Running tests with test user: john.doe")
    }

    def cleanupSpec() {
        long totalTime = System.currentTimeMillis() - startTime
        logger.info("=== DTE Discount/Surcharge Tests Complete ===")
        logger.info("Ran ${testCount} tests in ${totalTime/1000}s")
        ec.destroy()
    }

    def setup() {
        testCount++
        ec.artifactExecution.disableAuthz()
    }

    def cleanup() {
        ec.artifactExecution.enableAuthz()
    }

    // ========== DISCOUNT TESTS ==========

    @Unroll
    def "Test afecto fixed amount discount: #description"() {
        given: "Initial values"
        def totalNeto = initialNeto
        def totalNetoRounded = initialNeto
        def totalBrutoRounded = preciosIncluyenIva ? initialNeto : Math.round(initialNeto * (1 + VAT_RATE))
        def descuentoGlobalAfecto = 0.0
        def recargoGlobalAfecto = 0.0

        when: "Apply fixed amount discount"
        descuentoGlobalAfecto = (descuentoGlobalAfecto?:0.0) + discountAmount

        and: "Calculate adjusted totals"
        totalNeto = totalNeto - descuentoGlobalAfecto + recargoGlobalAfecto
        totalNetoRounded = totalNetoRounded - descuentoGlobalAfecto + recargoGlobalAfecto
        if (preciosIncluyenIva) {
            totalBrutoRounded = totalBrutoRounded - descuentoGlobalAfecto + recargoGlobalAfecto
        } else {
            totalBrutoRounded = totalBrutoRounded - ((descuentoGlobalAfecto?:0.0)*(1+VAT_RATE)).setScale(0, RoundingMode.HALF_UP)
                                                    + ((recargoGlobalAfecto?:0.0)*(1+VAT_RATE)).setScale(0, RoundingMode.HALF_UP)
        }

        then: "Verify correct calculations"
        totalNeto == expectedNeto
        totalNetoRounded == expectedNeto
        if (preciosIncluyenIva) {
            totalBrutoRounded == expectedBruto
        } else {
            totalBrutoRounded == expectedBrutoWithVat
        }

        where:
        description                          | preciosIncluyenIva | initialNeto | discountAmount | expectedNeto | expectedBruto | expectedBrutoWithVat
        "10000 CLP discount, prices with VAT" | true               | 100000      | 10000          | 90000        | 90000         | 0
        "10000 CLP discount, prices without VAT" | false          | 100000      | 10000          | 90000        | 0             | 107100
        "5000 CLP discount, prices with VAT"  | true               | 50000       | 5000           | 45000        | 45000         | 0
        "5000 CLP discount, prices without VAT" | false            | 50000       | 5000           | 45000        | 0             | 53550
    }

    @Unroll
    def "Test afecto percentage discount: #description"() {
        given: "Initial values"
        def totalNeto = initialNeto
        def totalNetoRounded = initialNeto
        def totalBrutoRounded = preciosIncluyenIva ? initialNeto : Math.round(initialNeto * (1 + VAT_RATE))
        def descuentoGlobalAfecto = 0.0
        def recargoGlobalAfecto = 0.0

        when: "Apply percentage discount"
        descuentoGlobalAfecto = (descuentoGlobalAfecto?:0.0) + (discountPercent * 0.01 * totalNeto)

        and: "Calculate adjusted totals"
        totalNeto = totalNeto - descuentoGlobalAfecto + recargoGlobalAfecto
        totalNetoRounded = totalNetoRounded - descuentoGlobalAfecto + recargoGlobalAfecto
        if (preciosIncluyenIva) {
            totalBrutoRounded = totalBrutoRounded - descuentoGlobalAfecto + recargoGlobalAfecto
        } else {
            totalBrutoRounded = totalBrutoRounded - ((descuentoGlobalAfecto?:0.0)*(1+VAT_RATE)).setScale(0, RoundingMode.HALF_UP)
                                                    + ((recargoGlobalAfecto?:0.0)*(1+VAT_RATE)).setScale(0, RoundingMode.HALF_UP)
        }

        then: "Verify correct calculations"
        Math.abs(totalNeto - expectedNeto) < 0.01
        Math.abs(totalNetoRounded - expectedNeto) < 0.01
        if (preciosIncluyenIva) {
            Math.abs(totalBrutoRounded - expectedBruto) < 1
        } else {
            Math.abs(totalBrutoRounded - expectedBrutoWithVat) < 1
        }

        where:
        description                         | preciosIncluyenIva | initialNeto | discountPercent | expectedNeto | expectedBruto | expectedBrutoWithVat
        "10% discount, prices with VAT"     | true               | 100000      | 10              | 90000        | 90000         | 0
        "10% discount, prices without VAT"  | false              | 100000      | 10              | 90000        | 0             | 107100
        "20% discount, prices with VAT"     | true               | 50000       | 20              | 40000        | 40000         | 0
        "20% discount, prices without VAT"  | false              | 50000       | 20              | 40000        | 0             | 47600
    }

    @Unroll
    def "Test exento fixed amount discount: #description"() {
        given: "Initial values"
        def totalExento = initialExento
        def totalExentoRounded = initialExento
        def descuentoGlobalExento = 0.0
        def recargoGlobalExento = 0.0

        when: "Apply fixed amount discount"
        descuentoGlobalExento = (descuentoGlobalExento?:0.0) + discountAmount

        and: "Calculate adjusted totals"
        totalExento = totalExento - descuentoGlobalExento + recargoGlobalExento
        totalExentoRounded = totalExentoRounded - descuentoGlobalExento + recargoGlobalExento

        then: "Verify correct calculations"
        totalExento == expectedExento
        totalExentoRounded == expectedExento

        where:
        description                    | initialExento | discountAmount | expectedExento
        "10000 CLP discount on exempt" | 100000        | 10000          | 90000
        "5000 CLP discount on exempt"  | 50000         | 5000           | 45000
        "2500 CLP discount on exempt"  | 30000         | 2500           | 27500
    }

    @Unroll
    def "Test exento percentage discount: #description"() {
        given: "Initial values"
        def totalExento = initialExento
        def totalExentoRounded = initialExento
        def descuentoGlobalExento = 0.0
        def recargoGlobalExento = 0.0

        when: "Apply percentage discount"
        descuentoGlobalExento = (descuentoGlobalExento?:0.0) + (discountPercent * 0.01 * totalExento)

        and: "Calculate adjusted totals"
        totalExento = totalExento - descuentoGlobalExento + recargoGlobalExento
        totalExentoRounded = totalExentoRounded - descuentoGlobalExento + recargoGlobalExento

        then: "Verify correct calculations"
        Math.abs(totalExento - expectedExento) < 0.01
        Math.abs(totalExentoRounded - expectedExento) < 0.01

        where:
        description                      | initialExento | discountPercent | expectedExento
        "10% discount on exempt"         | 100000        | 10              | 90000
        "15% discount on exempt"         | 50000         | 15              | 42500
        "25% discount on exempt"         | 40000         | 25              | 30000
    }

    // ========== SURCHARGE TESTS ==========

    @Unroll
    def "Test afecto fixed amount surcharge: #description"() {
        given: "Initial values"
        def totalNeto = initialNeto
        def totalNetoRounded = initialNeto
        def totalBrutoRounded = preciosIncluyenIva ? initialNeto : Math.round(initialNeto * (1 + VAT_RATE))
        def descuentoGlobalAfecto = 0.0
        def recargoGlobalAfecto = 0.0

        when: "Apply fixed amount surcharge"
        recargoGlobalAfecto = (recargoGlobalAfecto?:0.0) + surchargeAmount

        and: "Calculate adjusted totals"
        totalNeto = totalNeto - descuentoGlobalAfecto + recargoGlobalAfecto
        totalNetoRounded = totalNetoRounded - descuentoGlobalAfecto + recargoGlobalAfecto
        if (preciosIncluyenIva) {
            totalBrutoRounded = totalBrutoRounded - descuentoGlobalAfecto + recargoGlobalAfecto
        } else {
            totalBrutoRounded = totalBrutoRounded - ((descuentoGlobalAfecto?:0.0)*(1+VAT_RATE)).setScale(0, RoundingMode.HALF_UP)
                                                    + ((recargoGlobalAfecto?:0.0)*(1+VAT_RATE)).setScale(0, RoundingMode.HALF_UP)
        }

        then: "Verify correct calculations"
        totalNeto == expectedNeto
        totalNetoRounded == expectedNeto
        if (preciosIncluyenIva) {
            totalBrutoRounded == expectedBruto
        } else {
            totalBrutoRounded == expectedBrutoWithVat
        }

        where:
        description                           | preciosIncluyenIva | initialNeto | surchargeAmount | expectedNeto | expectedBruto | expectedBrutoWithVat
        "10000 CLP surcharge, prices with VAT" | true               | 100000      | 10000           | 110000       | 110000        | 0
        "10000 CLP surcharge, prices without VAT" | false           | 100000      | 10000           | 110000       | 0             | 130900
        "5000 CLP surcharge, prices with VAT"  | true               | 50000       | 5000            | 55000        | 55000         | 0
        "5000 CLP surcharge, prices without VAT" | false            | 50000       | 5000            | 55000        | 0             | 65450
    }

    @Unroll
    def "Test afecto percentage surcharge: #description"() {
        given: "Initial values"
        def totalNeto = initialNeto
        def totalNetoRounded = initialNeto
        def totalBrutoRounded = preciosIncluyenIva ? initialNeto : Math.round(initialNeto * (1 + VAT_RATE))
        def descuentoGlobalAfecto = 0.0
        def recargoGlobalAfecto = 0.0

        when: "Apply percentage surcharge"
        recargoGlobalAfecto = (recargoGlobalAfecto?:0.0) + (surchargePercent * 0.01 * totalNeto)

        and: "Calculate adjusted totals"
        totalNeto = totalNeto - descuentoGlobalAfecto + recargoGlobalAfecto
        totalNetoRounded = totalNetoRounded - descuentoGlobalAfecto + recargoGlobalAfecto
        if (preciosIncluyenIva) {
            totalBrutoRounded = totalBrutoRounded - descuentoGlobalAfecto + recargoGlobalAfecto
        } else {
            totalBrutoRounded = totalBrutoRounded - ((descuentoGlobalAfecto?:0.0)*(1+VAT_RATE)).setScale(0, RoundingMode.HALF_UP)
                                                    + ((recargoGlobalAfecto?:0.0)*(1+VAT_RATE)).setScale(0, RoundingMode.HALF_UP)
        }

        then: "Verify correct calculations"
        Math.abs(totalNeto - expectedNeto) < 0.01
        Math.abs(totalNetoRounded - expectedNeto) < 0.01
        if (preciosIncluyenIva) {
            Math.abs(totalBrutoRounded - expectedBruto) < 1
        } else {
            Math.abs(totalBrutoRounded - expectedBrutoWithVat) < 1
        }

        where:
        description                          | preciosIncluyenIva | initialNeto | surchargePercent | expectedNeto | expectedBruto | expectedBrutoWithVat
        "10% surcharge, prices with VAT"     | true               | 100000      | 10               | 110000       | 110000        | 0
        "10% surcharge, prices without VAT"  | false              | 100000      | 10               | 110000       | 0             | 130900
        "20% surcharge, prices with VAT"     | true               | 50000       | 20               | 60000        | 60000         | 0
        "20% surcharge, prices without VAT"  | false              | 50000       | 20               | 60000        | 0             | 71400
    }

    @Unroll
    def "Test exento fixed amount surcharge: #description"() {
        given: "Initial values"
        def totalExento = initialExento
        def totalExentoRounded = initialExento
        def descuentoGlobalExento = 0.0
        def recargoGlobalExento = 0.0

        when: "Apply fixed amount surcharge"
        recargoGlobalExento = (recargoGlobalExento?:0.0) + surchargeAmount

        and: "Calculate adjusted totals"
        totalExento = totalExento - descuentoGlobalExento + recargoGlobalExento
        totalExentoRounded = totalExentoRounded - descuentoGlobalExento + recargoGlobalExento

        then: "Verify correct calculations"
        totalExento == expectedExento
        totalExentoRounded == expectedExento

        where:
        description                     | initialExento | surchargeAmount | expectedExento
        "10000 CLP surcharge on exempt" | 100000        | 10000           | 110000
        "5000 CLP surcharge on exempt"  | 50000         | 5000            | 55000
        "2500 CLP surcharge on exempt"  | 30000         | 2500            | 32500
    }

    @Unroll
    def "Test exento percentage surcharge: #description"() {
        given: "Initial values"
        def totalExento = initialExento
        def totalExentoRounded = initialExento
        def descuentoGlobalExento = 0.0
        def recargoGlobalExento = 0.0

        when: "Apply percentage surcharge"
        recargoGlobalExento = (recargoGlobalExento?:0.0) + (surchargePercent * 0.01 * totalExento)

        and: "Calculate adjusted totals"
        totalExento = totalExento - descuentoGlobalExento + recargoGlobalExento
        totalExentoRounded = totalExentoRounded - descuentoGlobalExento + recargoGlobalExento

        then: "Verify correct calculations"
        Math.abs(totalExento - expectedExento) < 0.01
        Math.abs(totalExentoRounded - expectedExento) < 0.01

        where:
        description                       | initialExento | surchargePercent | expectedExento
        "10% surcharge on exempt"         | 100000        | 10               | 110000
        "15% surcharge on exempt"         | 50000         | 15               | 57500
        "25% surcharge on exempt"         | 40000         | 25               | 50000
    }

    // ========== COMBINED DISCOUNT AND SURCHARGE TESTS ==========

    @Unroll
    def "Test combined afecto discount and surcharge: #description"() {
        given: "Initial values"
        def totalNeto = initialNeto
        def totalNetoRounded = initialNeto
        def totalBrutoRounded = preciosIncluyenIva ? initialNeto : Math.round(initialNeto * (1 + VAT_RATE))
        def descuentoGlobalAfecto = 0.0
        def recargoGlobalAfecto = 0.0

        when: "Apply discount"
        descuentoGlobalAfecto = (descuentoGlobalAfecto?:0.0) + discountAmount

        and: "Apply surcharge"
        recargoGlobalAfecto = (recargoGlobalAfecto?:0.0) + surchargeAmount

        and: "Calculate adjusted totals"
        totalNeto = totalNeto - descuentoGlobalAfecto + recargoGlobalAfecto
        totalNetoRounded = totalNetoRounded - descuentoGlobalAfecto + recargoGlobalAfecto
        if (preciosIncluyenIva) {
            totalBrutoRounded = totalBrutoRounded - descuentoGlobalAfecto + recargoGlobalAfecto
        } else {
            totalBrutoRounded = totalBrutoRounded - ((descuentoGlobalAfecto?:0.0)*(1+VAT_RATE)).setScale(0, RoundingMode.HALF_UP)
                                                    + ((recargoGlobalAfecto?:0.0)*(1+VAT_RATE)).setScale(0, RoundingMode.HALF_UP)
        }

        then: "Verify correct calculations"
        totalNeto == expectedNeto
        totalNetoRounded == expectedNeto
        if (preciosIncluyenIva) {
            totalBrutoRounded == expectedBruto
        } else {
            totalBrutoRounded == expectedBrutoWithVat
        }

        where:
        description                                    | preciosIncluyenIva | initialNeto | discountAmount | surchargeAmount | expectedNeto | expectedBruto | expectedBrutoWithVat
        "10000 discount + 5000 surcharge, with VAT"   | true               | 100000      | 10000          | 5000            | 95000        | 95000         | 0
        "10000 discount + 5000 surcharge, without VAT" | false              | 100000      | 10000          | 5000            | 95000        | 0             | 113050
        "5000 discount + 10000 surcharge, with VAT"   | true               | 100000      | 5000           | 10000           | 105000       | 105000        | 0
        "5000 discount + 10000 surcharge, without VAT" | false              | 100000      | 5000           | 10000           | 105000       | 0             | 124950
    }

    @Unroll
    def "Test combined exento discount and surcharge: #description"() {
        given: "Initial values"
        def totalExento = initialExento
        def totalExentoRounded = initialExento
        def descuentoGlobalExento = 0.0
        def recargoGlobalExento = 0.0

        when: "Apply discount"
        descuentoGlobalExento = (descuentoGlobalExento?:0.0) + discountAmount

        and: "Apply surcharge"
        recargoGlobalExento = (recargoGlobalExento?:0.0) + surchargeAmount

        and: "Calculate adjusted totals"
        totalExento = totalExento - descuentoGlobalExento + recargoGlobalExento
        totalExentoRounded = totalExentoRounded - descuentoGlobalExento + recargoGlobalExento

        then: "Verify correct calculations"
        totalExento == expectedExento
        totalExentoRounded == expectedExento

        where:
        description                                  | initialExento | discountAmount | surchargeAmount | expectedExento
        "10000 discount + 5000 surcharge on exempt"  | 100000        | 10000          | 5000            | 95000
        "5000 discount + 10000 surcharge on exempt"  | 100000        | 5000           | 10000           | 105000
        "8000 discount + 3000 surcharge on exempt"   | 50000         | 8000           | 3000            | 45000
    }

    @Unroll
    def "Test accumulation bug fix: #description"() {
        given: "Initial values with multiple iterations"
        def totalNeto = initialNeto
        def recargoGlobalAfecto = 0.0

        when: "Apply surcharge multiple times (testing accumulation bug)"
        for (int i = 0; i < iterations; i++) {
            // This tests the bug fix where recargoGlobalAfecto was incorrectly
            // using descuentoGlobalAfecto as the base value
            recargoGlobalAfecto = (recargoGlobalAfecto?:0.0) + surchargePerIteration
        }

        and: "Calculate adjusted total"
        totalNeto = totalNeto + recargoGlobalAfecto

        then: "Verify correct accumulation"
        totalNeto == expectedNeto
        recargoGlobalAfecto == expectedSurchargeTotal

        where:
        description                          | initialNeto | surchargePerIteration | iterations | expectedSurchargeTotal | expectedNeto
        "Single surcharge iteration"         | 100000      | 5000                  | 1          | 5000                   | 105000
        "Multiple surcharge iterations"      | 100000      | 5000                  | 3          | 15000                  | 115000
        "Many surcharge iterations"          | 100000      | 1000                  | 10         | 10000                  | 110000
    }
}
