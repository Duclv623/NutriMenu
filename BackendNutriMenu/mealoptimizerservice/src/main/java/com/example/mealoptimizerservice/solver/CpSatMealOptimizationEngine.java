package com.example.mealoptimizerservice.solver;

import com.example.mealoptimizerservice.dto.DishSolverDto;
import com.example.mealoptimizerservice.dto.MathematicalBreakdownDto;
import com.example.mealoptimizerservice.entity.MealSlotTemplate;
import com.example.mealoptimizerservice.entity.SolverWeightProfile;
import com.example.mealoptimizerservice.entity.enums.*;
import com.google.ortools.sat.*;
import lombok.*;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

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

    @Data
    @Builder
    public static class SolverInputContext {
        @Builder.Default
        private PlanningMode planningMode = PlanningMode.MEDICAL;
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
    }

    public SolverExecutionResult solveOptimalMealPlan(SolverInputContext ctx) {
        SolverInputDataValidator.validate(ctx.getCandidates(),ctx.getPlanningMode());
        boolean fiberEvaluated = ctx.getPlanningMode()!=PlanningMode.GENERAL_REFERENCE || ctx.isEvaluateFiber();
        boolean cholesterolEvaluated = ctx.getPlanningMode()!=PlanningMode.GENERAL_REFERENCE || ctx.isEvaluateCholesterol();
        if (fiberEvaluated && ctx.getCandidates().stream().anyMatch(d -> d.getFiberX10()==null)) throw new IllegalArgumentException("Fiber constraint requires known values");
        if (cholesterolEvaluated && ctx.getCandidates().stream().anyMatch(d -> d.getCholesterolX10()==null)) throw new IllegalArgumentException("Cholesterol constraint requires known values");
        long startTime = System.currentTimeMillis();
        CpModel model = new CpModel();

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

                model.addLinearConstraint(mealCarbX20, minCarbX20, maxCarbX20);
                if (ctx.getPlanningMode() != PlanningMode.GENERAL_REFERENCE) model.addLessOrEqual(mealGlX20, maxGlX20);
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
            for (var selections : xVars.values()) {
                selections.forEach((id, selected) -> difference.addTerm(selected, previous.contains(id) ? -1 : 1));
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
        LinearExprBuilder totalPrefScore = LinearExpr.newBuilder();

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
                totalSodiumX20.addTerm(s, dish.getSodiumX10());
                if (dish.getCholesterolX10()!=null) totalCholesterolX20.addTerm(s, dish.getCholesterolX10());

                int perturbation = ctx.isEnableRandomPerturbation()
                        ? ThreadLocalRandom.current().nextInt(-18, 19) : 0;
                totalPrefScore.addTerm(x, Math.max(10, dish.getBasePreferenceScore() + perturbation));
            }
        }

        // 5. RÀNG BUỘC CỨNG TOÀN NGÀY: GL <= 80/day, NATRI < 2000mg/day (Bệnh lý), CHOLESTEROL < 200/300mg/day
        long maxDailyGlX20 = scaleToX20(ctx.getMaxDailyGl() != null ? ctx.getMaxDailyGl() : new BigDecimal("80.0"));
        if (ctx.getPlanningMode() != PlanningMode.GENERAL_REFERENCE) model.addLessOrEqual(totalGlX20, maxDailyGlX20);
        model.addLinearConstraint(totalCalX20, scaleToX20(remainingMin), scaleToX20(remainingMax));

        long maxDailySodiumX20 = scaleToX20(PlanningMode.effectiveDailySodiumMg(
                ctx.getPlanningMode(), ctx.getMaxDailySodiumMg()));
        model.addLessOrEqual(totalSodiumX20, maxDailySodiumX20);

        long maxDailyCholX20 = scaleToX20(ctx.getMaxDailyCholesterolMg() != null ? ctx.getMaxDailyCholesterolMg() : new BigDecimal("300.0"));
        if (cholesterolEvaluated) model.addLessOrEqual(totalCholesterolX20, maxDailyCholX20);

        // Đảm bảo Chất xơ đạt tối thiểu 20g/ngày (biến bù fiberUnder để phạt nếu thiếu)
        long minDailyFiberX20 = scaleToX20(ctx.getMinDailyFiberG() != null ? ctx.getMinDailyFiberG() : new BigDecimal("20.0"));
        IntVar fiberUnder = model.newIntVar(0, 5_000, "fiber_under");
        if (fiberEvaluated) model.addGreaterOrEqual(LinearExpr.newBuilder().add(totalFiberX20).add(fiberUnder), minDailyFiberX20);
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
        LinearExprBuilder objective = LinearExpr.newBuilder();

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

        model.minimize(objective);

        // 7. KÍCH HOẠT CP-SAT SOLVER
        CpSolver solver = new CpSolver();
        solver.getParameters().setMaxTimeInSeconds(wp.getMaxTimeSeconds());
        solver.getParameters().setNumSearchWorkers(wp.getNumSearchWorkers());

        CpSolverStatus status = solver.solve(model);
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
        log.info("CP-SAT ended with {} after {}ms for {} candidates",status,elapsedMs,candidates.size());
        return SolverExecutionResult.builder()
                .status(unsuccessful)
                .selectedDishes(Collections.emptyList())
                .breakdown(MathematicalBreakdownDto.builder()
                        .solverStatus(unsuccessful)
                        .solveTimeMs(elapsedMs)
                        .totalCandidatesEvaluated(candidates.size())
                        .totalDecisionVariables(totalDecisionVars)
                        .build())
                .build();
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

    private static long scaleToX20(BigDecimal val) {
        if (val == null) return 0L;
        return val.multiply(new BigDecimal("20.0")).setScale(0, RoundingMode.HALF_UP).longValue();
    }

    private static BigDecimal unscaleFromX20(long scaledX20) {
        return BigDecimal.valueOf(scaledX20).divide(new BigDecimal("20.0"), 2, RoundingMode.HALF_UP);
    }
}
