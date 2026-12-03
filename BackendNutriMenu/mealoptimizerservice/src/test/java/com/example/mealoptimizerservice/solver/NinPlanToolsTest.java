package com.example.mealoptimizerservice.solver;

import com.example.mealoptimizerservice.client.FoodCatalogIntegrationClient;
import com.example.mealoptimizerservice.config.OptimizerConfiguration;
import com.example.mealoptimizerservice.dao.repository.*;
import com.example.mealoptimizerservice.dto.request.*;
import com.example.mealoptimizerservice.entity.*;
import com.example.mealoptimizerservice.entity.enums.*;
import com.example.mealoptimizerservice.service.*;
import com.google.ortools.Loader;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import tools.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class NinPlanToolsTest {
    @ParameterizedTest
    @EnumSource(PlanningMode.class)
    void rebalanceKeepsEatenSnapshotsAndUsesTheSavedDailyEnergyRange(PlanningMode mode) throws Exception {
        Loader.loadNativeLibraries();
        var catalog = mock(FoodCatalogIntegrationClient.class);
        var candidates = NinBulkSourceDatasetTest.sourceCandidates(Set.of("ALLERGEN_EGG", "ALLERGEN_SOY"), mode);
        when(catalog.fetchCandidatesForSolver(any(),any(),anySet(),anySet(),anySet(),any())).thenAnswer(call -> {
            Set<Long> excluded = call.getArgument(3);
            return candidates.stream().filter(dish -> !excluded.contains(dish.getDishId())).toList();
        });
        var weights = mock(SolverWeightProfileRepository.class);
        when(weights.findFirstByIsDefaultTrue()).thenReturn(Optional.of(SolverWeightProfile.builder().maxTimeSeconds(2.0).numSearchWorkers(2).build()));
        var templates = mock(MealSlotTemplateRepository.class);
        List<MealSlotTemplate> slots = new ArrayList<>();
        when(templates.saveAll(anyList())).thenAnswer(c -> {
            slots.addAll(c.getArgument(0));
            return slots;
        });
        new OptimizerConfiguration(weights, templates).seedOptimizerDefaults().run();
        when(templates.findByTemplateCodeOrderByIdAsc("STANDARD_4_MEALS")).thenReturn(slots);
        var plans = mock(MealPlanRepository.class);
        var stored = new AtomicReference<MealPlan>();
        when(plans.saveAndFlush(any())).thenAnswer(call -> {
            MealPlan plan = call.getArgument(0); plan.setId(77L); plan.setVersion(0L);
            for (int i=0; i<plan.getItems().size(); i++) if (plan.getItems().get(i).getId()==null) plan.getItems().get(i).setId(100L+i);
            stored.set(plan); return plan;
        });
        when(plans.findOwnedForUpdate(77L,99L)).thenAnswer(c -> Optional.of(stored.get()));
        when(plans.findById(77L)).thenAnswer(c -> Optional.of(stored.get()));
        var executor = new ThreadPoolTaskExecutor(); executor.setCorePoolSize(1); executor.initialize();
        try {
            var engine = spy(new CpSatMealOptimizationEngine());
            var service = new MealOptimizerService(weights,templates,plans,
                    mock(CuratedFallbackPlanRepository.class),mock(SolverAuditLogRepository.class),catalog,engine,
                    mock(DiabeticClinicalTargetCalculator.class),new MealPlanArchiveService(mock(MealPlanRevisionRepository.class),new ObjectMapper()),executor);
            service.generateOptimalDailyMealPlan(99L,GenerateDailyMealRequest.builder().planDate(LocalDate.of(2026,11,26))
                    .planningMode(mode).targetCaloriesKcal(new BigDecimal("1800"))
                    .enableRandomPerturbation(false).build());
            var plan = stored.get();
            var eatenSlots = Set.of(MealSlot.BREAKFAST);
            int solves = 2;
            if (mode == PlanningMode.MEDICAL) {
                assertEquals(MealSlotTemplate.MEDICAL_OPTIONAL_SOUP, plan.getTemplateCode());
                var snack = plan.getItems().stream().filter(item -> item.getMealSlot() == MealSlot.AFTERNOON_SNACK).findFirst().orElseThrow();
                service.swapSingleDishInPlan(99L, 77L, SwapSingleDishRequest.builder().droppedMealPlanItemId(snack.getId()).build());
                assertTrue(plan.getItems().stream().noneMatch(item -> snack.getDishId().equals(item.getDishId())));
                eatenSlots = Set.of(MealSlot.BREAKFAST, MealSlot.LUNCH, MealSlot.DINNER);
                solves = 3;
            }
            Set<MealSlot> selected = eatenSlots;
            var eaten = plan.getItems().stream().filter(item -> selected.contains(item.getMealSlot())).toList();
            var request = RebalanceRemainingMealsRequest.builder().alreadyEatenSlots(selected)
                    .consumedCaloriesKcal(sum(eaten,MealPlanItem::getSnapshotCaloriesKcal))
                    .consumedNetCarbG(sum(eaten,MealPlanItem::getSnapshotNetCarbG))
                    .consumedProteinG(sum(eaten,MealPlanItem::getSnapshotProteinG))
                    .consumedFatG(sum(eaten,MealPlanItem::getSnapshotFatG))
                    .policy(mode == PlanningMode.GENERAL_REFERENCE ? new MealEditPolicy(0L,Set.of(),Set.of()) : null)
                    .build();
            var result = service.rebalanceRemainingMeals(99L,77L,request);
            assertTrue(Set.of(SolverRunStatus.FEASIBLE,SolverRunStatus.OPTIMAL).contains(result.getSolverStatus()));
            assertEquals(eaten, plan.getItems().stream().filter(item -> selected.contains(item.getMealSlot())).toList());
            BigDecimal sodiumCap = mode == PlanningMode.MEDICAL ? new BigDecimal("2000") : new BigDecimal("2400");
            assertTrue(plan.getActualSodiumMg().compareTo(sodiumCap) <= 0);
            assertTrue(plan.getActualCaloriesKcal().subtract(new BigDecimal("1800")).abs().compareTo(new BigDecimal("180")) <= 0);
            var contexts = org.mockito.ArgumentCaptor.forClass(CpSatMealOptimizationEngine.SolverInputContext.class);
            verify(engine,times(solves)).solveOptimalMealPlan(contexts.capture());
            var rebalance = contexts.getAllValues().getLast();
            assertEquals(mode,rebalance.getPlanningMode());
            if (mode == PlanningMode.GENERAL_REFERENCE) {
                assertFalse(rebalance.isEvaluateFiber());
                assertEquals(0,new BigDecimal("100").compareTo(rebalance.getActiveSlots().stream().map(MealSlotTemplate::getCalorieRatioPct).reduce(BigDecimal.ZERO,BigDecimal::add).setScale(5,java.math.RoundingMode.HALF_UP)));
            } else {
                assertEquals(1, rebalance.getActiveSlots().size());
                assertEquals(MealSlot.AFTERNOON_SNACK, rebalance.getActiveSlots().getFirst().getMealSlot());
                assertTrue(sum(plan.getItems().stream().filter(item -> !selected.contains(item.getMealSlot())).toList(),
                        MealPlanItem::getSnapshotCaloriesKcal).compareTo(new BigDecimal("315")) < 0);
                var savedItems = List.copyOf(plan.getItems());
                request.setConsumedCaloriesKcal(new BigDecimal("1980"));
                assertEquals(422, assertThrows(com.example.mealoptimizerservice.exception.OptimizerBusinessException.class,
                        () -> service.rebalanceRemainingMeals(99L, 77L, request)).getStatus().value());
                assertEquals(savedItems, plan.getItems());
                verify(plans, times(3)).saveAndFlush(any());
            }
            System.out.println("NIN_TOOLS_REBALANCE "+result.getSolverStatus()+" kcal="+plan.getActualCaloriesKcal());
        } finally { executor.shutdown(); }
    }

    private BigDecimal sum(List<MealPlanItem> items,java.util.function.Function<MealPlanItem,BigDecimal> value) {
        return items.stream().map(value).reduce(BigDecimal.ZERO,BigDecimal::add);
    }
}
