package com.example.foodcatalogservice.service;

import com.example.foodcatalogservice.entity.Dish;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.math.BigDecimal;
import java.util.Objects;

final class MedicalReferenceCatalog {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final JsonNode REVIEW = readReview();

    private MedicalReferenceCatalog() {}

    private static JsonNode readReview() {
        try (var input = MedicalReferenceCatalog.class.getResourceAsStream(
                "/catalog/nin-bulk-20261126/medical-reference-screening.json")) {
            return JSON.readTree(Objects.requireNonNull(input, "Missing medical reference review"));
        } catch (IOException error) {
            throw new IllegalStateException("Could not read medical reference review", error);
        }
    }

    static boolean lowGl(Dish dish) {
        if (dish.getCode() == null || dish.getNetCarbG() == null || dish.getNetCarbG().signum() < 0
                || dish.getNetCarbG().compareTo(BigDecimal.valueOf(9)) > 0
                || !CatalogNutritionQuality.generalEligible(dish)) return false;
        String expected = REVIEW.path("lowGlSourceImageHashes").path(dish.getCode()).asText("");
        if (expected.isEmpty()) return false;
        try {
            return expected.equals(JSON.readTree(dish.getNutritionQualityJson()).path("imageSha256").asText(""));
        } catch (RuntimeException malformedEvidence) {
            return false;
        }
    }

    static boolean eligible(Dish dish, BigDecimal maxGi) {
        if (dish.getCode() == null) return false;
        for (JsonNode rejected : REVIEW.path("energyDiscrepancyCodes")) {
            if (dish.getCode().equals(rejected.asText())) return false;
        }
        if (lowGl(dish) && dish.getEstimatedGi() == null) return true;
        return CatalogNutritionQuality.baseEligible(dish)
                && (CatalogNutritionQuality.giNotApplicable(dish) || publishedGiAtMost(dish, maxGi));
    }

    private static boolean publishedGiAtMost(Dish dish, BigDecimal maxGi) {
        if (dish.getEstimatedGi() == null || dish.getEstimatedGi().compareTo(maxGi) > 0) return false;
        try {
            var evidence = JSON.readTree(dish.getNutritionQualityJson()).path("glycemicEvidence");
            return "MATCHED_MEASURED_GI".equals(evidence.path("status").asText(""))
                    && evidence.path("reference").path("sourceUrl").asText("").startsWith("https://");
        } catch (RuntimeException malformedEvidence) {
            return false;
        }
    }
}
