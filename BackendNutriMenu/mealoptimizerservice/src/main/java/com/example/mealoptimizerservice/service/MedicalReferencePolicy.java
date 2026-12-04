package com.example.mealoptimizerservice.service;

import com.example.mealoptimizerservice.entity.MealPlan;
import com.example.mealoptimizerservice.dto.DishSolverDto;
import com.example.mealoptimizerservice.entity.enums.PlanningMode;
import com.example.mealoptimizerservice.exception.OptimizerBusinessException;
import org.springframework.http.HttpStatus;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;
import java.util.Properties;
import java.util.List;

public final class MedicalReferencePolicy {
    public static final String TEMPLATE = "MEDICAL_T2_REFERENCE_V1";
    public static final String ESTIMATED_GL = "GL thấp ước tính theo quy ước hệ thống";
    public static final String OUT_OF_SCOPE = "Ngoài phạm vi thực đơn tham khảo cho đái tháo đường típ 2. Hãy hỏi bác sĩ để được hướng dẫn phù hợp.";
    private static final Properties VALUES = load();

    private MedicalReferencePolicy() {}

    private static Properties load() {
        try (var input = MedicalReferencePolicy.class.getResourceAsStream("/medical-reference.properties")) {
            var values = new Properties();
            values.load(Objects.requireNonNull(input, "Missing medical reference policy"));
            return values;
        } catch (IOException error) {
            throw new IllegalStateException("Could not read medical reference policy", error);
        }
    }

    public static int rule(String key) {
        return Integer.parseInt(VALUES.getProperty(key));
    }

    public static BigDecimal maxGi() {
        return BigDecimal.valueOf(rule("maxGi")).setScale(1);
    }

    public static void requireScreening(Boolean riskPresent) {
        if (riskPresent == null) throw new OptimizerBusinessException(HttpStatus.BAD_REQUEST,
                "Cần trả lời câu hỏi sàng lọc trước khi tạo thực đơn bệnh lý.");
        if (riskPresent) throw new OptimizerBusinessException(HttpStatus.UNPROCESSABLE_ENTITY, OUT_OF_SCOPE);
    }

    public static BigDecimal idealWeight(BigDecimal heightMeters) {
        if (heightMeters == null || heightMeters.signum() <= 0)
            throw new OptimizerBusinessException(HttpStatus.UNPROCESSABLE_ENTITY, "Cần chiều cao hợp lệ để tính mục tiêu năng lượng.");
        return heightMeters.pow(2).multiply(BigDecimal.valueOf(rule("idealWeightBmi")));
    }

    static void requireProfileEnergy(BigDecimal target, BigDecimal heightCm) {
        BigDecimal ideal = idealWeight(heightCm == null ? null : heightCm.movePointLeft(2));
        BigDecimal min = ideal.multiply(BigDecimal.valueOf(rule("minKcalPerIdealKg"))).setScale(0, RoundingMode.CEILING);
        BigDecimal max = ideal.multiply(BigDecimal.valueOf(rule("maxKcalPerIdealKg"))).setScale(0, RoundingMode.FLOOR);
        if (target.compareTo(min) < 0 || target.compareTo(max) > 0)
            throw new OptimizerBusinessException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Khoảng năng lượng khởi đầu theo chiều cao hồ sơ là " + min + "–" + max + " kcal/ngày.");
    }

    public static void requireSupportedEdit(MealPlan plan) {
        if (TEMPLATE.equals(plan.getTemplateCode()))
            throw new OptimizerBusinessException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Hãy tạo lại ngày này để kiểm tra đủ ràng buộc của thực đơn bệnh lý tham khảo.");
    }

    static List<DishSolverDto> forLegacyEdits(MealPlan plan, List<DishSolverDto> candidates) {
        if (plan.getPlanningMode() != PlanningMode.MEDICAL) return candidates;
        return candidates.stream().filter(dish -> !Boolean.TRUE.equals(dish.getEstimatedGlycemicLoad())
                && dish.getGlX10() != null && dish.getFiberX10() != null
                && dish.getSodiumX10() != null && dish.getCholesterolX10() != null).toList();
    }
}
