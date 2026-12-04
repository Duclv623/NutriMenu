package com.example.foodcatalogservice.service;

import com.example.foodcatalogservice.dto.DishSolverDto;
import com.example.foodcatalogservice.dto.RecipeIngredientBreakdownDto;
import com.example.foodcatalogservice.dto.request.*;
import com.example.foodcatalogservice.dto.response.*;
import com.example.foodcatalogservice.entity.*;
import com.example.foodcatalogservice.entity.enums.*;
import com.example.foodcatalogservice.exception.BusinessRuleException;
import com.example.foodcatalogservice.exception.ResourceNotFoundException;
import com.example.foodcatalogservice.dao.repository.*;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class FoodCatalogService {

    @Transactional(readOnly = true)
    public List<DishDetailResponse> getFoodLibrary(long userId) {
        return dishRepository.searchDishesForUser(CatalogSourcePolicy.dishIdentities(), userId, null, null, null, "", org.springframework.data.domain.Pageable.unpaged())
                .map(dish -> DishDetailResponse.fromEntity(dish, true)).getContent();
    }

    @Transactional(readOnly = true)
    public DishDetailResponse getVisibleDish(long userId, long id) {
        Dish dish = getDishOrThrow(id);
        if (dish.getCreatedByUserId() != null && !Objects.equals(dish.getCreatedByUserId(), userId)) {
            throw new ResourceNotFoundException("Không tìm thấy món ăn ID: " + id);
        }
        return DishDetailResponse.fromEntity(dish, true);
    }


    private final DishRepository dishRepository;
    private final IngredientRepository ingredientRepository;
    private final DishIngredientRepository dishIngredientRepository;
    private final YieldFactorRepository yieldFactorRepository;
    private final UserFoodPreferenceRepository preferenceRepository;
    private final NutritionCalculationEngine calculationEngine;

    // -------------------------------------------------------------------------
    // ADMIN OPERATIONS
    // -------------------------------------------------------------------------
    @Transactional
    public Ingredient createIngredient(UpsertIngredientRequest req) {
        if (ingredientRepository.findByVfcCode(req.getVfcCode()).isPresent()) {
            throw new BusinessRuleException(HttpStatus.CONFLICT, "Mã VFC đã tồn tại: " + req.getVfcCode());
        }
        Ingredient ing = new Ingredient();
        applyIngredientFields(ing, req);
        return ingredientRepository.save(ing);
    }

    @Transactional
    public Ingredient updateIngredientAndCascade(Long id, UpsertIngredientRequest req) {
        Ingredient ing = ingredientRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy nguyên liệu ID: " + id));
        applyIngredientFields(ing, req);
        Ingredient saved = ingredientRepository.save(ing);
        recalculateDishesContainingIngredient(id);
        return saved;
    }

    @Transactional(readOnly = true)
    public Page<Ingredient> searchIngredients(IngredientGroup group, GiLevel giLevel, String keyword, int page, int size) {
        String normalizedKw = VietnameseTextUtils.removeAccents(keyword);
        return ingredientRepository.searchIngredients(CatalogSourcePolicy.ingredientCodes(), group, giLevel, normalizedKw, PageRequest.of(page, size));
    }

    @Transactional
    public void deleteIngredientSafely(Long id) {
        if (dishIngredientRepository.existsByIngredientId(id)) {
            throw new BusinessRuleException(HttpStatus.CONFLICT,
                    "Không thể xóa nguyên liệu này vì đang nằm trong công thức của một hoặc nhiều món ăn!");
        }
        ingredientRepository.deleteById(id);
    }

    @Transactional
    public YieldRetentionFactor upsertYieldFactor(UpsertYieldFactorRequest req) {
        YieldRetentionFactor yrf = YieldRetentionFactor.builder()
                .ingredientId(req.getIngredientId())
                .ingredientGroup(req.getIngredientGroup())
                .cookingMethod(req.getCookingMethod())
                .yieldFactor(req.getYieldFactor())
                .oilAbsorptionPct(req.getOilAbsorptionPct())
                .build();
        return yieldFactorRepository.save(yrf);
    }

    @Transactional(readOnly = true)
    public List<YieldRetentionFactor> getAllYieldFactors() {
        return yieldFactorRepository.findAll();
    }

    @Transactional
    public DishDetailResponse updateDishStatus(Long dishId, boolean isActive) {
        Dish dish = getDishOrThrow(dishId);
        dish.setIsActive(isActive);
        return DishDetailResponse.fromEntity(dishRepository.save(dish), false);
    }

    @Transactional
    public DishDetailResponse updateDishPopularity(Long dishId, int popularityScore) {
        Dish dish = getDishOrThrow(dishId);
        dish.setPopularityScore(popularityScore);
        return DishDetailResponse.fromEntity(dishRepository.save(dish), false);
    }

    @Transactional
    public DishDetailResponse updateServingRules(Long dishId, UpdateServingRulesRequest req) {
        Dish dish = getDishOrThrow(dishId);
        if (req.getMinServingScaledX2() > req.getMaxServingScaledX2()) {
            throw new BusinessRuleException(HttpStatus.BAD_REQUEST, "minServingScaledX2 không được lớn hơn maxServingScaledX2");
        }
        if (dish.getDishRole() == DishRole.COMPOSITE_DISH && req.getStepServingScaledX2() == 1) {
            throw new BusinessRuleException(HttpStatus.BAD_REQUEST,
                    "Món ăn trọn gói (COMPOSITE_DISH như Phở, Bún) bắt buộc stepServingScaledX2 = 2 để tránh CP-SAT gợi ý 0.5 tô!");
        }
        dish.setMinServingScaledX2(req.getMinServingScaledX2());
        dish.setMaxServingScaledX2(req.getMaxServingScaledX2());
        dish.setStepServingScaledX2(req.getStepServingScaledX2());
        dish.setHouseholdUnitLabel(req.getHouseholdUnitLabel());
        return DishDetailResponse.fromEntity(dishRepository.save(dish), false);
    }

    @Transactional
    public DishDetailResponse overrideMedicalTags(Long dishId, OverrideMedicalTagsRequest req) {
        Dish dish = getDishOrThrow(dishId);
        dish.setMedicalTags(new HashSet<>(req.getMedicalTags()));
        dish.setLockManualTags(req.getLockManualTags());
        return DishDetailResponse.fromEntity(dishRepository.save(dish), false);
    }

    @Transactional
    public BulkImportReportResponse bulkImportIngredients(List<UpsertIngredientRequest> items) {
        int inserted = 0;
        int updated = 0;
        List<String> errors = new ArrayList<>();

        for (int i = 0; i < items.size(); i++) {
            UpsertIngredientRequest req = items.get(i);
            try {
                Optional<Ingredient> existing = ingredientRepository.findByVfcCode(req.getVfcCode());
                if (existing.isPresent()) {
                    Ingredient ing = existing.get();
                    applyIngredientFields(ing, req);
                    ingredientRepository.save(ing);
                    updated++;
                } else {
                    Ingredient ing = new Ingredient();
                    applyIngredientFields(ing, req);
                    ingredientRepository.save(ing);
                    inserted++;
                }
            } catch (Exception e) {
                errors.add("Dòng " + (i + 1) + " (" + req.getVfcCode() + "): " + e.getMessage());
            }
        }
        return BulkImportReportResponse.builder()
                .totalProcessed(items.size())
                .insertedCount(inserted)
                .updatedCount(updated)
                .errors(errors)
                .build();
    }

    @Transactional(readOnly = true)
    public SimulationResultResponse simulateRecipeNutrition(SimulateRecipeRequest req) {
        Dish tempDish = new Dish();
        tempDish.setCookingMethod(req.getCookingMethod());

        List<DishIngredient> tempItems = new ArrayList<>();
        BigDecimal totalRawG = BigDecimal.ZERO;

        for (RecipeItemRequest itemReq : req.getRecipeItems()) {
            Ingredient ing = ingredientRepository.findById(itemReq.getIngredientId())
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy nguyên liệu ID: " + itemReq.getIngredientId()));
            DishIngredient di = DishIngredient.builder()
                    .dish(tempDish)
                    .ingredient(ing)
                    .rawWeightG(itemReq.getRawWeightG())
                    .isMainIngredient(itemReq.isMainIngredient())
                    .build();
            tempItems.add(di);
            totalRawG = totalRawG.add(itemReq.getRawWeightG());
        }

        calculationEngine.computeNutritionAndMedicalTags(tempDish, tempItems);
        TrafficLightBadge badge = TrafficLightBadge.evaluate(tempDish.getEstimatedGi(), tempDish.getGlycemicLoad());

        List<String> recommendations = new ArrayList<>();
        if (tempDish.getMedicalTags().contains(MedicalTag.HIGH_GL)) {
            recommendations.add("Tải lượng đường huyết (GL = " + tempDish.getGlycemicLoad() + ") vượt ngưỡng 20. Hãy giảm 25% khối lượng tinh bột hoặc thêm rau xanh.");
        }
        if (tempDish.getMedicalTags().contains(MedicalTag.HIGH_SODIUM)) {
            recommendations.add("Lượng Natri (" + tempDish.getSodiumMg() + "mg) vượt ngưỡng 600mg/khẩu phần, rủi ro cho bệnh nhân kèm Tăng huyết áp.");
        }
        if (tempDish.getMedicalTags().contains(MedicalTag.HIGH_SATURATED_FAT)) {
            recommendations.add("Chất béo bão hòa hoặc Cholesterol cao. Khuyến nghị đổi sang phương pháp STEAMED (Hấp) hoặc BOILED (Luộc).");
        }
        if (recommendations.isEmpty()) {
            recommendations.add("Công thức đạt chuẩn an toàn y khoa cho bệnh nhân Đái tháo đường típ 2.");
        }

        return SimulationResultResponse.builder()
                .totalRawWeightG(totalRawG)
                .totalCookedWeightG(tempDish.getStandardServingCookedG())
                .caloriesKcal(tempDish.getCaloriesKcal())
                .totalCarbG(tempDish.getTotalCarbG())
                .fiberG(tempDish.getFiberG())
                .netCarbG(tempDish.getNetCarbG())
                .proteinG(tempDish.getProteinG())
                .fatG(tempDish.getFatG())
                .saturatedFatG(tempDish.getSaturatedFatG())
                .cholesterolMg(tempDish.getCholesterolMg())
                .sodiumMg(tempDish.getSodiumMg())
                .potassiumMg(tempDish.getPotassiumMg())
                .purineMg(tempDish.getPurineMg())
                .estimatedGi(tempDish.getEstimatedGi())
                .giLevel(tempDish.getGiLevel())
                .glycemicLoad(tempDish.getGlycemicLoad())
                .trafficLightBadge(badge)
                .triggeredMedicalTags(tempDish.getMedicalTags())
                .medicalRecommendations(recommendations)
                .build();
    }

    @Transactional
    public DishDetailResponse createDish(CreateDishRequest req, Long createdByUserId) {
        if (createdByUserId != null) throw new BusinessRuleException(HttpStatus.UNPROCESSABLE_ENTITY,
                "Danh mục hiện chỉ dùng dữ liệu NIN mới; dữ liệu nguyên liệu chưa đủ để tạo món tùy chỉnh.");
        Dish dish = new Dish();
        dish.setCreatedByUserId(createdByUserId);
        populateAndComputeDish(dish, req);
        return DishDetailResponse.fromEntity(dishRepository.save(dish), true);
    }

    @Transactional
    public DishDetailResponse updateDish(Long dishId, CreateDishRequest req) {
        Dish dish = getDishOrThrow(dishId);
        dish.getIngredients().clear();
        populateAndComputeDish(dish, req);
        return DishDetailResponse.fromEntity(dishRepository.save(dish), true);
    }

    @Transactional
    public CascadeRecalculationResponse recalculateDishesContainingIngredient(Long ingredientId) {
        Ingredient ing = ingredientRepository.findById(ingredientId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy nguyên liệu ID: " + ingredientId));

        List<Long> dishIds = dishIngredientRepository.findDishIdsByIngredientId(ingredientId);
        List<Dish> affectedDishes = dishRepository.findAllById(dishIds);
        List<String> updatedCodes = new ArrayList<>();

        for (Dish dish : affectedDishes) {
            calculationEngine.computeNutritionAndMedicalTags(dish, dish.getIngredients());
            dishRepository.save(dish);
            updatedCodes.add(dish.getCode());
        }
        return CascadeRecalculationResponse.builder()
                .ingredientId(ing.getId())
                .ingredientName(ing.getNameVi())
                .affectedDishesCount(updatedCodes.size())
                .updatedDishCodes(updatedCodes)
                .build();
    }

    @Transactional(readOnly = true)
    public SolverCoverageDiagnosticResponse analyzeSolverCoverage(SolverCoverageDiagnosticRequest req) {
        BigDecimal maxGi = req.getMaxGiAllowed() != null ? req.getMaxGiAllowed() : new BigDecimal("50.0");
        Set<MedicalTag> excludedTags = (req.getExcludedMedicalTags() == null)
                ? Set.of(MedicalTag.HIGH_GI) : req.getExcludedMedicalTags();
        boolean hasExIds = req.getExcludedRecentDishIds() != null && !req.getExcludedRecentDishIds().isEmpty();
        Set<Long> safeExIds = hasExIds ? req.getExcludedRecentDishIds() : Set.of(-1L);

        List<Dish> eligible = dishRepository.findCandidatesForSolver(
                CatalogSourcePolicy.dishIdentities(), null, maxGi, EnumSet.allOf(MealSlot.class), hasExIds, safeExIds, excludedTags, true
        ).stream().filter(CatalogSourcePolicy::isCurrentSource).filter(d -> CatalogNutritionQuality.eligibleFor(d, excludedTags)).toList();

        Map<MealSlot, Map<DishRole, Integer>> matrix = new EnumMap<>(MealSlot.class);
        for (MealSlot slot : MealSlot.values()) {
            Map<DishRole, Integer> roleCounts = new EnumMap<>(DishRole.class);
            for (DishRole role : DishRole.values()) roleCounts.put(role, 0);
            matrix.put(slot, roleCounts);
        }

        for (Dish d : eligible) {
            for (MealSlot slot : d.getMealSlots()) {
                matrix.get(slot).merge(d.getDishRole(), 1, Integer::sum);
            }
        }

        List<String> warnings = new ArrayList<>();
        for (MealSlot mainSlot : List.of(MealSlot.LUNCH, MealSlot.DINNER)) {
            for (DishRole requiredRole : List.of(DishRole.MAIN_STARCH, DishRole.PROTEIN_DISH, DishRole.VEGGIE_DISH, DishRole.SOUP)) {
                int count = matrix.get(mainSlot).getOrDefault(requiredRole, 0);
                if (count < 2) {
                    warnings.add(String.format(
                            "NGUY CƠ INFEASIBLE tại [%s - %s]: Chỉ còn %d món hợp lệ (Cần tối thiểu >= 2 món).",
                            mainSlot, requiredRole, count));
                }
            }
        }

        return SolverCoverageDiagnosticResponse.builder()
                .isSolverReady(warnings.isEmpty())
                .totalEligibleDishes(eligible.size())
                .slotRoleMatrix(matrix)
                .bottleneckWarnings(warnings)
                .build();
    }

    // -------------------------------------------------------------------------
    // USER - PATIENT OPERATIONS
    // -------------------------------------------------------------------------
    @Transactional(readOnly = true)
    public Page<DishDetailResponse> searchDishesForUser(
            Long userId, DishRole role, MealSlot slot, GiLevel giLevel, String keyword, int page, int size) {
        String normalizedKw = VietnameseTextUtils.removeAccents(keyword);
        return dishRepository.searchDishesForUser(CatalogSourcePolicy.dishIdentities(), userId, role, slot, giLevel, normalizedKw, PageRequest.of(page, size))
                .map(d -> DishDetailResponse.fromEntity(d, false));
    }

    @Transactional(readOnly = true)
    public DishDetailResponse getDishDetail(Long dishId) {
        return DishDetailResponse.fromEntity(getDishOrThrow(dishId), true);
    }

    @Transactional
    public void setUserDishPreference(Long userId, Long dishId, PreferenceType type) {
        Dish dish = getDishOrThrow(dishId);
        if (dish.getCreatedByUserId() != null && !Objects.equals(dish.getCreatedByUserId(), userId))
            throw new ResourceNotFoundException("Không tìm thấy món ăn");
        UserFoodPreference pref = preferenceRepository.findByUserIdAndDishId(userId, dishId)
                .orElse(UserFoodPreference.builder()
                        .userId(userId)
                        .dish(dish)
                        .preferenceType(type)
                        .build());
        pref.setPreferenceType(type);
        pref.setUpdatedAt(LocalDateTime.now());
        preferenceRepository.save(pref);
    }

    @Transactional(readOnly = true)
    public UserPreferenceResponse getUserPreferences(Long userId) {
        List<UserFoodPreference> prefs = preferenceRepository.findByUserId(userId);
        List<DishDetailResponse> favorites = prefs.stream()
                .filter(p -> CatalogSourcePolicy.isCurrentSource(p.getDish()))
                .filter(p -> p.getPreferenceType() == PreferenceType.FAVORITE)
                .map(p -> DishDetailResponse.fromEntity(p.getDish(), false))
                .toList();
        List<DishDetailResponse> dislikes = prefs.stream()
                .filter(p -> CatalogSourcePolicy.isCurrentSource(p.getDish()))
                .filter(p -> p.getPreferenceType() == PreferenceType.DISLIKE)
                .map(p -> DishDetailResponse.fromEntity(p.getDish(), false))
                .toList();
        return UserPreferenceResponse.builder()
                .userId(userId)
                .favoriteDishes(favorites)
                .dislikedDishes(dislikes)
                .build();
    }

    @Transactional
    public void removeFavorite(Long userId, Long dishId) {
        // Removing a favourite must not clear a separate dislike preference.
        preferenceRepository.findByUserIdAndDishId(userId, dishId)
                .filter(pref -> pref.getPreferenceType() == PreferenceType.FAVORITE)
                .ifPresent(preferenceRepository::delete);
    }

    @Transactional
    public void removeDislike(Long userId, Long dishId) {
        preferenceRepository.findByUserIdAndDishId(userId, dishId)
                .filter(pref -> pref.getPreferenceType() == PreferenceType.DISLIKE)
                .ifPresent(preferenceRepository::delete);
    }

    @Transactional(readOnly = true)
    public DynamicServingResponse calculateDynamicServing(Long dishId, BigDecimal multiplier) {
        Dish d = getDishOrThrow(dishId);
        BigDecimal maxMultiplier = new BigDecimal("4.0");
        if (d.getSourceRecordId()!=null && d.getMaxServingScaledX2() != null)
            maxMultiplier = maxMultiplier.max(BigDecimal.valueOf(d.getMaxServingScaledX2()).divide(new BigDecimal("2")));
        if (multiplier == null || multiplier.compareTo(new BigDecimal("0.25")) < 0 || multiplier.compareTo(maxMultiplier) > 0)
            throw new BusinessRuleException(HttpStatus.BAD_REQUEST,
                    "Hệ số khẩu phần phải nằm trong khoảng [0.25, " + maxMultiplier + "] theo định lượng nguồn.");

        if (!CatalogNutritionQuality.completeCoreNutrition(d)) throw new BusinessRuleException(HttpStatus.UNPROCESSABLE_ENTITY,"Thiếu dữ liệu dinh dưỡng cốt lõi để tính khẩu phần.");

        BigDecimal adjCookedG = multiplyKnown(d.getStandardServingCookedG(), multiplier);
        BigDecimal adjCal = d.getCaloriesKcal().multiply(multiplier).setScale(1, RoundingMode.HALF_UP);
        BigDecimal adjNetCarb = d.getNetCarbG().multiply(multiplier).setScale(1, RoundingMode.HALF_UP);
        BigDecimal adjFiber = multiplyKnown(d.getFiberG(),multiplier);
        BigDecimal adjProtein = d.getProteinG().multiply(multiplier).setScale(1, RoundingMode.HALF_UP);
        BigDecimal adjFat = d.getFatG().multiply(multiplier).setScale(1, RoundingMode.HALF_UP);
        BigDecimal adjSodium = d.getSodiumMg().multiply(multiplier).setScale(1, RoundingMode.HALF_UP);
        BigDecimal adjChol = multiplyKnown(d.getCholesterolMg(),multiplier);
        BigDecimal adjGl = multiplyKnown(d.getGlycemicLoad(),multiplier);

        TrafficLightBadge badge = TrafficLightBadge.evaluate(d.getEstimatedGi(), adjGl);
        boolean isGlExceeded = adjGl!=null && adjGl.compareTo(new BigDecimal("20.0")) >= 0;
        String warningMsg = CatalogNutritionQuality.giNotApplicable(d)
                ? "GI không áp dụng vì món không có carbohydrate khả dụng theo dữ liệu đã đối chiếu."
                : adjGl==null || d.getEstimatedGi()==null ? "Chưa đủ số liệu GI/GL để đánh giá đường huyết cho khẩu phần này." : isGlExceeded
                ? String.format("CẢNH BÁO: Nếu ăn %.1f khẩu phần này, tải lượng đường huyết (GL) tăng lên %s (>= 20), dễ gây tăng đường huyết sau ăn!", multiplier, adjGl)
                : "Lượng đường huyết của khẩu phần này nằm trong ngưỡng an toàn.";

        List<RecipeIngredientBreakdownDto> adjIngredients = d.getIngredients().stream()
                .map(di -> RecipeIngredientBreakdownDto.builder()
                        .ingredientId(di.getIngredient().getId())
                        .ingredientNameVi(di.getIngredient().getNameVi())
                        .sourceAmountText(di.getSourceAmountText())
                        .rawWeightG(multiplyKnown(di.getRawWeightG(), multiplier))
                        .appliedYieldFactor(di.getAppliedYieldFactor())
                        .cookedWeightG(multiplyKnown(di.getCookedWeightG(), multiplier))
                        .isMainIngredient(Boolean.TRUE.equals(di.getIsMainIngredient()))
                        .build()).toList();

        return DynamicServingResponse.builder()
                .dishId(d.getId())
                .dishNameVi(d.getNameVi())
                .multiplier(multiplier)
                .adjustedHouseholdLabel(multiplier.stripTrailingZeros().toPlainString() + " x (" + d.getHouseholdUnitLabel() + ")")
                .adjustedCookedWeightG(adjCookedG)
                .caloriesKcal(adjCal)
                .netCarbG(adjNetCarb)
                .fiberG(adjFiber)
                .proteinG(adjProtein)
                .fatG(adjFat)
                .sodiumMg(adjSodium)
                .cholesterolMg(adjChol)
                .estimatedGi(d.getEstimatedGi())
                .adjustedGlycemicLoad(adjGl)
                .adjustedBadge(badge)
                .isGlExceededWarning(isGlExceeded)
                .medicalWarningMessage(warningMsg)
                .adjustedIngredients(adjIngredients)
                .build();
    }

    @Transactional(readOnly = true)
    public SafetyCheckResponse checkPersonalizedSafety(Long dishId, SafetyCheckRequest req) {
        Dish d = getDishOrThrow(dishId);
        if (!CatalogNutritionQuality.eligibleFor(d, req.getPatientContraindications())) {
            return SafetyCheckResponse.builder().dishId(d.getId()).dishNameVi(d.getNameVi())
                    .isSafeForPatient(false).badge(null).conflictingTags(Set.of())
                    .detailedWarnings(List.of("Chưa đủ dữ liệu dinh dưỡng/khẩu phần hoặc dữ liệu bệnh nền để kết luận an toàn. Xem nguồn và chất lượng dữ liệu."))
                    .cookingAdjustmentTips(List.of()).build();
        }
        Set<MedicalTag> conflicts = new HashSet<>(d.getMedicalTags());
        if (req.getPatientContraindications() != null) {
            conflicts.retainAll(req.getPatientContraindications());
        } else {
            conflicts.clear();
        }

        List<String> warnings = new ArrayList<>();
        List<String> tips = new ArrayList<>();

        BigDecimal maxGl = req.getMaxAllowedGlPerMeal() != null ? req.getMaxAllowedGlPerMeal() : new BigDecimal("20.0");
        if (d.getGlycemicLoad().compareTo(maxGl) > 0) {
            warnings.add("Tải lượng đường huyết của món (" + d.getGlycemicLoad() + ") vượt quá giới hạn mỗi bữa của bạn (" + maxGl + ").");
            tips.add("Hãy giảm khẩu phần ăn xuống 0.5 khẩu phần và ăn kèm rau lá xanh luộc trước.");
        }
        if (conflicts.contains(MedicalTag.HIGH_SODIUM)) {
            warnings.add("Hàm lượng Natri cao (" + d.getSodiumMg() + "mg), không phù hợp với bệnh Tăng huyết áp.");
            tips.add("Giảm 50% lượng muối/nước mắm khi chế biến và hạn chế chan nước kho.");
        }
        if (conflicts.contains(MedicalTag.HIGH_SATURATED_FAT)) {
            warnings.add("Giàu chất béo bão hòa (" + d.getSaturatedFatG() + "g) hoặc Cholesterol (" + d.getCholesterolMg() + "mg), cần hạn chế với Rối loạn mỡ máu.");
            tips.add("Bỏ da/mỡ động vật và ưu tiên luộc hoặc hấp.");
        }

        boolean isSafe = conflicts.isEmpty() && warnings.isEmpty();
        return SafetyCheckResponse.builder()
                .dishId(d.getId())
                .dishNameVi(d.getNameVi())
                .isSafeForPatient(isSafe)
                .badge(TrafficLightBadge.evaluate(d.getEstimatedGi(), d.getGlycemicLoad()))
                .conflictingTags(conflicts)
                .detailedWarnings(warnings)
                .cookingAdjustmentTips(tips)
                .build();
    }

    @Transactional(readOnly = true)
    public List<DishDetailResponse> findAlternatives(Long dishId, MealSlot mealSlot) {
        Dish current = getDishOrThrow(dishId);
        CatalogNutritionQuality.requireCompleteSolverNutrition(current);
        BigDecimal minCarb = current.getNetCarbG().multiply(new BigDecimal("0.80")).subtract(new BigDecimal("5.0")).max(BigDecimal.ZERO);
        BigDecimal maxCarb = current.getNetCarbG().multiply(new BigDecimal("1.20")).add(new BigDecimal("5.0"));
        BigDecimal minCal = current.getCaloriesKcal().multiply(new BigDecimal("0.80"));
        BigDecimal maxCal = current.getCaloriesKcal().multiply(new BigDecimal("1.20"));

        return dishRepository.findSimilarAlternatives(
                        CatalogSourcePolicy.dishIdentities(), current.getId(), current.getDishRole(), mealSlot,
                        minCarb, maxCarb, minCal, maxCal, current.getGlycemicLoad())
                .stream()
                .filter(CatalogSourcePolicy::isCurrentSource)
                .filter(CatalogNutritionQuality::baseEligible)
                .limit(10)
                .map(d -> DishDetailResponse.fromEntity(d, false))
                .toList();
    }

    @Transactional(readOnly = true)
    public List<DishDetailResponse> memberAlternatives(long user, long id, MealSlot slot,
                                                        Set<MedicalTag> allergens, Set<String> exclusions) {
        Dish current = getDishOrThrow(id);
        if (current.getCaloriesKcal() == null || current.getNetCarbG() == null)
            throw new BusinessRuleException(HttpStatus.UNPROCESSABLE_ENTITY, "Món này thiếu số liệu năng lượng hoặc carbohydrate để tìm món tương đương.");
        var calorieMargin = current.getCaloriesKcal().multiply(new BigDecimal("0.20"));
        var carbMargin = current.getNetCarbG().multiply(new BigDecimal("0.20")).add(new BigDecimal("5"));
        var disliked = preferenceRepository.findByUserId(user).stream()
                .filter(p -> p.getPreferenceType() == PreferenceType.DISLIKE)
                .map(p -> p.getDish().getId()).collect(Collectors.toSet());
        var page = dishRepository.searchDishesForUser(CatalogSourcePolicy.dishIdentities(), user,
                current.getDishRole(), slot, null, "", org.springframework.data.domain.Pageable.unpaged());
        return page.stream().filter(d -> !d.getId().equals(id) && !disliked.contains(d.getId()))
                .filter(d -> CatalogNutritionQuality.eligibleFor(d, allergens, PlanningMode.GENERAL_REFERENCE)
                        && Collections.disjoint(d.getMedicalTags(), allergens))
                .filter(d -> d.getCaloriesKcal().subtract(current.getCaloriesKcal()).abs().compareTo(calorieMargin) <= 0
                        && d.getNetCarbG().subtract(current.getNetCarbG()).abs().compareTo(carbMargin) <= 0)
                .filter(d -> exclusions.isEmpty() || (CatalogNutritionQuality.ingredientEvidenceComplete(d.getNutritionQualityJson())
                        && exclusions.stream().noneMatch(term -> ProfileFoodFilters.containsRestriction(d.getNameVi(), term)
                                || d.getIngredients().stream().anyMatch(i -> ProfileFoodFilters.containsRestriction(i.getIngredient().getNameVi(), term)))))
                .sorted(Comparator.comparing((Dish d) -> d.getCaloriesKcal().subtract(current.getCaloriesKcal()).abs())
                        .thenComparing(Dish::getCode))
                .limit(10).map(d -> DishDetailResponse.fromEntity(d, false)).toList();
    }

    private static BigDecimal difference(BigDecimal first, BigDecimal second) {
        return first == null || second == null ? null : first.subtract(second);
    }

    @Transactional(readOnly = true)
    public DishComparisonResponse compareTwoDishes(Long dish1Id, Long dish2Id) {
        Dish d1 = getDishOrThrow(dish1Id);
        Dish d2 = getDishOrThrow(dish2Id);
        if (dish1Id.equals(dish2Id))
            throw new BusinessRuleException(HttpStatus.BAD_REQUEST, "Hãy chọn hai món khác nhau.");
        var glDiff = difference(d1.getGlycemicLoad(), d2.getGlycemicLoad());
        boolean comparable = glDiff != null && CatalogNutritionQuality.baseEligible(d1) && CatalogNutritionQuality.baseEligible(d2);
        Dish lower = comparable && glDiff.signum() != 0 ? (glDiff.signum() < 0 ? d1 : d2) : null;
        String summary = !comparable ? "So sánh theo khẩu phần ghi trong nguồn. Chưa đủ dữ liệu để xếp hạng theo tải lượng đường huyết."
                : lower == null ? "Hai khẩu phần có cùng tải lượng đường huyết."
                : lower.getNameVi() + " có tải lượng đường huyết thấp hơn theo khẩu phần ghi trong nguồn.";
        return DishComparisonResponse.builder()
                .dish1(DishDetailResponse.fromEntity(d1, false))
                .dish2(DishDetailResponse.fromEntity(d2, false))
                .netCarbDiffG(difference(d1.getNetCarbG(), d2.getNetCarbG()))
                .fiberDiffG(difference(d1.getFiberG(), d2.getFiberG()))
                .giDiff(d1.getEstimatedGi() == null || d2.getEstimatedGi() == null
                        ? null : d1.getEstimatedGi().subtract(d2.getEstimatedGi()))
                .glDiff(glDiff)
                .recommendedDishIdForDiabetic(lower == null ? null : lower.getId())
                .comparisonSummaryVi(summary)
                .build();
    }

    // -------------------------------------------------------------------------
    // INTERNAL CP-SAT SOLVER OPERATIONS
    // -------------------------------------------------------------------------
    @Transactional(readOnly = true)
    public Map<String,Object> getSourceReadiness() {
        var general=CandidateFilterRequest.builder().planningMode(PlanningMode.GENERAL_REFERENCE).maxGiAllowed(new BigDecimal("100"))
                .excludedMedicalTags(Set.of()).maxCandidatesPerRole(Integer.MAX_VALUE).build();
        var medical=CandidateFilterRequest.builder().maxGiAllowed(new BigDecimal("50"))
                .excludedMedicalTags(Set.of()).maxCandidatesPerRole(Integer.MAX_VALUE).build();
        return Map.of("contractVersion",3,"optionalNutritionSupported",true,"perAllergenEvidence",true,
                "loadedSourceDishCount",dishRepository.countActiveSources(CatalogSourcePolicy.dishIdentities()),
                "datasetId",CatalogSourcePolicy.datasetId(),
                "expectedSourceDishCount",CatalogSourcePolicy.dishCodes().size(),
                "generalEligibleDishCount",getCandidateDishesForSolver(general).size(),
                "medicalEligibleDishCount",getCandidateDishesForSolver(medical).size());
    }

    @Transactional(readOnly = true)
    public List<DishSolverDto> getCandidateDishesForSolver(CandidateFilterRequest req) {
        BigDecimal maxGi = req.getMaxGiAllowed() != null ? req.getMaxGiAllowed() : new BigDecimal("50.0");
        Set<Long> mergedExcludedIds = new HashSet<>(req.getExcludedRecentDishIds() != null ? req.getExcludedRecentDishIds() : Set.of());
        Set<Long> mergedLikedIds = new HashSet<>(req.getLikedDishIds() != null ? req.getLikedDishIds() : Set.of());

        if (req.getUserId() != null) {
            for (UserFoodPreference pref : preferenceRepository.findByUserId(req.getUserId())) {
                if (pref.getPreferenceType() == PreferenceType.DISLIKE) {
                    mergedExcludedIds.add(pref.getDish().getId());
                } else if (pref.getPreferenceType() == PreferenceType.FAVORITE) {
                    mergedLikedIds.add(pref.getDish().getId());
                }
            }
        }

        boolean hasExcludedIds = !mergedExcludedIds.isEmpty();
        Set<Long> safeExcludedIds = hasExcludedIds ? mergedExcludedIds : Set.of(-1L);
        Set<MedicalTag> safeExcludedTags = (req.getExcludedMedicalTags() == null)
                ? Set.of(MedicalTag.HIGH_GI) : req.getExcludedMedicalTags();
        Set<MealSlot> slots = (req.getRequiredMealSlots() == null || req.getRequiredMealSlots().isEmpty())
                ? EnumSet.allOf(MealSlot.class) : req.getRequiredMealSlots();
        int limitPerRole = (req.getMaxCandidatesPerRole() == null || req.getMaxCandidatesPerRole() <= 0)
                ? 100 : req.getMaxCandidatesPerRole();

        List<Dish> rawCandidates = dishRepository.findCandidatesForSolver(
                CatalogSourcePolicy.dishIdentities(), req.getUserId(), maxGi, slots, hasExcludedIds, safeExcludedIds, safeExcludedTags, false
        );

        boolean medical = req.getPlanningMode() != PlanningMode.GENERAL_REFERENCE;
        Map<DishRole, List<Dish>> groupedByRole = rawCandidates.stream()
                .filter(CatalogSourcePolicy::isCurrentSource)
                .filter(d -> medical ? MedicalReferenceCatalog.eligible(d, maxGi)
                        && CatalogNutritionQuality.respectsRestrictions(d, safeExcludedTags)
                        : CatalogNutritionQuality.eligibleFor(d, safeExcludedTags, req.getPlanningMode()))
                .collect(Collectors.groupingBy(Dish::getDishRole,() -> new EnumMap<>(DishRole.class),Collectors.toList()));

        List<DishSolverDto> result = new ArrayList<>();
        for (Map.Entry<DishRole, List<Dish>> entry : groupedByRole.entrySet()) {
            entry.getValue().stream()
                    .limit(limitPerRole)
                    .map(d -> {
                        var dto = toSolverDto(d, mergedLikedIds.contains(d.getId()));
                        if (medical && dto.getGlX10() == null && MedicalReferenceCatalog.lowGl(d)) {
                            dto.setGlX10(d.getNetCarbG().multiply(new BigDecimal("11"))
                                    .setScale(0, RoundingMode.CEILING).longValueExact());
                            dto.setEstimatedGlycemicLoad(true);
                        }
                        return dto;
                    })
                    .forEach(result::add);
        }
        return result;
    }

    @Transactional(readOnly = true)
    public DishSolverDto getSingleSolverDto(Long dishId, Long userId, boolean activeOnly) {
        Dish dish = getDishOrThrow(dishId);
        boolean visibleToUser = dish.getCreatedByUserId() == null || Objects.equals(dish.getCreatedByUserId(), userId);
        if (!visibleToUser || (activeOnly && (!Boolean.TRUE.equals(dish.getIsActive()) || !CatalogSourcePolicy.isCurrentSource(dish)))) {
            throw new ResourceNotFoundException("Không tìm thấy món ăn ID: " + dishId);
        }
        return toSolverDto(dish, false, !activeOnly && !CatalogSourcePolicy.isCurrentSource(dish));
    }

    @Transactional(readOnly = true)
    public List<DishDetailResponse> getBatchDetails(List<Long> dishIds) {
        return dishRepository.findAllById(dishIds).stream()
                .map(d -> DishDetailResponse.fromEntity(d, true))
                .toList();
    }

    // -------------------------------------------------------------------------
    // HELPERS
    // -------------------------------------------------------------------------
    private Dish getDishOrThrow(Long dishId) {
        return dishRepository.findById(dishId)
                .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy món ăn ID: " + dishId));
    }

    private void applyIngredientFields(Ingredient ing, UpsertIngredientRequest req) {
        ing.setVfcCode(req.getVfcCode());
        ing.setNameVi(req.getNameVi());
        ing.setIngredientGroup(req.getIngredientGroup());
        if (req.getEdiblePortionPct() != null) ing.setEdiblePortionPct(req.getEdiblePortionPct());
        ing.setCaloriesPer100g(req.getCaloriesPer100g());
        ing.setTotalCarbG(req.getTotalCarbG());
        ing.setFiberG(req.getFiberG());
        ing.setProteinG(req.getProteinG());
        ing.setFatG(req.getFatG());
        ing.setSaturatedFatG(req.getSaturatedFatG() != null ? req.getSaturatedFatG() : BigDecimal.ZERO);
        ing.setCholesterolMg(req.getCholesterolMg() != null ? req.getCholesterolMg() : BigDecimal.ZERO);
        ing.setSodiumMg(req.getSodiumMg() != null ? req.getSodiumMg() : BigDecimal.ZERO);
        ing.setPotassiumMg(req.getPotassiumMg() != null ? req.getPotassiumMg() : BigDecimal.ZERO);
        ing.setPurineMg(req.getPurineMg() != null ? req.getPurineMg() : BigDecimal.ZERO);
        ing.setGiValue(req.getGiValue());
        ing.setAllergenTags(req.getAllergenTags() != null ? new HashSet<>(req.getAllergenTags()) : new HashSet<>());
    }

    private void populateAndComputeDish(Dish dish, CreateDishRequest req) {
        dish.setCode(req.getCode());
        dish.setNameVi(req.getNameVi());
        dish.setImageUrl(req.getImageUrl());
        dish.setDiabeticCookingTip(req.getDiabeticCookingTip());
        dish.setCookingMethod(req.getCookingMethod());
        dish.setDishRole(req.getDishRole());
        dish.setHouseholdUnitLabel(req.getHouseholdUnitLabel());
        dish.setMealSlots(new HashSet<>(req.getMealSlots()));

        if (req.getDishRole() == DishRole.COMPOSITE_DISH) {
            dish.setMinServingScaledX2(2);
            dish.setMaxServingScaledX2(2);
            dish.setStepServingScaledX2(2);
        } else if (req.getMinServingScaledX2() != null && req.getMaxServingScaledX2() != null) {
            dish.setMinServingScaledX2(req.getMinServingScaledX2());
            dish.setMaxServingScaledX2(req.getMaxServingScaledX2());
            dish.setStepServingScaledX2(req.getStepServingScaledX2() != null ? req.getStepServingScaledX2() : 1);
        } else {
            dish.setMinServingScaledX2(1);
            dish.setMaxServingScaledX2(3);
            dish.setStepServingScaledX2(1);
        }

        List<DishIngredient> dishIngredients = new ArrayList<>();
        for (RecipeItemRequest itemReq : req.getRecipeItems()) {
            Ingredient ing = ingredientRepository.findById(itemReq.getIngredientId())
                    .orElseThrow(() -> new ResourceNotFoundException("Không tìm thấy nguyên liệu ID: " + itemReq.getIngredientId()));
            DishIngredient di = DishIngredient.builder()
                    .dish(dish)
                    .ingredient(ing)
                    .rawWeightG(itemReq.getRawWeightG())
                    .isMainIngredient(itemReq.isMainIngredient())
                    .build();
            dishIngredients.add(di);
        }

        dish.getIngredients().addAll(dishIngredients);
        calculationEngine.computeNutritionAndMedicalTags(dish, dish.getIngredients());
    }

    private DishSolverDto toSolverDto(Dish d, boolean isUserFavorite) {
        return toSolverDto(d, isUserFavorite, false);
    }

    private DishSolverDto toSolverDto(Dish d, boolean isUserFavorite, boolean historical) {
        if (!historical && !CatalogNutritionQuality.generalEligible(d))
            throw new BusinessRuleException(HttpStatus.UNPROCESSABLE_ENTITY,"Món chưa đủ dữ liệu năng lượng, macro, natri và khẩu phần.");
        if (historical && !CatalogNutritionQuality.completeCoreNutrition(d))
            throw new BusinessRuleException(HttpStatus.UNPROCESSABLE_ENTITY,"Món lịch sử thiếu dữ liệu dinh dưỡng cốt lõi.");
        int finalScore = d.getPopularityScore() + (isUserFavorite ? 150 : 0);
        Map<Long, DishSolverDto.RawIngredientNeedDto> rawIngredients = new LinkedHashMap<>();
        for (DishIngredient item : d.getIngredients()) {
            Ingredient ingredient = item.getIngredient();
            rawIngredients.put(ingredient.getId(), DishSolverDto.RawIngredientNeedDto.builder()
                    .ingredientId(ingredient.getId())
                    .ingredientNameVi(ingredient.getNameVi())
                    .group(ingredient.getIngredientGroup())
                    .rawWeightG(item.getRawWeightG())
                    .build());
        }
        return DishSolverDto.builder()
                .dishId(d.getId())
                .code(d.getCode())
                .nameVi(d.getNameVi())
                .role(d.getDishRole())
                .ingredientGroup(d.getPrimaryIngredientGroup())
                .validMealSlots(d.getMealSlots())
                .caloriesX10(d.getCaloriesScaledX10())
                .netCarbX10(d.getNetCarbScaledX10())
                .fiberX10(d.getFiberScaledX10())
                .proteinX10(d.getProteinScaledX10())
                .fatX10(d.getFatScaledX10())
                .glX10(d.getGlScaledX10())
                .saturatedFatX10(d.getSaturatedFatG() == null ? null : d.getSaturatedFatG().movePointRight(1)
                        .setScale(0, RoundingMode.CEILING).longValueExact())
                .sodiumX10(d.getSodiumScaledX10())
                .cholesterolX10(d.getCholesterolScaledX10())
                .standardServingCookedG(d.getStandardServingCookedG())
                .minServingX2(d.getMinServingScaledX2())
                .maxServingX2(d.getMaxServingScaledX2())
                .stepServingX2(d.getStepServingScaledX2())
                .basePreferenceScore(finalScore)
                .householdUnitLabel(d.getHouseholdUnitLabel())
                .rawIngredientsPerServing(rawIngredients)
                .build();
    }

    private static BigDecimal multiplyKnown(BigDecimal value, BigDecimal multiplier) {
        return value == null ? null : value.multiply(multiplier).setScale(1, RoundingMode.HALF_UP);
    }
}
