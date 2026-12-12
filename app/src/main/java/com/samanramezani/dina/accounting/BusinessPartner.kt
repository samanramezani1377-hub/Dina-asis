package com.samanramezani.dina.accounting

enum class BusinessPartnerKind { CUSTOMER, SUPPLIER, BOTH }

data class BusinessPartner(
    val id: String, val code: String, val name: String, val kind: BusinessPartnerKind,
    val phone: String = "", val email: String = "", val nationalId: String = "",
    val address: String = "", val notes: String = "", val isActive: Boolean = true
) {
    init { require(id.isNotBlank()); require(code.isNotBlank()); require(name.isNotBlank()) }
}

interface BusinessPartnerStore {
    fun findBusinessPartner(id: String): BusinessPartner?
    fun findBusinessPartnerByCode(code: String): BusinessPartner?
    fun businessPartners(): List<BusinessPartner>
    fun saveBusinessPartner(partner: BusinessPartner)
}

class BusinessPartnerCatalog(private val store: BusinessPartnerStore) {
    fun list(): List<BusinessPartner> = store.businessPartners().sortedBy { it.name.lowercase() }
    fun findByName(name: String): BusinessPartner? {
        val value = name.trim()
        if (value.isEmpty()) return null
        return store.businessPartners().firstOrNull { it.name.equals(value, ignoreCase = true) }
    }
    fun create(partner: BusinessPartner): LedgerResult<BusinessPartner> {
        val item = partner.copy(code = partner.code.trim(), name = partner.name.trim(),
            phone = partner.phone.trim(), email = partner.email.trim(), nationalId = partner.nationalId.trim(),
            address = partner.address.trim(), notes = partner.notes.trim())
        if (item.id.isBlank() || item.code.isBlank() || item.name.isBlank())
            return LedgerResult.Failure("MISSING_PARTNER_FIELD", "شناسه، کد و نام طرف حساب الزامی است.")
        if (store.findBusinessPartner(item.id) != null || store.findBusinessPartnerByCode(item.code) != null)
            return LedgerResult.Failure("DUPLICATE_PARTNER", "کد طرف حساب تکراری است.")
        return try { store.saveBusinessPartner(item); LedgerResult.Success(item) }
        catch (t: Throwable) { LedgerResult.Failure("PARTNER_SAVE_FAILED", t.message ?: "ذخیره طرف حساب انجام نشد.") }
    }
    fun setActive(id: String, active: Boolean): LedgerResult<BusinessPartner> {
        val current = store.findBusinessPartner(id)
            ?: return LedgerResult.Failure("PARTNER_NOT_FOUND", "طرف حساب پیدا نشد.")
        val updated = current.copy(isActive = active)
        return try { store.saveBusinessPartner(updated); LedgerResult.Success(updated) }
        catch (t: Throwable) { LedgerResult.Failure("PARTNER_UPDATE_FAILED", t.message ?: "تغییر وضعیت انجام نشد.") }
    }
}
