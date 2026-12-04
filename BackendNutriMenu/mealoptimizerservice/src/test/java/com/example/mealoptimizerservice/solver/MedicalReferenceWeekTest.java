package com.example.mealoptimizerservice.solver;

import com.example.mealoptimizerservice.config.OptimizerConfiguration;
import com.example.mealoptimizerservice.dao.repository.MealSlotTemplateRepository;
import com.example.mealoptimizerservice.dao.repository.SolverWeightProfileRepository;
import com.example.mealoptimizerservice.dto.DishSolverDto;
import com.example.mealoptimizerservice.entity.MealSlotTemplate;
import com.example.mealoptimizerservice.entity.SolverWeightProfile;
import com.example.mealoptimizerservice.entity.enums.MealSlot;
import com.example.mealoptimizerservice.entity.enums.PlanningMode;
import com.example.mealoptimizerservice.entity.enums.SolverRunStatus;
import com.example.mealoptimizerservice.exception.OptimizerBusinessException;
import com.example.mealoptimizerservice.service.MedicalReferencePolicy;
import com.example.mealoptimizerservice.service.NewSourceCatalogPolicy;
import com.google.ortools.Loader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

class MedicalReferenceWeekTest {
    @Test
    void explicitNegativeScreeningIsRequired() {
        assertThrows(OptimizerBusinessException.class, () -> MedicalReferencePolicy.requireScreening(null));
        assertEquals(MedicalReferencePolicy.OUT_OF_SCOPE,
                assertThrows(OptimizerBusinessException.class, () -> MedicalReferencePolicy.requireScreening(true)).getMessage());
        assertDoesNotThrow(() -> MedicalReferencePolicy.requireScreening(false));
    }

    @ParameterizedTest
    @ValueSource(ints = {1400, 1600})
    void solvesSevenDaysWithActualSourceData(int kcal) throws Exception {
        runWeek(kcal, false);
    }

    @Test
    void diagnosesInfeasible1800WithoutSavingAPartialWeek() throws Exception {
        runWeek(1800, true);
    }

    private void runWeek(int kcal, boolean expectInfeasible) throws Exception {
        Loader.loadNativeLibraries();
        MedicalReferencePolicy.requireScreening(false);
        var candidates = NinBulkSourceDatasetTest.sourceCandidates(Set.of(), PlanningMode.MEDICAL, true);
        assertEquals(156, candidates.size());
        var templates = mock(MealSlotTemplateRepository.class);
        var slots = new ArrayList<MealSlotTemplate>();
        when(templates.saveAll(anyList())).thenAnswer(call -> {
            slots.addAll(call.getArgument(0));
            return slots;
        });
        new OptimizerConfiguration(mock(SolverWeightProfileRepository.class), templates).seedOptimizerDefaults().run();
        var activeSlots = slots.stream().map(slot -> slot.toBuilder().templateCode(MedicalReferencePolicy.TEMPLATE).build()).toList();
        NewSourceCatalogPolicy.requireCoverage(activeSlots, candidates);
        var engine = new CpSatMealOptimizationEngine();
        var menus = new LinkedHashSet<Set<Long>>();
        var allDishes = new HashSet<Long>();
        BigDecimal energy = BigDecimal.valueOf(kcal);
        for (int day = 1; day <= 7; day++) {
            var result = engine.solveOptimalMealPlan(CpSatMealOptimizationEngine.SolverInputContext.builder()
                    .planningMode(PlanningMode.MEDICAL).medicalReference(true).targetCaloriesKcal(energy)
                    .targetNetCarbG(energy.multiply(new BigDecimal("0.1375")))
                    .targetProteinG(energy.multiply(new BigDecimal("0.05")))
                    .targetFatG(energy.divide(BigDecimal.valueOf(36), 2, java.math.RoundingMode.HALF_UP))
                    .maxDailyGl(BigDecimal.valueOf(80)).maxDailySodiumMg(BigDecimal.valueOf(2000))
                    .maxDailyCholesterolMg(BigDecimal.valueOf(300)).minDailyFiberG(BigDecimal.valueOf(20))
                    .activeSlots(activeSlots).candidates(candidates).previousMenus(menus)
                    .enableRandomPerturbation(false)
                    .weightProfile(SolverWeightProfile.builder().numSearchWorkers(4).maxTimeSeconds(5.0).build())
                    .build());
            var items = result.getSelectedDishes();
            if (result.getStatus() == SolverRunStatus.INFEASIBLE) {
                assertTrue(expectInfeasible, () -> "Unexpected conflict at " + kcal + ": " + result.getConflictingRules());
                assertEquals(1, day);
                assertTrue(items.isEmpty());
                assertFalse(result.getConflictingRules().isEmpty());
                System.out.printf("STEP3 target=%d failedDay=%d status=INFEASIBLE conflicts=%s distinctDishesPartial=%d%n",
                        kcal, day, result.getConflictingRules(), allDishes.size());
                return;
            }
            assertTrue(Set.of(SolverRunStatus.FEASIBLE, SolverRunStatus.OPTIMAL).contains(result.getStatus()),
                    () -> "No feasibility conclusion at " + kcal + ": " + result.getStatus());
            long cal = sum(items, DishSolverDto::getCaloriesX10);
            long carb = sum(items, DishSolverDto::getNetCarbX10);
            long protein = sum(items, DishSolverDto::getProteinX10);
            long fat = sum(items, DishSolverDto::getFatX10);
            long fiber = sum(items, DishSolverDto::getFiberX10);
            long sodium = sum(items, DishSolverDto::getSodiumX10);
            long cholesterol = sum(items, DishSolverDto::getCholesterolX10);
            long saturated = sum(items, DishSolverDto::getSaturatedFatX10);
            long gl = sum(items, DishSolverDto::getGlX10);
            long snack = sum(items.stream().filter(item -> item.getMealSlot() == MealSlot.AFTERNOON_SNACK).toList(),
                    DishSolverDto::getCaloriesX10);
            assertTrue(cal >= kcal * 18L && cal <= kcal * 22L);
            assertTrue(carb >= 2600 && 400 * carb >= 50 * cal && 400 * carb <= 60 * cal);
            assertTrue(400 * protein >= 15 * cal && 400 * protein <= 20 * cal);
            assertTrue(900 * fat >= 20 * cal && 900 * fat <= 25 * cal);
            assertTrue(fiber >= 400 && fiber <= 600);
            assertTrue(100 * snack >= 10 * cal && 100 * snack <= 15 * cal);
            assertTrue(sodium < 40000 && cholesterol < 6000 && 900 * saturated < 10 * cal && gl <= 1600);
            assertEquals(4, items.stream().map(CpSatMealOptimizationEngine.SelectedDishSolution::getMealSlot).distinct().count());
            var codes = items.stream().map(item -> item.getDish().getDishId()).collect(Collectors.toUnmodifiableSet());
            assertTrue(menus.add(codes));
            allDishes.addAll(codes);
            System.out.printf(Locale.ROOT,
                    "STEP3 target=%d day=%d status=%s energy=%.2f carbG=%.2f carbPct=%.2f proteinPct=%.2f fatPct=%.2f snackPct=%.2f fiberKnown=%.2f missingFiber=%d sodiumKnown=%.2f missingSodium=%d cholesterolKnown=%.2f missingChol=%d satKnownPct=%.2f missingSat=%d GL=%.2f codes=%s%n",
                    kcal, day, result.getStatus(), cal / 20.0, carb / 20.0, 400.0 * carb / cal,
                    400.0 * protein / cal, 900.0 * fat / cal, 100.0 * snack / cal, fiber / 20.0,
                    missing(items, DishSolverDto::getFiberX10), sodium / 20.0, missing(items, DishSolverDto::getSodiumX10),
                    cholesterol / 20.0, missing(items, DishSolverDto::getCholesterolX10), 900.0 * saturated / cal,
                    missing(items, DishSolverDto::getSaturatedFatX10), gl / 20.0,
                    items.stream().map(i -> i.getDish().getCode() + "x" + i.getServingScaledX2() / 2.0).toList());
        }
        assertFalse(expectInfeasible, "Expected an infeasibility proof for " + kcal);
        System.out.printf("STEP3 target=%d completed=7 distinctDishes=%d%n", kcal, allDishes.size());
    }

    private static long sum(List<CpSatMealOptimizationEngine.SelectedDishSolution> items, Function<DishSolverDto, Long> value) {
        return items.stream().mapToLong(item -> Objects.requireNonNullElse(value.apply(item.getDish()), 0L)
                * item.getServingScaledX2()).sum();
    }

    private static long missing(List<CpSatMealOptimizationEngine.SelectedDishSolution> items, Function<DishSolverDto, Long> value) {
        return items.stream().filter(item -> value.apply(item.getDish()) == null).count();
    }
}
