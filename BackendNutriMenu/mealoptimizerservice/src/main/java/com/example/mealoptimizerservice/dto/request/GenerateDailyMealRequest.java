package com.example.mealoptimizerservice.dto.request;

import com.example.mealoptimizerservice.entity.MealPlan;
import com.example.mealoptimizerservice.entity.MealPlanItem;
import com.example.mealoptimizerservice.entity.enums.*;
import jakarta.validation.constraints.*;
import lombok.*;
import com.fasterxml.jackson.annotation.JsonCreator;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

// --- DTO Yêu cầu Tạo Thực đơn (User & Dry-Run) ---
@Data
@NoArgsConstructor(onConstructor_ = @JsonCreator)
@AllArgsConstructor
@Builder
public class GenerateDailyMealRequest {
    @NotNull
    @Builder.Default
    private PlanningMode planningMode = PlanningMode.MEDICAL;

    private Long sourceProfileVersion;
    private Boolean medicalRiskPresent;
    @NotNull
    private LocalDate planDate;

    /** Explicit, versioned replacement intent; ordinary creation never overwrites. */
    @Positive
    private Long replacePlanId;
    @PositiveOrZero
    private Long expectedVersion;
    @Builder.Default
    private boolean replacementConfirmed = false;
    @PositiveOrZero
    private Long previousProfileVersion;


    @NotNull @DecimalMin("1000.0") @DecimalMax("3500.0")
    @Builder.Default
    private BigDecimal targetCaloriesKcal = new BigDecimal("1600.0");

    @NotNull @DecimalMin("80.0") @DecimalMax("500.0")
    @Builder.Default
    private BigDecimal targetNetCarbG = new BigDecimal("220.0"); // 55% của 1600 kcal

    @NotNull @DecimalMin("35.0") @DecimalMax("200.0")
    @Builder.Default
    private BigDecimal targetProteinG = new BigDecimal("80.0"); // 20% của 1600 kcal

    @NotNull @DecimalMin("20.0") @DecimalMax("120.0")
    @Builder.Default
    private BigDecimal targetFatG = new BigDecimal("44.4");     // 25% của 1600 kcal (QĐ 5481)

    @Builder.Default
    @DecimalMin("0.0") @DecimalMax("100.0")
    private BigDecimal maxGiAllowed = com.example.mealoptimizerservice.service.MedicalReferencePolicy.maxGi();

    @Builder.Default
    private BigDecimal maxDailyGl = new BigDecimal("80.0");     // Ràng buộc GL <= 80/ngày

    @Builder.Default
    private BigDecimal maxDailySodiumMg = new BigDecimal("2000.0"); // Natri < 2000mg/ngày (5g muối - QĐ 5481)

    @Builder.Default
    private BigDecimal maxDailyCholesterolMg = new BigDecimal("300.0"); // < 300mg (hoặc < 200mg nếu mỡ máu)

    @Builder.Default
    private BigDecimal minDailyFiberG = new BigDecimal("20.0"); // Chất xơ 20-25g/ngày

    @Builder.Default
    private Set<MedicalTag> patientContraindications = new HashSet<>();

    /** Explicit exclusions resolved from the user's dish/ingredient preferences. */
    @NotNull @Size(max = 1000)
    @Builder.Default
    private Set<@Positive Long> excludedDishIds = new HashSet<>();

    @Builder.Default
    private String templateCode = "STANDARD_4_MEALS";

    private Long weightProfileId;

    @Builder.Default
    private boolean enableRandomPerturbation = true;
}
