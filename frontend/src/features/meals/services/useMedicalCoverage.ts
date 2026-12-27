import { useEffect, useState } from "react";
import { useApp } from "../../../store/UserDataProvider";
import { mealPlanService } from "./mealPlanService";

export function useMedicalCoverage() {
  const { userData, user } = useApp();
  const enabled = userData.capabilities?.medicalCoverage;
  const version = userData.profile.version;
  const key = [user?.id, version].join(":");
  const [result, setResult] = useState<{ key: string; reason: string }>();
  useEffect(() => {
    if (!enabled) return;
    const controller = new AbortController();
    mealPlanService.medicalCoverage(version, controller.signal).then(({ reason }) => {
      if (!controller.signal.aborted) setResult({ key, reason });
    }).catch(error => {
      if (!controller.signal.aborted) setResult({ key, reason: error.message });
    });
    return () => controller.abort();
  }, [enabled, version, key]);
  return enabled ? (result?.key === key ? result.reason : "Đang kiểm tra các nhóm món cho chế độ Bệnh lý…") : "";
}
