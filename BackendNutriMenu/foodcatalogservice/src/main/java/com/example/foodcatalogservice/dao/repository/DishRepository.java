package com.example.foodcatalogservice.dao.repository;
import com.example.foodcatalogservice.entity.*;
import com.example.foodcatalogservice.entity.enums.DishRole;
import com.example.foodcatalogservice.entity.enums.GiLevel;
import com.example.foodcatalogservice.entity.enums.MealSlot;
import com.example.foodcatalogservice.entity.enums.MedicalTag;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.Set;
@Repository
public interface DishRepository extends JpaRepository<Dish, Long> {
    Optional<Dish> findByCode(String code);

    @Query("""
        SELECT COUNT(d) FROM Dish d
        WHERE d.isActive = true
          AND CONCAT(CONCAT(CONCAT(CONCAT(d.code, ':'), d.sourceRecordId), ':'), d.sourceUrl) IN :sourceIdentities
          AND d.createdByUserId IS NULL
          AND d.nutritionQualityJson IS NOT NULL
          AND TRIM(d.nutritionQualityJson) <> ''
    """)
    long countActiveSources(@Param("sourceIdentities") Set<String> sourceIdentities);

    @Query("""
        SELECT DISTINCT d FROM Dish d
        JOIN d.mealSlots ms
        WHERE d.isActive = true
          AND CONCAT(CONCAT(CONCAT(CONCAT(d.code, ':'), d.sourceRecordId), ':'), d.sourceUrl) IN :sourceIdentities
          AND d.sourceRecordId IS NOT NULL
          AND d.nutritionQualityJson IS NOT NULL
          AND (d.createdByUserId IS NULL OR d.createdByUserId = :userId)
          AND (:applyGiFilter = false OR d.estimatedGi <= :maxGi
                OR (d.estimatedGi IS NULL AND d.netCarbG = 0 AND d.glycemicLoad = 0))
          AND ms IN :slots
          AND (:hasExcludedIds = false OR d.id NOT IN :excludedDishIds)
          AND NOT EXISTS (
              SELECT 1 FROM Dish d2 JOIN d2.medicalTags mt
              WHERE d2 = d AND mt IN :excludedTags
          )
        ORDER BY d.popularityScore DESC, d.glycemicLoad ASC, d.code ASC
    """)
    List<Dish> findCandidatesForSolver(
            @Param("sourceIdentities") Set<String> sourceIdentities,
            @Param("userId") Long userId,
            @Param("maxGi") BigDecimal maxGi,
            @Param("slots") Set<MealSlot> slots,
            @Param("hasExcludedIds") boolean hasExcludedIds,
            @Param("excludedDishIds") Set<Long> excludedDishIds,
            @Param("excludedTags") Set<MedicalTag> excludedTags,
            @Param("applyGiFilter") boolean applyGiFilter
    );

    @Query("""
        SELECT DISTINCT d FROM Dish d
        LEFT JOIN d.mealSlots ms
        WHERE d.isActive = true
          AND CONCAT(CONCAT(CONCAT(CONCAT(d.code, ':'), d.sourceRecordId), ':'), d.sourceUrl) IN :sourceIdentities
          AND d.sourceRecordId IS NOT NULL
          AND d.nutritionQualityJson IS NOT NULL
          AND (d.createdByUserId IS NULL OR d.createdByUserId = :userId)
          AND (:role IS NULL OR d.dishRole = :role)
          AND (:slot IS NULL OR ms = :slot)
          AND (:giLevel IS NULL OR d.giLevel = :giLevel)
          AND (:kw IS NULL OR :kw = '' OR d.nameNormalized LIKE CONCAT('%', :kw, '%'))
        ORDER BY d.glycemicLoad ASC, d.popularityScore DESC, d.code ASC
    """)
    Page<Dish> searchDishesForUser(
            @Param("sourceIdentities") Set<String> sourceIdentities,
            @Param("userId") Long userId,
            @Param("role") DishRole role,
            @Param("slot") MealSlot slot,
            @Param("giLevel") GiLevel giLevel,
            @Param("kw") String normalizedKeyword,
            Pageable pageable
    );

    @Query("""
        SELECT d FROM Dish d
        WHERE d.isActive = true
          AND CONCAT(CONCAT(CONCAT(CONCAT(d.code, ':'), d.sourceRecordId), ':'), d.sourceUrl) IN :sourceIdentities
          AND d.sourceRecordId IS NOT NULL
          AND d.nutritionQualityJson IS NOT NULL
          AND d.createdByUserId IS NULL
          AND d.id <> :currentDishId
          AND d.dishRole = :role
          AND (:slot IS NULL OR :slot MEMBER OF d.mealSlots)
          AND d.giLevel IN ('NONE', 'LOW', 'MEDIUM')
          AND d.netCarbG BETWEEN :minCarb AND :maxCarb
          AND d.caloriesKcal BETWEEN :minCal AND :maxCal
        ORDER BY ABS(d.glycemicLoad - :targetGl) ASC
    """)
    List<Dish> findSimilarAlternatives(
            @Param("sourceIdentities") Set<String> sourceIdentities,
            @Param("currentDishId") Long currentDishId,
            @Param("role") DishRole role,
            @Param("slot") MealSlot slot,
            @Param("minCarb") BigDecimal minCarb,
            @Param("maxCarb") BigDecimal maxCarb,
            @Param("minCal") BigDecimal minCal,
            @Param("maxCal") BigDecimal maxCal,
            @Param("targetGl") BigDecimal targetGl
    );
}
