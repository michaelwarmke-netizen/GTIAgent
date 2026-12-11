package com.govtech.intel.resolution

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class EntityResolutionTest {

    @Test
    fun `normalizes company name by lowercasing, stripping punctuation and trailing legal suffixes`() {
        assertEquals("ata engineering", CompanyNameNormalizer.normalize("ATA ENGINEERING, INC.").legalName)
        assertEquals("gamma reality", CompanyNameNormalizer.normalize("Gamma Reality Inc.").legalName)
        assertEquals("intellisense systems", CompanyNameNormalizer.normalize("INTELLISENSE SYSTEMS INC").legalName)
        assertEquals("acme defense labs", CompanyNameNormalizer.normalize("Acme Defense Labs, L.L.C.").legalName)
        assertEquals("apex technologies", CompanyNameNormalizer.normalize("Apex Technologies Corporation").legalName)
        assertEquals("bravo robotics", CompanyNameNormalizer.normalize("Bravo Robotics Co., Ltd.").legalName)
    }

    @Test
    fun `preserves domain words while stripping legal suffixes`() {
        val result = CompanyNameNormalizer.normalize("Orbital Systems Technologies Defense Labs LLC")
        assertEquals("orbital systems technologies defense labs", result.legalName)
        assertNull(result.dbaAlias)
    }

    @Test
    fun `splits DBA and D B A aliases into legal name and normalized alias`() {
        val dba1 = CompanyNameNormalizer.normalize("Vanguard Holdings, Inc. DBA Quantum Sensors LLC")
        assertEquals("vanguard holdings", dba1.legalName)
        assertEquals("quantum sensors", dba1.dbaAlias)

        val dba2 = CompanyNameNormalizer.normalize("Northstar Corp. d/b/a Starlight Systems Inc.")
        assertEquals("northstar", dba2.legalName)
        assertEquals("starlight systems", dba2.dbaAlias)
    }

    @Test
    fun `validates DUNS by stripping quotes, hyphens, spaces and rejecting sentinels`() {
        assertEquals("081315312", DunsValidator.clean("'081315312'"))
        assertEquals("081315312", DunsValidator.clean("08-131-5312"))
        assertNull(DunsValidator.clean("'000000000'"))
        assertNull(DunsValidator.clean("'999999999'"))
        assertNull(DunsValidator.clean("'111111111'"))
        assertNull(DunsValidator.clean("'123456789'"))
        assertNull(DunsValidator.clean("'9'"))
        assertNull(DunsValidator.clean(""))
        assertNull(DunsValidator.clean(null))
    }

    @Test
    fun `invalidates shared DUNS mapped to more than three distinct normalized company names`() {
        val dunsToCompanies = mapOf(
            "081315312" to setOf("ata engineering", "ata engineering west"),
            "555123456" to setOf("alpha", "beta", "gamma", "delta"),
        )
        val overloaded = DunsValidator.findOverloadedDuns(dunsToCompanies)

        assertEquals(setOf("555123456"), overloaded)
        assertEquals("081315312", DunsValidator.clean("'081315312'", overloaded))
        assertNull(DunsValidator.clean("'555123456'", overloaded))
    }

    @Test
    fun `determines deterministic vendor key using clean DUNS first then normalized legal name`() {
        assertEquals("duns:081315312", VendorKeyBuilder.build("081315312", "ata engineering"))
        assertEquals("name:ata engineering", VendorKeyBuilder.build(null, "ata engineering"))
    }
}
