package com.example.mealoptimizerservice.solver;

import com.example.mealoptimizerservice.config.OptimizerConfiguration;
import com.example.mealoptimizerservice.dao.repository.MealSlotTemplateRepository;
import com.example.mealoptimizerservice.dao.repository.SolverWeightProfileRepository;
import com.example.mealoptimizerservice.dto.DishSolverDto;
import com.example.mealoptimizerservice.dto.response.MealPlanResponse;
import com.example.mealoptimizerservice.entity.*;
import com.example.mealoptimizerservice.entity.enums.*;
import com.example.mealoptimizerservice.service.GeneralReferencePolicy;
import com.example.mealoptimizerservice.service.NewSourceCatalogPolicy;
import com.example.mealoptimizerservice.exception.OptimizerBusinessException;
import com.google.ortools.Loader;
import org.junit.jupiter.api.*;
import tools.jackson.databind.*;
import java.math.*;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.ArgumentMatchers.anyList;

/** Real bulk source values and explicit egg/soy evidence, native CP-SAT; no DB or HTTP claims. */
class NinBulkSourceDatasetTest {
    @BeforeAll static void nativeLibraries() { Loader.loadNativeLibraries(); }
    static Long scaled(JsonNode value) { return value==null || value.isNull() || value.isMissingNode() ? null : value.decimalValue().multiply(BigDecimal.TEN).setScale(0,RoundingMode.HALF_UP).longValueExact(); }
    static List<DishSolverDto> sourceCandidates(boolean requireEggSoy) throws Exception {
        return sourceCandidates(requireEggSoy ? Set.of("ALLERGEN_EGG", "ALLERGEN_SOY") : Set.of());
    }
    static List<DishSolverDto> sourceCandidates(Set<String> allergens) throws Exception {
        return sourceCandidates(allergens, PlanningMode.GENERAL_REFERENCE);
    }

    private static JsonNode sourceCatalog(PlanningMode mode) throws Exception {
        Path path=Path.of("../foodcatalogservice/src/main/resources/catalog/nin-bulk-20261126/nin-source-import.json");
        if(!Files.isRegularFile(path))path=Path.of("foodcatalogservice/src/main/resources/catalog/nin-bulk-20261126/nin-source-import.json");
        var mapper=new ObjectMapper(); var source=mapper.readTree(Files.readString(path));
        if (mode == PlanningMode.MEDICAL) {
            var published = mapper.readTree(Files.readString(path.resolveSibling("../published-gi/source-import.json").normalize()));
            ((tools.jackson.databind.node.ArrayNode) source.path("ingredients")).addAll((tools.jackson.databind.node.ArrayNode) published.path("ingredients"));
            ((tools.jackson.databind.node.ArrayNode) source.path("dishes")).addAll((tools.jackson.databind.node.ArrayNode) published.path("dishes"));
        }
        return source;
    }

    static Map<String, Set<String>> medicalAllergenEvidence() throws Exception {
        var mapper = new ObjectMapper();
        var result = new HashMap<String, Set<String>>();
        for (var row : sourceCatalog(PlanningMode.MEDICAL).path("dishes")) {
            if (!row.path("solverEligible").asBoolean()) continue;
            var quality = mapper.readTree(row.path("qualityJson").asString());
            if (!quality.path("medicalEligible").asBoolean()) continue;
            var confirmed = new HashSet<String>();
            quality.path("perAllergenEvidence").properties().stream()
                    .filter(entry -> "ABSENT_CONFIRMED".equals(entry.getValue().path("status").asString()))
                    .forEach(entry -> confirmed.add(entry.getKey()));
            result.put(row.path("code").asString(), confirmed);
        }
        return result;
    }

    static List<DishSolverDto> sourceCandidates(Set<String> allergens, PlanningMode mode) throws Exception {
        return sourceCandidates(allergens, mode, false);
    }

    static List<DishSolverDto> sourceCandidates(Set<String> allergens, PlanningMode mode, boolean reference) throws Exception {
        var mapper = new ObjectMapper();
        var source = sourceCatalog(mode);
        Path reviewPath = Path.of("../foodcatalogservice/src/main/resources/catalog/nin-bulk-20261126/medical-reference-screening.json");
        if (!Files.isRegularFile(reviewPath)) reviewPath = Path.of("foodcatalogservice/src/main/resources/catalog/nin-bulk-20261126/medical-reference-screening.json");
        var review = reference ? mapper.readTree(Files.readString(reviewPath)) : null;
        var rejected = new HashSet<String>();
        if (reference) review.path("energyDiscrepancyCodes").forEach(code -> rejected.add(code.asString()));
        Map<String,IngredientGroup> groups=new HashMap<>(); Map<String,Long> identities=new HashMap<>(); long next=10000;
        for(var row:source.path("ingredients")) { String code=row.path("code").asString(); identities.put(code,next++);groups.put(code,IngredientGroup.valueOf(row.path("group").asString())); }
        List<DishSolverDto> candidates=new ArrayList<>();
        for(var row:source.path("dishes")) {
            if(!row.path("solverEligible").asBoolean())continue;
            var quality=mapper.readTree(row.path("qualityJson").asString());
            String code = row.path("code").asString();
            var n = row.path("nutrition");
            boolean reviewedLowGl = reference && review.path("lowGlSourceImageHashes").has(code)
                    && review.path("lowGlSourceImageHashes").path(code).asString().equals(quality.path("imageSha256").asString())
                    && n.path("estimatedGi").isNull() && n.path("netCarbG").decimalValue().compareTo(BigDecimal.valueOf(9)) <= 0;
            if (rejected.contains(code) || mode == PlanningMode.MEDICAL && !reviewedLowGl && !quality.path("medicalEligible").asBoolean()) continue;
            var gi = scaled(n.path("estimatedGi"));
            var evidence = quality.path("glycemicEvidence");
            if (reference && !reviewedLowGl && gi != null && (gi > 500
                    || !"MATCHED_MEASURED_GI".equals(evidence.path("status").asString())
                    || !evidence.path("reference").path("sourceUrl").asString().startsWith("https://"))) continue;
            if (!allergens.stream().allMatch(tag -> "ABSENT_CONFIRMED".equals(
                    quality.path("perAllergenEvidence").path(tag).path("status").asString()))) continue;
            Set<MealSlot> slots=new HashSet<>();for(var slot:row.path("mealSlots"))slots.add(MealSlot.valueOf(slot.asString()));
            Map<Long,DishSolverDto.RawIngredientNeedDto> ingredients=new LinkedHashMap<>(); IngredientGroup primary=IngredientGroup.MIXED;
            for(var item:row.path("recipeItems")) {
                String ingredientCode=item.path("ingredientCode").asString(); long id=identities.get(ingredientCode);
                ingredients.put(id,DishSolverDto.RawIngredientNeedDto.builder().ingredientId(id).ingredientNameVi(ingredientCode).group(groups.get(ingredientCode)).rawWeightG(item.path("rawWeightG").decimalValue()).build());
                if(item.path("mainIngredient").asBoolean())primary=groups.get(ingredientCode);
            }
            Long gl = scaled(n.path("glycemicLoad"));
            boolean estimated = reviewedLowGl && gl == null;
            if (estimated) gl = n.path("netCarbG").decimalValue().multiply(BigDecimal.valueOf(11)).setScale(0, RoundingMode.CEILING).longValueExact();
            var saturated = n.path("saturatedFatG");
            Long saturatedX10 = saturated.isNumber() ? saturated.decimalValue().movePointRight(1).setScale(0, RoundingMode.CEILING).longValueExact() : null;
            candidates.add(DishSolverDto.builder().dishId(1000L+candidates.size()).code(row.path("code").asString()).nameVi(row.path("nameVi").asString())
                    .role(DishRole.valueOf(row.path("dishRole").asString())).ingredientGroup(primary).validMealSlots(slots)
                    .caloriesX10(scaled(n.path("caloriesKcal"))).netCarbX10(scaled(n.path("netCarbG"))).proteinX10(scaled(n.path("proteinG"))).fatX10(scaled(n.path("fatG"))).sodiumX10(scaled(n.path("sodiumMg")))
                    .fiberX10(scaled(n.path("fiberG"))).glX10(gl).cholesterolX10(scaled(n.path("cholesterolMg")))
                    .estimatedGlycemicLoad(estimated).saturatedFatX10(saturatedX10)
                    .minServingX2(row.path("minServingScaledX2").asInt()).maxServingX2(row.path("maxServingScaledX2").asInt()).stepServingX2(row.path("stepServingScaledX2").asInt())
                    .rawIngredientsPerServing(ingredients).householdUnitLabel(row.path("householdUnitLabel").asString()).build());
        }
        return candidates;
    }
    @Test void medicalReadinessRunsNativeWithTheProductionMealStructure() throws Exception {
        var profiles = mock(SolverWeightProfileRepository.class);
        var templates = mock(MealSlotTemplateRepository.class);
        List<MealSlotTemplate> seededSlots = new ArrayList<>();
        when(templates.saveAll(anyList())).thenAnswer(call -> {
            seededSlots.addAll(call.getArgument(0));
            return seededSlots;
        });
        try {
            new OptimizerConfiguration(profiles, templates).seedOptimizerDefaults().run();
        } catch (Exception e) {
            throw new IllegalStateException("Could not obtain the production meal structure", e);
        }
        assertEquals(4, seededSlots.size());
        var slots = seededSlots.stream().map(slot -> slot.toBuilder()
                .templateCode(MealSlotTemplate.MEDICAL_OPTIONAL_SOUP).build()).toList();

        var infeasibleProfiles = new ArrayList<Set<String>>();
        for (Set<String> exclusions : List.<Set<String>>of(Set.of(), Set.of("ALLERGEN_EGG", "ALLERGEN_SOY"))) {
            var candidates = sourceCandidates(exclusions, PlanningMode.MEDICAL);
            NewSourceCatalogPolicy.requireCoverage(slots, candidates);
            assertEquals(exclusions.isEmpty(), candidates.stream().anyMatch(d -> "GI_PUBLISHED_GIL_1747".equals(d.getCode())));
            var result = new CpSatMealOptimizationEngine().solveOptimalMealPlan(
                    CpSatMealOptimizationEngine.SolverInputContext.builder()
                            .planningMode(PlanningMode.MEDICAL)
                            .targetCaloriesKcal(new BigDecimal("1800"))
                            .targetNetCarbG(new BigDecimal("247.5"))
                            .targetProteinG(new BigDecimal("90.0"))
                            .targetFatG(new BigDecimal("50.0"))
                            .maxDailyGl(new BigDecimal("80"))
                            .maxDailySodiumMg(new BigDecimal("2000"))
                            .maxDailyCholesterolMg(new BigDecimal("300"))
                            .minDailyFiberG(new BigDecimal("20"))
                            .activeSlots(slots).candidates(candidates)
                            .weightProfile(SolverWeightProfile.builder().maxTimeSeconds(1.5).numSearchWorkers(2).build())
                            .enableRandomPerturbation(false).build());
            boolean feasible = Set.of(SolverRunStatus.FEASIBLE, SolverRunStatus.OPTIMAL).contains(result.getStatus());
            long sodiumX20 = result.getSelectedDishes().stream().mapToLong(i -> i.getDish().getSodiumX10() * i.getServingScaledX2()).sum();
            assertTrue(sodiumX20 <= 40_000, "Medical sodium exceeded 2000mg QĐ 5481 ceiling: " + (sodiumX20 / 20.0));
            System.out.printf("NIN_MEDICAL_DAY excluded=%s candidates=%d status=%s%n",
                    exclusions, candidates.size(), result.getStatus());
            if (!feasible) {
                assertEquals(SolverRunStatus.INFEASIBLE, result.getStatus());
                infeasibleProfiles.add(exclusions);
                try {
                    NewSourceCatalogPolicy.requireCoverage(slots, candidates);
                } catch (OptimizerBusinessException error) {
                    System.out.println("NIN_MEDICAL_COVERAGE " + error.getMessage());
                }
            }
            if (feasible && exclusions.isEmpty()) {
                var selectedCodes = result.getSelectedDishes().stream().map(dish -> dish.getDish().getCode()).toList();
                assertTrue(result.getSelectedDishes().stream().anyMatch(dish -> dish.getMealSlot() == MealSlot.BREAKFAST
                        && Set.of("GI_PUBLISHED_ATK21_0438", "GI_PUBLISHED_ATK21_1987").contains(dish.getDish().getCode())),
                        selectedCodes::toString);
                assertFalse(selectedCodes.contains("GI_PUBLISHED_ATK21_0532"), selectedCodes::toString);
            }
        }
        assertTrue(infeasibleProfiles.isEmpty(), "Missing feasible medical days for " + infeasibleProfiles);
    }

    @Test void generalDayUsesOnlySourceDishesReviewedForFishNutsAndWheat() throws Exception {
        var candidates = sourceCandidates(Set.of("ALLERGEN_FISH", "ALLERGEN_NUT", "ALLERGEN_WHEAT"));
        var context = CpSatMealOptimizationEngine.SolverInputContext.builder()
                .planningMode(PlanningMode.GENERAL_REFERENCE).evaluateFiber(false).evaluateCholesterol(false)
                .targetCaloriesKcal(new BigDecimal("1800")).targetNetCarbG(new BigDecimal("247.5"))
                .targetProteinG(new BigDecimal("78.75")).targetFatG(new BigDecimal("55"))
                .maxDailySodiumMg(new BigDecimal("2400")).activeSlots(GeneralReferencePolicy.slots())
                .candidates(candidates).weightProfile(SolverWeightProfile.builder()
                        .maxTimeSeconds(1.5).numSearchWorkers(2).build()).enableRandomPerturbation(false).build();
        var result = new CpSatMealOptimizationEngine().solveOptimalMealPlan(context);
        assertTrue(Set.of(SolverRunStatus.FEASIBLE, SolverRunStatus.OPTIMAL).contains(result.getStatus()),
                () -> "Status " + result.getStatus() + " with " + candidates.size() + " reviewed dishes");
    }
    @Test void actualBulkEggSoyMenuKeepsUnknownOptionalNutrientsUnknown() throws Exception {
        var candidates=sourceCandidates(true);
        assertTrue(candidates.size()>20,"Need real reviewed egg/soy candidates");
        SolverInputDataValidator.validate(candidates,PlanningMode.GENERAL_REFERENCE);
        assertThrows(IllegalArgumentException.class,()->SolverInputDataValidator.validate(candidates,PlanningMode.MEDICAL));
        boolean fiber=candidates.stream().allMatch(d -> d.getFiberX10()!=null),chol=candidates.stream().allMatch(d -> d.getCholesterolX10()!=null);
        assertFalse(fiber); assertFalse(chol);
        for (int target:List.of(1600,1800,2000)) {
        var ctx=CpSatMealOptimizationEngine.SolverInputContext.builder().planningMode(PlanningMode.GENERAL_REFERENCE).evaluateFiber(fiber).evaluateCholesterol(chol)
                .targetCaloriesKcal(BigDecimal.valueOf(target)).targetNetCarbG(new BigDecimal("247.5")).targetProteinG(new BigDecimal("78.75")).targetFatG(new BigDecimal("55"))
                .maxDailySodiumMg(new BigDecimal("2400")).activeSlots(GeneralReferencePolicy.slots()).candidates(candidates)
                .weightProfile(SolverWeightProfile.builder().maxTimeSeconds(1.5).numSearchWorkers(2).build()).enableRandomPerturbation(false).build();
        long start=System.nanoTime(); var result=new CpSatMealOptimizationEngine().solveOptimalMealPlan(ctx);
        assertTrue(Set.of(SolverRunStatus.FEASIBLE,SolverRunStatus.OPTIMAL).contains(result.getStatus()),result.getStatus()+"; candidates="+candidates.size());
        assertTrue((System.nanoTime()-start)/1_000_000<5000,"Must fit deployed bulkhead");
        long energy=result.getSelectedDishes().stream().mapToLong(i -> i.getDish().getCaloriesX10()*i.getServingScaledX2()).sum();
        long sodium=result.getSelectedDishes().stream().mapToLong(i -> i.getDish().getSodiumX10()*i.getServingScaledX2()).sum();
        assertTrue(energy>=target*18 && energy<=target*22);assertTrue(sodium<=48000);
        assertTrue(result.getSelectedDishes().stream().allMatch(i -> i.getDish().getCode().startsWith("NIN_BULK_")));
        assertEquals(result.getSelectedDishes().size(),result.getSelectedDishes().stream().map(i -> i.getDish().getDishId()).distinct().count());
        System.out.println("BULK_EGG_SOY_"+target+" "+result.getStatus()+" candidates="+candidates.size()+" kcal="+energy/20.0+" sodiumMg="+sodium/20.0);
        for(var item:result.getSelectedDishes())System.out.println(item.getMealSlot()+" "+item.getDish().getCode()+" x"+item.getServingScaledX2()/2.0);
        }
        var plan=MealPlan.builder().planningMode(PlanningMode.GENERAL_REFERENCE).evaluateFiber(false).evaluateCholesterol(false).solverStatus(SolverRunStatus.FEASIBLE).build();
        var item=new MealPlanItem();item.setSnapshotCaloriesKcal(BigDecimal.ONE);item.setSnapshotNetCarbG(BigDecimal.ONE);item.setSnapshotProteinG(BigDecimal.ONE);item.setSnapshotFatG(BigDecimal.ONE);
        item.setSnapshotFiberG(null);item.setSnapshotGl(null);item.setSnapshotCholesterolMg(null);item.setMealSlot(MealSlot.BREAKFAST);plan.getItems().add(item);plan.recalculateTotalsFromItems();
        assertNull(plan.getActualFiberG());assertNull(plan.getActualTotalGl());assertNull(plan.getActualCholesterolMg());
        var response=MealPlanResponse.fromEntity(plan,null,List.of());
        assertFalse(response.isEvaluateFiber());assertFalse(response.isEvaluateCholesterol());assertTrue(response.getMedicalWarnings().stream().anyMatch(s -> s.contains("chưa đánh giá")));
    }
    @Test void bulkGeneralProductionPoolFitsProductionBudget() throws Exception {
        var all=sourceCandidates(false);
        assertTrue(all.size()>500);
        Map<DishRole,List<DishSolverDto>> roles=new EnumMap<>(DishRole.class);
        all.stream().sorted(Comparator.comparing(DishSolverDto::getGlX10,Comparator.nullsLast(Comparator.naturalOrder())).thenComparing(DishSolverDto::getCode))
                .forEach(d -> roles.computeIfAbsent(d.getRole(),key -> new ArrayList<>()).add(d));
        var candidates=roles.values().stream().flatMap(list -> list.stream().limit(25)).toList();
        assertEquals(143,candidates.size());
        var ctx=CpSatMealOptimizationEngine.SolverInputContext.builder().planningMode(PlanningMode.GENERAL_REFERENCE).evaluateFiber(false).evaluateCholesterol(false)
                .targetCaloriesKcal(new BigDecimal("1800")).targetNetCarbG(new BigDecimal("247.5")).targetProteinG(new BigDecimal("78.75")).targetFatG(new BigDecimal("55"))
                .maxDailySodiumMg(new BigDecimal("2400")).activeSlots(GeneralReferencePolicy.slots()).candidates(candidates)
                .weightProfile(SolverWeightProfile.builder().maxTimeSeconds(1.5).numSearchWorkers(2).build()).enableRandomPerturbation(false).build();
        long start=System.nanoTime();var result=new CpSatMealOptimizationEngine().solveOptimalMealPlan(ctx);long millis=(System.nanoTime()-start)/1_000_000;
        assertTrue(Set.of(SolverRunStatus.FEASIBLE,SolverRunStatus.OPTIMAL).contains(result.getStatus()),result.getStatus().name());
        assertTrue(millis<5000,"Production source pool must fit deployed bulkhead");
        long energy=result.getSelectedDishes().stream().mapToLong(i -> i.getDish().getCaloriesX10()*i.getServingScaledX2()).sum();
        long sodium=result.getSelectedDishes().stream().mapToLong(i -> i.getDish().getSodiumX10()*i.getServingScaledX2()).sum();
        assertTrue(energy>=32400 && energy<=39600);assertTrue(sodium<=48000);
        System.out.println("BULK_NO_ALLERGY_1800 "+result.getStatus()+" candidates="+candidates.size()+" millis="+millis+" kcal="+energy/20.0+" sodiumMg="+sodium/20.0);
    }
}
