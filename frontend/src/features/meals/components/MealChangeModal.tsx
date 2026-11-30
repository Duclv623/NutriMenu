import { ArrowLeft, ArrowRight } from "lucide-react";
import { useEffect, useState } from "react";
import { useApp } from "../../../store/UserDataProvider";
import type { CatalogNutrients, Food, Plan, PlanItem, MealResult, Nutrients } from "../../../types";
import { API_MODE } from "../../../lib/config";
import { mealPlanService } from "../../../features/meals/services/mealPlanService";
import { MEALS } from "../../../data/seed";
import {
  allowedFood,
  assertEligible,
  assertNewSourceSelection,
  number,
  planningReady,
  planCarbohydrateLabel,
  planUsesHistoricalData,
  scaleAmount,
  servingLabel,
  sumNutrition,
} from "../../../utils";
import { Alert, Button, FoodMark, Modal, Nutrition } from "../../../components/common/ui";
function swapPortions(food?: Food): number[] {
  const rules = food?.servingRules || { min: 0.5, max: 3, step: 0.5 };
  if (API_MODE === "api") {
    // The checked swap API validates half-servings against the dish's solver rules.
    const step = rules.step * 2;
    if (!Number.isInteger(step) || step < 1) return [];
    const first = Math.ceil(Math.max(1, rules.min * 2) / step) * step;
    const last = Math.min(24, Math.floor(rules.max * 2));
    return Array.from({ length: Math.max(0, Math.floor((last - first) / step) + 1) },
      (_, index) => (first + index * step) / 2);
  }
  const first = Math.ceil(rules.min / rules.step) * rules.step;
  return Array.from({ length: Math.max(0, Math.floor((rules.max - first) / rules.step) + 1) },
    (_, index) => first + index * rules.step);
}

function phrase(value: string, unaccented = false) {
  let text = value.normalize("NFC").toLocaleLowerCase("vi");
  if (unaccented)
    text = text
      .normalize("NFD")
      .replace(/[\u0300-\u036f]/g, "")
      .replace(/đ/g, "d");
  return ` ${text
    .replace(/[^\p{L}\p{N}\s]/gu, " ")
    .replace(/\s+/g, " ")
    .trim()} `;
}
type MealChangeProps = {
  plan: Plan;
  item: PlanItem;
  onClose: () => void;
  onSaved?: (next: Plan) => void;
  editor?: NonNullable<MealResult["editor"]>;
};

export function MealChangeModal(props: MealChangeProps) {
  const { userData } = useApp();
  const [attempt, setAttempt] = useState(0);
  const [result, setResult] = useState<{ key: string; ids?: string[]; error?: string }>();
  const { plan, item } = props;
  const remote = API_MODE === "api" && userData.capabilities?.swapOptions === true;
  const key = [plan.id, plan.version, plan.profileVersion, item.id, attempt].join(":");
  useEffect(() => {
    if (!remote) return;
    let active = true;
    mealPlanService.swapOptions(plan, item.id).then(ids => {
      if (active) setResult({ key, ids });
    }).catch(error => { if (active) setResult({ key, error: error.message }); });
    return () => { active = false; };
  }, [remote, key, plan, item.id]);
  if (remote && (result?.key !== key || !result.ids)) {
    return <Modal title="Đổi món / khẩu phần" onClose={props.onClose}>
      {result?.key === key && result.error
        ? <Alert error>{result.error} <Button onClick={() => setAttempt(n => n + 1)}>Thử lại</Button></Alert>
        : <p role="status">Đang tìm món phù hợp với bữa ăn và hồ sơ…</p>}
    </Modal>;
  }
  return <MealChangeForm key={key} {...props} candidateIds={remote ? result?.ids : undefined} />;
}

function MealChangeForm({ plan, item, onClose, onSaved, editor, candidateIds }: MealChangeProps & { candidateIds?: string[] }) {
  const { userData: w, update, toast } = useApp();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState("");
  const [preview, setPreview] = useState(false);
  const [checkedPreview, setCheckedPreview] = useState<Plan | null>(null);
  const currentFood = w.foods.find((f) => f.id === item.dishId);
  const historical = planUsesHistoricalData(plan, w.foods);
  const directions = Object.entries(editor?.nutrientDirections || {}) as [keyof Nutrients, number][];
  const currentNutrition = directions.length && (currentFood || item.nutrition)
    ? sumNutrition([item], w.foods) : undefined;
  function matchesNutrition(before: CatalogNutrients | undefined, after: CatalogNutrients) {
    return directions.every(([key, direction]) => {
      const a = before?.[key], b = after[key];
      return a != null && b !== null && (b - a) * direction > 0.00001;
    });
  }
  function allowedPortions(food?: Food) {
    if (!food) return [];
    const requested = editor?.requestedServings ?? (editor?.servingFactor !== undefined
      ? item.servingMultiplier * editor.servingFactor : undefined);
    return swapPortions(food).filter(amount =>
      (requested === undefined || Math.abs(requested - amount) < 0.00001) &&
      (!editor?.servingDirection || (amount - item.servingMultiplier) * editor.servingDirection > 0) &&
      (!directions.length || matchesNutrition(currentNutrition, sumNutrition([{ ...item, dishId: food.id,
        servingMultiplier: amount, nutrition: undefined }], [food]))));
  }
  const options = w.foods.filter(
    (f) =>
      !historical &&
      (!candidateIds || candidateIds.includes(f.id)) &&
      !w.disliked?.includes(f.id) &&
      !plan.items.some(other => other.id !== item.id && other.dishId === f.id) &&
      f.meals.includes(item.meal) &&
      planningReady(f, API_MODE === "demo", plan.planningMode) &&
      allowedFood(f, w.profile) &&
      (!editor?.keepDish || f.id === item.dishId) &&
      (!editor || allowedPortions(f).length > 0) &&
      (!currentFood?.role || f.role === currentFood.role) &&
      (!editor?.preferredTerms?.length ||
        editor.preferredTerms.every((term) =>
          phrase(f.name, /^[\x00-\x7F]*$/.test(term)).includes(
            phrase(term, /^[\x00-\x7F]*$/.test(term)),
          ),
        )) &&
      !(
        (editor?.excludedTerms?.length || 0) > 0 &&
        f.ingredientsComplete === false
      ) &&
      !(editor?.excludedTerms || []).some((term) =>
        [f.name, ...f.ingredients.map((i) => i.name)].some((name) =>
          phrase(name, /^[\x00-\x7F]*$/.test(term)).includes(
            phrase(term, /^[\x00-\x7F]*$/.test(term)),
          ),
        ),
      ),
  );
  const initialFood = options.find(f => f.id === item.dishId)
    ?? (editor && options.length === 1 ? options[0] : undefined);
  const [dishId, setDishId] = useState(initialFood?.id ?? item.dishId);
  const [servingMultiplier, setServingMultiplier] = useState(() => {
    const available = allowedPortions(initialFood);
    return available.includes(item.servingMultiplier) ? item.servingMultiplier
      : available[0] ?? editor?.requestedServings ?? item.servingMultiplier;
  });
  const food = options.find((f) => f.id === dishId);
  const portions = allowedPortions(food);
  const changed = dishId !== item.dishId || servingMultiplier !== item.servingMultiplier;
  const items = plan.items.map((i) =>
    i.id === item.id ? { ...i, dishId, servingMultiplier, nutrition: undefined, carbohydrateDefinition: food?.carbohydrateDefinition } : i,
  );
  async function checkPreview() {
    setBusy(true);
    setError("");
    setCheckedPreview(null);
    try {
      assertEligible(w.profile);
      if (!changed || !food || !portions.includes(servingMultiplier))
        throw new Error("Hãy chọn món hoặc khẩu phần hợp lệ khác.");
      if (API_MODE === "api") {
        const result = await mealPlanService.previewSwap(
          plan,
          item.id,
          dishId,
          servingMultiplier,
        );
        if (
          !result.validationPassed ||
          !result.changeSignature ||
          !["OPTIMAL", "FEASIBLE"].includes(result.solverStatus)
        )
          throw new Error(
            "Chưa thể xác nhận phương án thay đổi. Vui lòng thử lại.",
          );
        assertNewSourceSelection(result, w.foods);
        const changedItem = result.items.find(i => i.id === item.id);
        if (!changedItem || changedItem.dishId !== dishId || changedItem.servingMultiplier !== servingMultiplier ||
            !matchesNutrition(currentNutrition, sumNutrition([changedItem], w.foods)) ||
            (editor?.wholeDay && !matchesNutrition(sumNutrition(plan.items, w.foods), sumNutrition(result.items, w.foods))))
          throw new Error("Phương án máy chủ trả về chưa đáp ứng yêu cầu. Hãy chọn phương án khác.");
        setCheckedPreview(result);
      }
      setPreview(true);
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  async function apply() {
    setBusy(true);
    setError("");
    try {
      assertEligible(w.profile);
      if (!food || !changed || !portions.includes(servingMultiplier))
        throw new Error("Món thay thế hoặc khẩu phần chưa hợp lệ.");
      let next: Plan;
      if (API_MODE === "api") {
        if (!checkedPreview?.changeSignature)
          throw new Error("Cần xem trước phương án trước khi lưu.");
        next = await mealPlanService.swap(
          plan,
          item.id,
          dishId,
          servingMultiplier,
          checkedPreview.changeSignature,
        );
        if (
          !next.validationPassed ||
          !["OPTIMAL", "FEASIBLE"].includes(next.solverStatus)
        )
          throw new Error(
            next.notes.join(" ") ||
              "Chưa có phương án hợp lệ. Thực đơn hiện tại được giữ nguyên.",
          );
        if (next.profileVersion !== w.profile.version)
          throw new Error(
            "Phiên bản hồ sơ đã thay đổi. Hãy tải lại hồ sơ trước khi đổi món.",
          );
        assertNewSourceSelection(next, w.foods);
        sumNutrition(next.items, w.foods);
      } else
        next = {
          ...plan,
          version: plan.version + 1,
          items,
          solverStatus: "NOT_RUN",
          notes: [
            "Thực đơn minh họa đã đổi món/khẩu phần; chưa chạy lại CP-SAT.",
          ],
        };
      update((s) => ({
        ...s,
        plans: s.plans.map((p) => (p.id === plan.id ? next : p)),
      }));
      toast("Đã lưu thay đổi thực đơn.");
      onSaved?.(next);
      onClose();
    } catch (e) {
      setError((e as Error).message);
    } finally {
      setBusy(false);
    }
  }
  return (
    <Modal title={`Đổi món · ${MEALS[item.meal].name}`} onClose={onClose} wide>
      <div className="stack">
        {historical && (
          <Alert>
            Thực đơn dùng dữ liệu cũ chỉ được xem lại. Hãy chọn ngày khác hoặc
            xóa thực đơn cũ trước khi tạo thực đơn bằng dữ liệu mới.
          </Alert>
        )}
        {!options.length && (
          <Alert>
            Chưa có món cùng nhóm phù hợp với yêu cầu và hồ sơ để thay thế. Bạn
            có thể điều chỉnh yêu cầu; thực đơn vẫn được giữ nguyên.
          </Alert>
        )}
        {editor && (
          <Alert>
            Yêu cầu: {editor.instruction}. Chọn phương án phù hợp bên dưới; các
            điều kiện của hồ sơ vẫn được kiểm tra khi xem trước.
          </Alert>
        )}
        <p>Chọn món thay thế và xem tổng dinh dưỡng trước khi áp dụng.</p>
        <label>
          Món thay thế
          <select
            value={dishId}
            disabled={busy}
            onChange={(e) => {
              setDishId(e.target.value);
              const nextFood = options.find((f) => f.id === e.target.value);
              const [firstPortion] = allowedPortions(nextFood);
              if (firstPortion !== undefined) setServingMultiplier(firstPortion);
              setPreview(false);
              setCheckedPreview(null);
            }}
          >
            {!food && (
              <option value={item.dishId} disabled>
                Chọn món khác phù hợp yêu cầu
              </option>
            )}
            {options.map((f) => (
              <option value={f.id} key={f.id}>
                {f.name}
              </option>
            ))}
          </select>
        </label>
        <label>
          Khẩu phần
          <select
            value={servingMultiplier}
            disabled={busy}
            onChange={(e) => {
              setServingMultiplier(Number(e.target.value));
              setPreview(false);
              setCheckedPreview(null);
            }}
          >
            {!portions.includes(servingMultiplier) && (
              <option value={servingMultiplier} disabled>
                {number(servingMultiplier, 2)} phần — ngoài mức hỗ trợ của món
              </option>
            )}
            {portions.map((s) => (
              <option key={s} value={s}>
                {number(s, 2)} phần
              </option>
            ))}
          </select>
        </label>
        {food && (
          <div className="profile-mini">
            <FoodMark food={food} small />
            <div>
              <strong>{food.name}</strong>
              <span>
                {servingLabel(food, servingMultiplier)} ·{" "}
                {number(scaleAmount(food.nutrition.energyKcal, servingMultiplier))} kcal
              </span>
            </div>
          </div>
        )}
        {preview && food && (
          <>
            <h3>Tổng dinh dưỡng sau thay đổi</h3>
            <Nutrition
              value={sumNutrition(checkedPreview?.items || items, w.foods)}
              carbLabel={planCarbohydrateLabel(checkedPreview?.items || items, w.foods)}
            />
            <Alert>
              {API_MODE === "demo"
                ? "Đây là xem trước phép cộng dữ liệu mẫu; chưa xác nhận ràng buộc của thực đơn."
                : "Thay đổi được kiểm tra lại trước khi lưu. Nếu chưa phù hợp, thực đơn hiện tại được giữ nguyên."}
            </Alert>
          </>
        )}
        {error && <Alert error>{error}</Alert>}
        <div className="modal-actions">
          <Button variant="secondary" onClick={onClose}>
            <ArrowLeft size={15} />
            Hủy
          </Button>
          {preview ? (
            <Button busy={busy} disabled={!food} onClick={() => void apply()}>
              Áp dụng thay đổi
            </Button>
          ) : (
            <Button
              busy={busy}
              disabled={!food || !changed}
              onClick={() => void checkPreview()}
            >
              Xem trước thay đổi
              <ArrowRight size={16} />
            </Button>
          )}
        </div>
      </div>
    </Modal>
  );
}
