package com.example.foodcatalogservice.service;

import com.example.foodcatalogservice.entity.Dish;
import com.example.foodcatalogservice.entity.enums.MedicalTag;
import com.example.foodcatalogservice.entity.enums.PlanningMode;
import tools.jackson.databind.ObjectMapper;
import com.example.foodcatalogservice.exception.BusinessRuleException;
import org.springframework.http.HttpStatus;
import java.math.BigDecimal;
import java.util.Arrays;
import java.util.Set;

/** Quality checks before incomplete source values can reach solver arithmetic. */
public final class CatalogNutritionQuality {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private CatalogNutritionQuality() {}

    /** Member screens only need quality flags. The detail endpoint retains the source audit. */
    public static String memberQuality(String json) {
        if (json == null) return null;
        try {
            var source = MAPPER.readTree(json);
            if (source == null || !source.isObject()) return json;
            var compact = MAPPER.createObjectNode();
            for (String field : new String[]{"generalEligible", "medicalEligible", "carbohydrateDefinition",
                    "blockingOcrUncertainties", "nonQuantifiedSourceAnnotations", "perFieldEvidence", "glycemicEvidence",
                    "browseStudyReference"}) {
                if (source.has(field)) compact.set(field, source.get(field));
            }
            if (source.path("ingredientListReview").isObject()) {
                compact.set("ingredientListReview", source.get("ingredientListReview"));
                if (source.has("imageSha256")) compact.set("imageSha256", source.get("imageSha256"));
            }
            var allergens = compact.putObject("perAllergenEvidence");
            for (var entry : source.path("perAllergenEvidence").properties()) {
                allergens.putObject(entry.getKey()).put("status", entry.getValue().path("status").asString("UNKNOWN"));
            }
            return compact.toString();
        } catch (RuntimeException invalidQuality) {
            return json;
        }
    }

    public static boolean ingredientEvidenceComplete(String json) {
        try {
            var source = MAPPER.readTree(json);
            if (source == null || !source.isObject() || !source.path("nonQuantifiedSourceAnnotations").isEmpty())
                return false;
            String imageHash = source.path("imageSha256").asString("");
            return source.path("blockingOcrUncertainties").isEmpty() || (!imageHash.isBlank()
                    && imageHash.equals(source.path("ingredientListReview").path("imageSha256").asString("")));
        } catch (RuntimeException invalidQuality) {
            return false;
        }
    }

    public static boolean baseEligible(Dish d) {
        if (Boolean.FALSE.equals(d.getSolverEligible()) || !completeNutrition(d)) return false;
        if (d.getCode() == null || !d.getCode().startsWith("NIN_BULK_")) return true;
        try {
            var quality = MAPPER.readTree(d.getNutritionQualityJson());
            if (!quality.path("medicalEligible").asBoolean(false)) return false;
            return d.getEstimatedGi() == null ||
                    "VERIFIED_AVAILABLE_CARBOHYDRATE".equals(quality.path("glycemicEvidence")
                            .path("reference").path("verifiedDish").path("availableCarbBasis").asString(""));
        } catch (RuntimeException invalidQuality) {
            return false;
        }
    }

    /** Historical reads still require numeric evidence but do not reactivate a retired row. */
    public static boolean completeCoreNutrition(Dish d) {
        if (Arrays.stream(new BigDecimal[]{d.getCaloriesKcal(),d.getNetCarbG(),d.getProteinG(),d.getFatG(),d.getSodiumMg()})
                .anyMatch(v -> v==null || v.signum()<0) || d.getCaloriesKcal().signum()==0) return false;
        return d.getSourceRecordId()==null || (Boolean.TRUE.equals(d.getPortionEvidenceComplete())
                && d.getNutritionQualityJson()!=null && !d.getNutritionQualityJson().isBlank()
                && d.getNutritionBasis()!=null && !d.getIngredients().isEmpty()
                && d.getIngredients().stream().noneMatch(i -> i.getRawWeightG()==null || i.getRawWeightG().signum()<=0));
    }
    public static boolean generalEligible(Dish d) {
        if (Boolean.FALSE.equals(d.getSolverEligible()) || !completeCoreNutrition(d)) return false;
        try { return completeNutrition(d) || MAPPER.readTree(d.getNutritionQualityJson()).path("generalEligible").asBoolean(false); }
        catch(Exception error) { return false; }
    }
    public static String allergenStatus(Dish d, MedicalTag allergen) {
        try {
            var evidence=MAPPER.readTree(d.getNutritionQualityJson()).path("perAllergenEvidence");
            if (!evidence.isMissingNode()) return evidence.path(allergen.name()).path("status").asString("UNKNOWN");
        } catch(Exception ignored) { return "UNKNOWN"; }
        if (Set.of(MedicalTag.ALLERGEN_FISH, MedicalTag.ALLERGEN_NUT, MedicalTag.ALLERGEN_WHEAT).contains(allergen)) return "UNKNOWN";
        return Boolean.TRUE.equals(d.getAllergenEvidenceComplete()) && !d.getMedicalTags().contains(allergen) ? "ABSENT_CONFIRMED" : "UNKNOWN";
    }

    public static boolean completeNutrition(Dish d) {
        if (Arrays.stream(new BigDecimal[]{d.getCaloriesKcal(), d.getNetCarbG(), d.getFiberG(),
                d.getProteinG(), d.getFatG(), d.getGlycemicLoad(),
                d.getSodiumMg(), d.getCholesterolMg()}).anyMatch(v -> v == null || v.signum() < 0)) return false;
        if (d.getEstimatedGi() == null ? !giNotApplicable(d)
                : d.getEstimatedGi().signum() < 0 || d.getEstimatedGi().compareTo(new BigDecimal("100")) > 0) return false;
        if (d.getSourceRecordId() != null && (!Boolean.TRUE.equals(d.getPortionEvidenceComplete())
                || d.getNutritionQualityJson() == null || d.getNutritionQualityJson().isBlank()
                || d.getNutritionBasis() == null || d.getIngredients().isEmpty() || d.getIngredients().stream()
                .anyMatch(i -> i.getRawWeightG() == null || i.getRawWeightG().signum() <= 0))) return false;
        return true;
    }

    public static boolean giNotApplicable(Dish d) {
        if (d.getEstimatedGi() != null || d.getNetCarbG() == null || d.getNetCarbG().signum() != 0
                || d.getGlycemicLoad() == null || d.getGlycemicLoad().signum() != 0
                || d.getNutritionQualityJson() == null) return false;
        try {
            return "NOT_APPLICABLE_ZERO_CARBOHYDRATE".equals(MAPPER.readTree(d.getNutritionQualityJson())
                    .path("glycemicEvidence").path("status").asString());
        } catch (Exception error) {
            return false;
        }
    }

    public static boolean eligibleFor(Dish d, Set<MedicalTag> excluded) { return eligibleFor(d,excluded,PlanningMode.MEDICAL); }
    public static boolean eligibleFor(Dish d, Set<MedicalTag> excluded, PlanningMode mode) {
        if (mode==PlanningMode.GENERAL_REFERENCE ? !generalEligible(d) : !baseEligible(d)) return false;
        return respectsRestrictions(d, excluded);
    }

    static boolean respectsRestrictions(Dish d, Set<MedicalTag> excluded) {
        if (excluded == null) return true;
        if (excluded.contains(MedicalTag.HIGH_PURINE) && d.getPurineMg() == null) return false;
        if (excluded.contains(MedicalTag.HIGH_POTASSIUM) && d.getPotassiumMg() == null) return false;
        if (excluded.contains(MedicalTag.HIGH_SATURATED_FAT) && d.getSaturatedFatG() == null) return false;
        return excluded.stream().filter(t -> t.name().startsWith("ALLERGEN_"))
                .allMatch(t -> "ABSENT_CONFIRMED".equals(allergenStatus(d,t)));
    }

    public static void requireCompleteSolverNutrition(Dish d) {
        if (!baseEligible(d)) throw new BusinessRuleException(HttpStatus.UNPROCESSABLE_ENTITY,
                "Món nguồn chưa đủ dữ liệu khẩu phần/GI/dinh dưỡng để tính hoặc đưa vào solver. Xem thông tin chất lượng dữ liệu.");
    }
}
