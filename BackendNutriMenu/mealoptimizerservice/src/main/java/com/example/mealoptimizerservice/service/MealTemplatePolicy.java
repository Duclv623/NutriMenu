package com.example.mealoptimizerservice.service;

import com.example.mealoptimizerservice.dao.repository.MealSlotTemplateRepository;
import com.example.mealoptimizerservice.entity.MealSlotTemplate;

import java.util.List;

final class MealTemplatePolicy {
    static final String STANDARD = "STANDARD_4_MEALS";

    private MealTemplatePolicy() {}

    static List<MealSlotTemplate> slots(MealSlotTemplateRepository templates, String code) {
        if (GeneralReferencePolicy.TEMPLATE.equals(code)) return GeneralReferencePolicy.slots();
        if (!MealSlotTemplate.MEDICAL_OPTIONAL_SOUP.equals(code) && !MedicalReferencePolicy.TEMPLATE.equals(code)) {
            return templates.findByTemplateCodeOrderByIdAsc(code);
        }
        return templates.findByTemplateCodeOrderByIdAsc(STANDARD).stream()
                .map(slot -> slot.toBuilder().id(null).templateCode(code).build())
                .toList();
    }
}
