package com.example.mealoptimizerservice.solver;

import com.example.mealoptimizerservice.dto.DishSolverDto;
import com.example.mealoptimizerservice.dto.MathematicalBreakdownDto;
import com.example.mealoptimizerservice.entity.MealSlotTemplate;
import com.example.mealoptimizerservice.entity.SolverWeightProfile;
import com.example.mealoptimizerservice.entity.enums.*;
import com.google.ortools.sat.*;
import com.example.mealoptimizerservice.service.MedicalReferencePolicy;
import lombok.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/**
 * LÕI THUẬT TOÁN QUY HOẠCH NGUYÊN GOOGLE OR-TOOLS CP-SAT
 * Đồng nhất hệ số nhân x20 (Scaled x20):
 *   - Dinh dưỡng món ăn: Scaled x10
 *   - Biến khẩu phần s[i,m]: Scaled x2 (1 = 0.5 khẩu phần, 2 = 1.0 khẩu phần, 3 = 1.5 khẩu phần)
 *   => Tích số (Nutr_X10 * s[i,m]) có đơn vị Scaled x20.
 */
@Slf4j
@Component
public class CpSatMealOptimizationEngine {

    // Prefer these exact, familiar samples when they meet the same medical constraints.
    private static final Set<String> FAMILIAR_PUBLISHED_DISHES = Set.of(
            "GI_PUBLISHED_ATK21_0438", // Steel-cut oat porridge
            "GI_PUBLISHED_ATK21_1987", "GI_PUBLISHED_ATK21_0669", "GI_PUBLISHED_ATK21_0674", // Rice vermicelli
            "GI_PUBLISHED_ATK21_0634", "GI_PUBLISHED_ATK21_0635", "GI_PUBLISHED_ATK21_0574", // Cooked rice
            "GI_PUBLISHED_ATK21_1493", // Mung bean vermicelli
            "GI_PUBLISHED_ATK21_1804", // Boiled carrot
            "GI_PUBLISHED_ATK21_1895", "GI_PUBLISHED_ATK21_1889", "GI_PUBLISHED_ATK21_1893", // Boiled sweet potato
            "GI_PUBLISHED_ATK21_1131", "GI_PUBLISHED_ATK21_1153", // Fresh guava and papaya
            "GI_PUBLISHED_ATK21_0937", "GI_PUBLISHED_ATK21_1047" // Plain milk and yogurt
    );
    private static final long LESS_FAMILIAR_DISH_PENALTY = 30_000;

    @Data
    @Builder
    public static class SolverInputContext {
        @Builder.Default
        private PlanningMode planningMode = PlanningMode.MEDICAL;
        private boolean medicalReference;
        @Builder.Default private boolean evaluateFiber = true;
        @Builder.Default private boolean evaluateCholesterol = true;
        private BigDecimal targetCaloriesKcal;
        // Keep the day's energy range when only the uneaten meals are being optimized.
        @Builder.Default private BigDecimal consumedCaloriesKcal = BigDecimal.ZERO;
        private BigDecimal targetNetCarbG;
        private BigDecimal targetProteinG;
        private BigDecimal targetFatG;

        @Builder.Default
        private BigDecimal maxDailyGl = new BigDecimal("80.0");
        private BigDecimal maxDailySodiumMg;
        @Builder.Default
        private BigDecimal maxDailyCholesterolMg = new BigDecimal("300.0");
        @Builder.Default
        private BigDecimal minDailyFiberG = new BigDecimal("20.0");

        private List<MealSlotTemplate> activeSlots;
        private List<DishSolverDto> candidates;
        private SolverWeightProfile weightProfile;
        private boolean enableRandomPerturbation;
        @Builder.Default
        private Collection<Set<Long>> previousMenus = List.of();

        // Phục vụ Đổi 1 món lẻ (Partial Re-optimization) & Khóa món (Pin)
        @Builder.Default
        private Map<MealSlot, Set<Long>> lockedDishIdsBySlot = Collections.emptyMap();
        @Builder.Default
        private Map<MealSlot, Set<Long>> forbiddenDishIdsBySlot = Collections.emptyMap();
        @Builder.Default
        private Map<MealSlot, Map<Long, Integer>> fixedServingsBySlot = Collections.emptyMap();

        // Chế độ nới lỏng phục vụ chẩn đoán IIS
        @Builder.Default
        private boolean enforceAntiDuplicateProteinInMeal = true;
        @Builder.Default
        private boolean enforcePerMealCarbAndGlCeiling = true;
    }

    @Data
    @Builder
    public static class SelectedDishSolution {
        private MealSlot mealSlot;
        private DishSolverDto dish;
        private int servingScaledX2;
    }

    @Data
    @Builder
    public static class SolverExecutionResult {
        private SolverRunStatus status;
        private List<SelectedDishSolution> selectedDishes;
        private MathematicalBreakdownDto breakdown;
        @Builder.Default private List<String> conflictingRules = List.of();
    }

    private static final ThreadLocal<Long> EXECUTION_DEADLINE = new ThreadLocal<>();

    public static <T> T runWithDeadline(long deadline, Supplier<T> action) {
        Long previous = EXECUTION_DEADLINE.get();
        EXECUTION_DEADLINE.set(deadline);
        try {
            return action.get();
        } finally {
            if (previous == null) EXECUTION_DEADLINE.remove();
            else EXECUTION_DEADLINE.set(previous);
        }
    }

    public SolverExecutionResult solveOptimalMealPlan(SolverInputContext ctx) {
        Long deadline = EXECUTION_DEADLINE.get();
        return solveOptimalMealPlan(ctx, null, deadline != null ? deadline : Long.MAX_VALUE);
    }

    public SolverExecutionResult solveOptimalMealPlan(SolverInputContext ctx, long deadline) {
        return solveOptimalMealPlan(ctx, null, deadline);
    }

    SolverExecutionResult solveOptimalMealPlan(SolverInputContext ctx, BiConsumer<CpModel, Map<Integer, String>> inspectModel) {
        Long deadline = EXECUTION_DEADLINE.get();
        return solveOptimalMealPlan(ctx, inspectModel, deadline != null ? deadline : Long.MAX_VALUE);
    }

    SolverExecutionResult solveOptimalMealPlan(SolverInputContext ctx, BiConsumer<CpModel, Map<Integer, String>> inspectModel, long deadline) {
        boolean reference = ctx.isMedicalReference();
        SolverInputDataValidator.validate(ctx.getCandidates(),ctx.getPlanningMode(),reference);
        boolean fiberEvaluated = ctx.getPlanningMode()!=PlanningMode.GENERAL_REFERENCE || ctx.isEvaluateFiber();
        boolean cholesterolEvaluated = ctx.getPlanningMode()!=PlanningMode.GENERAL_REFERENCE || ctx.isEvaluateCholesterol();
        if (!reference && fiberEvaluated && ctx.getCandidates().stream().anyMatch(d -> d.getFiberX10()==null)) throw new IllegalArgumentException("Fiber constraint requires known values");
        if (!reference && cholesterolEvaluated && ctx.getCandidates().stream().anyMatch(d -> d.getCholesterolX10()==null)) throw new IllegalArgumentException("Cholesterol constraint requires known values");
        long startTime = System.currentTimeMillis();
        CpModel model = new CpModel();
        Map<Integer, String> assumed = new LinkedHashMap<>();
        BoolVar mealCarbLimits = reference ? assume(model, assumed, "giới hạn glucid theo từng bữa") : null;
        BoolVar mealGlLimits = reference ? assume(model, assumed, "giới hạn GL theo từng bữa") : null;

        List<DishSolverDto> candidates = ctx.getCandidates();
        List<MealSlotTemplate> slots = ctx.getActiveSlots();
        BigDecimal dailyTarget = ctx.getTargetCaloriesKcal();
        BigDecimal consumed = ctx.getConsumedCaloriesKcal();
        BigDecimal remainingTarget = dailyTarget.subtract(consumed).max(BigDecimal.ZERO);
        BigDecimal remainingMin = dailyTarget.multiply(new BigDecimal("0.9")).subtract(consumed);
        BigDecimal remainingMax = dailyTarget.multiply(new BigDecimal("1.1")).subtract(consumed);

        // Map lưu biến quyết định: x[m][i] thuộc {0,1} và s[m][i] thuộc {0, min..max}
        Map<MealSlot, Map<Long, BoolVar>> xVars = new EnumMap<>(MealSlot.class);
        Map<MealSlot, Map<Long, IntVar>> sVars = new EnumMap<>(MealSlot.class);
        int totalDecisionVars = 0;

        // 1. KHỞI TẠO BIẾN QUYẾT ĐỊNH & RÀNG BUỘC KÊNH (CHANNELING CONSTRAINTS)
        for (MealSlotTemplate slotTpl : slots) {
            MealSlot slot = slotTpl.getMealSlot();
            xVars.put(slot, new HashMap<>());
            sVars.put(slot, new HashMap<>());

            for (DishSolverDto dish : candidates) {
                if (!dish.getValidMealSlots().contains(slot)) continue;

                String suffix = slot.name() + "_" + dish.getDishId();
                BoolVar x = model.newBoolVar("x_" + suffix);
                IntVar s = model.newIntVar(0, dish.getMaxServingX2(), "s_" + suffix);
                totalDecisionVars += 2;

                // Channeling: x = 0 => s = 0 ; x = 1 => minServingX2 <= s <= maxServingX2
                model.addEquality(s, 0).onlyEnforceIf(x.not());
                model.addGreaterOrEqual(s, dish.getMinServingX2()).onlyEnforceIf(x);
                model.addLessOrEqual(s, dish.getMaxServingX2()).onlyEnforceIf(x);

                // Nếu stepServingX2 == 2 (chỉ ăn khẩu phần chẵn 1.0, 2.0): cấm s = 1 hoặc s = 3
                if (dish.getStepServingX2() == 2) {
                    for (int odd = 1; odd <= dish.getMaxServingX2(); odd += 2) {
                        model.addDifferent(s, odd);
                    }
                }

                // Khóa món (Pin / Partial Re-optimization)
                if (ctx.getLockedDishIdsBySlot().getOrDefault(slot, Set.of()).contains(dish.getDishId())) {
                    model.addEquality(x, 1);
                }
                Integer fixed = ctx.getFixedServingsBySlot().getOrDefault(slot, Map.of()).get(dish.getDishId());
                if (fixed != null) {
                    model.addEquality(x, 1);
                    model.addEquality(s, fixed);
                }
                // Cấm món vừa bị người dùng bấm "Đổi món"
                if (ctx.getForbiddenDishIdsBySlot().getOrDefault(slot, Set.of()).contains(dish.getDishId())) {
                    model.addEquality(x, 0);
                }

                xVars.get(slot).put(dish.getDishId(), x);
                sVars.get(slot).put(dish.getDishId(), s);
            }
        }

        // 2. RÀNG BUỘC CỨNG: CẤU TRÚC MÂM CƠM VIỆT NAM & TRẦN ĐƯỜNG HUYẾT TỪNG BỮA
        for (MealSlotTemplate slotTpl : slots) {
            MealSlot slot = slotTpl.getMealSlot();
            Map<Long, BoolVar> slotX = xVars.get(slot);
            Map<Long, IntVar> slotS = sVars.get(slot);

            if (ctx.getPlanningMode() != PlanningMode.GENERAL_REFERENCE) {
                for (DishRole role : DishRole.values()) {
                    if (role == DishRole.SOUP && slotTpl.medicalSoupOptional()) {
                        var soups = filterVarsByRole(candidates, slotX, role);
                        if (!soups.isEmpty()) model.addAtMostOne(soups);
                    } else {
                        enforceExactRoleCount(model, candidates, slotX, role, slotTpl.medicalRequiredCount(role));
                    }
                }
            }

            if (ctx.getPlanningMode() == PlanningMode.GENERAL_REFERENCE) {
                // Lunch/dinner: one composite meal OR starch + protein + soup, always a vegetable side.
                boolean alternative = Boolean.TRUE.equals(slotTpl.getAllowCompositeDish()) && slotTpl.getReqMainStarch() > 0;
                BoolVar traditional = alternative ? model.newBoolVar("traditional_" + slot) : null;
                for (DishRole role : DishRole.values()) {
                    LinearExprBuilder count = LinearExpr.newBuilder();
                    for (Literal selected : filterVarsByRole(candidates,slotX,role)) count.add((BoolVar)selected);
                    if (alternative && role == DishRole.COMPOSITE_DISH) model.addEquality(count.add(traditional),1);
                    else if (alternative && role==DishRole.SOUP) model.addLessOrEqual(count.addTerm(traditional,-1),0);
                    else if (alternative && (role == DishRole.MAIN_STARCH || role == DishRole.PROTEIN_DISH))
                        model.addEquality(count.addTerm(traditional,-1),0);
                    else {
                        int required = switch (role) {
                            case COMPOSITE_DISH -> Boolean.TRUE.equals(slotTpl.getAllowCompositeDish()) ? 1 : 0;
                            case VEGGIE_DISH -> slotTpl.getReqVeggieDish();
                            case SNACK -> slotTpl.getReqSnack();
                            default -> 0;
                        };
                        model.addEquality(count,required);
                    }
                }
            }

            if (ctx.getPlanningMode() == PlanningMode.GENERAL_REFERENCE) {
                LinearExprBuilder mealEnergy = LinearExpr.newBuilder();
                for (DishSolverDto dish : candidates) {
                    IntVar portion = slotS.get(dish.getDishId());
                    if (portion != null) mealEnergy.addTerm(portion,dish.getCaloriesX10());
                }
                BigDecimal ratio = slotTpl.getCalorieRatioPct().movePointLeft(2);
                BigDecimal mealMin = remainingTarget.multiply(new BigDecimal("0.6")).multiply(ratio);
                BigDecimal mealMax = remainingTarget.multiply(new BigDecimal("1.4")).max(remainingMax).multiply(ratio);
                model.addLinearConstraint(mealEnergy, scaleToX20(mealMin), scaleToX20(mealMax));
            }

            // Kiểm soát Net Carb & GL từng bữa (Scaled x20)
            if (ctx.isEnforcePerMealCarbAndGlCeiling()) {
                LinearExprBuilder mealCarbX20 = LinearExpr.newBuilder();
                LinearExprBuilder mealGlX20 = LinearExpr.newBuilder();

                for (DishSolverDto dish : candidates) {
                    IntVar s = slotS.get(dish.getDishId());
                    if (s != null) {
                        mealCarbX20.addTerm(s, dish.getNetCarbX10());
                        if (dish.getGlX10()!=null) mealGlX20.addTerm(s, dish.getGlX10());
                    }
                }

                long minCarbX20 = scaleToX20(slotTpl.getMinNetCarbG());
                long maxCarbX20 = scaleToX20(slotTpl.getMaxNetCarbG());
                long maxGlX20 = scaleToX20(slotTpl.getMaxGl());

                var mealCarbs = model.addLinearConstraint(mealCarbX20, minCarbX20, maxCarbX20);
                if (reference) mealCarbs.onlyEnforceIf(mealCarbLimits);
                if (ctx.getPlanningMode() != PlanningMode.GENERAL_REFERENCE) {
                    var mealGl = model.addLessOrEqual(mealGlX20, maxGlX20);
                    if (reference) mealGl.onlyEnforceIf(mealGlLimits);
                }
            }

            // Chống trùng lặp nhóm nguyên liệu đạm trong cùng 1 bữa (VD: Gà + Gà)
            if (ctx.isEnforceAntiDuplicateProteinInMeal()) {
                for (IngredientGroup proteinGroup : List.of(
                        IngredientGroup.PORK, IngredientGroup.BEEF, IngredientGroup.POULTRY,
                        IngredientGroup.FISH_SEAFOOD, IngredientGroup.SOY_TOFU)) {
                    List<Literal> groupVars = new ArrayList<>();
                    for (DishSolverDto dish : candidates) {
                        if (dish.getIngredientGroup() == proteinGroup && slotX.containsKey(dish.getDishId())) {
                            groupVars.add(slotX.get(dish.getDishId()));
                        }
                    }
                    if (groupVars.size() > 1) {
                        model.addLessOrEqual(LinearExpr.sum(groupVars.toArray(new Literal[0])), 1);
                    }
                }
            }
        }

        // 3. RÀNG BUỘC CỨNG: MỖI MÓN ĂN CHỈ XUẤT HIỆN TỐI ĐA 1 LẦN TRONG NGÀY
        for (DishSolverDto dish : candidates) {
            List<Literal> dishAcrossMeals = new ArrayList<>();
            for (MealSlotTemplate slotTpl : slots) {
                BoolVar x = xVars.get(slotTpl.getMealSlot()).get(dish.getDishId());
                if (x != null) dishAcrossMeals.add(x);
            }
            if (dishAcrossMeals.size() > 1) {
                model.addLessOrEqual(LinearExpr.sum(dishAcrossMeals.toArray(new Literal[0])), 1);
            }
        }

        for (Set<Long> previous : ctx.getPreviousMenus()) {
            LinearExprBuilder difference = LinearExpr.newBuilder();
            for (Map<Long, BoolVar> selections : xVars.values()) {
                for (Map.Entry<Long, BoolVar> selection : selections.entrySet()) {
                    difference.addTerm(selection.getValue(), previous.contains(selection.getKey()) ? -1 : 1);
                }
            }
            model.addGreaterOrEqual(difference, 1 - previous.size());
        }

        // 4. BIẾN BÙ (SLACK VARIABLES) & TỔNG DINH DƯỠNG CẢ NGÀY
        LinearExprBuilder totalCalX20 = LinearExpr.newBuilder();
        LinearExprBuilder totalCarbX20 = LinearExpr.newBuilder();
        LinearExprBuilder totalProtX20 = LinearExpr.newBuilder();
        LinearExprBuilder totalFatX20 = LinearExpr.newBuilder();
        LinearExprBuilder totalFiberX20 = LinearExpr.newBuilder();
        LinearExprBuilder totalGlX20 = LinearExpr.newBuilder();
        LinearExprBuilder totalSodiumX20 = LinearExpr.newBuilder();
        LinearExprBuilder totalCholesterolX20 = LinearExpr.newBuilder();
        LinearExprBuilder totalSaturatedFatX20 = LinearExpr.newBuilder();
        LinearExprBuilder snackCalX20 = LinearExpr.newBuilder();
        LinearExprBuilder totalPrefScore = LinearExpr.newBuilder();
        LinearExprBuilder objective = LinearExpr.newBuilder();

        for (MealSlotTemplate slotTpl : slots) {
            MealSlot slot = slotTpl.getMealSlot();
            for (DishSolverDto dish : candidates) {
                IntVar s = sVars.get(slot).get(dish.getDishId());
                BoolVar x = xVars.get(slot).get(dish.getDishId());
                if (s == null || x == null) continue;

                totalCalX20.addTerm(s, dish.getCaloriesX10());
                totalCarbX20.addTerm(s, dish.getNetCarbX10());
                totalProtX20.addTerm(s, dish.getProteinX10());
                totalFatX20.addTerm(s, dish.getFatX10());
                if (dish.getFiberX10()!=null) totalFiberX20.addTerm(s, dish.getFiberX10());
                if (dish.getGlX10()!=null) totalGlX20.addTerm(s, dish.getGlX10());
                if (dish.getSodiumX10()!=null) totalSodiumX20.addTerm(s, dish.getSodiumX10());
                if (dish.getCholesterolX10()!=null) totalCholesterolX20.addTerm(s, dish.getCholesterolX10());
                if (dish.getSaturatedFatX10()!=null) totalSaturatedFatX20.addTerm(s, dish.getSaturatedFatX10());
                if (slot == MealSlot.MORNING_SNACK || slot == MealSlot.AFTERNOON_SNACK) snackCalX20.addTerm(s, dish.getCaloriesX10());

                int perturbation = ctx.isEnableRandomPerturbation()
                        ? ThreadLocalRandom.current().nextInt(-18, 19) : 0;
                totalPrefScore.addTerm(x, Math.max(10, dish.getBasePreferenceScore() + perturbation));
                String code = dish.getCode();
                if (ctx.getPlanningMode() == PlanningMode.MEDICAL && code != null
                        && code.startsWith("GI_PUBLISHED_") && !FAMILIAR_PUBLISHED_DISHES.contains(code)) {
                    objective.addTerm(x, LESS_FAMILIAR_DISH_PENALTY);
                }
            }
        }

        // 5. RÀNG BUỘC CỨNG TOÀN NGÀY: GL <= 80/day, NATRI < 2000mg/day (Bệnh lý), CHOLESTEROL < 200/300mg/day
        long maxDailyGlX20 = scaleToX20(ctx.getMaxDailyGl() != null ? ctx.getMaxDailyGl() : new BigDecimal("80.0"));
        if (ctx.getPlanningMode() != PlanningMode.GENERAL_REFERENCE) {
            var glLimit = model.addLessOrEqual(totalGlX20, maxDailyGlX20);
            if (reference) glLimit.onlyEnforceIf(assume(model, assumed, "GL cả ngày"));
        }
        var energyLimit = model.addLinearConstraint(totalCalX20, scaleToX20(remainingMin), scaleToX20(remainingMax));
        if (reference) energyLimit.onlyEnforceIf(assume(model, assumed, "khoảng năng lượng trong ngày"));

        long maxDailySodiumX20 = scaleToX20(PlanningMode.effectiveDailySodiumMg(
                ctx.getPlanningMode(), ctx.getMaxDailySodiumMg()));
        if (!reference) model.addLessOrEqual(totalSodiumX20, maxDailySodiumX20);

        long maxDailyCholX20 = scaleToX20(ctx.getMaxDailyCholesterolMg() != null ? ctx.getMaxDailyCholesterolMg() : new BigDecimal("300.0"));
        if (!reference && cholesterolEvaluated) model.addLessOrEqual(totalCholesterolX20, maxDailyCholX20);

        if (reference) {
            BoolVar carbohydrate = assume(model, assumed, "glucid 50–60% năng lượng và ít nhất 130 g");
            rangePct(model, carbohydrate, totalCarbX20, totalCalX20, 4, "minCarbPct", "maxCarbPct");
            model.addGreaterOrEqual(totalCarbX20, 20L * MedicalReferencePolicy.rule("minCarbG")).onlyEnforceIf(carbohydrate);
            rangePct(model, assume(model, assumed, "đạm 15–20% năng lượng"), totalProtX20, totalCalX20, 4, "minProteinPct", "maxProteinPct");
            rangePct(model, assume(model, assumed, "béo tổng 20–25% năng lượng"), totalFatX20, totalCalX20, 9, "minFatPct", "maxFatPct");
            rangePct(model, assume(model, assumed, "bữa phụ 10–15% năng lượng"), snackCalX20, totalCalX20, 1, "minSnackPct", "maxSnackPct");
            model.addLinearConstraint(totalFiberX20, 20L * MedicalReferencePolicy.rule("minFiberG"), 20L * MedicalReferencePolicy.rule("maxFiberG"))
                    .onlyEnforceIf(assume(model, assumed, "chất xơ đã biết 20–30 g"));
            model.addLessOrEqual(totalSodiumX20, Math.min(maxDailySodiumX20, 20L * MedicalReferencePolicy.rule("maxSodiumMgExclusive")) - 1)
                    .onlyEnforceIf(assume(model, assumed, "natri đã biết dưới 2.000 mg"));
            model.addLessOrEqual(totalCholesterolX20, Math.min(maxDailyCholX20, 20L * MedicalReferencePolicy.rule("maxCholesterolMgExclusive")) - 1)
                    .onlyEnforceIf(assume(model, assumed, "cholesterol đã biết dưới 300 mg"));
            model.addLessOrEqual(LinearExpr.newBuilder().addTerm(totalSaturatedFatX20.build(), 900)
                    .addTerm(totalCalX20.build(), -MedicalReferencePolicy.rule("maxSaturatedFatPctExclusive")), -1)
                    .onlyEnforceIf(assume(model, assumed, "béo bão hòa đã biết dưới 10% năng lượng"));
        }

        // Đảm bảo Chất xơ đạt tối thiểu 20g/ngày (biến bù fiberUnder để phạt nếu thiếu)
        long minDailyFiberX20 = scaleToX20(ctx.getMinDailyFiberG() != null ? ctx.getMinDailyFiberG() : new BigDecimal("20.0"));
        IntVar fiberUnder = model.newIntVar(0, 5_000, "fiber_under");
        if (fiberEvaluated && !reference) model.addGreaterOrEqual(LinearExpr.newBuilder().add(totalFiberX20).add(fiberUnder), minDailyFiberX20);
        else model.addEquality(fiberUnder,0);

        long targetCalX20 = scaleToX20(remainingTarget);
        long targetCarbX20 = scaleToX20(ctx.getTargetNetCarbG());
        long targetProtX20 = scaleToX20(ctx.getTargetProteinG());
        long targetFatX20 = scaleToX20(ctx.getTargetFatG());

        IntVar calOver = model.newIntVar(0, 100_000, "cal_over");
        IntVar calUnder = model.newIntVar(0, 100_000, "cal_under");
        model.addEquality(LinearExpr.newBuilder().add(totalCalX20).add(calUnder).addTerm(calOver, -1), targetCalX20);

        IntVar carbOver = model.newIntVar(0, 20_000, "carb_over");
        IntVar carbUnder = model.newIntVar(0, 20_000, "carb_under");
        model.addEquality(LinearExpr.newBuilder().add(totalCarbX20).add(carbUnder).addTerm(carbOver, -1), targetCarbX20);

        IntVar protOver = model.newIntVar(0, 20_000, "prot_over");
        IntVar protUnder = model.newIntVar(0, 20_000, "prot_under");
        model.addEquality(LinearExpr.newBuilder().add(totalProtX20).add(protUnder).addTerm(protOver, -1), targetProtX20);

        IntVar fatOver = model.newIntVar(0, 20_000, "fat_over");
        IntVar fatUnder = model.newIntVar(0, 20_000, "fat_under");
        model.addEquality(LinearExpr.newBuilder().add(totalFatX20).add(fatUnder).addTerm(fatOver, -1), targetFatX20);

        // 6. THIẾT LẬP HÀM MỤC TIÊU ĐA TRỌNG SỐ (MINIMIZE Z)
        SolverWeightProfile wp = ctx.getWeightProfile();

        // Phạt lệch Carb (Phạt nặng gấp 1.5 lần nếu thừa Carb so với thiếu Carb)
        objective.addTerm(carbOver, wp.getWeightCarbDeviation() * 3 / 2);
        objective.addTerm(carbUnder, wp.getWeightCarbDeviation());

        // Phạt tổng tải lượng đường huyết GL
        if (ctx.getPlanningMode() != PlanningMode.GENERAL_REFERENCE) objective.addTerm(totalGlX20.build(), wp.getWeightGlycemicLoad());

        // Phạt lệch Calo, Đạm, Béo và phạt thiếu Chất xơ dưới 20g/ngày
        objective.addTerm(calOver, wp.getWeightCalorieDeviation());
        objective.addTerm(calUnder, wp.getWeightCalorieDeviation());
        objective.addTerm(protOver, wp.getWeightProteinFatDeviation());
        objective.addTerm(protUnder, wp.getWeightProteinFatDeviation());
        objective.addTerm(fatOver, wp.getWeightProteinFatDeviation());
        objective.addTerm(fatUnder, wp.getWeightProteinFatDeviation());
        if (fiberEvaluated) objective.addTerm(fiberUnder, wp.getWeightFiberBonus() * 3);

        // Thưởng Chất xơ & Điểm yêu thích (Mang dấu âm trong hàm Minimize)
        if (fiberEvaluated) objective.addTerm(totalFiberX20.build(), -wp.getWeightFiberBonus());
        objective.addTerm(totalPrefScore.build(), -wp.getWeightPreferenceBonus());

        model.minimize(reference ? totalGlX20 : objective);
        if (inspectModel != null) inspectModel.accept(model.getClone(), Collections.unmodifiableMap(assumed));

        // 7. KÍCH HOẠT CP-SAT SOLVER
        CpSolver solver = new CpSolver();
        double solveSeconds = reference ? MedicalReferencePolicy.rule("solverSeconds") : wp.getMaxTimeSeconds();
        double remaining = deadline == Long.MAX_VALUE ? solveSeconds
                : (deadline - System.nanoTime()) / 1_000_000_000.0;
        if (remaining <= 0 || Thread.currentThread().isInterrupted()) {
            throw new CancellationException("Solver deadline reached");
        }
        solver.getParameters().setMaxTimeInSeconds(Math.min(solveSeconds, remaining));
        solver.getParameters().setNumSearchWorkers(reference ? MedicalReferencePolicy.rule("solverWorkers") : wp.getNumSearchWorkers());

        CpSolverStatus status = solver.solve(model);
        if (status == CpSolverStatus.UNKNOWN && deadline != Long.MAX_VALUE) {
            throw new CancellationException("Solver timed out without a solution");
        }
        long elapsedMs = System.currentTimeMillis() - startTime;

        if (status == CpSolverStatus.OPTIMAL || status == CpSolverStatus.FEASIBLE) {
            List<SelectedDishSolution> selected = new ArrayList<>();
            for (MealSlotTemplate slotTpl : slots) {
                MealSlot slot = slotTpl.getMealSlot();
                for (DishSolverDto dish : candidates) {
                    BoolVar x = xVars.get(slot).get(dish.getDishId());
                    IntVar s = sVars.get(slot).get(dish.getDishId());
                    if (x != null && solver.booleanValue(x)) {
                        selected.add(SelectedDishSolution.builder()
                                .mealSlot(slot)
                                .dish(dish)
                                .servingScaledX2((int) solver.value(s))
                                .build());
                    }
                }
            }

            SolverRunStatus mappedStatus = (status == CpSolverStatus.OPTIMAL)
                    ? SolverRunStatus.OPTIMAL : SolverRunStatus.FEASIBLE;

            MathematicalBreakdownDto breakdown = MathematicalBreakdownDto.builder()
                    .solverStatus(mappedStatus)
                    .solveTimeMs(elapsedMs)
                    .objectiveValue(solver.objectiveValue())
                    .totalCandidatesEvaluated(candidates.size())
                    .totalDecisionVariables(totalDecisionVars)
                    .calOverKcal(unscaleFromX20(solver.value(calOver)))
                    .calUnderKcal(unscaleFromX20(solver.value(calUnder)))
                    .carbOverG(unscaleFromX20(solver.value(carbOver)))
                    .carbUnderG(unscaleFromX20(solver.value(carbUnder)))
                    .proteinOverG(unscaleFromX20(solver.value(protOver)))
                    .proteinUnderG(unscaleFromX20(solver.value(protUnder)))
                    .fatOverG(unscaleFromX20(solver.value(fatOver)))
                    .fatUnderG(unscaleFromX20(solver.value(fatUnder)))
                    .fiberUnderG(fiberEvaluated ? unscaleFromX20(solver.value(fiberUnder)) : null)
                    .build();

            return SolverExecutionResult.builder()
                    .status(mappedStatus)
                    .selectedDishes(selected)
                    .breakdown(breakdown)
                    .build();
        }

        SolverRunStatus unsuccessful = switch (status) {
            case INFEASIBLE -> SolverRunStatus.INFEASIBLE;
            case MODEL_INVALID -> SolverRunStatus.MODEL_INVALID;
            default -> SolverRunStatus.UNKNOWN;
        };
        List<String> conflicts = List.of();
        if (reference && status == CpSolverStatus.INFEASIBLE) {
            conflicts = diagnoseConflict(model, assumed, deadline);
        }
        log.info("CP-SAT ended with {} after {}ms for {} candidates",status,elapsedMs,candidates.size());
        return SolverExecutionResult.builder()
                .status(unsuccessful)
                .conflictingRules(conflicts)
                .selectedDishes(Collections.emptyList())
                .breakdown(MathematicalBreakdownDto.builder()
                        .solverStatus(unsuccessful)
                        .solveTimeMs(elapsedMs)
                        .totalCandidatesEvaluated(candidates.size())
                        .totalDecisionVariables(totalDecisionVars)
                        .build())
                .build();
    }

    private List<String> diagnoseConflict(CpModel fullModel, Map<Integer, String> rules, long executionDeadline) {
        var remaining = new LinkedHashSet<>(rules.keySet());
        List<Integer> reverseOrder = new ArrayList<>(remaining);
        Collections.reverse(reverseOrder);
        long deadline = Math.min(executionDeadline,
                System.nanoTime() + 1_000_000_000L * MedicalReferencePolicy.rule("diagnosisSeconds"));
        for (int rule : reverseOrder) {
            double secondsLeft = (deadline - System.nanoTime()) / 1_000_000_000.0;
            if (secondsLeft <= 0 || Thread.currentThread().isInterrupted()) break;
            var proof = fullModel.getClone();
            proof.clearObjective();
            proof.clearAssumptions();
            for (int id : rules.keySet()) {
                proof.addEquality(proof.getBoolVarFromProtoIndex(id), id != rule && remaining.contains(id) ? 1 : 0);
            }
            var probe = new CpSolver();
            probe.getParameters().setNumSearchWorkers(MedicalReferencePolicy.rule("solverWorkers"));
            probe.getParameters().setMaxTimeInSeconds(Math.min(2.0, secondsLeft));
            // Only a proof of infeasibility removes a rule. Probe solutions are never returned.
            if (probe.solve(proof) == CpSolverStatus.INFEASIBLE) remaining.remove(rule);
        }
        return remaining.stream().map(rules::get).toList();
    }

    private List<Literal> filterVarsByRole(List<DishSolverDto> candidates, Map<Long, BoolVar> slotX, DishRole role) {
        List<Literal> list = new ArrayList<>();
        for (DishSolverDto d : candidates) {
            if (d.getRole() == role && slotX.containsKey(d.getDishId())) {
                list.add(slotX.get(d.getDishId()));
            }
        }
        return list;
    }

    private void enforceExactRoleCount(
            CpModel model, List<DishSolverDto> candidates, Map<Long, BoolVar> slotX, DishRole role, int requiredCount) {
        List<Literal> roleVars = filterVarsByRole(candidates, slotX, role);
        if (!roleVars.isEmpty()) {
            model.addEquality(LinearExpr.sum(roleVars.toArray(new Literal[0])), requiredCount);
        } else if (requiredCount > 0) {
            BoolVar impossible = model.newBoolVar("missing_role_" + role);
            model.addEquality(impossible, 1);
            model.addEquality(impossible, 0);
        }
    }

    private static BoolVar assume(CpModel model, Map<Integer, String> assumptions, String label) {
        BoolVar enabled = model.newBoolVar(label);
        assumptions.put(enabled.getIndex(), label);
        model.addAssumption(enabled);
        return enabled;
    }

    private static void rangePct(CpModel model, BoolVar enabled, LinearExprBuilder amount, LinearExprBuilder energy,
                                 int kcalPerUnit, String minimum, String maximum) {
        model.addGreaterOrEqual(LinearExpr.newBuilder().addTerm(amount.build(), 100L * kcalPerUnit)
                .addTerm(energy.build(), -MedicalReferencePolicy.rule(minimum)), 0).onlyEnforceIf(enabled);
        model.addLessOrEqual(LinearExpr.newBuilder().addTerm(amount.build(), 100L * kcalPerUnit)
                .addTerm(energy.build(), -MedicalReferencePolicy.rule(maximum)), 0).onlyEnforceIf(enabled);
    }

    private static long scaleToX20(BigDecimal val) {
        if (val == null) return 0L;
        return val.multiply(new BigDecimal("20.0")).setScale(0, RoundingMode.HALF_UP).longValue();
    }

    private static BigDecimal unscaleFromX20(long scaledX20) {
        return BigDecimal.valueOf(scaledX20).divide(new BigDecimal("20.0"), 2, RoundingMode.HALF_UP);
    }
}
