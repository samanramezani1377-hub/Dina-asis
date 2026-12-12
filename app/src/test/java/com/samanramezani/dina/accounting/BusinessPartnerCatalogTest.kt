package com.samanramezani.dina.accounting

import org.junit.Assert.*
import org.junit.Test

class BusinessPartnerCatalogTest {
    private class MemoryStore : BusinessPartnerStore {
        private val rows = linkedMapOf<String, BusinessPartner>()
        override fun findBusinessPartner(id: String) = rows[id]
        override fun findBusinessPartnerByCode(code: String) = rows.values.firstOrNull { it.code == code }
        override fun businessPartners() = rows.values.toList()
        override fun saveBusinessPartner(partner: BusinessPartner) { rows[partner.id] = partner }
    }

    @Test fun createsAndFindsByExactName() {
        val catalog = BusinessPartnerCatalog(MemoryStore())
        assertTrue(catalog.create(BusinessPartner("1", "BP-1", "مشتری نمونه", BusinessPartnerKind.CUSTOMER)) is LedgerResult.Success)
        assertEquals("1", catalog.findByName("مشتری نمونه")?.id)
        assertNull(catalog.findByName("مشتری"))
    }

    @Test fun rejectsDuplicateCode() {
        val catalog = BusinessPartnerCatalog(MemoryStore())
        catalog.create(BusinessPartner("1", "BP-1", "اول", BusinessPartnerKind.CUSTOMER))
        assertEquals("DUPLICATE_PARTNER",
            (catalog.create(BusinessPartner("2", "BP-1", "دوم", BusinessPartnerKind.SUPPLIER)) as LedgerResult.Failure).code)
    }

    @Test fun togglesActiveState() {
        val catalog = BusinessPartnerCatalog(MemoryStore())
        catalog.create(BusinessPartner("1", "BP-1", "مشتری", BusinessPartnerKind.CUSTOMER))
        assertFalse((catalog.setActive("1", false) as LedgerResult.Success).value.isActive)
        assertTrue((catalog.setActive("1", true) as LedgerResult.Success).value.isActive)
    }

    @Test fun rejectsBlankName() {
        val catalog = BusinessPartnerCatalog(MemoryStore())
        assertEquals("MISSING_PARTNER_FIELD",
            (catalog.create(BusinessPartner("1", "BP-1", " ", BusinessPartnerKind.CUSTOMER)) as LedgerResult.Failure).code)
    }
}
