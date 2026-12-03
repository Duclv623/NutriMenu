package com.example.foodcatalogservice.service;

import com.example.foodcatalogservice.client.UserIdentityClient;
import com.example.foodcatalogservice.controller.*;
import com.example.foodcatalogservice.dto.DishSolverDto;
import com.example.foodcatalogservice.entity.*;
import com.example.foodcatalogservice.entity.enums.*;
import com.example.foodcatalogservice.dao.repository.*;
import org.junit.jupiter.api.*;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/** Actual source import -> real HTTP binding/service; repository double applies every JPQL candidate predicate. */
class SourceCatalogCandidateHttpTest {
    final Map<String,Dish> imported=new LinkedHashMap<>();
    final Map<String,Ingredient> ingredients=new HashMap<>();
    final ObjectMapper mapper=new ObjectMapper();
    final AtomicLong ids=new AtomicLong(100);
    DishRepository dishes;
    MockMvc mvc;
    Set<MedicalTag> queriedTags;

    @BeforeEach void setup() throws Exception {
        dishes=mock(DishRepository.class);
        var ingredientRepository=mock(IngredientRepository.class);
        when(ingredientRepository.findByVfcCode(any())).thenAnswer(c -> Optional.ofNullable(ingredients.get(c.getArgument(0))));
        when(ingredientRepository.save(any())).thenAnswer(c -> { Ingredient i=c.getArgument(0); if(i.getId()==null)i.setId(ids.incrementAndGet()); ingredients.put(i.getVfcCode(),i); return i; });
        when(dishes.findByCode(any())).thenAnswer(c -> Optional.ofNullable(imported.get(c.getArgument(0))));
        when(dishes.save(any())).thenAnswer(c -> save(c.getArgument(0)));
        when(dishes.saveAndFlush(any())).thenAnswer(c -> save(c.getArgument(0)));
        try(var stream=getClass().getResourceAsStream("/catalog/nin-bulk-20261126/nin-source-import.json")) {
            var fixture=mapper.readValue(stream,SourceCatalogImportService.CatalogFile.class);
            assertEquals(1023,new SourceCatalogImportService(dishes,ingredientRepository).importCatalog(fixture));
        }
        var importer = new SourceCatalogImportService(dishes,ingredientRepository);
        assertEquals(52, importer.importCatalog(CatalogSourcePolicy.catalogs().get(1)));
        assertEquals(543, importer.importCatalog(CatalogSourcePolicy.catalogs().get(2)));
        // A legacy row must never appear even when general mode permits HIGH_GI foods.
        imported.put("QA_UNRELATED",Dish.builder().id(999L).code("QA_UNRELATED").sourceRecordId("legacy")
                .sourceUrl(CatalogSourcePolicy.SOURCE_URL).nutritionQualityJson("{}").estimatedGi(BigDecimal.ZERO)
                .dishRole(DishRole.MAIN_STARCH).mealSlots(EnumSet.allOf(MealSlot.class)).isActive(true).build());
        when(dishes.countActiveSources(eq(CatalogSourcePolicy.dishIdentities()))).thenAnswer(c -> imported.values().stream()
                .filter(d -> Boolean.TRUE.equals(d.getIsActive())).filter(CatalogSourcePolicy::isCurrentSource).count());
        when(dishes.findCandidatesForSolver(anySet(),any(),any(),anySet(),anyBoolean(),anySet(),anySet(),anyBoolean())).thenAnswer(c -> {
            Set<String> identities=c.getArgument(0); Long user=c.getArgument(1); BigDecimal maxGi=c.getArgument(2);
            Set<MealSlot> slots=c.getArgument(3); boolean exclude=c.getArgument(4); Set<Long> excludedIds=c.getArgument(5);
            queriedTags=Set.copyOf(c.getArgument(6)); boolean applyGi=c.getArgument(7);
            // Mirrors DishRepository.findCandidatesForSolver rather than returning all imported rows.
            return imported.values().stream().filter(d -> Boolean.TRUE.equals(d.getIsActive()))
                    .filter(d -> identities.contains(d.getCode()+":"+d.getSourceRecordId()+":"+d.getSourceUrl()))
                    .filter(d -> d.getNutritionQualityJson()!=null)
                    .filter(d -> d.getCreatedByUserId()==null || Objects.equals(d.getCreatedByUserId(),user))
                    .filter(d -> !applyGi || (d.getEstimatedGi() != null
                            ? d.getEstimatedGi().compareTo(maxGi) <= 0
                            : d.getNetCarbG() != null && d.getGlycemicLoad() != null
                                    && d.getNetCarbG().signum() == 0 && d.getGlycemicLoad().signum() == 0))
                    .filter(d -> !Collections.disjoint(d.getMealSlots(),slots))
                    .filter(d -> !exclude || !excludedIds.contains(d.getId()))
                    .filter(d -> Collections.disjoint(d.getMedicalTags(),queriedTags))
                    .sorted(Comparator.comparing(Dish::getPopularityScore).reversed().thenComparing(Dish::getGlycemicLoad,Comparator.nullsLast(Comparator.naturalOrder())).thenComparing(Dish::getCode)).toList();
        });
        var catalog=new FoodCatalogService(dishes,null,null,null,mock(UserFoodPreferenceRepository.class),null);
        mvc=MockMvcBuilders.standaloneSetup(new InternalSolverCatalogController(catalog),new AdminCatalogController(catalog,mock(IngredientService.class))).build();
    }
    @Test void memberCatalogComparesAndFindsSimilarSourcePortionsWithoutGl() {
        var banana = imported.get("NIN_BULK_VPF_000400");
        var mango = imported.get("NIN_BULK_VPF_000427");
        when(dishes.findById(banana.getId())).thenReturn(Optional.of(banana));
        when(dishes.findById(mango.getId())).thenReturn(Optional.of(mango));
        when(dishes.searchDishesForUser(anySet(), eq(12L), eq(DishRole.SNACK), isNull(), isNull(), eq(""), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(banana, mango)));
        var preferences = mock(UserFoodPreferenceRepository.class);
        var catalog = new FoodCatalogService(dishes, null, null, null, preferences, null);
        var comparison = catalog.compareTwoDishes(banana.getId(), mango.getId());
        assertNull(comparison.getGlDiff());
        assertNull(comparison.getRecommendedDishIdForDiabetic());
        assertEquals(0, comparison.getNetCarbDiffG().compareTo(banana.getNetCarbG().subtract(mango.getNetCarbG())));
        assertEquals(mango.getId(), catalog.memberAlternatives(12L, banana.getId(), null,
                Set.of(MedicalTag.ALLERGEN_FISH), Set.of()).get(0).getId());
        assertTrue(catalog.memberAlternatives(12L, banana.getId(), null, Set.of(), Set.of("xoai")).isEmpty());
        var compact = mapper.readTree(CatalogNutritionQuality.memberQuality(mango.getNutritionQualityJson()));
        assertFalse(compact.has("originalRecipe"));
        assertFalse(compact.has("glycemicReference"));
        assertNull(mango.getEstimatedGi());
        assertNull(mango.getGlycemicLoad());
        assertFalse(CatalogNutritionQuality.baseEligible(mango));
        assertEquals("ABSENT_CONFIRMED", compact.path("perAllergenEvidence").path("ALLERGEN_FISH").path("status").asString());
    }
    @Test void memberEndpointPreservesVerifiedIngredientListAndKeepsUnreviewedRecipesIncomplete() throws Exception {
        var beef = imported.get("NIN_BULK_VPF_000092");
        var chicken = imported.get("NIN_BULK_VPF_000094");
        when(dishes.searchDishesForUser(anySet(), eq(12L), isNull(), isNull(), isNull(), eq(""), any()))
                .thenReturn(new org.springframework.data.domain.PageImpl<>(List.of(beef, chicken)));
        var accounts = mock(UserIdentityClient.class);
        when(accounts.identity("Bearer test")).thenReturn(new UserIdentityClient.Identity(12L));
        var catalog = new FoodCatalogService(dishes, null, null, null, mock(UserFoodPreferenceRepository.class), null);
        var member = MockMvcBuilders.standaloneSetup(new FoodLibraryController(catalog, accounts, mock(IngredientService.class))).build();
        var response = member.perform(get("/api/foods").param("view", "member").header("Authorization", "Bearer test"))
                .andReturn().getResponse();
        assertEquals(200, response.getStatus(), response.getContentAsString());
        var rows = mapper.readTree(response.getContentAsString());
        var beefQuality = rows.get(0).path("nutritionQualityJson").asString();
        var compact = mapper.readTree(beefQuality);
        assertFalse(compact.path("imageSha256").asString("").isBlank());
        assertEquals(compact.path("imageSha256"), compact.path("ingredientListReview").path("imageSha256"));
        assertFalse(compact.has("originalRecipe"));
        assertFalse(compact.path("blockingOcrUncertainties").isEmpty());
        assertTrue(CatalogNutritionQuality.ingredientEvidenceComplete(beefQuality));
        assertFalse(CatalogNutritionQuality.ingredientEvidenceComplete(rows.get(1).path("nutritionQualityJson").asString()));
    }
    private Dish save(Dish dish) { if(dish.getId()==null)dish.setId(ids.incrementAndGet()); dish.syncScaledValuesForCpSat(); imported.put(dish.getCode(),dish); return dish; }
    private DishSolverDto[] candidates(String json) throws Exception {
        var response=mvc.perform(post("/api/v1/internal/dishes/candidates").contentType(MediaType.APPLICATION_JSON).content(json)).andReturn().getResponse();
        assertEquals(200,response.getStatus(),response.getContentAsString());
        return mapper.readValue(response.getContentAsString(),DishSolverDto[].class);
    }
    @Test void explicitEmptyTagsWithGi100ReturnsAllFortySourceDishesThroughHttp() throws Exception {
        var result=candidates("{\"planningMode\":\"GENERAL_REFERENCE\",\"maxGiAllowed\":100,\"excludedMedicalTags\":[],\"excludedRecentDishIds\":[],\"maxCandidatesPerRole\":10000}");
        assertTrue(result.length>500,"Bulk general candidate pool");
        assertEquals(imported.values().stream().filter(CatalogSourcePolicy::isCurrentSource).filter(d -> Boolean.TRUE.equals(d.getSolverEligible())).count(),result.length);
        assertTrue(Arrays.stream(result).anyMatch(d -> d.getFiberX10()==null && d.getGlX10()==null && d.getCholesterolX10()==null));
        assertEquals(Set.of(),queriedTags);
        assertEquals(EnumSet.allOf(DishRole.class),new HashSet<>(Arrays.stream(result).map(DishSolverDto::getRole).toList()));
        for(var dto:result) {
            Dish original=imported.get(dto.getCode()); assertNotNull(original); assertTrue(CatalogSourcePolicy.isCurrentSource(original));
            assertEquals(original.getDishRole(),dto.getRole()); assertEquals(original.getMealSlots(),dto.getValidMealSlots());
            assertEquals(original.getCaloriesScaledX10().longValue(),dto.getCaloriesX10());
            assertEquals(original.getNetCarbScaledX10().longValue(),dto.getNetCarbX10());
            assertEquals(original.getProteinScaledX10().longValue(),dto.getProteinX10());
            assertEquals(original.getFatScaledX10().longValue(),dto.getFatX10());
            assertEquals(original.getFiberScaledX10(),dto.getFiberX10());
            assertEquals(original.getGlScaledX10(),dto.getGlX10());
            assertEquals(original.getSodiumScaledX10().longValue(),dto.getSodiumX10());
            assertEquals(original.getCholesterolScaledX10(),dto.getCholesterolX10());
            assertFalse(dto.getRawIngredientsPerServing().isEmpty());
        }
    }
    @Test void numericMedicalGi50StillRestrictsExplicitEmptyTags() throws Exception {
        var result=candidates("{\"maxGiAllowed\":50,\"excludedMedicalTags\":[]}");
        var codes = new HashSet<>(Arrays.stream(result).map(DishSolverDto::getCode).toList());
        assertEquals(Set.of(
                        "NIN_BULK_VPF_000092", "NIN_BULK_VPF_000094", "NIN_BULK_VPF_000095",
                        "NIN_BULK_VPF_000096", "NIN_BULK_VPF_000097", "NIN_BULK_VPF_000116",
                        "NIN_BULK_VPF_000138", "NIN_BULK_VPF_000140",
                        "GI_PUBLISHED_GIL_1747", "GI_PUBLISHED_ATK21_1284", "GI_PUBLISHED_ATK21_1798",
                        "GI_PUBLISHED_RAMDATH2018_BWL", "GI_PUBLISHED_RAMDATH2018_BLP", "GI_PUBLISHED_ATK21_1804",
                        "GI_PUBLISHED_ATK21_1131", "GI_PUBLISHED_ATK21_0438", "GI_PUBLISHED_ATK21_1153",
                        "GI_PUBLISHED_ATK21_1160", "GI_PUBLISHED_ATK21_1792",
                        "GI_PUBLISHED_ATK21_0634", "GI_PUBLISHED_ATK21_0574", "GI_PUBLISHED_ATK21_0635",
                        "GI_PUBLISHED_ATK21_0532", "GI_PUBLISHED_ATK21_0669", "GI_PUBLISHED_ATK21_0674",
                        "GI_PUBLISHED_ATK21_1493", "GI_PUBLISHED_ATK21_1458", "GI_PUBLISHED_ATK21_1470",
                        "GI_PUBLISHED_ATK21_1477", "GI_PUBLISHED_ATK21_1296", "GI_PUBLISHED_ATK21_1295",
                        "GI_PUBLISHED_ATK21_1895", "GI_PUBLISHED_ATK21_1889", "GI_PUBLISHED_ATK21_1893",
                        "GI_PUBLISHED_ATK21_1790", "GI_PUBLISHED_ATK21_1987", "GI_PUBLISHED_ATK21_1161",
                        "GI_PUBLISHED_ATK21_1132", "GI_PUBLISHED_ATK21_1154", "GI_PUBLISHED_ATK21_1149",
                        "GI_PUBLISHED_ATK21_0937", "GI_PUBLISHED_ATK21_1047",
                        "GI_PUBLISHED_ATK21_2076", "GI_PUBLISHED_ATK21_0333", "GI_PUBLISHED_ATK21_0332",
                        "GI_PUBLISHED_ATK21_0219", "GI_PUBLISHED_ATK21_0216", "GI_PUBLISHED_ATK21_0196",
                        "GI_PUBLISHED_ATK21_1462", "GI_PUBLISHED_ATK21_1499", "GI_PUBLISHED_ATK21_1502",
                        "GI_PUBLISHED_ATK21_1290", "GI_PUBLISHED_ATK21_1299", "GI_PUBLISHED_ATK21_1304",
                        "GI_PUBLISHED_ATK21_1305", "GI_PUBLISHED_ATK21_1306", "GI_PUBLISHED_ATK21_1282",
                        "GI_PUBLISHED_ATK21_1068", "GI_PUBLISHED_ATK21_1671", "GI_PUBLISHED_ATK21_1097"), codes);
        assertEquals(Set.of(), queriedTags);
        var eggPresent = Set.of("GI_PUBLISHED_GIL_1747", "GI_PUBLISHED_ATK21_1671");
        var eggUnknown = Set.of(
                "GI_PUBLISHED_ATK21_2076", "GI_PUBLISHED_ATK21_0333", "GI_PUBLISHED_ATK21_0332",
                "GI_PUBLISHED_ATK21_0219", "GI_PUBLISHED_ATK21_0216", "GI_PUBLISHED_ATK21_0196",
                "GI_PUBLISHED_ATK21_1462", "GI_PUBLISHED_ATK21_1499");
        var soyPresent = Set.of(
                "GI_PUBLISHED_ATK21_2076", "GI_PUBLISHED_ATK21_0196",
                "GI_PUBLISHED_ATK21_1068", "GI_PUBLISHED_ATK21_1671");
        var soyUnknown = Set.of(
                "GI_PUBLISHED_GIL_1747", "GI_PUBLISHED_ATK21_0333", "GI_PUBLISHED_ATK21_0332",
                "GI_PUBLISHED_ATK21_0219", "GI_PUBLISHED_ATK21_0216", "GI_PUBLISHED_ATK21_1462",
                "GI_PUBLISHED_ATK21_1499", "GI_PUBLISHED_ATK21_1306", "GI_PUBLISHED_ATK21_1282");
        for (var candidate : result) {
            var dish = imported.get(candidate.getCode());
            var code = dish.getCode();
            if (code.equals("GI_PUBLISHED_GIL_1747")) {
                assertEquals(0, new BigDecimal("38").compareTo(dish.getEstimatedGi()));
                assertEquals(95L, candidate.getGlX10());
                assertEquals("PRESENT", CatalogNutritionQuality.allergenStatus(dish, MedicalTag.ALLERGEN_EGG));
                assertEquals("UNKNOWN", CatalogNutritionQuality.allergenStatus(dish, MedicalTag.ALLERGEN_SOY));
            } else if (code.startsWith("GI_PUBLISHED_")) {
                assertNotNull(dish.getEstimatedGi());
                var expectedEgg = eggPresent.contains(code) ? "PRESENT" : (eggUnknown.contains(code) ? "UNKNOWN" : "ABSENT_CONFIRMED");
                var expectedSoy = soyPresent.contains(code) ? "PRESENT" : (soyUnknown.contains(code) ? "UNKNOWN" : "ABSENT_CONFIRMED");
                assertEquals(expectedEgg, CatalogNutritionQuality.allergenStatus(dish, MedicalTag.ALLERGEN_EGG), code);
                assertEquals(expectedSoy, CatalogNutritionQuality.allergenStatus(dish, MedicalTag.ALLERGEN_SOY), code);
                assertFalse(PreparationGuide.steps(dish).isEmpty(), code);
            } else {
                assertNull(dish.getEstimatedGi());
                assertTrue(CatalogNutritionQuality.giNotApplicable(dish));
                assertEquals(0L, candidate.getGlX10());
            }
        }
        var beef = imported.get("NIN_BULK_VPF_000092");
        beef.setNutritionQualityJson("{}");
        assertEquals(59, candidates("{\"maxGiAllowed\":50,\"excludedMedicalTags\":[]}").length);
        var eggFree = candidates("{\"maxGiAllowed\":50,\"excludedMedicalTags\":[\"ALLERGEN_EGG\"]}");
        assertTrue(Arrays.stream(eggFree).noneMatch(d -> d.getCode().equals("GI_PUBLISHED_GIL_1747")));
    }

    @Test void legacyImportedGiWithoutVerifiedAvailableCarbohydratesCannotEnterMedicalCandidates() throws Exception {
        var dish = imported.get("NIN_BULK_VPF_000420");
        dish.setEstimatedGi(new BigDecimal("19"));
        dish.setGlycemicLoad(new BigDecimal("1.67"));
        var quality = (ObjectNode) mapper.readTree(dish.getNutritionQualityJson());
        quality.put("medicalEligible", true);
        dish.setNutritionQualityJson(quality.toString());
        dish.syncScaledValuesForCpSat();

        assertTrue(CatalogNutritionQuality.generalEligible(dish));
        assertFalse(CatalogNutritionQuality.baseEligible(dish));
        assertTrue(Arrays.stream(candidates("{}")).noneMatch(dto -> dto.getCode().equals(dish.getCode())));
    }

    @Test void omittedHttpFieldsKeepLegacySafetyDefaults() throws Exception {
        var result=candidates("{}");
        assertEquals(60,result.length); assertEquals(Set.of(MedicalTag.HIGH_GI),queriedTags);
        var request=mapper.readValue("{}",com.example.foodcatalogservice.dto.request.CandidateFilterRequest.class);
        assertEquals(new BigDecimal("50.0"),request.getMaxGiAllowed());
        assertEquals(100,request.getMaxCandidatesPerRole());
        assertEquals(EnumSet.allOf(MealSlot.class),request.getRequiredMealSlots());
    }

    @Test void candidateEndpointHonorsEverySupportedCombinationOfAllergens() throws Exception {
        var tags = Arrays.stream(MedicalTag.values()).filter(tag -> tag.name().startsWith("ALLERGEN_")).toList();
        assertEquals(8, tags.size());
        for (int mask = 0; mask < (1 << tags.size()); mask++) {
            var exclusions = EnumSet.noneOf(MedicalTag.class);
            for (int index = 0; index < tags.size(); index++) {
                if ((mask & (1 << index)) != 0) exclusions.add(tags.get(index));
            }
            var result = candidates(mapper.writeValueAsString(Map.of("planningMode", "MEDICAL", "maxGiAllowed", 50,
                    "excludedMedicalTags", exclusions)));
            assertEquals(exclusions, queriedTags);
            var roles = new EnumMap<DishRole, Integer>(DishRole.class);
            for (var candidate : result) {
                var dish = imported.get(candidate.getCode());
                assertTrue(exclusions.stream().allMatch(tag -> "ABSENT_CONFIRMED".equals(
                        CatalogNutritionQuality.allergenStatus(dish, tag))), candidate.getCode() + " " + exclusions);
                roles.merge(candidate.getRole(), 1, Integer::sum);
            }
            assertTrue(roles.getOrDefault(DishRole.COMPOSITE_DISH, 0) >= 1, exclusions.toString());
            assertTrue(roles.getOrDefault(DishRole.MAIN_STARCH, 0) >= 2, exclusions.toString());
            assertTrue(roles.getOrDefault(DishRole.PROTEIN_DISH, 0) >= 2, exclusions.toString());
            assertTrue(roles.getOrDefault(DishRole.VEGGIE_DISH, 0) >= 2, exclusions.toString());
            assertTrue(roles.getOrDefault(DishRole.SNACK, 0) >= 1, exclusions.toString());
        }
        System.out.println("MEDICAL_HTTP_ALLERGY_COMBINATIONS " + (1 << tags.size()));
    }
    @Test void explicitNullTagsKeepLegacySafetyDefaultAtGi100() throws Exception {
        assertEquals(60,candidates("{\"maxGiAllowed\":100,\"excludedMedicalTags\":null}").length);
        assertEquals(Set.of(MedicalTag.HIGH_GI),queriedTags);
    }
    @Test void coverageDiagnosticUsesTheSameExplicitEmptyTagSemantics() throws Exception {
        var response=mvc.perform(post("/api/v1/admin/diagnostics/solver-coverage").contentType(MediaType.APPLICATION_JSON)
                .content("{\"maxGiAllowed\":100,\"excludedMedicalTags\":[]}")).andReturn().getResponse();
        assertEquals(200,response.getStatus());
        assertEquals(60,mapper.readTree(response.getContentAsString()).get("totalEligibleDishes").asInt());
        assertEquals(Set.of(),queriedTags);
    }
    @Test void readinessReportsPackagedExpectedCountAndLiveFilteredCounts() throws Exception {
        var response=mvc.perform(get("/api/v1/internal/dishes/readiness")).andReturn().getResponse();
        assertEquals(200,response.getStatus()); var readiness=mapper.readTree(response.getContentAsString());
        assertEquals(1618,readiness.get("expectedSourceDishCount").asInt());
        assertEquals(1618,readiness.get("loadedSourceDishCount").asInt());
        assertTrue(readiness.get("generalEligibleDishCount").asInt()>500);
        assertEquals(60,readiness.get("medicalEligibleDishCount").asInt());
        assertFalse(readiness.get("datasetId").asString().isBlank());
        int remaining=0;
        for(Dish dish:imported.values()) if(CatalogSourcePolicy.isCurrentSource(dish)) dish.setIsActive(++remaining<=2);
        response=mvc.perform(get("/api/v1/internal/dishes/readiness")).andReturn().getResponse();
        readiness=mapper.readTree(response.getContentAsString());
        assertEquals(1618,readiness.get("expectedSourceDishCount").asInt());
        assertEquals(2,readiness.get("loadedSourceDishCount").asInt());
    }
    @Test void reportedStudyPortionsAreBrowsableAndCannotEnterEitherSolverMode() throws Exception {
        var sample = imported.get("GI_PUBLISHED_ATK21_1078");
        assertNotNull(sample);
        assertTrue(CatalogSourcePolicy.isCurrentSource(sample));
        assertEquals(0, new BigDecimal("44").compareTo(sample.getEstimatedGi()));
        assertEquals(0, new BigDecimal("22.0").compareTo(sample.getGlycemicLoad()));
        assertNull(sample.getSodiumMg());
        assertFalse(CatalogNutritionQuality.generalEligible(sample));
        assertFalse(CatalogNutritionQuality.baseEligible(sample));
        assertTrue(mapper.readTree(CatalogNutritionQuality.memberQuality(sample.getNutritionQualityJson()))
                .path("browseStudyReference").asBoolean());
    }
    @Test void allergyFilterDoesNotTreatUnverifiedIngredientsAsSafe() throws Exception {
        var result=candidates("{\"planningMode\":\"GENERAL_REFERENCE\",\"maxGiAllowed\":100,\"excludedMedicalTags\":[\"ALLERGEN_EGG\",\"ALLERGEN_SOY\"],\"maxCandidatesPerRole\":10000}");
        assertEquals(133, result.length);
        for(var dto:result) {
            Dish dish=imported.get(dto.getCode());
            assertEquals("ABSENT_CONFIRMED",CatalogNutritionQuality.allergenStatus(dish,MedicalTag.ALLERGEN_EGG));
            assertEquals("ABSENT_CONFIRMED",CatalogNutritionQuality.allergenStatus(dish,MedicalTag.ALLERGEN_SOY));
        }
        assertEquals(Set.of(MedicalTag.ALLERGEN_EGG,MedicalTag.ALLERGEN_SOY),queriedTags);
        System.out.println("BULK_HTTP_EGG_SOY candidates="+result.length);
    }
    @Test void productionDefaultCandidateCapUsesStableSourceOrder() throws Exception {
        var result=candidates("{\"planningMode\":\"GENERAL_REFERENCE\",\"maxGiAllowed\":100,\"excludedMedicalTags\":[]}");
        for(DishRole role:DishRole.values()) {
            var actual=Arrays.stream(result).filter(d -> d.getRole()==role).map(DishSolverDto::getCode).toList();
            assertTrue(actual.size()<=100);
            var expected=imported.values().stream().filter(CatalogSourcePolicy::isCurrentSource).filter(d -> d.getDishRole()==role && Boolean.TRUE.equals(d.getSolverEligible()))
                    .sorted(Comparator.comparing(Dish::getPopularityScore).reversed().thenComparing(Dish::getGlycemicLoad,Comparator.nullsLast(Comparator.naturalOrder())).thenComparing(Dish::getCode)).limit(100).map(Dish::getCode).toList();
            assertEquals(expected,actual);
        }
        assertEquals(imported.values().stream().filter(CatalogSourcePolicy::isCurrentSource)
                .filter(d -> Boolean.TRUE.equals(d.getSolverEligible()))
                .collect(java.util.stream.Collectors.groupingBy(Dish::getDishRole, java.util.stream.Collectors.counting()))
                .values().stream().mapToLong(c -> Math.min(c, 100L)).sum(), result.length);
        System.out.println("BULK_HTTP_PRODUCTION candidates="+result.length);
    }
}
