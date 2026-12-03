package com.example.mealoptimizerservice.service;

import com.example.mealoptimizerservice.client.FoodCatalogIntegrationClient;
import com.example.mealoptimizerservice.config.OptimizerConfiguration;
import com.example.mealoptimizerservice.dto.DishSolverDto;
import com.example.mealoptimizerservice.dto.request.GenerateDailyMealRequest;
import com.example.mealoptimizerservice.dto.request.GenerateWeeklyMealRequest;
import com.example.mealoptimizerservice.dto.request.MealEditPolicy;
import com.example.mealoptimizerservice.dto.request.SwapSingleDishRequest;
import com.example.mealoptimizerservice.entity.MealPlan;
import com.example.mealoptimizerservice.entity.MealPlanItem;
import com.example.mealoptimizerservice.entity.enums.MedicalTag;
import com.example.mealoptimizerservice.entity.enums.PlanningMode;
import com.example.mealoptimizerservice.entity.MealSlotTemplate;
import com.example.mealoptimizerservice.entity.SolverWeightProfile;
import com.example.mealoptimizerservice.entity.enums.DishRole;
import com.example.mealoptimizerservice.entity.enums.IngredientGroup;
import com.example.mealoptimizerservice.entity.enums.MealSlot;
import com.example.mealoptimizerservice.dao.repository.*;
import com.example.mealoptimizerservice.solver.CpSatMealOptimizationEngine;
import com.google.ortools.Loader;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.ArrayList;
import java.util.Optional;
import java.util.Set;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MealExclusionPipelineTest {
    private static class StopAtCatalog extends RuntimeException {}

    @Test void detailedSwapKeepsRecordedAndCurrentExclusionsAndTheGeneralMode() {
        var plans = mock(MealPlanRepository.class);
        var catalog = mock(FoodCatalogIntegrationClient.class);
        var item = MealPlanItem.builder().id(5L).dishId(6L).dishCode("NIN_BULK_TEST").mealSlot(MealSlot.BREAKFAST).build();
        var plan = MealPlan.builder().id(7L).userId(12L).version(2L).changePolicyRecorded(true)
                .planningMode(PlanningMode.GENERAL_REFERENCE).templateCode(GeneralReferencePolicy.TEMPLATE)
                .excludedDishIds(Set.of(8L)).contraindications(Set.of(MedicalTag.ALLERGEN_EGG))
                .items(new java.util.ArrayList<>(List.of(item))).build();
        when(plans.findOwnedForUpdate(7L,12L)).thenReturn(java.util.Optional.of(plan));
        when(catalog.fetchCandidatesForSolver(any(),any(),any(),any(),any(),any())).thenThrow(new StopAtCatalog());
        var service = new MealOptimizerService(mock(SolverWeightProfileRepository.class),mock(MealSlotTemplateRepository.class),plans,
                mock(CuratedFallbackPlanRepository.class),mock(SolverAuditLogRepository.class),catalog,
                mock(CpSatMealOptimizationEngine.class),mock(DiabeticClinicalTargetCalculator.class),null,mock(ThreadPoolTaskExecutor.class));
        var input = SwapSingleDishRequest.builder().droppedMealPlanItemId(5L)
                .policy(new MealEditPolicy(2L,Set.of(9L),Set.of(MedicalTag.ALLERGEN_SOY))).build();
        assertThrows(StopAtCatalog.class,() -> service.swapSingleDishInPlan(12L,7L,input));
        verify(catalog).fetchCandidatesForSolver(eq(12L),any(),eq(Set.of(MedicalTag.ALLERGEN_EGG,MedicalTag.ALLERGEN_SOY)),
                eq(Set.of(8L,9L)),any(),eq(PlanningMode.GENERAL_REFERENCE));
        verify(plans,never()).saveAndFlush(any());
    }

    private void verifyExclusions(Set<Long> explicit, Set<Long> recent, Set<Long> expected) {
        MealSlotTemplateRepository templates = mock(MealSlotTemplateRepository.class);
        FoodCatalogIntegrationClient catalog = mock(FoodCatalogIntegrationClient.class);
        when(templates.findByTemplateCodeOrderByIdAsc("STANDARD_4_MEALS"))
                .thenReturn(List.of(MealSlotTemplate.builder().mealSlot(MealSlot.BREAKFAST).build()));
        when(catalog.fetchCandidatesForSolver(any(), any(), any(), any(), any(), any()))
                .thenThrow(new StopAtCatalog());
        MealOptimizerService service = new MealOptimizerService(
                mock(SolverWeightProfileRepository.class), templates, mock(MealPlanRepository.class),
                mock(CuratedFallbackPlanRepository.class), mock(SolverAuditLogRepository.class), catalog,
                mock(CpSatMealOptimizationEngine.class), mock(DiabeticClinicalTargetCalculator.class), null,
                mock(ThreadPoolTaskExecutor.class));
        GenerateDailyMealRequest request = GenerateDailyMealRequest.builder().excludedDishIds(explicit).build();
        assertThrows(StopAtCatalog.class, () -> ReflectionTestUtils.invokeMethod(service,
                "runOptimizationPipelineWithExtraExclusions", 12L, request, recent, false, "TEST"));
        verify(catalog).fetchCandidatesForSolver(eq(12L), any(), any(), eq(expected), eq(Set.of(MealSlot.BREAKFAST)),any());
    }

    @Test
    void explicitExclusionsAreMergedWithRecentDishesBeforeCatalogSelection() {
        verifyExclusions(Set.of(4L, 8L), Set.of(8L, 9L), Set.of(4L, 8L, 9L));
    }

    @Test
    void callersWithoutExplicitExclusionsKeepExistingBehavior() {
        verifyExclusions(Set.of(), Set.of(9L), Set.of(9L));
    }
    @Test void generalMayReusePreviousDaysButKeepsExplicitUserExclusions() {
        var plans=mock(MealPlanRepository.class);
        Set<Long> allForty=java.util.stream.LongStream.rangeClosed(1,40).boxed().collect(java.util.stream.Collectors.toSet());
        when(plans.findRecentDishIdsByUserId(any(),any(),any())).thenReturn(allForty);
        var catalog=mock(FoodCatalogIntegrationClient.class);
        when(catalog.fetchCandidatesForSolver(any(),any(),any(),any(),any(),any())).thenThrow(new StopAtCatalog());
        var service=new MealOptimizerService(mock(SolverWeightProfileRepository.class),mock(MealSlotTemplateRepository.class),plans,
                mock(CuratedFallbackPlanRepository.class),mock(SolverAuditLogRepository.class),catalog,
                mock(CpSatMealOptimizationEngine.class),mock(DiabeticClinicalTargetCalculator.class),null,mock(ThreadPoolTaskExecutor.class));
        var request=GenerateDailyMealRequest.builder().planDate(java.time.LocalDate.of(2026,11,25))
                .planningMode(com.example.mealoptimizerservice.entity.enums.PlanningMode.GENERAL_REFERENCE).excludedDishIds(Set.of(8L)).build();
        assertThrows(StopAtCatalog.class,()->service.generateOptimalDailyMealPlan(12L,request));
        verify(catalog).fetchCandidatesForSolver(eq(12L),any(),any(),eq(Set.of(8L)),any(),any());
        verify(plans,never()).findRecentDishIdsByUserId(any(),any(),any());
    }

    @Test void personalMedicalWeekCanReuseDishesWhileKeepingAllergyAndExplicitExclusions() throws Exception {
        Loader.loadNativeLibraries();
        var templates = mock(MealSlotTemplateRepository.class);
        var weights = mock(SolverWeightProfileRepository.class);
        var slots = new ArrayList<MealSlotTemplate>();
        when(templates.saveAll(anyList())).thenAnswer(call -> {
            slots.addAll(call.getArgument(0));
            return slots;
        });
        new OptimizerConfiguration(weights, templates).seedOptimizerDefaults().run();
        when(templates.findByTemplateCodeOrderByIdAsc("STANDARD_4_MEALS")).thenReturn(slots);
        when(weights.findFirstByIsDefaultTrue()).thenReturn(Optional.of(SolverWeightProfile.builder()
                .maxTimeSeconds(1.5).numSearchWorkers(1).build()));

        var dishes = new ArrayList<DishSolverDto>();
        dishes.add(testDish(1, MealSlot.BREAKFAST, DishRole.COMPOSITE_DISH, 50, 15));
        dishes.add(testDish(2, MealSlot.AFTERNOON_SNACK, DishRole.SNACK, 16, 5));
        for (MealSlot meal : List.of(MealSlot.LUNCH, MealSlot.DINNER)) {
            dishes.add(testDish(dishes.size() + 1, meal, DishRole.MAIN_STARCH, 40, 12));
            dishes.add(testDish(dishes.size() + 1, meal, DishRole.PROTEIN_DISH, 0, 0));
            dishes.add(testDish(dishes.size() + 1, meal, DishRole.VEGGIE_DISH, 8, 3));
            dishes.add(testDish(dishes.size() + 1, meal, DishRole.SOUP, 4, 1));
        }

        var catalog = mock(FoodCatalogIntegrationClient.class);
        var allergies = Set.of(MedicalTag.ALLERGEN_EGG, MedicalTag.ALLERGEN_SOY);
        var exclusions = Set.of(99L);
        when(catalog.fetchCandidatesForSolver(eq(12L), any(), eq(allergies), eq(exclusions), any(), eq(PlanningMode.MEDICAL)))
                .thenReturn(dishes);
        var plans = mock(MealPlanRepository.class);
        when(plans.saveAndFlush(any())).thenAnswer(call -> {
            MealPlan plan = call.getArgument(0);
            plan.setId((long) plan.getPlanDate().getDayOfMonth());
            plan.setVersion(0L);
            return plan;
        });
        var executor = new ThreadPoolTaskExecutor();
        executor.initialize();
        try {
            var service = new MealOptimizerService(weights, templates, plans, mock(CuratedFallbackPlanRepository.class),
                    mock(SolverAuditLogRepository.class), catalog, new CpSatMealOptimizationEngine(),
                    mock(DiabeticClinicalTargetCalculator.class), null, executor);
            LocalDate start = LocalDate.of(2026, 12, 1);
            var daily = GenerateDailyMealRequest.builder().patientContraindications(allergies).excludedDishIds(exclusions).build();
            var week = GenerateWeeklyMealRequest.builder().startDate(start).dailyTargetTemplate(daily).build();
            var results = service.generateWeeklyMealPlans(12L, week);
            assertEquals(7, results.size());
            for (int day = 0; day < 7; day++) {
                var result = results.get(day);
                assertEquals(start.plusDays(day), result.getPlanDate());
                assertEquals(PlanningMode.MEDICAL, result.getPlanningMode());
                assertTrue(result.getActualTotalGl().compareTo(daily.getMaxDailyGl()) <= 0);
                assertTrue(result.getActualCaloriesKcal().subtract(daily.getTargetCaloriesKcal()).abs()
                        .compareTo(new java.math.BigDecimal("160")) <= 0);
            }
            verify(catalog, times(7)).fetchCandidatesForSolver(eq(12L), any(), eq(allergies), eq(exclusions), any(), eq(PlanningMode.MEDICAL));
            daily.setTargetCaloriesKcal(new java.math.BigDecimal("3500"));
            assertThrows(com.example.mealoptimizerservice.exception.OptimizerBusinessException.class,
                    () -> service.generateWeeklyMealPlans(12L, week));
            verify(plans, times(7)).saveAndFlush(any());
        } finally {
            executor.shutdown();
        }
    }

    private DishSolverDto testDish(long id, MealSlot slot, DishRole role, long carb, long gl) {
        return DishSolverDto.builder().dishId(id).code("NIN_BULK_TEST_" + id).nameVi("Synthetic dish " + id)
                .validMealSlots(Set.of(slot)).role(role).ingredientGroup(IngredientGroup.MIXED)
                .minServingX2(2).maxServingX2(2).stepServingX2(2)
                .caloriesX10(1600L).netCarbX10(carb * 10).glX10(gl * 10).proteinX10(70L).fatX10(50L)
                .fiberX10(21L).sodiumX10(600L).cholesterolX10(30L).build();
    }
}
