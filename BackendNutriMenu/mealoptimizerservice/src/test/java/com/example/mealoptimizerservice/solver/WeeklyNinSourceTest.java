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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import tools.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class WeeklyNinSourceTest {
    @Test
    void medicalAllergyEvidenceRemainsMandatoryForTheExpandedPool() throws Exception {
        var allCandidates = NinBulkSourceDatasetTest.sourceCandidates(Set.of(), PlanningMode.MEDICAL, true);
        var eggSoy = NinBulkSourceDatasetTest.sourceCandidates(
                Set.of("ALLERGEN_EGG", "ALLERGEN_SOY"), PlanningMode.MEDICAL, true);
        assertEquals(156, allCandidates.size());
        assertFalse(eggSoy.isEmpty());
        assertTrue(eggSoy.size() < allCandidates.size());
        assertTrue(allCandidates.stream().anyMatch(dish -> "GI_PUBLISHED_GIL_1747".equals(dish.getCode())));
        assertTrue(eggSoy.stream().noneMatch(dish -> "GI_PUBLISHED_GIL_1747".equals(dish.getCode())));
    }

    @Test
    void personalMedicalWeekGatesRiskAndUsesTheReferenceTemplate() throws Exception {
        Loader.loadNativeLibraries();
        var candidates = NinBulkSourceDatasetTest.sourceCandidates(Set.of(), PlanningMode.MEDICAL, true);
        var catalog = mock(FoodCatalogIntegrationClient.class);
        when(catalog.fetchCandidatesForSolver(eq(99L), eq(MedicalReferencePolicy.maxGi()), eq(Set.of()),
                eq(Set.of()), anySet(), eq(PlanningMode.MEDICAL))).thenReturn(candidates);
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
        var ids = new AtomicLong(100);
        when(plans.saveAndFlush(any())).thenAnswer(call -> {
            MealPlan plan = call.getArgument(0);
            plan.setId(ids.incrementAndGet());
            plan.setVersion(0L);
            plan.getItems().forEach(item -> item.setId(ids.incrementAndGet()));
            assertEquals(MedicalReferencePolicy.TEMPLATE, plan.getTemplateCode());
            assertEquals(4, plan.getItems().stream().map(MealPlanItem::getMealSlot).distinct().count());
            return plan;
        });
        var accountClient = mock(MealAccountClient.class);
        var profile = new MealAccountClient.Profile(30, "female", new BigDecimal("170"), new BigDecimal("60"),
                "light", "maintain", Set.of(), Set.of(), true, false, false, 3L);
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
            var start = LocalDate.of(2026, 12, 5);
            for (Boolean risk : Arrays.asList(true, null)) {
                var rejected = new GenerateMealPlanRequestDTO(start, 1600, true, 0, false, 3L, PlanningMode.MEDICAL,
                        null, null, false, risk);
                var error = assertThrows(com.example.mealoptimizerservice.exception.OptimizerBusinessException.class,
                        () -> service.generateWeekly("Bearer test", rejected));
                assertEquals(risk == null ? 400 : 422, error.getStatus().value());
                if (Boolean.TRUE.equals(risk)) assertEquals(MedicalReferencePolicy.OUT_OF_SCOPE, error.getMessage());
            }
            verifyNoInteractions(catalog);
            var approved = new GenerateMealPlanRequestDTO(start, 1600, true, 0, false, 3L, PlanningMode.MEDICAL,
                    null, null, false, false);
            var week = service.generateWeekly("Bearer test", approved);
            assertEquals(7, week.size());
            assertTrue(week.stream().allMatch(plan -> plan.medicalReference() && plan.notes().stream().anyMatch(
                    note -> note.startsWith("Béo bão hòa: chưa kiểm tra"))));
            assertEquals(7, week.stream().map(plan -> plan.items().stream().map(item -> item.dishId())
                    .collect(Collectors.toUnmodifiableSet())).distinct().count());
            assertTrue(week.stream().flatMap(plan -> plan.items().stream()).anyMatch(item -> item.estimatedGlycemicLoad()));
            verify(plans, times(7)).saveAndFlush(any());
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
