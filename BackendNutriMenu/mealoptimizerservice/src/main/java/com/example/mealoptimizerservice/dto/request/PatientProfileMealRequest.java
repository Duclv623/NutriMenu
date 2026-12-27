package com.example.mealoptimizerservice.dto.request;

import com.example.mealoptimizerservice.entity.MealPlan;
import com.example.mealoptimizerservice.entity.MealPlanItem;
import com.example.mealoptimizerservice.entity.enums.*;
import jakarta.validation.constraints.*;
import lombok.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

// --- FILE MỚI: PatientProfileMealRequest.java (Nhận Hồ sơ Bệnh nhân -> Tính Target -> Gợi ý) ---
@Data
@NoArgsConstructor
@AllArgsConstructor(onConstructor_ = @com.fasterxml.jackson.annotation.JsonCreator(mode = com.fasterxml.jackson.annotation.JsonCreator.Mode.DISABLED))
@Builder
public class PatientProfileMealRequest {

    @NotNull
    private LocalDate planDate;
    private Boolean medicalRiskPresent;

    @NotNull
    private Gender gender; // MALE (x22) hoặc FEMALE (x21)

    @NotNull
    @DecimalMin("1.20") @DecimalMax("2.20")
    private BigDecimal heightMeters; // Chiều cao tính bằng mét (VD: 1.65)

    @NotNull
    @DecimalMin("30.0") @DecimalMax("200.0")
    private BigDecimal actualWeightKg; // Cân nặng thực tế (kg) để kiểm tra Gầy / Béo phì

    @NotNull
    private PhysicalActivityLevel activityLevel; // BEDRIDDEN(25), LIGHT(30), MODERATE(35), HEAVY(40)

    // Legacy request fields. True values are rejected by the type 2 planner.
    @Builder.Default
    private boolean hasDyslipidemia = false;

    @Builder.Default
    private boolean hasHypertension = false;

    @Builder.Default
    private boolean hasGout = false;

    @Builder.Default
    private boolean hasChronicKidneyDisease = false;

    @Builder.Default
    private Set<MedicalTag> additionalAllergens = new HashSet<>();

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class ComputedClinicalTargetsDto {
        private BigDecimal idealBodyWeightKg;     // CNLT (kg)
        private BigDecimal actualBmi;             // BMI thực tế
        private String bodyWeightStatusVi;        // Gầy / Bình thường / Thừa cân - Béo phì
        private BigDecimal baseEnergyKcal;        // Năng lượng trước hiệu chỉnh cân nặng
        private BigDecimal targetCaloriesKcal;    // Năng lượng khẩu phần sau hiệu chỉnh
        private BigDecimal targetGlucidG;         // 55% tổng năng lượng (trong khoảng 50-60%)
        private BigDecimal minGlucidG;            // 50% tổng năng lượng
        private BigDecimal maxGlucidG;            // 60% tổng năng lượng
        private BigDecimal targetProteinG;        // 20% tổng năng lượng (trong khoảng 15-20%)
        private BigDecimal targetLipidG;          // 25% tổng năng lượng (trong khoảng 20-25% QĐ 5481)
        private BigDecimal maxGiAllowed;          // <= 50.0
        private BigDecimal maxDailyGl;            // <= 80.0 / ngày
        private BigDecimal maxDailyCholesterolMg;
        private BigDecimal maxDailySodiumMg;      // < 2000mg / ngày (5g muối - QĐ 5481)
        private BigDecimal minDailyFiberG;        // 20g / ngày
        private BigDecimal targetDailyFiberG;     // 25g / ngày
        private Set<MedicalTag> appliedExcludedTags;
    }
}
