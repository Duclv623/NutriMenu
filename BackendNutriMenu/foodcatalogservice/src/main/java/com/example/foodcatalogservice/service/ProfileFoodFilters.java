package com.example.foodcatalogservice.service;

import com.example.foodcatalogservice.entity.enums.MedicalTag;
import java.util.*;

public final class ProfileFoodFilters {
    private ProfileFoodFilters() {}
    private static final Map<String, String> LABELS = Map.of("Hải sản", "ALLERGEN_SEAFOOD", "Trứng", "ALLERGEN_EGG",
            "Sữa", "ALLERGEN_DAIRY", "Đậu nành", "ALLERGEN_SOY", "Đậu phộng", "ALLERGEN_PEANUT",
            "Cá", "ALLERGEN_FISH", "Hạt", "ALLERGEN_NUT", "Lúa mì", "ALLERGEN_WHEAT");

    public static Optional<Set<MedicalTag>> allergens(Set<String> labels) {
        Set<MedicalTag> tags = EnumSet.noneOf(MedicalTag.class);
        for (var label : labels) {
            String code = LABELS.getOrDefault(label, label);
            if (!LABELS.containsValue(code)) return Optional.empty();
            tags.add(MedicalTag.valueOf(code));
        }
        return Optional.of(tags);
    }

    public static boolean containsRestriction(String name, String term) {
        boolean unaccented = term.chars().allMatch(c -> c < 128);
        var required = words(term, unaccented);
        return !required.isEmpty() && words(name, unaccented).containsAll(required);
    }

    private static java.util.Set<String> words(String value, boolean unaccented) {
        String text = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFC).toLowerCase(java.util.Locale.ROOT);
        if (unaccented) text = java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}", "").replace('đ', 'd');
        return java.util.Arrays.stream(text.split("[^\\p{L}]+")).filter(word -> !word.isEmpty())
                .collect(java.util.stream.Collectors.toSet());
    }
}
