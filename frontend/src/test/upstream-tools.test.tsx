import { beforeEach, expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { createDemoData } from "../data/seed";
import { PlanToolDialog } from "../features/meals/components/PlanTools";
import { MealPlannerPage } from "../features/meals/pages/MealPlannerPage";
import { FoodDetail } from "../features/catalog/components/FoodDetail";
import { addDays } from "../utils";

const mocks = vi.hoisted(() => ({ reload: vi.fn(), update: vi.fn(), toast: vi.fn() }));
let workspace = createDemoData();
vi.mock("../lib/config", () => ({ API_MODE: "api", RAG_ENABLED: true }));
vi.mock("../store/UserDataProvider", () => ({ useApp: () => ({ userData: workspace, ...mocks }) }));

beforeEach(() => {
  vi.clearAllMocks();
  workspace = structuredClone(createDemoData());
  workspace.plans = [];
  workspace.favorites = [];
  workspace.disliked = [];
  mocks.reload.mockResolvedValue(undefined);
  sessionStorage.setItem("nutriguide.token", "test-token");
});

it("opens the weekly planner directly from a day that already has a plan and sends the next free week", async () => {
  const selectedDate = "2026-11-26";
  const startDate = addDays(selectedDate, 1);
  workspace.plans = [{ ...createDemoData().plans[0], date: selectedDate }];
  const rows = Array.from({ length: 7 }, (_, day) => ({ planId: day + 100, planDate: addDays(startDate, day), solverStatus: "FEASIBLE" }));
  const fetcher = vi.fn().mockResolvedValue(new Response(JSON.stringify(rows), { status: 200, headers: { "Content-Type": "application/json" } }));
  vi.stubGlobal("fetch", fetcher);
  render(<MemoryRouter initialEntries={[`/thuc-don?date=${selectedDate}`]}><MealPlannerPage /></MemoryRouter>);
  expect(screen.getByRole("button", { name: "Tạo lại thực đơn" })).toBeInTheDocument();
  fireEvent.click(screen.getByRole("button", { name: "Tạo thực đơn 7 ngày" }));
  const dialog = screen.getByRole("dialog");
  expect(within(dialog).getByRole("button", { name: "Bảy ngày" })).toHaveAttribute("aria-pressed", "true");
  fireEvent.change(within(dialog).getByLabelText("Chế độ thực đơn"), { target: { value: "GENERAL_REFERENCE" } });
  fireEvent.click(within(dialog).getByRole("button", { name: "Tạo thực đơn bảy ngày" }));
  await screen.findByText("Kết quả theo ngày");
  expect(screen.getAllByRole("link", { name: "Xem thực đơn" })).toHaveLength(7);
  expect(fetcher).toHaveBeenCalledOnce();
  const [url, init] = fetcher.mock.calls[0];
  expect(url).toBe(`/api/meal-plans/tools/users/me/meal-plans/generate-weekly?profileVersion=${workspace.profile.version}`);
  expect(new Headers(init.headers).get("Authorization")).toBe("Bearer test-token");
  expect(JSON.parse(init.body)).toMatchObject({ startDate, dailyTargetTemplate: { planningMode: "GENERAL_REFERENCE", targetCaloriesKcal: 1600 } });
  expect(mocks.reload).toHaveBeenCalledWith(true);
});

it("uses the full carbohydrate target for 3500 kcal in the medical form", () => {
  const selectedDate = "2026-11-26";
  render(<MemoryRouter initialEntries={[`/thuc-don?date=${selectedDate}`]}><MealPlannerPage /></MemoryRouter>);
  fireEvent.click(screen.getByRole("button", { name: "Tạo thực đơn 7 ngày" }));
  const dialog = screen.getByRole("dialog");
  fireEvent.change(within(dialog).getByLabelText("Chế độ thực đơn"), { target: { value: "MEDICAL" } });
  fireEvent.change(within(dialog).getByLabelText("Mục tiêu năng lượng (kcal)"), { target: { value: "3500" } });
  expect(within(dialog).getByLabelText("Mục tiêu carb thuần (g)")).toHaveValue(481.3);
});

it("clearing a disliked food uses DELETE for dislike rather than deleting an unrelated favourite", async () => {
  const food = workspace.foods[0];
  workspace.disliked = [food.id];
  const fetcher = vi.fn().mockResolvedValue(new Response(null, { status: 204 }));
  vi.stubGlobal("fetch", fetcher);
  render(<MemoryRouter><FoodDetail food={food} onClose={() => {}} /></MemoryRouter>);
  fireEvent.click(screen.getByRole("button", { name: "Bỏ không thích" }));
  await waitFor(() => expect(mocks.update).toHaveBeenCalled());
  expect(fetcher).toHaveBeenCalledWith(`/api/foods/tools/users/me/dishes/${food.id}/dislike`, expect.objectContaining({ method: "DELETE" }));
  const next = mocks.update.mock.calls[0][0](workspace);
  expect(next.disliked).toEqual([]);
});

it("shows only foods eligible for the saved plan mode and profile when choosing a replacement", () => {
  const reference = workspace.foods[0];
  const option = (id: string, name: string, medicalEligible: boolean) => ({
    ...reference, id, name, listed: true, role: "VEGGIE_DISH", meals: ["lunch"] as const,
    recipeSource: "NIN_BULK_" + id, catalogSelectable: true, isHistoricalOnly: false,
    solverEligible: true, ingredientsComplete: true,
    nutritionQualityJson: JSON.stringify({ medicalEligible }),
  });
  workspace.foods = [
    option("1", "Cà rốt luộc", true), option("2", "Đậu Hà Lan", true),
    option("3", "Rau cải luộc", false), option("4", "Rau xào tôm", true),
  ].map((food) => ({ ...food, meals: [...food.meals] }));
  workspace.profile.allergies = [];
  workspace.profile.excludedFoods = ["tôm"];
  const demoPlan = createDemoData().plans[0];
  const item = { ...demoPlan.items[0], dishId: "1", meal: "lunch" as const };
  const plan = { ...demoPlan, planningMode: "MEDICAL" as const, items: [item] };
  render(<MemoryRouter><PlanToolDialog tool={{ kind: "replace", item }} plan={plan} date={plan.date} onClose={() => {}} /></MemoryRouter>);
  const select = within(screen.getByRole("dialog")).getByRole("combobox", { name: "Món thay thế" });
  expect(within(select).getByRole("option", { name: "Đậu Hà Lan" })).toBeInTheDocument();
  expect(within(select).queryByRole("option", { name: "Rau cải luộc" })).not.toBeInTheDocument();
  expect(within(select).queryByRole("option", { name: "Rau xào tôm" })).not.toBeInTheDocument();
});
