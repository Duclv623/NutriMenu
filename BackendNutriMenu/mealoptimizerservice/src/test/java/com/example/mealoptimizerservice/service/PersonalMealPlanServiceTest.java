package com.example.mealoptimizerservice.service;

import com.example.mealoptimizerservice.client.*;
import com.example.mealoptimizerservice.client.MealAccountClient.*;
import com.example.mealoptimizerservice.dao.repository.MealPlanRepository;
import com.example.mealoptimizerservice.dto.request.*;
import com.example.mealoptimizerservice.dto.response.*;
import com.example.mealoptimizerservice.entity.enums.*;
import com.example.mealoptimizerservice.mapper.MealPlanMapper;
import com.example.mealoptimizerservice.exception.OptimizerBusinessException;
import jakarta.validation.Validator;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import tools.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PersonalMealPlanServiceTest {
    MealAccountClient accounts;
    MealOptimizerService optimizer;
    MealPlanRepository plans;
    FoodCatalogIntegrationClient catalog;
    PersonalMealPlanService service;
    final LocalDate date = LocalDate.of(2026, 11, 26);
    @BeforeEach void setup() {
        accounts = mock(MealAccountClient.class);
        optimizer = mock(MealOptimizerService.class);
        plans = mock(MealPlanRepository.class);
        var profile = new Profile(30,"female",new BigDecimal("160"),new BigDecimal("60"),"light","maintain",
                Set.of(),Set.of(),true,false,false,3L);
        when(accounts.account("Bearer test")).thenReturn(new MealAccount(99L,profile,Map.of()));
        when(optimizer.generatePersonalDailyMealPlan(eq(99L),any())).thenReturn(raw(3L));
        catalog = mock(FoodCatalogIntegrationClient.class);
        service = new PersonalMealPlanService(accounts,catalog,optimizer,
                mock(CheckedMealChangeService.class),plans,new MealPlanMapper(new ObjectMapper()),
                mock(JdbcTemplate.class),mock(Validator.class));
    }
    MealPlanResponse raw(long sourceVersion) {
        return MealPlanResponse.builder().planId(7L).userId(99L).version(4L).sourceProfileVersion(sourceVersion)
                .planDate(date).planningMode(PlanningMode.GENERAL_REFERENCE).solverStatus(SolverRunStatus.FEASIBLE)
                .targetCaloriesKcal(new BigDecimal("1800")).mealsBySlot(Map.of()).medicalWarnings(List.of()).build();
    }
    GenerateMealPlanRequestDTO request(Long id,Long version,boolean confirmed) {
        return new GenerateMealPlanRequestDTO(date,1800,true,0,false,3L,PlanningMode.GENERAL_REFERENCE,id,version,confirmed);
    }
    @Test void forwardsModeAndCurrentProfileVersion() {
        var result = service.generate("Bearer test",request(null,null,false));
        var capture = ArgumentCaptor.forClass(GenerateDailyMealRequest.class);
        verify(optimizer).generatePersonalDailyMealPlan(eq(99L),capture.capture());
        assertEquals(PlanningMode.GENERAL_REFERENCE,capture.getValue().getPlanningMode());
        assertEquals(3L,capture.getValue().getSourceProfileVersion());
        assertEquals("GENERAL_REFERENCE",result.planningMode());
        assertEquals(3L,result.profileVersion());
    }
    @Test void replacementPreservesOwnerAndConvertsFrontendVersion() {
        when(optimizer.getMealPlanDetail(99L,7L)).thenReturn(raw(2L));
        service.generate("Bearer test",request(7L,5L,true));
        var capture = ArgumentCaptor.forClass(GenerateDailyMealRequest.class);
        verify(optimizer).generatePersonalDailyMealPlan(eq(99L),capture.capture());
        assertEquals(7L,capture.getValue().getReplacePlanId());
        assertEquals(4L,capture.getValue().getExpectedVersion());
        assertEquals(2L,capture.getValue().getPreviousProfileVersion());
        assertTrue(capture.getValue().isReplacementConfirmed());
    }
    @Test void rejectsUnconfirmedReplacementBeforeCallingSolver() {
        assertThrows(OptimizerBusinessException.class,() -> service.generate("Bearer test",request(7L,5L,false)));
        verify(optimizer,never()).generatePersonalDailyMealPlan(anyLong(),any());
    }
    @Test void rejectsStaleReplacementVersion() {
        when(optimizer.getMealPlanDetail(99L,7L)).thenReturn(raw(2L));
        assertThrows(OptimizerBusinessException.class,() -> service.generate("Bearer test",request(7L,4L,true)));
        verify(optimizer,never()).generatePersonalDailyMealPlan(anyLong(),any());
    }

    @Test void weeklyUsesTheSameOwnerProfileAndAllSevenDates() {
        var weekly = java.util.stream.IntStream.range(0,7).mapToObj(index -> {
            var day = raw(3L); day.setPlanId(7L+index); day.setPlanDate(date.plusDays(index)); return day;
        }).toList();
        when(optimizer.generateWeeklyMealPlans(eq(99L),any(),eq(false))).thenReturn(weekly);
        var results = service.generateWeekly("Bearer test",request(null,null,false));
        assertEquals(7,results.size());
        for (int index=0; index<7; index++) {
            assertEquals(date.plusDays(index).toString(),results.get(index).date());
            assertEquals(3L,results.get(index).profileVersion());
            assertEquals("GENERAL_REFERENCE",results.get(index).planningMode());
        }
        var capture = ArgumentCaptor.forClass(GenerateWeeklyMealRequest.class);
        verify(optimizer).generateWeeklyMealPlans(eq(99L),capture.capture(),eq(false));
        assertEquals(3L,capture.getValue().getDailyTargetTemplate().getSourceProfileVersion());
        assertEquals(PlanningMode.GENERAL_REFERENCE,capture.getValue().getDailyTargetTemplate().getPlanningMode());
    }

    @Test void weeklyRefusesAnOccupiedDateBeforeSolvingOrOverwritingAnything() {
        when(plans.findByUserIdAndPlanDateBetweenOrderByPlanDateAsc(99L,date,date.plusDays(6)))
                .thenReturn(List.of(com.example.mealoptimizerservice.entity.MealPlan.builder().planDate(date.plusDays(2)).build()));
        assertThrows(OptimizerBusinessException.class,() -> service.generateWeekly("Bearer test",request(null,null,false)));
        verify(optimizer,never()).generateWeeklyMealPlans(anyLong(),any(),anyBoolean());
        verify(plans,never()).delete(any());
    }

    @Test void weeklyRejectsReplacementAndIncompleteSolverResults() {
        assertThrows(OptimizerBusinessException.class,() -> service.generateWeekly("Bearer test",request(7L,5L,true)));
        verify(optimizer,never()).generateWeeklyMealPlans(anyLong(),any(),anyBoolean());
        when(optimizer.generateWeeklyMealPlans(eq(99L),any(),eq(false))).thenReturn(List.of(raw(3L)));
        assertThrows(OptimizerBusinessException.class,() -> service.generateWeekly("Bearer test",request(null,null,false)));
    }

    @Test void confirmedIngredientListSurvivesUnrelatedExclusionsWithoutBypassingIngredientMatches() {
        var mapper = new ObjectMapper();
        var reviewed = mapper.createObjectNode().put("id", 1L).put("code", "NIN_BULK_VPF_000092")
                .put("nameVi", "Thịt bò bắp luộc")
                .put("nutritionQualityJson", """
                        {"blockingOcrUncertainties":["Unknown raw or cooked basis"],"imageSha256":"fixture",
                         "ingredientListReview":{"imageSha256":"fixture"}}
                        """);
        reviewed.putArray("recipeBreakdown").addObject().put("ingredientNameVi", "Thịt bò bắp");
        var unreviewed = reviewed.deepCopy().put("id", 2L).put("code", "NIN_BULK_VPF_000094")
                .put("nutritionQualityJson", """
                        {"blockingOcrUncertainties":["Unknown raw or cooked basis"],"imageSha256":"fixture"}
                        """);
        var vegetable = mapper.createObjectNode().put("id", 3L).put("code", "GI_PUBLISHED_CARROTS")
                .put("nameVi", "Cà rốt luộc").put("nutritionQualityJson", "{}");
        vegetable.putArray("recipeBreakdown").addObject().put("ingredientNameVi", "Cà rốt");
        when(catalog.foods("Bearer test")).thenReturn(List.of(reviewed, unreviewed, vegetable));
        assertEquals(Set.of(2L, 3L), service.exclusions("Bearer test", profileWithExclusion("cà rốt")));
        assertEquals(Set.of(1L, 2L), service.exclusions("Bearer test", profileWithExclusion("thịt bò")));
    }

    @Test void medicalModeEnforcesBytQd5481SodiumAndMacroRatios() {
        service.generate("Bearer test", new GenerateMealPlanRequestDTO(date, 1600, true, 0, false, 3L, PlanningMode.MEDICAL, null, null, false, false));
        var capture = ArgumentCaptor.forClass(GenerateDailyMealRequest.class);
        verify(optimizer).generatePersonalDailyMealPlan(eq(99L), capture.capture());
        assertEquals(0, new BigDecimal("2000").compareTo(capture.getValue().getMaxDailySodiumMg()));
        assertEquals(0, new BigDecimal("80.0").compareTo(capture.getValue().getTargetProteinG()));
        assertEquals(0, new BigDecimal("44.4").compareTo(capture.getValue().getTargetFatG()));
        var clinicalProfile = com.example.mealoptimizerservice.dto.request.PatientProfileMealRequest.builder()
                .planDate(date)
                .gender(com.example.mealoptimizerservice.entity.enums.Gender.FEMALE)
                .heightMeters(new BigDecimal("1.60"))
                .actualWeightKg(new BigDecimal("55"))
                .activityLevel(com.example.mealoptimizerservice.entity.enums.PhysicalActivityLevel.LIGHT)
                .build();
        var clinicalTargets = new com.example.mealoptimizerservice.service.DiabeticClinicalTargetCalculator()
                .calculateTargets(clinicalProfile);
        assertEquals(0, new BigDecimal("2000").compareTo(clinicalTargets.getMaxDailySodiumMg()));
        BigDecimal e = clinicalTargets.getTargetCaloriesKcal();
        assertEquals(0, e.multiply(new BigDecimal("0.20")).divide(new BigDecimal("4"), 1, java.math.RoundingMode.HALF_UP)
                .compareTo(clinicalTargets.getTargetProteinG()));
        assertEquals(0, e.multiply(new BigDecimal("0.25")).divide(new BigDecimal("9"), 1, java.math.RoundingMode.HALF_UP)
                .compareTo(clinicalTargets.getTargetLipidG()));
    }

    private Profile profileWithExclusion(String excluded) {
        return new Profile(30,"female",new BigDecimal("160"),new BigDecimal("60"),"light","maintain",
                Set.of(),Set.of(excluded),true,false,false,3L);
    }
}
