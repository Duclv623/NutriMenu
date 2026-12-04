package com.example.mealoptimizerservice.service;

import com.example.mealoptimizerservice.client.FoodCatalogIntegrationClient;
import com.example.mealoptimizerservice.dto.*;
import com.example.mealoptimizerservice.dto.request.PatientProfileMealRequest.ComputedClinicalTargetsDto;
import com.example.mealoptimizerservice.entity.*;
import com.example.mealoptimizerservice.entity.enums.*;
import com.example.mealoptimizerservice.exception.OptimizerBusinessException;
import com.example.mealoptimizerservice.exception.ResourceNotFoundException;
import com.example.mealoptimizerservice.dao.repository.*;
import com.example.mealoptimizerservice.solver.CpSatMealOptimizationEngine;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import com.example.mealoptimizerservice.dto.request.*;
import com.example.mealoptimizerservice.dto.response.*;

// --- FILE: MealOptimizerService.java ---
@Slf4j
@Service
@RequiredArgsConstructor
public class MealOptimizerService {

    private final SolverWeightProfileRepository profileRepo;
    private final MealSlotTemplateRepository templateRepo;
    private final MealPlanRepository mealPlanRepo;
    private final CuratedFallbackPlanRepository fallbackRepo;
    private final SolverAuditLogRepository auditLogRepo;
    private final FoodCatalogIntegrationClient catalogClient;
    private final CpSatMealOptimizationEngine cpSatEngine;
    private final DiabeticClinicalTargetCalculator clinicalCalculator;
    private final MealPlanArchiveService archiveService;

    @Qualifier("cpSatSolverBulkheadExecutor")
    private final ThreadPoolTaskExecutor solverExecutor;

    // -------------------------------------------------------------------------
    // ADMIN OPERATIONS
    // -------------------------------------------------------------------------
    @Transactional(readOnly = true)
    public List<SolverWeightProfile> getAllWeightProfiles() {
        return profileRepo.findAll();
    }

    @Transactional
    public SolverWeightProfile createWeightProfile(SolverWeightProfile req) {
        return profileRepo.save(req);
    }

    @Transactional
    public SolverWeightProfile updateWeightProfile(Long id, SolverWeightProfile req) {
        SolverWeightProfile existing = profileRepo.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy cấu hình trọng số ID: " + id));
        existing.setNameVi(req.getNameVi());
        existing.setWeightCarbDeviation(req.getWeightCarbDeviation());
        existing.setWeightGlycemicLoad(req.getWeightGlycemicLoad());
        existing.setWeightCalorieDeviation(req.getWeightCalorieDeviation());
        existing.setWeightProteinFatDeviation(req.getWeightProteinFatDeviation());
        existing.setWeightFiberBonus(req.getWeightFiberBonus());
        existing.setWeightPreferenceBonus(req.getWeightPreferenceBonus());
        existing.setMaxTimeSeconds(req.getMaxTimeSeconds());
        existing.setNumSearchWorkers(req.getNumSearchWorkers());
        return profileRepo.save(existing);
    }

    @Transactional
    public SolverWeightProfile activateDefaultProfile(Long id) {
        List<SolverWeightProfile> all = profileRepo.findAll();
        SolverWeightProfile activated = null;
        for (SolverWeightProfile p : all) {
            p.setIsDefault(Objects.equals(p.getId(), id));
            if (p.getIsDefault()) activated = p;
        }
        profileRepo.saveAll(all);
        if (activated == null) {
            throw new ResourceNotFoundException("Không tìm thấy cấu hình trọng số ID: " + id);
        }
        return activated;
    }

    @Transactional(readOnly = true)
    public List<MealSlotTemplate> getMealTemplates(String templateCode) {
        return templateRepo.findByTemplateCodeOrderByIdAsc(templateCode);
    }

    @Transactional
    public MealSlotTemplate updateMealTemplate(Long id, MealSlotTemplate req) {
        MealSlotTemplate tpl = templateRepo.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy mẫu bữa ăn ID: " + id));
        tpl.setCalorieRatioPct(req.getCalorieRatioPct());
        tpl.setMinNetCarbG(req.getMinNetCarbG());
        tpl.setMaxNetCarbG(req.getMaxNetCarbG());
        tpl.setMaxGl(req.getMaxGl());
        return templateRepo.save(tpl);
    }

    @Transactional(readOnly = true)
    public Page<SolverAuditLog> getAuditLogs(int page, int size) {
        return auditLogRepo.findAllByOrderByExecutedAtDesc(PageRequest.of(page, size));
    }

    @Transactional(readOnly = true)
    public SolverMetricsSummaryResponse getMetricsSummary() {
        List<SolverAuditLog> logs = auditLogRepo.findAll();
        long total = logs.size();
        long optimal = logs.stream().filter(l -> l.getSolverStatus() == SolverRunStatus.OPTIMAL).count();
        long feasible = logs.stream().filter(l -> l.getSolverStatus() == SolverRunStatus.FEASIBLE).count();
        long infeasible = logs.stream().filter(l -> l.getSolverStatus() == SolverRunStatus.INFEASIBLE).count();
        double avgMs = logs.stream().mapToLong(l -> l.getSolveTimeMs() != null ? l.getSolveTimeMs() : 0L).average().orElse(0.0);

        return SolverMetricsSummaryResponse.builder()
                .totalRuns(total)
                .optimalCount(optimal)
                .feasibleCount(feasible)
                .infeasibleCount(infeasible)
                .successRatePct(total > 0 ? ((optimal + feasible) * 100.0 / total) : 100.0)
                .avgSolveTimeMs(Math.round(avgMs * 10.0) / 10.0)
                .activeSolverThreads(solverExecutor.getActiveCount())
                .queuedSolverTasks(solverExecutor.getThreadPoolExecutor().getQueue().size())
                .build();
    }

    @Transactional
    public CuratedFallbackPlan createCuratedFallbackPlan(CuratedFallbackPlan plan) {
        return fallbackRepo.save(plan);
    }

    @Transactional(readOnly = true)
    public List<CuratedFallbackPlan> getAllCuratedFallbackPlans() {
        return fallbackRepo.findAllByOrderByTargetCalorieLevelAsc();
    }

    @Transactional
    public MealPlanResponse executeDryRunSandbox(GenerateDailyMealRequest req) {
        return runOptimizationPipeline(null, req, false, "DRY_RUN");
    }

    @Transactional
    public BenchmarkComparisonResponse benchmarkTwoProfiles(BenchmarkComparisonRequest req) {
        SolverWeightProfile pA = profileRepo.findById(req.getProfileIdA())
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy Profile A: " + req.getProfileIdA()));
        SolverWeightProfile pB = profileRepo.findById(req.getProfileIdB())
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy Profile B: " + req.getProfileIdB()));

        req.getSampleRequest().setEnableRandomPerturbation(false);
        req.getSampleRequest().setWeightProfileId(pA.getId());
        MealPlanResponse resA = runOptimizationPipeline(null, req.getSampleRequest(), false, "BENCHMARK_A");

        req.getSampleRequest().setWeightProfileId(pB.getId());
        MealPlanResponse resB = runOptimizationPipeline(null, req.getSampleRequest(), false, "BENCHMARK_B");

        String conclusion = String.format(
                "Profile [%s] cho Tổng GL = %s (Lệch Carb: %sg, Thời gian: %dms) | Profile [%s] cho Tổng GL = %s (Lệch Carb: %sg, Thời gian: %dms).",
                pA.getNameVi(), resA.getActualTotalGl(),
                resA.getActualNetCarbG().subtract(resA.getTargetNetCarbG()).abs(), resA.getSolveTimeMs(),
                pB.getNameVi(), resB.getActualTotalGl(),
                resB.getActualNetCarbG().subtract(resB.getTargetNetCarbG()).abs(), resB.getSolveTimeMs()
        );

        return BenchmarkComparisonResponse.builder()
                .profileNameA(pA.getNameVi())
                .resultA(resA)
                .profileNameB(pB.getNameVi())
                .resultB(resB)
                .comparisonConclusionVi(conclusion)
                .build();
    }

    @Transactional(readOnly = true)
    public InfeasibilityDiagnosisResponse explainInfeasibility(GenerateDailyMealRequest req) {
        return explainInfeasibility(null, req);
    }

    @Transactional(readOnly = true)
    public InfeasibilityDiagnosisResponse explainInfeasibility(Long userId, GenerateDailyMealRequest req) {
        GeneralReferencePolicy.normalize(req);
        boolean reference = req.getPlanningMode() == PlanningMode.MEDICAL;
        if (reference) req.setTemplateCode(MedicalReferencePolicy.TEMPLATE);
        List<MealSlotTemplate> slots = getActiveTemplateOrThrow(req.getTemplateCode());
        List<DishSolverDto> candidates = catalogClient.fetchCandidatesForSolver(
                userId, req.getMaxGiAllowed(), req.getPatientContraindications(), req.getExcludedDishIds(), mealSlotsOf(slots), req.getPlanningMode());
        candidates = NewSourceCatalogPolicy.onlyNewSource(candidates);
        List<String> missing = NewSourceCatalogPolicy.coverageGaps(slots, candidates);
        if (!missing.isEmpty())
            return InfeasibilityDiagnosisResponse.builder()
                    .isFeasibleUnderStandardRules(false)
                    .detectedConflicts(missing.stream().map(gap -> "Thiếu " + gap + ".").toList())
                    .actionableRecommendations(List.of("Danh mục sau khi lọc chưa đủ nhóm món để tạo thực đơn."))
                    .build();
        boolean evaluateFiber = !GeneralReferencePolicy.isGeneral(req.getPlanningMode()) || candidates.stream().allMatch(d -> d.getFiberX10()!=null);
        boolean evaluateCholesterol = !GeneralReferencePolicy.isGeneral(req.getPlanningMode()) || candidates.stream().allMatch(d -> d.getCholesterolX10()!=null);
        SolverWeightProfile wp = getActiveWeightProfile(req.getWeightProfileId());

        List<String> conflicts = new ArrayList<>();
        List<String> recommendations = new ArrayList<>();

        CpSatMealOptimizationEngine.SolverInputContext baseCtx = CpSatMealOptimizationEngine.SolverInputContext.builder()
                .medicalReference(reference)
                .targetCaloriesKcal(req.getTargetCaloriesKcal())
                .targetNetCarbG(req.getTargetNetCarbG())
                .targetProteinG(req.getTargetProteinG())
                .targetFatG(req.getTargetFatG())
                .planningMode(req.getPlanningMode()).evaluateFiber(evaluateFiber).evaluateCholesterol(evaluateCholesterol)
                .maxDailyGl(req.getMaxDailyGl())
                .maxDailySodiumMg(req.getMaxDailySodiumMg())
                .maxDailyCholesterolMg(req.getMaxDailyCholesterolMg())
                .minDailyFiberG(req.getMinDailyFiberG())
                .activeSlots(slots)
                .candidates(candidates)
                .weightProfile(wp)
                .build();

        CpSatMealOptimizationEngine.SolverExecutionResult baseRes = cpSatEngine.solveOptimalMealPlan(baseCtx);
        if (baseRes.getStatus()==SolverRunStatus.UNKNOWN || baseRes.getStatus()==SolverRunStatus.MODEL_INVALID)
            throw new OptimizerBusinessException(HttpStatus.SERVICE_UNAVAILABLE,"Chưa hoàn tất đánh giá tính khả thi; không kết luận có nghiệm hoặc vô nghiệm.");
        if (baseRes.getStatus() == SolverRunStatus.OPTIMAL || baseRes.getStatus() == SolverRunStatus.FEASIBLE) {
            return InfeasibilityDiagnosisResponse.builder()
                    .isFeasibleUnderStandardRules(true)
                    .detectedConflicts(List.of("Mô hình hoàn toàn khả thi (FEASIBLE/OPTIMAL), không có xung đột ràng buộc cứng."))
                    .actionableRecommendations(List.of("Có thể tiến hành tạo thực đơn bình thường."))
                    .build();
        }

        if (reference) return InfeasibilityDiagnosisResponse.builder()
                .isFeasibleUnderStandardRules(false)
                .detectedConflicts(baseRes.getConflictingRules())
                .actionableRecommendations(List.of())
                .build();
        baseCtx.setEnforcePerMealCarbAndGlCeiling(false);
        CpSatMealOptimizationEngine.SolverExecutionResult relaxCarbRes = cpSatEngine.solveOptimalMealPlan(baseCtx);
        if (isUsable(relaxCarbRes)) {
            conflicts.add("Xung đột tại Ràng buộc [Meal Carb & GL Ceiling]: Khoảng [minNetCarbG, maxNetCarbG] hoặc trần maxGl của từng bữa quá hẹp so với định lượng các món hiện có.");
            recommendations.add("Danh mục hiện chưa có tổ hợp khẩu phần đáp ứng giới hạn carb và GL của từng bữa ở mục tiêu này.");
        }
        if (conflicts.isEmpty()) {
            conflicts.add("Không có thực đơn trong khoảng ±10% mục tiêu kcal đồng thời đáp ứng các ràng buộc hiện tại.");
            recommendations.add("Kiểm tra lại mục tiêu năng lượng và thử kiểm tra khả thi ở mục tiêu khác.");
        }

        return InfeasibilityDiagnosisResponse.builder()
                .isFeasibleUnderStandardRules(false)
                .detectedConflicts(conflicts)
                .actionableRecommendations(recommendations)
                .build();
    }

    // -------------------------------------------------------------------------
    // USER - PATIENT OPERATIONS
    // -------------------------------------------------------------------------
    @Transactional(readOnly = true)
    public Page<MealPlanResponse> getUserMealPlans(Long userId, int page, int size) {
        return mealPlanRepo.findByUserIdOrderByPlanDateDesc(userId, PageRequest.of(page, size))
                .map(mp -> MealPlanResponse.fromEntity(mp, null, null));
    }

    @Transactional(readOnly = true)
    public MealPlanResponse getMealPlanDetail(Long userId, Long planId) {
        MealPlan plan = getMealPlanOrThrow(userId, planId);
        return MealPlanResponse.fromEntity(plan, null, evaluateMedicalWarnings(plan));
    }

    @Transactional
    public void deleteMealPlan(Long userId, Long planId) {
        MealPlan plan = getMealPlanOrThrow(userId, planId);
        mealPlanRepo.delete(plan);
    }

    @Transactional
    public MealPlanResponse updateMealItemStatus(Long userId, Long planId, Long itemId, MealItemStatus status) {
        MealPlan plan = getMealPlanOrThrow(userId, planId);
        if (status == MealItemStatus.SKIPPED) MedicalReferencePolicy.requireSupportedEdit(plan);
        MealPlanItem target = plan.getItems().stream()
                .filter(i -> Objects.equals(i.getId(), itemId))
                .findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy món ăn trong thực đơn ID: " + itemId));
        target.setStatus(status);
        plan.setUpdatedAt(java.time.LocalDateTime.now());
        plan.recalculateTotalsFromItems();
        return MealPlanResponse.fromEntity(mealPlanRepo.saveAndFlush(plan), null, evaluateMedicalWarnings(plan));
    }

    @Transactional
    public MealPlanResponse toggleMealItemLock(Long userId, Long planId, Long itemId, boolean isLocked) {
        MealPlan plan = getMealPlanOrThrow(userId, planId);
        MealPlanItem target = plan.getItems().stream()
                .filter(i -> Objects.equals(i.getId(), itemId))
                .findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy món ăn trong thực đơn ID: " + itemId));
        if (isLocked && !NewSourceCatalogPolicy.isNewSource(target.getDishCode()))
            throw new OptimizerBusinessException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Không thể giữ món dùng dữ liệu cũ cho thực đơn mới.");
        target.setIsLocked(isLocked);
        plan.setUpdatedAt(java.time.LocalDateTime.now());
        return MealPlanResponse.fromEntity(mealPlanRepo.saveAndFlush(plan), null, null);
    }

    @Transactional
    public MealPlanResponse rateMealPlan(Long userId, Long planId, RateMealPlanRequest req) {
        MealPlan plan = getMealPlanOrThrow(userId, planId);
        plan.setUserRating(req.getRating());
        plan.setUserFeedback(req.getFeedback());
        return MealPlanResponse.fromEntity(mealPlanRepo.saveAndFlush(plan), null, null);
    }

    @Transactional(readOnly = true)
    public ShoppingListResponse generateSmartShoppingList(Long userId, LocalDate fromDate, LocalDate toDate) {
        List<MealPlan> plans = mealPlanRepo.findByUserIdAndPlanDateBetweenOrderByPlanDateAsc(userId, fromDate, toDate);
        Map<Long, ShoppingListResponse.ShoppingItemDto> aggregated = new LinkedHashMap<>();
        Map<Long, Optional<DishSolverDto>> dishesById = new HashMap<>();
        int totalMeals = 0;

        for (MealPlan plan : plans) {
            for (MealPlanItem item : plan.getItems()) {
                if (item.getStatus() == MealItemStatus.SKIPPED) continue;
                totalMeals++;
                if (!Boolean.TRUE.equals(item.getCatalogDish())) continue;
                Map<Long, DishSolverDto.RawIngredientNeedDto> recipe = dishesById
                        .computeIfAbsent(item.getDishId(), id -> catalogClient.findDishById(id, userId, false))
                        .map(DishSolverDto::getRawIngredientsPerServing)
                        .orElseGet(Map::of);
                for (DishSolverDto.RawIngredientNeedDto rawNeed : recipe.values()) {
                    BigDecimal neededG = rawNeed.getRawWeightG()
                            .multiply(item.getServingMultiplier())
                            .setScale(1, RoundingMode.HALF_UP);
                    aggregated.compute(rawNeed.getIngredientId(), (id, existing) -> {
                        if (existing == null) {
                            return ShoppingListResponse.ShoppingItemDto.builder()
                                    .ingredientId(id)
                                    .ingredientNameVi(rawNeed.getIngredientNameVi())
                                    .group(rawNeed.getGroup())
                                    .totalRawWeightG(neededG)
                                    .build();
                        }
                        existing.setTotalRawWeightG(existing.getTotalRawWeightG().add(neededG));
                        return existing;
                    });
                }
            }
        }

        return ShoppingListResponse.builder()
                .fromDate(fromDate)
                .toDate(toDate)
                .totalMealsIncluded(totalMeals)
                .items(new ArrayList<>(aggregated.values()))
                .build();
    }

    @Transactional
    public MealPlanResponse manualReplaceMealItem(Long userId, Long planId, Long itemId, ManualReplaceItemRequest req) {
        MealPlan plan = getMealPlanOrThrow(userId, planId);
        MedicalReferencePolicy.requireSupportedEdit(plan);
        NewSourceCatalogPolicy.requireNewSourcePlan(plan);
        if (GeneralReferencePolicy.isGeneral(plan.getPlanningMode())) throw new OptimizerBusinessException(HttpStatus.UNPROCESSABLE_ENTITY,
                "Thực đơn phổ thông cần dùng chức năng đổi món có kiểm tra; không dùng API tái cân bằng bệnh lý.");
        MealPlanItem item = plan.getItems().stream()
                .filter(i -> Objects.equals(i.getId(), itemId))
                .findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy mục thực đơn ID: " + itemId));

        DishSolverDto newDish = catalogClient.findDishById(req.getNewDishId(), userId, true)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy món ăn thay thế ID: " + req.getNewDishId()));

        if (!NewSourceCatalogPolicy.isNewSource(newDish.getCode()))
            throw new OptimizerBusinessException(HttpStatus.UNPROCESSABLE_ENTITY, "Món thay thế phải thuộc dữ liệu mới.");
        populateItemSnapshotFromSolverDto(item, newDish, req.getNewServingScaledX2());
        item.setStatus(MealItemStatus.MODIFIED);
        plan.recalculateTotalsFromItems();

        MealPlan saved = mealPlanRepo.saveAndFlush(plan);
        return MealPlanResponse.fromEntity(saved, null, evaluateMedicalWarnings(saved));
    }

    @Transactional(readOnly = true)
    public NutritionalAnalyticsResponse getNutritionalAnalytics(Long userId, int days) {
        LocalDate from = LocalDate.now().minusDays(days);
        List<MealPlan> plans = mealPlanRepo.findByUserIdAndPlanDateBetweenOrderByPlanDateAsc(userId, from, LocalDate.now().plusDays(1));
        if (plans.isEmpty()) {
            return NutritionalAnalyticsResponse.builder()
                    .analyzedDays(0).completedItemsCount(0)
                    .adherenceRatePct(BigDecimal.ZERO)
                    .avgDailyCaloriesKcal(BigDecimal.ZERO)
                    .avgDailyNetCarbG(BigDecimal.ZERO)
                    .avgDailyFiberG(BigDecimal.ZERO)
                    .avgDailyGl(BigDecimal.ZERO)
                    .build();
        }

        int totalItems = 0;
        int completedItems = 0;
        BigDecimal sumCal = BigDecimal.ZERO;
        BigDecimal sumCarb = BigDecimal.ZERO;
        BigDecimal sumFiber = BigDecimal.ZERO;
        BigDecimal sumGl = BigDecimal.ZERO;

        for (MealPlan p : plans) {
            sumCal = sumCal.add(p.getActualCaloriesKcal());
            sumCarb = sumCarb.add(p.getActualNetCarbG());
            sumFiber = sumFiber==null || p.getActualFiberG()==null ? null : sumFiber.add(p.getActualFiberG());
            sumGl = sumGl==null || p.getActualTotalGl()==null ? null : sumGl.add(p.getActualTotalGl());
            for (MealPlanItem item : p.getItems()) {
                totalItems++;
                if (item.getStatus() == MealItemStatus.COMPLETED) completedItems++;
            }
        }

        BigDecimal countBd = BigDecimal.valueOf(plans.size());
        BigDecimal adherence = totalItems > 0
                ? BigDecimal.valueOf(completedItems * 100.0 / totalItems).setScale(1, RoundingMode.HALF_UP)
                : BigDecimal.ZERO;

        return NutritionalAnalyticsResponse.builder()
                .analyzedDays(plans.size())
                .completedItemsCount(completedItems)
                .adherenceRatePct(adherence)
                .avgDailyCaloriesKcal(sumCal.divide(countBd, 1, RoundingMode.HALF_UP))
                .avgDailyNetCarbG(sumCarb.divide(countBd, 1, RoundingMode.HALF_UP))
                .avgDailyFiberG(sumFiber==null ? null : sumFiber.divide(countBd, 1, RoundingMode.HALF_UP))
                .avgDailyGl(sumGl==null ? null : sumGl.divide(countBd, 1, RoundingMode.HALF_UP))
                .build();
    }

    // Tính mục tiêu từ hồ sơ ĐTĐ típ 2 và tạo thực đơn.
    @Transactional
    public Map<String, Object> generateDailyFromPatientProfile(Long userId, PatientProfileMealRequest profileReq) {
        MedicalReferencePolicy.requireScreening(profileReq.isHasChronicKidneyDisease() ? Boolean.TRUE : profileReq.getMedicalRiskPresent());
        ComputedClinicalTargetsDto targets = clinicalCalculator.calculateTargets(profileReq);
        GenerateDailyMealRequest dailyReq = clinicalCalculator.toDailyMealRequest(profileReq, targets);
        dailyReq.setMedicalRiskPresent(profileReq.getMedicalRiskPresent());

        MealPlanResponse mealPlan = generateOptimalDailyMealPlan(userId, dailyReq);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("computedClinicalTargets", targets);
        response.put("optimalMealPlan", mealPlan);
        return response;
    }

    // --- [CORE CP-SAT] 1. SINH THỰC ĐƠN 1 NGÀY TỐI ƯU ---
    @Transactional
    public MealPlanResponse generateOptimalDailyMealPlan(Long userId, GenerateDailyMealRequest req) {
        return runOptimizationPipeline(userId, req, true, "DAILY_GEN");
    }

    MealPlanResponse generatePersonalDailyMealPlan(Long userId, GenerateDailyMealRequest req) {
        return runOptimizationPipeline(userId, req, true, "DAILY_GEN");
    }

    // --- [CORE CP-SAT] 2. ĐỔI 1 MÓN LẺ TỨC THÌ (PARTIAL RE-OPTIMIZATION) ---
    @Transactional
    public MealPlanResponse swapSingleDishInPlan(Long userId, Long planId, SwapSingleDishRequest req) {
        MealEditPolicy policy = req.getPolicy();
        MealPlan plan = getMealPlanForEdit(userId, planId, policy);
        if (policy != null) policy = policy.withRecordedFilters(plan);
        NewSourceCatalogPolicy.requireNewSourcePlan(plan);
        if (policy == null && GeneralReferencePolicy.isGeneral(plan.getPlanningMode())) throw new OptimizerBusinessException(HttpStatus.UNPROCESSABLE_ENTITY,
                "Thực đơn phổ thông cần dùng chức năng đổi món có kiểm tra; không dùng API tái cân bằng bệnh lý.");
        MealPlanItem droppedItem = plan.getItems().stream()
                .filter(i -> Objects.equals(i.getId(), req.getDroppedMealPlanItemId()))
                .findFirst()
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy món cần đổi ID: " + req.getDroppedMealPlanItemId()));

        Map<MealSlot, Set<Long>> lockedMap = new EnumMap<>(MealSlot.class);
        Map<MealSlot, Set<Long>> forbiddenMap = new EnumMap<>(MealSlot.class);
        Map<MealSlot, Map<Long, Integer>> fixedServings = new EnumMap<>(MealSlot.class);
        if (policy != null && (Boolean.TRUE.equals(droppedItem.getIsLocked())
                || droppedItem.getStatus() == MealItemStatus.COMPLETED
                || plan.getItems().stream().anyMatch(item -> item.getStatus() == MealItemStatus.SKIPPED))) {
            throw new OptimizerBusinessException(HttpStatus.CONFLICT,
                    "Có món đang giữ, đã ăn hoặc đã bỏ. Không thể tự động đổi thực đơn này.");
        }

        for (MealPlanItem item : plan.getItems()) {
            if (!Objects.equals(item.getId(), droppedItem.getId())) {
                lockedMap.computeIfAbsent(item.getMealSlot(), k -> new HashSet<>()).add(item.getDishId());
                if (policy != null) {
                    fixedServings.computeIfAbsent(item.getMealSlot(), k -> new HashMap<>())
                            .put(item.getDishId(), item.getServingScaledX2());
                }
            } else {
                Set<Long> forbidden = forbiddenMap.computeIfAbsent(item.getMealSlot(), k -> new HashSet<>());
                if (Boolean.TRUE.equals(item.getCatalogDish())) {
                    forbidden.add(item.getDishId());
                }
                if (req.getAdditionalExcludedDishIds() != null) {
                    forbidden.addAll(req.getAdditionalExcludedDishIds());
                }
            }
        }

        List<MealSlotTemplate> slots = getActiveTemplateOrThrow(plan.getTemplateCode());
        List<DishSolverDto> candidates = catalogClient.fetchCandidatesForSolver(
                userId, Objects.requireNonNullElse(plan.getMaxGiAllowed(), new BigDecimal("50.0")),
                policy == null ? plan.getContraindications() : policy.contraindications(),
                policy == null ? plan.getExcludedDishIds() : policy.excludedDishIds(), mealSlotsOf(slots), plan.getPlanningMode());
        candidates = MedicalReferencePolicy.forLegacyEdits(plan, candidates);
        for (MealPlanItem item : plan.getItems()) {
            if (Objects.equals(item.getId(), droppedItem.getId())) continue;
            DishSolverDto retained = candidates.stream().filter(dish ->
                    Objects.equals(dish.getDishId(), item.getDishId()) && dish.getValidMealSlots().contains(item.getMealSlot()))
                    .findFirst().orElse(null);
            if (!Boolean.TRUE.equals(item.getCatalogDish()) || retained == null) {
                throw new OptimizerBusinessException(HttpStatus.UNPROCESSABLE_ENTITY,
                        "Không thể giữ món " + item.getDishNameVi() + " vì món không còn trong danh sách ứng viên của bữa.");
            }
            if (policy != null) {
                requireUnchangedSnapshot(item, retained);
            }
        }
        if (policy != null) {
            Set<Long> retainedIds = lockedMap.values().stream().flatMap(Set::stream).collect(Collectors.toSet());
            candidates = candidates.stream().filter(dish -> retainedIds.contains(dish.getDishId())
                    || (dish.getRole() == droppedItem.getDishRole()
                    && dish.getValidMealSlots().contains(droppedItem.getMealSlot()))).toList();
            for (MealSlotTemplate slot : slots) {
                if (slot.getMealSlot() != droppedItem.getMealSlot()) {
                    Set<Long> retainedHere = lockedMap.getOrDefault(slot.getMealSlot(), Set.of());
                    forbiddenMap.put(slot.getMealSlot(), candidates.stream().map(DishSolverDto::getDishId)
                            .filter(id -> !retainedHere.contains(id)).collect(Collectors.toSet()));
                }
            }
        }
        candidates = NewSourceCatalogPolicy.onlyNewSource(candidates);
        NewSourceCatalogPolicy.requireCoverage(slots, candidates);
        SolverWeightProfile wp = getActiveWeightProfile(null);

        CpSatMealOptimizationEngine.SolverInputContext ctx = CpSatMealOptimizationEngine.SolverInputContext.builder()
                .planningMode(plan.getPlanningMode()).evaluateFiber(plan.isEvaluateFiber()).evaluateCholesterol(plan.isEvaluateCholesterol())
                .targetCaloriesKcal(plan.getTargetCaloriesKcal())
                .targetNetCarbG(plan.getTargetNetCarbG())
                .targetProteinG(plan.getTargetProteinG())
                .targetFatG(plan.getTargetFatG())
                .maxDailyGl(plan.getMaxDailyGl())
                .maxDailySodiumMg(plan.getMaxDailySodiumMg())
                .maxDailyCholesterolMg(plan.getMaxDailyCholesterolMg())
                .minDailyFiberG(plan.getMinDailyFiberG())
                .activeSlots(slots)
                .candidates(candidates)
                .weightProfile(wp)
                .enableRandomPerturbation(true)
                .lockedDishIdsBySlot(lockedMap)
                .fixedServingsBySlot(fixedServings)
                .forbiddenDishIdsBySlot(forbiddenMap)
                .build();

        CpSatMealOptimizationEngine.SolverExecutionResult result = executeInsideBulkhead(ctx);
        if (result.getStatus() != SolverRunStatus.OPTIMAL && result.getStatus() != SolverRunStatus.FEASIBLE) {
            throw new OptimizerBusinessException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Không tìm được món thay thế khả thi thỏa mãn trần đường huyết của bữa " + droppedItem.getMealSlot());
        }

        if (policy != null) {
            List<CpSatMealOptimizationEngine.SelectedDishSolution> replacements = result.getSelectedDishes().stream()
                    .filter(selection -> !lockedMap.getOrDefault(selection.getMealSlot(), Set.of())
                            .contains(selection.getDish().getDishId())).toList();
            if (replacements.size() != 1 || replacements.getFirst().getMealSlot() != droppedItem.getMealSlot()) {
                throw new OptimizerBusinessException(HttpStatus.UNPROCESSABLE_ENTITY, "Không tìm được đúng một món thay thế.");
            }
            var replacement = replacements.getFirst();
            CheckedMealChangeService.writeItem(droppedItem, replacement.getDish(), replacement.getServingScaledX2());
            droppedItem.setStatus(MealItemStatus.MODIFIED);
        } else {
            replaceAllAfterSwap(plan, result);
        }
        plan.setSolverStatus(result.getStatus());
        plan.setSolveTimeMs(result.getBreakdown().getSolveTimeMs());
        plan.setUpdatedAt(java.time.LocalDateTime.now());
        plan.recalculateTotalsFromItems();

        recordAuditLog(userId, "SWAP_DISH", result);
        MealPlan saved = mealPlanRepo.saveAndFlush(plan);
        return MealPlanResponse.fromEntity(saved, result.getBreakdown(), evaluateMedicalWarnings(saved));
    }

    private void replaceAllAfterSwap(MealPlan plan, CpSatMealOptimizationEngine.SolverExecutionResult result) {
        Map<Long, Boolean> previousLocks = new HashMap<>();
        plan.getItems().stream()
                .filter(item -> Boolean.TRUE.equals(item.getCatalogDish()))
                .forEach(item -> previousLocks.put(item.getDishId(), item.getIsLocked()));
        plan.getItems().clear();

        for (CpSatMealOptimizationEngine.SelectedDishSolution sel : result.getSelectedDishes()) {
            MealPlanItem newItem = new MealPlanItem();
            newItem.setMealPlan(plan);
            newItem.setMealSlot(sel.getMealSlot());
            newItem.setIsLocked(previousLocks.getOrDefault(sel.getDish().getDishId(), false));
            populateItemSnapshotFromSolverDto(newItem, sel.getDish(), sel.getServingScaledX2());
            plan.getItems().add(newItem);
        }

    }

    // --- [CORE CP-SAT] 3. TÁI CÂN BẰNG CÁC BỮA CÒN LẠI TRONG NGÀY ---
    @Transactional
    public MealPlanResponse rebalanceRemainingMeals(Long userId, Long planId, RebalanceRemainingMealsRequest req) {
        MealEditPolicy policy = req.getPolicy();
        MealPlan plan = getMealPlanForEdit(userId, planId, policy);
        if (policy != null) policy = policy.withRecordedFilters(plan);
        NewSourceCatalogPolicy.requireNewSourcePlan(plan);
        if (policy == null && GeneralReferencePolicy.isGeneral(plan.getPlanningMode())) throw new OptimizerBusinessException(HttpStatus.UNPROCESSABLE_ENTITY,
                "Thực đơn phổ thông cần dùng chức năng đổi món có kiểm tra; không dùng API tái cân bằng bệnh lý.");

        BigDecimal remainingCarb = plan.getTargetNetCarbG().subtract(req.getConsumedNetCarbG()).max(BigDecimal.ZERO);
        BigDecimal remainingProt = plan.getTargetProteinG().subtract(req.getConsumedProteinG()).max(BigDecimal.ZERO);
        BigDecimal remainingFat = plan.getTargetFatG().subtract(req.getConsumedFatG()).max(BigDecimal.ZERO);

        List<MealSlotTemplate> templates = getActiveTemplateOrThrow(plan.getTemplateCode());
        Set<MealSlot> eatenSlots = req.getAlreadyEatenSlots();
        if (policy != null && (!mealSlotsOf(templates).containsAll(eatenSlots)
                || plan.getItems().stream().anyMatch(item -> !eatenSlots.contains(item.getMealSlot())
                && (Boolean.TRUE.equals(item.getIsLocked()) || item.getStatus() == MealItemStatus.COMPLETED)))) {
            throw new OptimizerBusinessException(HttpStatus.CONFLICT,
                    "Chọn đủ các bữa đã ăn và bỏ giữ món ở những bữa cần cân bằng lại.");
        }
        List<MealSlotTemplate> remainingSlots = templates.stream()
                .filter(s -> !req.getAlreadyEatenSlots().contains(s.getMealSlot()))
                .toList();

        if (remainingSlots.isEmpty()) {
            throw new OptimizerBusinessException(HttpStatus.BAD_REQUEST, "Tất cả các bữa trong ngày đều đã được ăn!");
        }

        List<MealPlanItem> eatenItems = plan.getItems().stream().filter(item ->
                eatenSlots.contains(item.getMealSlot()) && item.getStatus() != MealItemStatus.SKIPPED).toList();
        boolean recordedFilters = policy != null || Boolean.TRUE.equals(plan.getChangePolicyRecorded());
        Set<Long> exclusions = new HashSet<>(policy == null ? plan.getExcludedDishIds() : policy.excludedDishIds());
        if (recordedFilters) {
            eatenItems.forEach(item -> exclusions.add(item.getDishId()));
        }
        List<DishSolverDto> candidates = catalogClient.fetchCandidatesForSolver(
                userId, Objects.requireNonNullElse(plan.getMaxGiAllowed(), new BigDecimal("50.0")),
                policy == null ? plan.getContraindications() : policy.contraindications(), exclusions, mealSlotsOf(remainingSlots), plan.getPlanningMode());
        candidates = MedicalReferencePolicy.forLegacyEdits(plan, candidates);
        if (GeneralReferencePolicy.isGeneral(plan.getPlanningMode())) {
            BigDecimal ratio = remainingSlots.stream().map(MealSlotTemplate::getCalorieRatioPct).reduce(BigDecimal.ZERO, BigDecimal::add);
            remainingSlots = remainingSlots.stream().map(slot -> MealSlotTemplate.builder()
                    .templateCode(slot.getTemplateCode()).mealSlot(slot.getMealSlot())
                    .calorieRatioPct(slot.getCalorieRatioPct().multiply(new BigDecimal("100")).divide(ratio, 8, RoundingMode.HALF_UP))
                    .minNetCarbG(slot.getMinNetCarbG()).maxNetCarbG(slot.getMaxNetCarbG()).maxGl(slot.getMaxGl())
                    .allowCompositeDish(slot.getAllowCompositeDish()).reqMainStarch(slot.getReqMainStarch())
                    .reqProteinDish(slot.getReqProteinDish()).reqVeggieDish(slot.getReqVeggieDish())
                    .reqSoup(slot.getReqSoup()).reqSnack(slot.getReqSnack()).build()).toList();
        }
        candidates = NewSourceCatalogPolicy.onlyNewSource(candidates);
        NewSourceCatalogPolicy.requireCoverage(remainingSlots, candidates);
        SolverWeightProfile wp = getActiveWeightProfile(null);

        CpSatMealOptimizationEngine.SolverInputContext ctx = CpSatMealOptimizationEngine.SolverInputContext.builder()
                .planningMode(plan.getPlanningMode()).evaluateFiber(plan.isEvaluateFiber()).evaluateCholesterol(plan.isEvaluateCholesterol())
                .targetCaloriesKcal(plan.getTargetCaloriesKcal())
                .consumedCaloriesKcal(req.getConsumedCaloriesKcal())
                .targetNetCarbG(remainingCarb)
                .targetProteinG(remainingProt)
                .targetFatG(remainingFat)
                .activeSlots(remainingSlots)
                .candidates(candidates)
                .weightProfile(wp)
                .enableRandomPerturbation(false)
                .build();
        ctx.setMaxDailySodiumMg(remainingBudget(PlanningMode.effectiveDailySodiumMg(
                plan.getPlanningMode(), plan.getMaxDailySodiumMg()), eatenItems, MealPlanItem::getSnapshotSodiumMg));
        if (recordedFilters) {
            ctx.setMaxDailyGl(remainingBudget(plan.getMaxDailyGl(), eatenItems, MealPlanItem::getSnapshotGl));
            ctx.setMaxDailyCholesterolMg(remainingBudget(plan.getMaxDailyCholesterolMg(), eatenItems, MealPlanItem::getSnapshotCholesterolMg));
            if (plan.getMinDailyFiberG() != null)
                ctx.setMinDailyFiberG(remainingBudget(plan.getMinDailyFiberG(), eatenItems, MealPlanItem::getSnapshotFiberG).max(BigDecimal.ZERO));
        }

        CpSatMealOptimizationEngine.SolverExecutionResult result = executeInsideBulkhead(ctx);
        if (result.getStatus() != SolverRunStatus.OPTIMAL && result.getStatus() != SolverRunStatus.FEASIBLE) {
            throw new OptimizerBusinessException(HttpStatus.UNPROCESSABLE_ENTITY,
                    "Không thể tái cân bằng với ngân sách dinh dưỡng còn lại.");
        }

        plan.getItems().removeIf(i -> !req.getAlreadyEatenSlots().contains(i.getMealSlot()));
        for (CpSatMealOptimizationEngine.SelectedDishSolution sel : result.getSelectedDishes()) {
            MealPlanItem newItem = new MealPlanItem();
            newItem.setMealPlan(plan);
            newItem.setMealSlot(sel.getMealSlot());
            populateItemSnapshotFromSolverDto(newItem, sel.getDish(), sel.getServingScaledX2());
            plan.getItems().add(newItem);
        }

        plan.setSolverStatus(result.getStatus());
        plan.setSolveTimeMs(result.getBreakdown().getSolveTimeMs());
        plan.recalculateTotalsFromItems();
        plan.setUpdatedAt(java.time.LocalDateTime.now());
        recordAuditLog(userId, "REBALANCE_REMAINING", result);
        MealPlan saved = mealPlanRepo.saveAndFlush(plan);
        return MealPlanResponse.fromEntity(saved, result.getBreakdown(), evaluateMedicalWarnings(saved));
    }

    // --- [CORE CP-SAT] 4. SINH THỰC ĐƠN 7 NGÀY LIÊN TIẾP CHỐNG LẶP MÓN (SLIDING WINDOW) ---
    @Transactional
    public List<MealPlanResponse> generateWeeklyMealPlans(Long userId, GenerateWeeklyMealRequest req) {
        return generateWeeklyMealPlans(userId, req, req.getDailyTargetTemplate().getPlanningMode() != PlanningMode.MEDICAL);
    }

    List<MealPlanResponse> generateWeeklyMealPlans(Long userId, GenerateWeeklyMealRequest req, boolean avoidRecentDishes) {
        List<MealPlanResponse> weeklyResults = new ArrayList<>();
        Deque<Set<Long>> slidingWindow2Days = new ArrayDeque<>();
        List<Set<Long>> previousMenus = new ArrayList<>();

        for (int dayOffset = 0; dayOffset < 7; dayOffset++) {
            LocalDate currentDate = req.getStartDate().plusDays(dayOffset);

            GenerateDailyMealRequest dayReq = GenerateDailyMealRequest.builder()
                    .medicalRiskPresent(req.getDailyTargetTemplate().getMedicalRiskPresent())
                    .planningMode(req.getDailyTargetTemplate().getPlanningMode())
                    .planDate(currentDate)
                    .sourceProfileVersion(req.getDailyTargetTemplate().getSourceProfileVersion())
                    .targetCaloriesKcal(req.getDailyTargetTemplate().getTargetCaloriesKcal())
                    .targetNetCarbG(req.getDailyTargetTemplate().getTargetNetCarbG())
                    .targetProteinG(req.getDailyTargetTemplate().getTargetProteinG())
                    .targetFatG(req.getDailyTargetTemplate().getTargetFatG())
                    .maxGiAllowed(req.getDailyTargetTemplate().getMaxGiAllowed())
                    .maxDailyGl(req.getDailyTargetTemplate().getMaxDailyGl())
                    .maxDailySodiumMg(req.getDailyTargetTemplate().getMaxDailySodiumMg())
                    .maxDailyCholesterolMg(req.getDailyTargetTemplate().getMaxDailyCholesterolMg())
                    .minDailyFiberG(req.getDailyTargetTemplate().getMinDailyFiberG())
                    .patientContraindications(req.getDailyTargetTemplate().getPatientContraindications())
                    .excludedDishIds(req.getDailyTargetTemplate().getExcludedDishIds())
                    .templateCode(req.getDailyTargetTemplate().getTemplateCode())
                    .weightProfileId(req.getDailyTargetTemplate().getWeightProfileId())
                    .enableRandomPerturbation(true)
                    .build();

            Set<Long> excludedFromWindow = new HashSet<>();
            if (avoidRecentDishes) slidingWindow2Days.forEach(excludedFromWindow::addAll);

            boolean preferVariety = !avoidRecentDishes && dayReq.getPlanningMode() == PlanningMode.MEDICAL;
            MealPlanResponse dayPlan = runOptimizationPipelineWithExtraExclusions(
                    userId, dayReq, excludedFromWindow, true, "WEEKLY_DAY_" + (dayOffset + 1),
                    preferVariety ? previousMenus : List.of());
            weeklyResults.add(dayPlan);
            if (preferVariety) {
                Set<Long> menu = dayPlan.getMealsBySlot().values().stream().flatMap(List::stream)
                        .map(MealPlanItemResponse::getDishId).collect(Collectors.toUnmodifiableSet());
                if (previousMenus.contains(menu)) {
                    dayPlan.getMedicalWarnings().add("Danh mục phù hợp còn ít. Ngày này lặp lại một bộ món đã chọn trong tuần.");
                }
                previousMenus.add(menu);
            }

            if (avoidRecentDishes) {
                Set<Long> todaysMainDishes = new HashSet<>();
                dayPlan.getMealsBySlot().values().forEach(list -> list.forEach(item -> {
                    if (item.getDishRole() == DishRole.PROTEIN_DISH
                            || item.getDishRole() == DishRole.COMPOSITE_DISH
                            || item.getDishRole() == DishRole.SOUP) {
                        todaysMainDishes.add(item.getDishId());
                    }
                }));
                slidingWindow2Days.addLast(todaysMainDishes);
                if (slidingWindow2Days.size() > 2) {
                    slidingWindow2Days.removeFirst();
                }
            }
        }
        return weeklyResults;
    }

    // -------------------------------------------------------------------------
    // INTERNAL OPERATIONS
    // -------------------------------------------------------------------------
    @Transactional(readOnly = true)
    public Set<Long> getRecentEatenDishIds(Long userId, int days) {
        LocalDate today = LocalDate.now();
        return mealPlanRepo.findRecentDishIdsByUserId(userId, today.minusDays(days), today.plusDays(1));
    }

    // -------------------------------------------------------------------------
    // PRIVATE HELPERS & BULKHEAD EXECUTION
    // -------------------------------------------------------------------------
    private Set<MealSlot> mealSlotsOf(List<MealSlotTemplate> templates) {
        return templates.stream().map(MealSlotTemplate::getMealSlot).collect(Collectors.toSet());
    }

    private MealPlanResponse runOptimizationPipeline(
            Long userId, GenerateDailyMealRequest req, boolean persistToDb, String operationType) {
        return runOptimizationPipelineWithExtraExclusions(userId, req, Set.of(), persistToDb, operationType);
    }

    private MealPlanResponse runOptimizationPipelineWithExtraExclusions(
            Long userId, GenerateDailyMealRequest req, Set<Long> excludedDishIds, boolean persistToDb, String operationType) {
        return runOptimizationPipelineWithExtraExclusions(userId, req, excludedDishIds, persistToDb, operationType, List.of());
    }

    private MealPlanResponse runOptimizationPipelineWithExtraExclusions(
            Long userId, GenerateDailyMealRequest req, Set<Long> excludedDishIds, boolean persistToDb, String operationType,
            List<Set<Long>> previousMenus) {

        GeneralReferencePolicy.normalize(req);
        if (req.getPlanningMode() == PlanningMode.MEDICAL) {
            if (persistToDb) MedicalReferencePolicy.requireScreening(req.getMedicalRiskPresent());
            req.setTemplateCode(MedicalReferencePolicy.TEMPLATE);
        }
        boolean replacing = req.getReplacePlanId() != null;
        if (replacing && (!persistToDb || req.getExpectedVersion() == null || !req.isReplacementConfirmed()))
            throw new OptimizerBusinessException(HttpStatus.BAD_REQUEST,"Tạo lại cần xác nhận thay thế và phiên bản thực đơn hiện tại.");
        if (!replacing && (req.getExpectedVersion() != null || req.isReplacementConfirmed()))
            throw new OptimizerBusinessException(HttpStatus.BAD_REQUEST,"Thiếu thực đơn cần tạo lại.");
        if (persistToDb && !replacing && mealPlanRepo.findByUserIdAndPlanDate(userId,req.getPlanDate()).isPresent())
            throw new OptimizerBusinessException(HttpStatus.CONFLICT,"Đã có thực đơn ngày này. Chọn Tạo lại và xác nhận thay thế để tiếp tục.");
        List<MealSlotTemplate> slots = getActiveTemplateOrThrow(req.getTemplateCode());
        // General reference menus may repeat across days; explicit exclusions remain mandatory.
        Set<Long> allExcludedDishIds = GeneralReferencePolicy.isGeneral(req.getPlanningMode())
                ? new HashSet<>() : new HashSet<>(excludedDishIds);
        if (req.getExcludedDishIds() != null) allExcludedDishIds.addAll(req.getExcludedDishIds());
        List<DishSolverDto> candidates = catalogClient.fetchCandidatesForSolver(
                userId, req.getMaxGiAllowed(), req.getPatientContraindications(), allExcludedDishIds, mealSlotsOf(slots),req.getPlanningMode());
        candidates = NewSourceCatalogPolicy.onlyNewSource(candidates);
        NewSourceCatalogPolicy.requireCoverage(slots, candidates);
        boolean evaluateFiber = !GeneralReferencePolicy.isGeneral(req.getPlanningMode()) || candidates.stream().allMatch(d -> d.getFiberX10()!=null);
        boolean evaluateCholesterol = !GeneralReferencePolicy.isGeneral(req.getPlanningMode()) || candidates.stream().allMatch(d -> d.getCholesterolX10()!=null);
        SolverWeightProfile wp = getActiveWeightProfile(req.getWeightProfileId());

        CpSatMealOptimizationEngine.SolverInputContext ctx = CpSatMealOptimizationEngine.SolverInputContext.builder()
                .medicalReference(MedicalReferencePolicy.TEMPLATE.equals(req.getTemplateCode()))
                .targetCaloriesKcal(req.getTargetCaloriesKcal())
                .targetNetCarbG(req.getTargetNetCarbG())
                .targetProteinG(req.getTargetProteinG())
                .targetFatG(req.getTargetFatG())
                .planningMode(req.getPlanningMode()).evaluateFiber(evaluateFiber).evaluateCholesterol(evaluateCholesterol)
                .maxDailyGl(req.getMaxDailyGl())
                .maxDailySodiumMg(req.getMaxDailySodiumMg())
                .maxDailyCholesterolMg(req.getMaxDailyCholesterolMg())
                .minDailyFiberG(req.getMinDailyFiberG())
                .activeSlots(slots)
                .candidates(candidates)
                .weightProfile(wp)
                .enableRandomPerturbation(req.isEnableRandomPerturbation())
                .build();

        CpSatMealOptimizationEngine.SolverExecutionResult result = solveWithWeeklyVariety(ctx, previousMenus);
        if (result.getStatus() != SolverRunStatus.OPTIMAL && result.getStatus() != SolverRunStatus.FEASIBLE)
            throw new OptimizerBusinessException(result.getStatus() == SolverRunStatus.INFEASIBLE
                    ? HttpStatus.UNPROCESSABLE_ENTITY : HttpStatus.SERVICE_UNAVAILABLE,
                    result.getStatus() == SolverRunStatus.INFEASIBLE
                            ? "Danh mục chưa có thực đơn đáp ứng các ràng buộc."
                                + (result.getConflictingRules().isEmpty() ? "" : " Nhóm ràng buộc xung đột: "
                                    + String.join(", ", result.getConflictingRules()) + ".")
                            : "Bộ giải chưa hoàn tất kiểm tra mục tiêu năng lượng và các giới hạn dinh dưỡng.");

        recordAuditLog(userId, operationType, result);
        MealPlan plan = MealPlan.builder()
                .planningMode(req.getPlanningMode()).evaluateFiber(evaluateFiber).evaluateCholesterol(evaluateCholesterol)
                .sourceProfileVersion(req.getSourceProfileVersion())
                .userId(userId != null ? userId : 0L)
                .planDate(req.getPlanDate())
                .targetCaloriesKcal(req.getTargetCaloriesKcal())
                .targetNetCarbG(req.getTargetNetCarbG())
                .targetProteinG(req.getTargetProteinG())
                .targetFatG(req.getTargetFatG())
                .solverStatus(result.getStatus())
                .maxGiAllowed(req.getMaxGiAllowed())
                .changePolicyRecorded(true)
                .templateCode(req.getTemplateCode())
                .maxDailyGl(req.getMaxDailyGl())
                .maxDailySodiumMg(req.getMaxDailySodiumMg())
                .maxDailyCholesterolMg(req.getMaxDailyCholesterolMg())
                .minDailyFiberG(req.getMinDailyFiberG())
                .excludedDishIds(new HashSet<>(req.getExcludedDishIds() == null ? Set.of() : req.getExcludedDishIds()))
                .contraindications(new HashSet<>(req.getPatientContraindications() == null ? Set.of() : req.getPatientContraindications()))
                .solveTimeMs(result.getBreakdown().getSolveTimeMs())
                .items(new ArrayList<>())
                .build();

        for (CpSatMealOptimizationEngine.SelectedDishSolution sel : result.getSelectedDishes()) {
            MealPlanItem item = new MealPlanItem();
            item.setMealPlan(plan);
            item.setMealSlot(sel.getMealSlot());
            populateItemSnapshotFromSolverDto(item, sel.getDish(), sel.getServingScaledX2());
            plan.getItems().add(item);
        }

        plan.recalculateTotalsFromItems();
        if (persistToDb) {
            if (replacing) {
                // No existing entity is loaded or changed until the solver has a usable result.
                MealPlan current=mealPlanRepo.findOwnedForUpdate(req.getReplacePlanId(),userId)
                        .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy thực đơn thuộc tài khoản để tạo lại."));
                if (!Objects.equals(current.getPlanDate(),req.getPlanDate()) || !Objects.equals(current.getVersion(),req.getExpectedVersion()))
                    throw new OptimizerBusinessException(HttpStatus.CONFLICT,"Thực đơn đã thay đổi hoặc không cùng ngày. Hãy tải lại trước khi tạo lại.");
                if (current.getItems().stream().anyMatch(i -> Boolean.TRUE.equals(i.getIsLocked()) || i.getStatus()==MealItemStatus.COMPLETED))
                    throw new OptimizerBusinessException(HttpStatus.CONFLICT,"Thực đơn có món đang giữ hoặc đã ăn. Hãy bỏ giữ hoặc bỏ ghi nhận đã ăn nếu đó là dữ liệu thử trước khi tạo lại.");
                archiveService.archive(current,req.getPreviousProfileVersion());
                replacePlanContents(current,plan);
                plan=current;
            } else if (mealPlanRepo.findByUserIdAndPlanDate(userId,req.getPlanDate()).isPresent()) {
                throw new OptimizerBusinessException(HttpStatus.CONFLICT,"Đã có thực đơn ngày này. Hãy tải lại và chọn Tạo lại.");
            }
            plan = mealPlanRepo.saveAndFlush(plan);
        }

        return MealPlanResponse.fromEntity(plan, result.getBreakdown(), evaluateMedicalWarnings(plan));
    }

    private CpSatMealOptimizationEngine.SolverExecutionResult solveWithWeeklyVariety(
            CpSatMealOptimizationEngine.SolverInputContext context, List<Set<Long>> previousMenus) {
        if (!previousMenus.isEmpty()) {
            context.setPreviousMenus(new LinkedHashSet<>(previousMenus));
            var solution = executeInsideBulkhead(context);
            if (isUsable(solution) || context.isMedicalReference()) return solution;
            if (context.getPreviousMenus().size() > 1) {
                context.setPreviousMenus(List.of(previousMenus.getLast()));
                solution = executeInsideBulkhead(context);
                if (isUsable(solution)) return solution;
            }
            context.setPreviousMenus(List.of());
        }
        return executeInsideBulkhead(context);
    }

    private boolean isUsable(CpSatMealOptimizationEngine.SolverExecutionResult solution) {
        return solution.getStatus() == SolverRunStatus.OPTIMAL || solution.getStatus() == SolverRunStatus.FEASIBLE;
    }

    private void replacePlanContents(MealPlan current, MealPlan replacement) {
        current.setSourceProfileVersion(replacement.getSourceProfileVersion());
        current.setEvaluateFiber(replacement.isEvaluateFiber()); current.setEvaluateCholesterol(replacement.isEvaluateCholesterol());
        current.setPlanningMode(replacement.getPlanningMode()); current.setTemplateCode(replacement.getTemplateCode());
        current.setTargetCaloriesKcal(replacement.getTargetCaloriesKcal()); current.setTargetNetCarbG(replacement.getTargetNetCarbG());
        current.setTargetProteinG(replacement.getTargetProteinG()); current.setTargetFatG(replacement.getTargetFatG());
        current.setMaxGiAllowed(replacement.getMaxGiAllowed()); current.setMaxDailyGl(replacement.getMaxDailyGl());
        current.setMaxDailySodiumMg(replacement.getMaxDailySodiumMg()); current.setMaxDailyCholesterolMg(replacement.getMaxDailyCholesterolMg());
        current.setExcludedDishIds(new HashSet<>(replacement.getExcludedDishIds()));
        current.setContraindications(new HashSet<>(replacement.getContraindications()));
        current.setMinDailyFiberG(replacement.getMinDailyFiberG()); current.setChangePolicyRecorded(true);
        current.setSolverStatus(replacement.getSolverStatus()); current.setSolveTimeMs(replacement.getSolveTimeMs());
        current.setUserRating(null); current.setUserFeedback(null); current.setUpdatedAt(java.time.LocalDateTime.now());
        current.getItems().clear();
        for (MealPlanItem item : replacement.getItems()) { item.setMealPlan(current); current.getItems().add(item); }
        current.recalculateTotalsFromItems();
    }

    @Transactional(readOnly=true)
    public List<MealPlanRevision> getMealPlanRevisions(Long userId, Long planId) {
        getMealPlanOrThrow(userId,planId);
        return archiveService.list(userId,planId);
    }

    private CpSatMealOptimizationEngine.SolverExecutionResult executeInsideBulkhead(
            CpSatMealOptimizationEngine.SolverInputContext ctx) {
        try {
            int timeoutSeconds = ctx.isMedicalReference()
                    ? MedicalReferencePolicy.rule("solverSeconds") + MedicalReferencePolicy.rule("diagnosisSeconds") + 2 : 5;
            return CompletableFuture.supplyAsync(() -> cpSatEngine.solveOptimalMealPlan(ctx), solverExecutor)
                    .get(timeoutSeconds, TimeUnit.SECONDS);
        } catch (RejectedExecutionException e) {
            log.warn("CP-SAT executor rejected the request", e);
            throw new OptimizerBusinessException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Bộ giải tối ưu thực đơn đang quá tải, vui lòng thử lại sau giây lát.");
        } catch (TimeoutException e) {
            log.warn("Timed out waiting for CP-SAT", e);
            throw new OptimizerBusinessException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Bộ giải chưa hoàn tất trong thời gian chờ. Vui lòng thử lại.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OptimizerBusinessException(HttpStatus.SERVICE_UNAVAILABLE,
                    "Yêu cầu tạo thực đơn bị gián đoạn. Vui lòng thử lại.");
        } catch (ExecutionException e) {
            log.error("CP-SAT failed to execute", e.getCause());
            throw new OptimizerBusinessException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "Bộ giải gặp lỗi kỹ thuật khi tạo thực đơn.");
        }
    }

    private void populateItemSnapshotFromSolverDto(MealPlanItem item, DishSolverDto dish, int servingScaledX2) {
        BigDecimal multiplier = BigDecimal.valueOf(servingScaledX2)
                .divide(new BigDecimal("2.0"), 2, RoundingMode.HALF_UP);

        item.setDishId(dish.getDishId());
        item.setCatalogDish(true);
        item.setDishCode(dish.getCode());
        item.setDishNameVi(dish.getNameVi());
        item.setDishRole(dish.getRole());
        item.setIngredientGroup(dish.getIngredientGroup());
        item.setServingScaledX2(servingScaledX2);
        item.setServingMultiplier(multiplier);
        item.setHouseholdUnitDisplay(multiplier.stripTrailingZeros().toPlainString() + " x (" + dish.getHouseholdUnitLabel() + ")");

        // Chuyển từ (Nutr_X10 * servingScaledX2) / 20 về giá trị thực Snapshot
        item.setSnapshotCaloriesKcal(unscaleX20(dish.getCaloriesX10() * servingScaledX2));
        item.setSnapshotNetCarbG(unscaleX20(dish.getNetCarbX10() * servingScaledX2));
        item.setSnapshotFiberG(dish.getFiberX10()==null ? null : unscaleX20(dish.getFiberX10() * servingScaledX2));
        item.setSnapshotProteinG(unscaleX20(dish.getProteinX10() * servingScaledX2));
        item.setSnapshotFatG(unscaleX20(dish.getFatX10() * servingScaledX2));
        item.setSnapshotGl(dish.getGlX10()==null ? null : unscaleX20(dish.getGlX10() * servingScaledX2));
        item.setSnapshotGlEstimated(dish.getEstimatedGlycemicLoad());
        item.setSnapshotSaturatedFatG(dish.getSaturatedFatX10()==null ? null : unscaleX20(dish.getSaturatedFatX10() * servingScaledX2));
        item.setSnapshotSodiumMg(dish.getSodiumX10()==null ? null : unscaleX20(dish.getSodiumX10() * servingScaledX2));
        item.setSnapshotCholesterolMg(dish.getCholesterolX10()==null ? null : unscaleX20(dish.getCholesterolX10() * servingScaledX2));
    }

    private static BigDecimal unscaleX20(long valX20) {
        return BigDecimal.valueOf(valX20).divide(new BigDecimal("20.0"), 2, RoundingMode.HALF_UP);
    }

    private List<String> evaluateMedicalWarnings(MealPlan plan) {
        if (GeneralReferencePolicy.isGeneral(plan.getPlanningMode())) return List.of(GeneralReferencePolicy.NOTICE);
        List<String> warnings = new ArrayList<>();
        Map<MealSlot, BigDecimal> glBySlot = new EnumMap<>(MealSlot.class);
        Set<MealSlot> unknownGl = EnumSet.noneOf(MealSlot.class);
        for (MealPlanItem item : plan.getItems()) {
            if (item.getStatus() == MealItemStatus.SKIPPED) continue;
            if (item.getSnapshotGl() == null) unknownGl.add(item.getMealSlot());
            else glBySlot.merge(item.getMealSlot(), item.getSnapshotGl(), BigDecimal::add);
        }
        if (!glBySlot.isEmpty()) {
            String template = plan.getTemplateCode() == null ? MealTemplatePolicy.STANDARD : plan.getTemplateCode();
            for (MealSlotTemplate slot : MealTemplatePolicy.slots(templateRepo, template)) {
                BigDecimal gl = glBySlot.get(slot.getMealSlot());
                if (gl != null && slot.getMaxGl() != null && gl.compareTo(slot.getMaxGl()) > 0)
                    warnings.add("Tải lượng đường huyết bữa [" + slot.getMealSlot() + "] vượt giới hạn GL " + slot.getMaxGl() + ".");
            }
        }
        BigDecimal dailyGlLimit = plan.getMaxDailyGl() == null ? new BigDecimal("80") : plan.getMaxDailyGl();
        if (!unknownGl.isEmpty() || plan.getActualTotalGl() == null) {
            warnings.add("Thiếu dữ liệu để đánh giá đầy đủ GL của thực đơn.");
        } else if (plan.getActualTotalGl().compareTo(dailyGlLimit) > 0) {
            warnings.add("Tổng GL cả ngày = " + plan.getActualTotalGl() + " (vượt giới hạn " + dailyGlLimit + ").");
        }
        BigDecimal dailySodiumLimit = PlanningMode.effectiveDailySodiumMg(plan.getPlanningMode(), plan.getMaxDailySodiumMg());
        if (plan.getActualSodiumMg() != null && plan.getActualSodiumMg().compareTo(dailySodiumLimit) > 0) {
            warnings.add("Tổng natri cả ngày = " + plan.getActualSodiumMg() + " mg (vượt giới hạn " + dailySodiumLimit + " mg).");
        }
        if (warnings.isEmpty() && !MedicalReferencePolicy.TEMPLATE.equals(plan.getTemplateCode())) {
            warnings.add(String.format(
                    "Tổng GL = %s/ngày | Natri = %smg | Cholesterol = %smg | Chất xơ = %sg.",
                    plan.getActualTotalGl(), plan.getActualSodiumMg(), plan.getActualCholesterolMg(), plan.getActualFiberG()
            ));
        }
        return warnings;
    }

    private void recordAuditLog(Long userId, String opType, CpSatMealOptimizationEngine.SolverExecutionResult res) {
        MathematicalBreakdownDto b = res.getBreakdown();
        BigDecimal calDev = (b.getCalOverKcal() != null && b.getCalUnderKcal() != null)
                ? b.getCalOverKcal().add(b.getCalUnderKcal()) : BigDecimal.ZERO;
        BigDecimal carbDev = (b.getCarbOverG() != null && b.getCarbUnderG() != null)
                ? b.getCarbOverG().add(b.getCarbUnderG()) : BigDecimal.ZERO;

        auditLogRepo.save(SolverAuditLog.builder()
                .userId(userId)
                .operationType(opType)
                .solverStatus(res.getStatus())
                .candidateCount(b.getTotalCandidatesEvaluated())
                .solveTimeMs(b.getSolveTimeMs())
                .objectiveValue(b.getObjectiveValue())
                .calDeviationKcal(calDev)
                .carbDeviationG(carbDev)
                .build());
    }

    private MealPlan getMealPlanOrThrow(Long userId, Long planId) {
        MealPlan plan = mealPlanRepo.findById(planId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy thực đơn ID: " + planId));
        if (userId != null && !Objects.equals(plan.getUserId(), userId)) {
            throw new OptimizerBusinessException(HttpStatus.FORBIDDEN, "Bạn không có quyền truy cập thực đơn này!");
        }
        return plan;
    }

    private MealPlan getMealPlanForEdit(Long userId, Long planId, MealEditPolicy policy) {
        if (policy == null) {
            MealPlan plan = getMealPlanOrThrow(userId, planId);
            MedicalReferencePolicy.requireSupportedEdit(plan);
            return plan;
        }
        MealPlan plan = mealPlanRepo.findOwnedForUpdate(planId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy thực đơn thuộc tài khoản."));
        if (!Boolean.TRUE.equals(plan.getChangePolicyRecorded())
                || !Objects.equals(plan.getVersion(), policy.expectedVersion())) {
            throw new OptimizerBusinessException(HttpStatus.CONFLICT, "Thực đơn đã đổi hoặc chưa lưu đủ quy tắc kiểm tra.");
        }
        MedicalReferencePolicy.requireSupportedEdit(plan);
        return plan;
    }

    private void requireUnchangedSnapshot(MealPlanItem item, DishSolverDto dish) {
        int serving = item.getServingScaledX2();
        if (serving < dish.getMinServingX2() || serving > dish.getMaxServingX2()
                || dish.getStepServingX2() < 1 || serving % dish.getStepServingX2() != 0) {
            throw new OptimizerBusinessException(HttpStatus.CONFLICT, "Khẩu phần đang lưu không khớp danh mục hiện tại.");
        }
        MealPlanItem latest = new MealPlanItem();
        CheckedMealChangeService.writeItem(latest, dish, serving);
        if (item.getDishRole() != dish.getRole() || !CheckedMealChangeService.sameNutrition(item, latest)) {
            throw new OptimizerBusinessException(HttpStatus.CONFLICT, "Dữ liệu món đang lưu không khớp danh mục hiện tại.");
        }
    }

    private BigDecimal remainingBudget(BigDecimal limit, List<MealPlanItem> eaten,
            java.util.function.Function<MealPlanItem, BigDecimal> amount) {
        return limit == null ? null : limit.subtract(eaten.stream().map(amount).filter(Objects::nonNull)
                .reduce(BigDecimal.ZERO, BigDecimal::add));
    }

    @Transactional(readOnly = true)
    public String medicalCoverage(long user, Set<MedicalTag> allergies, Set<Long> exclusions) {
        var template = GenerateDailyMealRequest.builder().build();
        var slots = getActiveTemplateOrThrow(MedicalReferencePolicy.TEMPLATE);
        var dishes = catalogClient.fetchCandidatesForSolver(user, template.getMaxGiAllowed(), allergies,
                exclusions, mealSlotsOf(slots), PlanningMode.MEDICAL);
        try {
            NewSourceCatalogPolicy.requireCoverage(slots, dishes);
            return "";
        } catch (OptimizerBusinessException e) {
            return e.getMessage();
        }
    }

    private List<MealSlotTemplate> getActiveTemplateOrThrow(String code) {
        String safeCode = (code == null || code.isBlank()) ? MealTemplatePolicy.STANDARD : code;
        List<MealSlotTemplate> list = MealTemplatePolicy.slots(templateRepo, safeCode);
        if (list.isEmpty()) {
            throw new ResourceNotFoundException("Không tìm thấy mẫu cấu trúc bữa ăn: " + safeCode);
        }
        return list;
    }

    private SolverWeightProfile getActiveWeightProfile(Long profileId) {
        if (profileId != null) {
            return profileRepo.findById(profileId)
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy cấu hình trọng số ID: " + profileId));
        }
        return profileRepo.findFirstByIsDefaultTrue()
                .orElseGet(() -> SolverWeightProfile.builder().code("DEFAULT").nameVi("Mặc định").build());
    }
}
