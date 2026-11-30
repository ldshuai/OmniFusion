package com.datacollect.service;

import com.datacollect.service.catalog.AssetCatalogLineageService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class DataServiceStage3Test {
    private final AssetCatalogLineageService service = new AssetCatalogLineageService(null, null, new ObjectMapper());

    @Test
    void sensitivityDetectorShouldClassifyCommonPiiColumns() {
        AssetCatalogLineageService.SensitivityHint phone = service.detectSensitivity("customer_phone");
        assertEquals("L3", phone.level());
        assertEquals("PHONE", phone.maskRule());

        AssetCatalogLineageService.SensitivityHint idCard = service.detectSensitivity("user_id_card");
        assertEquals("L4", idCard.level());
        assertEquals("ID_CARD", idCard.maskRule());

        AssetCatalogLineageService.SensitivityHint bank = service.detectSensitivity("bank_card_no");
        assertEquals("L4", bank.level());
        assertEquals("BANK_CARD", bank.maskRule());

        AssetCatalogLineageService.SensitivityHint email = service.detectSensitivity("contact_email");
        assertEquals("L2", email.level());
        assertEquals("EMAIL", email.maskRule());

        AssetCatalogLineageService.SensitivityHint normal = service.detectSensitivity("order_amount");
        assertEquals("L1", normal.level());
        assertEquals("NONE", normal.maskRule());
    }
}
