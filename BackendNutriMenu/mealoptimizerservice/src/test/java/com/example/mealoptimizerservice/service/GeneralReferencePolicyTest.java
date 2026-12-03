package com.example.mealoptimizerservice.service;

import com.example.mealoptimizerservice.dto.request.GenerateDailyMealRequest;
import com.example.mealoptimizerservice.entity.MealSlotTemplate;
import com.example.mealoptimizerservice.entity.enums.MedicalTag;
import com.example.mealoptimizerservice.entity.enums.PlanningMode;
import com.example.mealoptimizerservice.exception.OptimizerBusinessException;
import org.junit.jupiter.api.Test;
import java.math.BigDecimal;
import static org.junit.jupiter.api.Assertions.*;

class GeneralReferencePolicyTest {
    @Test void omittedModeKeepsClinicalDefaults() {
        var request = GenerateDailyMealRequest.builder().build();
        GeneralReferencePolicy.normalize(request);
        assertEquals(PlanningMode.MEDICAL,request.getPlanningMode());
        assertEquals(0,new BigDecimal("50").compareTo(request.getMaxGiAllowed()));
        assertEquals(MealSlotTemplate.MEDICAL_OPTIONAL_SOUP, request.getTemplateCode());
    }
    @Test void rejectsLegacyConditionFiltersButKeepsSodiumAndAllergyFilters() {
        var request = GenerateDailyMealRequest.builder().patientContraindications(
                java.util.Set.of(MedicalTag.HIGH_SODIUM, MedicalTag.ALLERGEN_EGG)).build();
        GeneralReferencePolicy.normalize(request);
        assertEquals(java.util.Set.of(MedicalTag.HIGH_SODIUM, MedicalTag.ALLERGEN_EGG), request.getPatientContraindications());
        request.setPatientContraindications(java.util.Set.of(MedicalTag.HIGH_PURINE));
        assertEquals(422, assertThrows(OptimizerBusinessException.class,
                () -> GeneralReferencePolicy.normalize(request)).getStatus().value());
    }
    @Test void generalPolicyIsServerOwnedAndDoesNotModifyOtherRequests() {
        var clinical = GenerateDailyMealRequest.builder().build();
        var general = GenerateDailyMealRequest.builder().planningMode(PlanningMode.GENERAL_REFERENCE)
                .targetCaloriesKcal(new BigDecimal("1800")).maxDailySodiumMg(new BigDecimal("99999")).build();
        GeneralReferencePolicy.normalize(general);
        assertEquals(GeneralReferencePolicy.TEMPLATE,general.getTemplateCode());
        assertEquals(new BigDecimal("100"),general.getMaxGiAllowed());
        assertEquals(new BigDecimal("2400"),general.getMaxDailySodiumMg());
        assertEquals(new BigDecimal("50.0"),clinical.getMaxGiAllowed());
        assertEquals(PlanningMode.MEDICAL,clinical.getPlanningMode());
        assertEquals(0, new BigDecimal("2000").compareTo(clinical.getMaxDailySodiumMg()));
        assertEquals(0, new BigDecimal("80").compareTo(clinical.getTargetProteinG()));
        assertEquals(0, new BigDecimal("44.4").compareTo(clinical.getTargetFatG()));
    }
    @Test void medicalCannotSelectGeneralTemplateOrRelaxGi() {
        var request=GenerateDailyMealRequest.builder().templateCode(GeneralReferencePolicy.TEMPLATE).build();
        assertThrows(OptimizerBusinessException.class,()->GeneralReferencePolicy.normalize(request));
        request.setTemplateCode("STANDARD_4_MEALS"); request.setMaxGiAllowed(new BigDecimal("100"));
        assertThrows(OptimizerBusinessException.class,()->GeneralReferencePolicy.normalize(request));
    }
    @Test void medicalSodiumCapAllowsLowerLimitsButRejectsHigherLimits() {
        var request = GenerateDailyMealRequest.builder().maxDailySodiumMg(null).build();
        GeneralReferencePolicy.normalize(request);
        assertEquals(0, new BigDecimal("2000").compareTo(request.getMaxDailySodiumMg()));

        request.setMaxDailySodiumMg(new BigDecimal("1800"));
        GeneralReferencePolicy.normalize(request);
        assertEquals(new BigDecimal("1800"), request.getMaxDailySodiumMg());

        request.setMaxDailySodiumMg(new BigDecimal("2000.01"));
        assertEquals(400, assertThrows(OptimizerBusinessException.class,
                () -> GeneralReferencePolicy.normalize(request)).getStatus().value());
    }
    @Test void nullModeIsRejected() {
        var request=GenerateDailyMealRequest.builder().planningMode(null).build();
        assertThrows(OptimizerBusinessException.class,()->GeneralReferencePolicy.normalize(request));
    }
    @Test void regeneratingCannotReplaceADayUsingAnotherMode() {
        var plans=org.mockito.Mockito.mock(com.example.mealoptimizerservice.dao.repository.MealPlanRepository.class);
        var catalog=org.mockito.Mockito.mock(com.example.mealoptimizerservice.client.FoodCatalogIntegrationClient.class);
        var date=java.time.LocalDate.of(2026,11,24);
        var existing=com.example.mealoptimizerservice.entity.MealPlan.builder().planningMode(PlanningMode.MEDICAL).build();
        org.mockito.Mockito.when(plans.findByUserIdAndPlanDate(1L,date)).thenReturn(java.util.Optional.of(existing));
        var service=new MealOptimizerService(null,null,plans,null,null,catalog,null,null,null,null);
        var request=GenerateDailyMealRequest.builder().planDate(date).planningMode(PlanningMode.GENERAL_REFERENCE).build();
        var error=assertThrows(OptimizerBusinessException.class,()->service.generateOptimalDailyMealPlan(1L,request));
        assertEquals(org.springframework.http.HttpStatus.CONFLICT,error.getStatus());
        org.mockito.Mockito.verifyNoInteractions(catalog);
    }
}
