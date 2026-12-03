package com.example.mealoptimizerservice.solver;

import com.example.mealoptimizerservice.client.FoodCatalogIntegrationClient;
import com.example.mealoptimizerservice.client.MealAccountClient;
import com.example.mealoptimizerservice.config.OptimizerConfiguration;
import com.example.mealoptimizerservice.dao.repository.*;
import com.example.mealoptimizerservice.dto.DishSolverDto;
import com.example.mealoptimizerservice.dto.request.*;
import com.example.mealoptimizerservice.entity.*;
import com.example.mealoptimizerservice.entity.enums.*;
import com.example.mealoptimizerservice.service.*;
import com.example.mealoptimizerservice.mapper.MealPlanMapper;
import com.google.ortools.Loader;
import jakarta.validation.Validator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import tools.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WeeklyNinSourceTest {
    static Stream<Arguments> medicalAllergyPools() throws Exception {
        var allCandidates = NinBulkSourceDatasetTest.sourceCandidates(Set.of(), PlanningMode.MEDICAL);
        var evidence = NinBulkSourceDatasetTest.medicalAllergenEvidence();
        var tags = Arrays.stream(MedicalTag.values()).map(Enum::name).filter(tag -> tag.startsWith("ALLERGEN_")).toList();
        assertEquals(8, tags.size());
        var profilesByPool = new LinkedHashMap<List<DishSolverDto>, List<Set<String>>>();
        for (int mask = 0; mask < (1 << tags.size()); mask++) {
            var profile = new TreeSet<String>();
            for (int index = 0; index < tags.size(); index++) {
                if ((mask & (1 << index)) != 0) profile.add(tags.get(index));
            }
            var candidates = allCandidates.stream().filter(dish -> evidence.get(dish.getCode()).containsAll(profile)).toList();
            profilesByPool.computeIfAbsent(candidates, key -> new ArrayList<>()).add(profile);
        }
        System.out.printf("MEDICAL_SOLVER_ALLERGY_COMBINATIONS=%d UNIQUE_POOLS=%d%n", 1 << tags.size(), profilesByPool.size());
        return profilesByPool.entrySet().stream().map(entry -> {
            var profiles = entry.getValue();
            var representative = profiles.stream().max(Comparator.comparingInt(Set::size)).orElseThrow();
            return Arguments.of(representative, entry.getKey(), profiles.size());
        });
    }

    @ParameterizedTest
    @MethodSource("medicalAllergyPools")
    void personalMedicalPlansUseRealFoodsAcrossAllergyProfiles(
            Set<String> profileAllergies, List<DishSolverDto> candidates, int equivalentProfiles) throws Exception {
        Loader.loadNativeLibraries();
        var allergies = profileAllergies.stream().map(MedicalTag::valueOf).collect(Collectors.toUnmodifiableSet());
        var catalog = mock(FoodCatalogIntegrationClient.class);
        when(catalog.fetchCandidatesForSolver(eq(99L), any(), eq(allergies), eq(Set.of()), anySet(), eq(PlanningMode.MEDICAL)))
                .thenReturn(candidates);

        var weights = mock(SolverWeightProfileRepository.class);
        var templates = mock(MealSlotTemplateRepository.class);
        var savedWeights = new ArrayList<SolverWeightProfile>();
        var savedTemplates = new ArrayList<MealSlotTemplate>();
        when(weights.saveAll(anyList())).thenAnswer(call -> {
            savedWeights.addAll(call.getArgument(0));
            return savedWeights;
        });
        when(templates.saveAll(anyList())).thenAnswer(call -> {
            savedTemplates.addAll(call.getArgument(0));
            return savedTemplates;
        });
        new OptimizerConfiguration(weights, templates).seedOptimizerDefaults().run();
        when(weights.findFirstByIsDefaultTrue()).thenReturn(savedWeights.stream().filter(SolverWeightProfile::getIsDefault).findFirst());
        when(templates.findByTemplateCodeOrderByIdAsc("STANDARD_4_MEALS")).thenReturn(savedTemplates);

        var plans = mock(MealPlanRepository.class);
        var dates = new LinkedHashMap<LocalDate, MealPlan>();
        var itemIds = new AtomicLong(100);
        when(plans.saveAndFlush(any())).thenAnswer(call -> {
            MealPlan plan = call.getArgument(0);
            dates.put(plan.getPlanDate(), plan);
            plan.setId((long) dates.size());
            plan.setVersion(0L);
            plan.getItems().forEach(item -> item.setId(itemIds.incrementAndGet()));
            return plan;
        });
        var accountClient = mock(MealAccountClient.class);
        var profile = new MealAccountClient.Profile(30, "female", new BigDecimal("160"), new BigDecimal("60"),
                "light", "maintain", profileAllergies, Set.of(), true, false, false, 3L);
        when(accountClient.account("Bearer test")).thenReturn(new MealAccountClient.MealAccount(99L, profile, Map.of()));
        var executor = new ThreadPoolTaskExecutor();
        executor.initialize();
        try {
            var mapper = new ObjectMapper();
            var optimizer = new MealOptimizerService(weights, templates, plans, mock(CuratedFallbackPlanRepository.class),
                    mock(SolverAuditLogRepository.class), catalog, new CpSatMealOptimizationEngine(),
                    mock(DiabeticClinicalTargetCalculator.class), new MealPlanArchiveService(mock(MealPlanRevisionRepository.class), mapper), executor);
            var service = new PersonalMealPlanService(accountClient, catalog, optimizer, mock(CheckedMealChangeService.class),
                    plans, new MealPlanMapper(mapper), mock(JdbcTemplate.class), mock(Validator.class));
            assertEquals("", service.medicalCoverage("Bearer test", 3L));
            var start = LocalDate.of(2026,12,1);
            var oneDay = new GenerateMealPlanRequestDTO(start,1800,true,0,false,3L,PlanningMode.MEDICAL,null,null,false);
            var first = service.generate("Bearer test", oneDay);
            assertEquals("MEDICAL", first.planningMode());
            var weekly = new GenerateMealPlanRequestDTO(start.plusDays(1),1800,true,0,false,3L,PlanningMode.MEDICAL,null,null,false);
            var week = service.generateWeekly("Bearer test", weekly);
            assertEquals(7, week.size());
            long distinctMenus = week.stream().map(plan -> plan.items().stream().map(item -> item.dishId())
                    .collect(Collectors.toUnmodifiableSet())).distinct().count();
            assertEquals(7, distinctMenus, profileAllergies.toString());
            System.out.printf("MEDICAL_WEEK_VARIETY allergy=%s equivalentProfiles=%d distinct=%d%n",
                    profileAllergies, equivalentProfiles, distinctMenus);
            assertEquals(8, dates.size());
            for (int day = 0; day < 8; day++) {
                var plan = dates.get(start.plusDays(day));
                assertNotNull(plan);
                assertEquals(MealSlotTemplate.MEDICAL_OPTIONAL_SOUP, plan.getTemplateCode());
                assertTrue(Set.of(SolverRunStatus.OPTIMAL, SolverRunStatus.FEASIBLE).contains(plan.getSolverStatus()));
                assertTrue(plan.getItems().size() >= 8 && plan.getItems().size() <= 10, "size=" + plan.getItems().size());
                assertEquals(4, plan.getItems().stream().map(MealPlanItem::getMealSlot).distinct().count());
                assertTrue(plan.getItems().stream().allMatch(item -> candidates.stream().anyMatch(d -> d.getCode().equals(item.getDishCode()))));
                assertTrue(plan.getActualTotalGl().compareTo(plan.getMaxDailyGl()) <= 0);
                assertTrue(plan.getActualSodiumMg().compareTo(plan.getMaxDailySodiumMg()) <= 0);
                assertTrue(plan.getActualSodiumMg().compareTo(java.math.BigDecimal.valueOf(2000)) <= 0);
                assertTrue(plan.getActualCholesterolMg().compareTo(plan.getMaxDailyCholesterolMg()) <= 0);
                System.out.printf("MEDICAL_REAL %s %s kcal=%s GL=%s sodium=%s%n", plan.getPlanDate(), plan.getSolverStatus(),
                        plan.getActualCaloriesKcal(), plan.getActualTotalGl(), plan.getActualSodiumMg());
            }
            verify(catalog, times(9)).fetchCandidatesForSolver(eq(99L), eq(new BigDecimal("50.0")), eq(allergies),
                    eq(Set.of()), anySet(), eq(PlanningMode.MEDICAL));
        } finally {
            executor.shutdown();
        }
    }

    @Test void runsAllSevenDaysThroughTheExistingWeeklySolverUsingRealNinEggSoyCandidates() throws Exception {
        Loader.loadNativeLibraries();
        var candidates = NinBulkSourceDatasetTest.sourceCandidates(true);
        var catalog = mock(FoodCatalogIntegrationClient.class);
        when(catalog.fetchCandidatesForSolver(any(),any(),anySet(),anySet(),anySet(),any())).thenReturn(candidates);
        var weights = mock(SolverWeightProfileRepository.class);
        when(weights.findFirstByIsDefaultTrue()).thenReturn(Optional.of(SolverWeightProfile.builder().maxTimeSeconds(1.5).numSearchWorkers(2).build()));
        var plans = mock(MealPlanRepository.class);
        var ids = new AtomicLong(100);
        when(plans.saveAndFlush(any())).thenAnswer(call -> {
            MealPlan plan = call.getArgument(0); plan.setId(ids.incrementAndGet()); plan.setVersion(0L); return plan;
        });
        var executor = new ThreadPoolTaskExecutor(); executor.setCorePoolSize(1); executor.initialize();
        try {
            var service = new MealOptimizerService(weights,mock(MealSlotTemplateRepository.class),plans,
                    mock(CuratedFallbackPlanRepository.class),mock(SolverAuditLogRepository.class),catalog,new CpSatMealOptimizationEngine(),
                    mock(DiabeticClinicalTargetCalculator.class),new MealPlanArchiveService(mock(MealPlanRevisionRepository.class),new ObjectMapper()),executor);
            var start = LocalDate.of(2026,11,26);
            var template = GenerateDailyMealRequest.builder().planningMode(PlanningMode.GENERAL_REFERENCE).sourceProfileVersion(3L)
                    .targetCaloriesKcal(new BigDecimal("1800")).patientContraindications(Set.of(MedicalTag.ALLERGEN_EGG,MedicalTag.ALLERGEN_SOY)).build();
            var results = service.generateWeeklyMealPlans(99L,GenerateWeeklyMealRequest.builder().startDate(start).dailyTargetTemplate(template).build());
            assertEquals(7,results.size());
            for (int day=0; day<7; day++) {
                var plan = results.get(day);
                assertEquals(start.plusDays(day),plan.getPlanDate());
                assertEquals(99L,plan.getUserId()); assertEquals(3L,plan.getSourceProfileVersion());
                assertEquals(PlanningMode.GENERAL_REFERENCE,plan.getPlanningMode());
                assertTrue(Set.of(SolverRunStatus.FEASIBLE,SolverRunStatus.OPTIMAL).contains(plan.getSolverStatus()));
                assertTrue(plan.getActualSodiumMg().compareTo(new BigDecimal("2400"))<=0);
                assertTrue(plan.getMealsBySlot().values().stream().flatMap(List::stream).allMatch(item -> item.getDishCode().startsWith("NIN_BULK_")));
                System.out.println("WEEKLY_NIN "+plan.getPlanDate()+" "+plan.getSolverStatus()+" kcal="+plan.getActualCaloriesKcal());
            }
            verify(plans,times(7)).saveAndFlush(any());
            verify(plans,never()).delete(any());
        } finally { executor.shutdown(); }
    }
}
