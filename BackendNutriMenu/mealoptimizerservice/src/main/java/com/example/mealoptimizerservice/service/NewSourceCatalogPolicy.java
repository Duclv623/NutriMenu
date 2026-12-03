package com.example.mealoptimizerservice.service;

import com.example.mealoptimizerservice.dto.DishSolverDto;
import com.example.mealoptimizerservice.entity.MealPlan;
import com.example.mealoptimizerservice.entity.MealSlotTemplate;
import com.example.mealoptimizerservice.entity.enums.DishRole;
import com.example.mealoptimizerservice.entity.enums.MealSlot;
import com.example.mealoptimizerservice.exception.OptimizerBusinessException;
import org.springframework.http.HttpStatus;

import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.List;

/** Production selection policy; historical snapshots remain readable. */
public final class NewSourceCatalogPolicy {
    private NewSourceCatalogPolicy() {}

    public static boolean isNewSource(String code) {
        return code != null && (code.startsWith("NIN_BULK_") || code.startsWith("GI_PUBLISHED_"));
    }

    public static List<DishSolverDto> onlyNewSource(List<DishSolverDto> dishes) {
        return dishes.stream().filter(d -> isNewSource(d.getCode())).toList();
    }

    public static void requireNewSourcePlan(MealPlan plan) {
        if (plan.getItems().stream().anyMatch(i -> !isNewSource(i.getDishCode()))) {
            throw new OptimizerBusinessException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Thực đơn dùng dữ liệu cũ chỉ được xem lại. Hãy chọn ngày khác hoặc xóa thực đơn cũ trước khi tạo thực đơn bằng dữ liệu mới.");
        }
    }

    public static void requireCoverage(List<MealSlotTemplate> slots, List<DishSolverDto> dishes) {
        List<String> missing = coverageGaps(slots, dishes);
        if (!missing.isEmpty()) throw new OptimizerBusinessException(HttpStatus.UNPROCESSABLE_ENTITY,
                "Danh mục sau khi lọc chưa đủ để tạo thực đơn: thiếu " + String.join(", ", missing) + ".");
    }

    static List<String> coverageGaps(List<MealSlotTemplate> slots, List<DishSolverDto> dishes) {
        List<String> missing = new ArrayList<>();
        var requiredInDay = new EnumMap<DishRole, Integer>(DishRole.class);
        var missingInMeal = EnumSet.noneOf(DishRole.class);
        var eligible = onlyNewSource(dishes);
        for (MealSlotTemplate slot : slots) {
            String meal = switch (slot.getMealSlot()) {
                case BREAKFAST -> "bữa sáng";
                case LUNCH -> "bữa trưa";
                case DINNER -> "bữa tối";
                default -> "bữa phụ";
            };
            if (GeneralReferencePolicy.TEMPLATE.equals(slot.getTemplateCode()) && slot.getReqMainStarch() > 0) {
                boolean composite = count(eligible, slot.getMealSlot(), DishRole.COMPOSITE_DISH) > 0;
                boolean traditional = count(eligible, slot.getMealSlot(), DishRole.MAIN_STARCH) > 0
                        && count(eligible, slot.getMealSlot(), DishRole.PROTEIN_DISH) > 0;
                if (!composite && !traditional) missing.add("món hoàn chỉnh hoặc bộ tinh bột và đạm cho " + meal);
                if (count(eligible, slot.getMealSlot(), DishRole.VEGGIE_DISH) < slot.getReqVeggieDish())
                    missing.add("món rau cho " + meal);
                continue;
            }
            for (DishRole role : DishRole.values()) {
                int required = slot.medicalRequiredCount(role);
                if (required <= 0) continue;
                requiredInDay.merge(role, required, Integer::sum);
                if (count(eligible, slot.getMealSlot(), role) < required) {
                    missing.add(label(role) + " cho " + meal);
                    missingInMeal.add(role);
                }
            }
        }
        requiredInDay.forEach((role, required) -> {
            if (missingInMeal.contains(role) || required < 2) return;
            long distinct = eligible.stream().filter(d -> d.getRole() == role)
                    .filter(d -> d.getValidMealSlots() != null)
                    .filter(d -> slots.stream().anyMatch(slot -> slot.medicalRequiredCount(role) > 0
                            && d.getValidMealSlots().contains(slot.getMealSlot())))
                    .map(DishSolverDto::getDishId).distinct().count();
            if (distinct < required)
                missing.add(label(role) + " (cần " + required + " món khác nhau, hiện có " + distinct + ")");
        });
        return missing;
    }

    private static String label(DishRole role) {
        return switch (role) {
            case MAIN_STARCH -> "món tinh bột";
            case PROTEIN_DISH -> "món đạm";
            case VEGGIE_DISH -> "món rau";
            case SOUP -> "món canh";
            case SNACK -> "món ăn phụ";
            case COMPOSITE_DISH -> "món ăn hoàn chỉnh";
        };
    }

    private static long count(List<DishSolverDto> dishes, MealSlot slot, DishRole role) {
        return dishes.stream().filter(d -> d.getRole() == role && d.getValidMealSlots() != null
                && d.getValidMealSlots().contains(slot)).map(DishSolverDto::getDishId).distinct().count();
    }
}
