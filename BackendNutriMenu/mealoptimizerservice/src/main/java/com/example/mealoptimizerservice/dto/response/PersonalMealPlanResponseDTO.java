package com.example.mealoptimizerservice.dto.response;

import java.math.BigDecimal;
import java.util.List;

public record PersonalMealPlanResponseDTO(
        String id, String date, long profileVersion, long version, List<Item> items, String planningMode,
        String solverStatus, String dataMode, BigDecimal target, List<String> notes,
        List<Item> skippedItems, Integer rating, String feedback, String createdAt, boolean validationPassed,
        String changeSignature, boolean medicalReference) {

    public PersonalMealPlanResponseDTO(String id, String date, long profileVersion, long version, List<Item> items,
                                       String planningMode, String solverStatus, String dataMode, BigDecimal target,
                                       List<String> notes, List<Item> skippedItems, Integer rating, String feedback,
                                       String createdAt, boolean validationPassed, String changeSignature) {
        this(id, date, profileVersion, version, items, planningMode, solverStatus, dataMode, target, notes,
                skippedItems, rating, feedback, createdAt, validationPassed, changeSignature, false);
    }

    public record Item(String name, String id, String dishId, String meal, BigDecimal servingMultiplier,
                       boolean locked, boolean completed, Nutrition nutrition, String carbohydrateDefinition,
                       boolean estimatedGlycemicLoad) {
        public Item(String name, String id, String dishId, String meal, BigDecimal servingMultiplier,
                    boolean locked, boolean completed, Nutrition nutrition, String carbohydrateDefinition) {
            this(name, id, dishId, meal, servingMultiplier, locked, completed, nutrition, carbohydrateDefinition, false);
        }
    }

    public record Nutrition(BigDecimal energyKcal, BigDecimal netCarbG, BigDecimal proteinG,
                            BigDecimal fatG, BigDecimal fiberG, BigDecimal sodiumMg) {}
}
