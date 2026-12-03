package com.example.mealoptimizerservice.entity.enums;

import java.math.BigDecimal;

/** General plans are reference menus, never disease-specific treatment plans. */
public enum PlanningMode {
    MEDICAL("2000"), GENERAL_REFERENCE("2400");

    private final BigDecimal defaultDailySodiumMg;

    PlanningMode(String defaultDailySodiumMg) {
        this.defaultDailySodiumMg = new BigDecimal(defaultDailySodiumMg);
    }

    public static BigDecimal effectiveDailySodiumMg(PlanningMode mode, BigDecimal requested) {
        PlanningMode effectiveMode = mode == GENERAL_REFERENCE ? GENERAL_REFERENCE : MEDICAL;
        if (requested == null) return effectiveMode.defaultDailySodiumMg;
        return effectiveMode == MEDICAL ? requested.min(effectiveMode.defaultDailySodiumMg) : requested;
    }
}
