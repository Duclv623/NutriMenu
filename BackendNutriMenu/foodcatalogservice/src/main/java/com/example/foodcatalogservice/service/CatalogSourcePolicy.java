package com.example.foodcatalogservice.service;

import com.example.foodcatalogservice.entity.Dish;
import tools.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** Current source identities only, enforced even when startup import is disabled. */
public final class CatalogSourcePolicy {
    private static final SourceCatalogImportService.CatalogFile SOURCE = load("/catalog/nin-bulk-20261126/nin-source-import.json");
    private static final SourceCatalogImportService.CatalogFile APPROVED = load("/catalog/published-gi/source-import.json");
    private static final List<SourceCatalogImportService.CatalogFile> CATALOGS =
            List.of(SOURCE, APPROVED, unreviewedStudySamples());
    private static final Map<String, SourceCatalogImportService.SourceDish> RECORDS = CATALOGS.stream()
            .flatMap(catalog -> catalog.dishes().stream())
            .collect(Collectors.toUnmodifiableMap(SourceCatalogImportService.SourceDish::code, dish -> dish));
    private static final Set<String> INGREDIENTS = CATALOGS.stream().flatMap(catalog -> catalog.ingredients().stream())
            .map(SourceCatalogImportService.SourceIngredient::code).collect(Collectors.toUnmodifiableSet());
    public static final String SOURCE_URL = "https://viendinhduong.vn/vi/cong-cu-va-tien-ich/gia-tri-dinh-duong-mon-an";

    private CatalogSourcePolicy() {}
    public static List<SourceCatalogImportService.CatalogFile> catalogs() { return CATALOGS; }
    public static String datasetId() { return SOURCE.datasetId(); }
    public static Set<String> dishCodes() { return RECORDS.keySet(); }
    public static Set<String> dishIdentities() {
        return RECORDS.values().stream().map(dish -> dish.code() + ":" + dish.sourceRecordId() + ":" + dish.sourceUrl())
                .collect(Collectors.toUnmodifiableSet());
    }
    public static Set<String> ingredientCodes() { return INGREDIENTS; }
    public static boolean isCurrentSource(Dish dish) {
        if (dish == null || dish.getCode() == null) return false;
        var source = RECORDS.get(dish.getCode());
        return source != null && source.sourceRecordId().equals(dish.getSourceRecordId())
                && source.sourceUrl().equals(dish.getSourceUrl()) && dish.getCreatedByUserId() == null
                && dish.getNutritionQualityJson() != null && !dish.getNutritionQualityJson().isBlank();
    }

    private static SourceCatalogImportService.CatalogFile unreviewedStudySamples() {
        var reference = load("/catalog/published-gi/atkinson-2021-reference.json");
        var approvedCodes = APPROVED.dishes().stream().map(SourceCatalogImportService.SourceDish::code)
                .collect(Collectors.toUnmodifiableSet());
        return new SourceCatalogImportService.CatalogFile(reference.schemaVersion(), reference.datasetId(),
                reference.ingredients(), reference.dishes().stream().filter(d -> !approvedCodes.contains(d.code())).toList());
    }

    private static SourceCatalogImportService.CatalogFile load(String resource) {
        try (var stream = CatalogSourcePolicy.class.getResourceAsStream(resource)) {
            if (stream == null) throw new IllegalStateException("Missing source catalog: " + resource);
            return new ObjectMapper().readValue(stream, SourceCatalogImportService.CatalogFile.class);
        } catch (Exception e) { throw new ExceptionInInitializerError(e); }
    }
}
