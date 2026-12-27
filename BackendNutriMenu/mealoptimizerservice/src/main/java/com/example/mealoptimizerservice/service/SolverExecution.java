package com.example.mealoptimizerservice.service;

import com.example.mealoptimizerservice.exception.OptimizerBusinessException;
import com.example.mealoptimizerservice.solver.CpSatMealOptimizationEngine;
import org.springframework.http.HttpStatus;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import java.util.concurrent.*;

final class SolverExecution {
    private SolverExecution() {}

    static CpSatMealOptimizationEngine.SolverExecutionResult run(CpSatMealOptimizationEngine engine,
            CpSatMealOptimizationEngine.SolverInputContext input, ThreadPoolTaskExecutor executor) {
        return run(engine, input, executor, 5);
    }

    static CpSatMealOptimizationEngine.SolverExecutionResult run(CpSatMealOptimizationEngine engine,
            CpSatMealOptimizationEngine.SolverInputContext input, ThreadPoolTaskExecutor executor, int timeoutSeconds) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds);
        var task = new FutureTask<>(() -> CpSatMealOptimizationEngine.runWithDeadline(
                deadline, () -> engine.solveOptimalMealPlan(input)));
        try {
            executor.execute(task);
            return task.get(Math.max(1L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw unavailable("Yêu cầu tính thực đơn bị ngắt.");
        } catch (TimeoutException e) {
            throw unavailable("Đã hết thời gian tính thực đơn.");
        } catch (RejectedExecutionException e) {
            throw unavailable("Bộ giải đang bận.");
        } catch (ExecutionException e) {
            if (e.getCause() instanceof CancellationException) throw unavailable("Đã hết thời gian tính thực đơn.");
            throw new OptimizerBusinessException(HttpStatus.INTERNAL_SERVER_ERROR,
                    "Bộ giải gặp lỗi kỹ thuật khi tạo thực đơn.");
        } finally {
            task.cancel(true);
            var pool = executor.getThreadPoolExecutor();
            if (pool != null) pool.remove(task);
        }
    }

    private static OptimizerBusinessException unavailable(String message) {
        return new OptimizerBusinessException(HttpStatus.SERVICE_UNAVAILABLE, message);
    }
}
