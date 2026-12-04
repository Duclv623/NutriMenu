package com.example.mealoptimizerservice.service;

import com.example.mealoptimizerservice.dto.request.GenerateDailyMealRequest;
import com.example.mealoptimizerservice.dto.request.PatientProfileMealRequest;
import com.example.mealoptimizerservice.dto.request.PatientProfileMealRequest.ComputedClinicalTargetsDto;
import com.example.mealoptimizerservice.entity.enums.MedicalTag;
import com.example.mealoptimizerservice.exception.OptimizerBusinessException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashSet;
import java.util.Set;

@Component
public class DiabeticClinicalTargetCalculator {

    public ComputedClinicalTargetsDto calculateTargets(PatientProfileMealRequest profile) {
        if (profile.isHasDyslipidemia() || profile.isHasHypertension()
                || profile.isHasGout() || profile.isHasChronicKidneyDisease())
            throw new OptimizerBusinessException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "Chế độ bệnh lý chỉ hỗ trợ đái tháo đường típ 2. Bệnh nền đi kèm nằm ngoài phạm vi tạo thực đơn.");
        BigDecimal heightSquared = profile.getHeightMeters().pow(2);
        BigDecimal idealWeight = MedicalReferencePolicy.idealWeight(profile.getHeightMeters());
        BigDecimal bmi = profile.getActualWeightKg().divide(heightSquared, 2, RoundingMode.HALF_UP);
        int initialRate = (MedicalReferencePolicy.rule("minKcalPerIdealKg")
                + MedicalReferencePolicy.rule("maxKcalPerIdealKg")) / 2;
        BigDecimal adjustedKcal = idealWeight.multiply(BigDecimal.valueOf(initialRate)).setScale(0, RoundingMode.HALF_UP);
        MedicalReferencePolicy.requireProfileEnergy(adjustedKcal, profile.getHeightMeters().movePointRight(2));
        if (adjustedKcal.compareTo(new BigDecimal("1000")) < 0 || adjustedKcal.compareTo(new BigDecimal("3500")) > 0)
            throw new OptimizerBusinessException(HttpStatus.UNPROCESSABLE_CONTENT,
                    "Mục tiêu kcal tính từ hồ sơ nằm ngoài khoảng đầu vào 1.000–3.500 kcal/ngày của bộ tạo thực đơn.");

        // 4. Tính định lượng Glucid (50-60%, lấy 55%), Protein (15-20%, lấy 20%), Lipid (20-25% QĐ 5481, lấy 25%)
        BigDecimal carbRatio = new BigDecimal("0.55");
        BigDecimal protRatio = new BigDecimal("0.20");
        BigDecimal fatRatio = BigDecimal.ONE.subtract(carbRatio).subtract(protRatio);

        BigDecimal targetCarbG = adjustedKcal.multiply(carbRatio).divide(new BigDecimal("4.0"), 1, RoundingMode.HALF_UP);
        BigDecimal minCarbG = adjustedKcal.multiply(pct("minCarbPct")).divide(new BigDecimal("4.0"), 1, RoundingMode.CEILING)
                .max(BigDecimal.valueOf(MedicalReferencePolicy.rule("minCarbG")));
        BigDecimal maxCarbG = adjustedKcal.multiply(pct("maxCarbPct")).divide(new BigDecimal("4.0"), 1, RoundingMode.HALF_UP);

        BigDecimal targetProtG = adjustedKcal.multiply(protRatio).divide(new BigDecimal("4.0"), 1, RoundingMode.HALF_UP);
        BigDecimal targetFatG = adjustedKcal.multiply(fatRatio).divide(new BigDecimal("9.0"), 1, RoundingMode.HALF_UP);

        Set<MedicalTag> excludedTags = new HashSet<>();
        if (profile.getAdditionalAllergens() != null) excludedTags.addAll(profile.getAdditionalAllergens());

        return ComputedClinicalTargetsDto.builder()
                .idealBodyWeightKg(idealWeight.setScale(2, RoundingMode.HALF_UP))
                .actualBmi(bmi)
                .bodyWeightStatusVi("BMI theo cân nặng và chiều cao hồ sơ")
                .baseEnergyKcal(adjustedKcal)
                .targetCaloriesKcal(adjustedKcal)
                .targetGlucidG(targetCarbG)
                .minGlucidG(minCarbG)
                .maxGlucidG(maxCarbG)
                .targetProteinG(targetProtG)
                .targetLipidG(targetFatG)
                .maxGiAllowed(MedicalReferencePolicy.maxGi())
                .maxDailyGl(BigDecimal.valueOf(80))
                .maxDailyCholesterolMg(BigDecimal.valueOf(MedicalReferencePolicy.rule("maxCholesterolMgExclusive")))
                .maxDailySodiumMg(BigDecimal.valueOf(MedicalReferencePolicy.rule("maxSodiumMgExclusive")))
                .minDailyFiberG(BigDecimal.valueOf(MedicalReferencePolicy.rule("minFiberG")))
                .targetDailyFiberG(BigDecimal.valueOf((MedicalReferencePolicy.rule("minFiberG")
                        + MedicalReferencePolicy.rule("maxFiberG")) / 2))
                .appliedExcludedTags(excludedTags)
                .build();
    }

    private static BigDecimal pct(String key) {
        return BigDecimal.valueOf(MedicalReferencePolicy.rule(key)).movePointLeft(2);
    }

    public GenerateDailyMealRequest toDailyMealRequest(
            PatientProfileMealRequest profile, ComputedClinicalTargetsDto targets) {
        return GenerateDailyMealRequest.builder()
                .planDate(profile.getPlanDate())
                .targetCaloriesKcal(targets.getTargetCaloriesKcal())
                .targetNetCarbG(targets.getTargetGlucidG())
                .targetProteinG(targets.getTargetProteinG())
                .targetFatG(targets.getTargetLipidG())
                .maxGiAllowed(targets.getMaxGiAllowed())
                .maxDailyGl(targets.getMaxDailyGl())
                .maxDailyCholesterolMg(targets.getMaxDailyCholesterolMg())
                .maxDailySodiumMg(targets.getMaxDailySodiumMg())
                .minDailyFiberG(targets.getMinDailyFiberG())
                .patientContraindications(targets.getAppliedExcludedTags())
                .templateCode(MedicalReferencePolicy.TEMPLATE)
                .medicalRiskPresent(profile.getMedicalRiskPresent())
                .enableRandomPerturbation(true)
                .build();
    }
}
