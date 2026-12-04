package com.example.mealoptimizerservice.solver;

import com.example.mealoptimizerservice.config.OptimizerConfiguration;
import com.example.mealoptimizerservice.dao.repository.MealSlotTemplateRepository;
import com.example.mealoptimizerservice.dao.repository.SolverWeightProfileRepository;
import com.example.mealoptimizerservice.entity.MealSlotTemplate;
import com.example.mealoptimizerservice.entity.SolverWeightProfile;
import com.example.mealoptimizerservice.entity.enums.PlanningMode;
import com.example.mealoptimizerservice.entity.enums.SolverRunStatus;
import com.example.mealoptimizerservice.service.MedicalReferencePolicy;
import com.google.ortools.Loader;
import com.google.ortools.sat.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.anyList;

class MedicalReferenceRelaxationDiagnosticTest {
    private record Bound(int index, int edge, long value, String group, String slot, LinearConstraintProto row) {
        boolean lower() { return edge == 0; }
    }

    @Test
    @EnabledIfSystemProperty(named = "nutrimenu.audit.relaxation", matches = "true")
    void measureIndividualNutritionBoundsAt1800() throws Exception {
        Loader.loadNativeLibraries();
        var slots = new ArrayList<MealSlotTemplate>();
        var templates = mock(MealSlotTemplateRepository.class);
        when(templates.saveAll(anyList())).thenAnswer(call -> {
            slots.addAll(call.getArgument(0));
            return slots;
        });
        new OptimizerConfiguration(mock(SolverWeightProfileRepository.class), templates).seedOptimizerDefaults().run();
        var candidates = NinBulkSourceDatasetTest.sourceCandidates(Set.of(), PlanningMode.MEDICAL, true);
        var ctx = CpSatMealOptimizationEngine.SolverInputContext.builder()
                .planningMode(PlanningMode.MEDICAL).medicalReference(true)
                .targetCaloriesKcal(BigDecimal.valueOf(1800)).targetNetCarbG(new BigDecimal("247.5"))
                .targetProteinG(BigDecimal.valueOf(90)).targetFatG(BigDecimal.valueOf(50))
                .maxDailySodiumMg(BigDecimal.valueOf(2000))
                .activeSlots(slots.stream().map(s -> s.toBuilder().templateCode(MedicalReferencePolicy.TEMPLATE).build()).toList())
                .candidates(candidates).weightProfile(SolverWeightProfile.builder().maxTimeSeconds(5.0).numSearchWorkers(4).build())
                .build();
        var capturedModel = new AtomicReference<CpModel>();
        var capturedRules = new AtomicReference<Map<Integer, String>>();
        var baseline = new CpSatMealOptimizationEngine().solveOptimalMealPlan(ctx, (model, rules) -> {
            capturedModel.set(model);
            capturedRules.set(rules);
        });
        assertEquals(SolverRunStatus.INFEASIBLE, baseline.getStatus());
        var original = capturedModel.get();
        var rules = capturedRules.get();
        var bounds = nutritionBounds(original, rules);
        assertEquals(29, bounds.size());

        var jobs = new ArrayList<Callable<String>>();
        var energy = bounds.stream().filter(b -> b.value() == 32400).findFirst().orElseThrow().row();
        bounds.forEach(bound -> jobs.add(() -> probeBound(original.getClone(), bound, energy)));
        if (Boolean.getBoolean("nutrimenu.audit.grouped")) {
            rules.forEach((id, label) -> jobs.add(() -> probeGroup(original.getClone(), id, label)));
        }
        var executor = Executors.newFixedThreadPool(4);
        try {
            for (var result : executor.invokeAll(jobs)) {
                System.out.println(result.get());
            }
        } finally {
            executor.shutdown();
        }
    }

    private List<Bound> nutritionBounds(CpModel model, Map<Integer, String> rules) {
        var indexes = new ArrayList<Bound>();
        var proto = model.model();
        for (int index = 0; index < proto.getConstraintsCount(); index++) {
            var constraint = proto.getConstraints(index);
            if (!constraint.hasLinear() || constraint.getEnforcementLiteralCount() != 1) continue;
            String group = rules.get(constraint.getEnforcementLiteral(0));
            if (group == null) continue;
            var row = constraint.getLinear();
            assertEquals(2, row.getDomainCount(), group);
            String variable = proto.getVariables(row.getVars(0)).getName();
            String slot = group.contains("từng bữa") ? variable.substring(2, variable.lastIndexOf('_')) : "DAY";
            for (int edge = 0; edge < row.getDomainCount(); edge++) {
                long value = row.getDomain(edge);
                if (value != Long.MIN_VALUE && value != Long.MAX_VALUE)
                    indexes.add(new Bound(index, edge, value, group, slot, row));
            }
        }
        return indexes;
    }

    private String probeBound(CpModel model, Bound bound, LinearConstraintProto energyRow) {
        model.clearObjective();
        var required = List.copyOf(model.model().getAssumptionsList());
        model.clearAssumptions();
        required.forEach(id -> model.addEquality(model.getBoolVarFromProtoIndex(id), 1));
        model.getBuilder().getConstraintsBuilder(bound.index()).getLinearBuilder()
                .setDomain(bound.edge(), bound.lower() ? Long.MIN_VALUE : Long.MAX_VALUE);
        var expression = expression(model, bound.row());
        if (bound.lower()) model.maximize(expression); else model.minimize(expression);
        var solver = new CpSolver();
        solver.getParameters().setNumSearchWorkers(3).setMaxTimeInSeconds(30.0);
        var status = solver.solve(model);
        assertNotEquals(CpSolverStatus.MODEL_INVALID, status, model.validate());
        boolean feasible = status == CpSolverStatus.OPTIMAL || status == CpSolverStatus.FEASIBLE;
        double violation = feasible ? (bound.lower() ? bound.value() - solver.objectiveValue() : solver.objectiveValue() - bound.value()) : Double.NaN;
        if (feasible) assertTrue(violation > 0, "The baseline cannot have a feasible solution");
        double provenMinimum = feasible ? Math.max(0, bound.lower()
                ? bound.value() - solver.bestObjectiveBound() : solver.bestObjectiveBound() - bound.value()) : Double.NaN;
        String reported = String.format(Locale.ROOT, "BOUND|%s|%s|%s|%d|%s|%.4f|%.4f",
                bound.group(), bound.slot(), bound.lower() ? "MIN" : "MAX", bound.value(), status, violation, provenMinimum);
        if (bound.value() != 0 || !feasible) return reported;

        // Optimizing the absolute residual is not equivalent to minimizing a percentage-point change.
        // Repeated rational objectives compare ratios without floating-point coefficients.
        var energy = expression(model, energyRow);
        long sign = bound.lower() ? 1 : -1;
        long denominator = solver.value(energy);
        long numerator = sign * solver.value(expression);
        boolean provenRatio = false;
        var ratioSolver = new CpSolver();
        ratioSolver.getParameters().setNumSearchWorkers(4).setMaxTimeInSeconds(30.0);
        for (int iteration = 0; iteration < 4; iteration++) {
            model.maximize(LinearExpr.newBuilder().addTerm(expression, sign * denominator).addTerm(energy, -numerator));
            var ratioStatus = ratioSolver.solve(model);
            if (ratioStatus != CpSolverStatus.FEASIBLE && ratioStatus != CpSolverStatus.OPTIMAL) break;
            long scaledGain = Math.round(ratioSolver.objectiveValue());
            if (scaledGain <= 0) {
                provenRatio = ratioStatus == CpSolverStatus.OPTIMAL;
                break;
            }
            numerator = sign * ratioSolver.value(expression);
            denominator = ratioSolver.value(energy);
        }
        return reported + String.format(Locale.ROOT, "|%.8f|%s", -(double) numerator / denominator, provenRatio ? "EXACT" : "WITNESS");
    }

    private LinearExpr expression(CpModel model, LinearConstraintProto row) {
        var expression = LinearExpr.newBuilder();
        for (int i = 0; i < row.getVarsCount(); i++) {
            expression.addTerm(model.getIntVarFromProtoIndex(row.getVars(i)), row.getCoeffs(i));
        }
        return expression.build();
    }

    private String probeGroup(CpModel model, int omitted, String label) {
        var active = model.model().getAssumptionsList().stream().filter(id -> id != omitted).toList();
        model.clearObjective();
        model.clearAssumptions();
        active.forEach(id -> model.addEquality(model.getBoolVarFromProtoIndex(id), 1));
        model.addEquality(model.getBoolVarFromProtoIndex(omitted), 0);
        var solver = new CpSolver();
        solver.getParameters().setNumSearchWorkers(2).setMaxTimeInSeconds(22.0);
        var status = solver.solve(model);
        assertNotEquals(CpSolverStatus.MODEL_INVALID, status, model.validate());
        return "GROUP|" + label + "|" + status;
    }
}
