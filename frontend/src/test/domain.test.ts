import { describe, expect, it } from "vitest";
import { createDemoData, foods, initialProfile } from "../data/seed";
import {
  addDays,
  allowedFood,
  assertEligible,
  localDate,
  safeUrl,
  shoppingList,
  sumNutrition,
} from "../utils";
import { shoppingKey } from "../features/shopping/pages/ShoppingPage";
import { generateDemo } from "../features/meals/services/demoMealPlan";
describe("meal planning boundary", () => {
  it("preserves known arithmetic and scales ingredients with servingMultiplier", () => {
    const state = createDemoData();
    expect(sumNutrition(state.plans[0].items, foods)).toEqual({
      energyKcal: 1675,
      netCarbG: 181,
      proteinG: 111,
      fatG: 55,
      fiberG: 21,
      sodiumMg: 1740,
    });
    state.plans[0].items[1].servingMultiplier = 1.5;
    expect(sumNutrition(state.plans[0].items, foods).energyKcal).toBe(1957.5);
    const chicken = shoppingList(state.plans[0], foods).find(
      (i) => i.name === "Thịt gà",
    );
    expect(chicken?.grams).toBe(260);
  });
  it("never treats a missing food as zero nutrition", () => {
    expect(() =>
      sumNutrition(
        [
          {
            id: "x",
            dishId: "missing",
            meal: "lunch",
            servingMultiplier: 1,
            locked: false,
          },
        ],
        [],
      ),
    ).toThrow("Thiếu dữ liệu");
  });
  it("filters allergies and exclusions at ingredient level", () => {
    const fish = foods.find((f) => f.id === "com-ca")!;
    expect(allowedFood(fish, { ...initialProfile, allergies: ["Cá"] })).toBe(
      false,
    );
    expect(
      allowedFood(fish, { ...initialProfile, excludedFoods: ["gỪnG"] }),
    ).toBe(false);
  });
  it("requires confirmed absence for every selected source-food allergen", () => {
    const dish = { ...foods[0], sourceRecordId: "record", allergens: [],
      allergenEvidence: { ALLERGEN_EGG: { status: "ABSENT_CONFIRMED" }, ALLERGEN_SOY: { status: "UNKNOWN" } } };
    expect(allowedFood(dish, { ...initialProfile, allergies: ["Trứng"] })).toBe(true);
    for (const label of ["Đậu nành", "Cá", "Hạt", "Lúa mì"])
      expect(allowedFood(dish, { ...initialProfile, allergies: ["Trứng", label] })).toBe(false);
    dish.allergenEvidence.ALLERGEN_SOY.status = "ABSENT_CONFIRMED";
    expect(allowedFood(dish, { ...initialProfile, allergies: ["Trứng", "Đậu nành"] })).toBe(true);
  });
  it("distinguishes accented ingredient names and also finds unaccented exclusions", () => {
    const tomato = { ...foods[0], name: "Cà chua", ingredients: [] };
    const poultry = { ...tomato, name: "Thịt gà" };
    expect(allowedFood(tomato, { ...initialProfile, excludedFoods: ["cá"] })).toBe(true);
    expect(allowedFood(poultry, { ...initialProfile, excludedFoods: ["ga"] })).toBe(false);
  });
  it("keeps checks for unchanged ingredients and resets changed amounts", () => {
    const row = { id: "1", name: "Nước", grams: null, details: ["Canh: 200 ml"] };
    expect(shoppingKey("42", 1, row)).toBe(shoppingKey("42", 2, row));
    expect(shoppingKey("42", 2, { ...row, details: ["Canh: 300 ml"] })).not.toBe(shoppingKey("42", 1, row));
    expect(shoppingKey("43", 1, row)).not.toBe(shoppingKey("42", 1, row));
  });
  it("keeps exclusions even when there are no candidates", () => {
    const state = createDemoData();
    state.profile.allergies = ["Cá"];
    state.profile.excludedFoods = ["gà", "thịt", "bánh", "yến mạch"];
    expect(() =>
      generateDemo(
        {
          date: localDate(),
          target: 1800,
          snacks: true,
          maxMinutes: 45,
          excludeRepeat: true,
        },
        state,
      ),
    ).toThrow("Không có món");
  });
  it("blocks unsupported profiles instead of generating a menu", () => {
    for (const update of [
      { age: 17 },
      { pregnant: true },
      { specialDiet: true },
      { confirmed: false },
    ])
      expect(() => assertEligible({ ...initialProfile, ...update })).toThrow();
  });
  it("labels demo results honestly and honors locked items", () => {
    const state = createDemoData();
    state.plans[0].items[0].locked = true;
    const plan = generateDemo(
      {
        date: localDate(),
        target: 1800,
        snacks: true,
        maxMinutes: 45,
        excludeRepeat: true,
      },
      state,
    );
    expect(plan.solverStatus).toBe("NOT_RUN");
    expect(plan.dataMode).toBe("demo");
    expect(plan.items[0]).toEqual(state.plans[0].items[0]);
    expect(new Set(plan.items.map((i) => i.dishId)).size).toBe(4);
  });
  it("blocks a locked food invalidated by a new profile", () => {
    const state = createDemoData();
    state.plans[0].items[0].locked = true;
    state.profile.excludedFoods = ["gà"];
    expect(() =>
      generateDemo(
        {
          date: localDate(),
          target: 1800,
          snacks: false,
          maxMinutes: 45,
          excludeRepeat: false,
        },
        state,
      ),
    ).toThrow("Món đang giữ");
  });
  it("handles local dates over month and year boundaries", () => {
    expect(addDays("2026-12-31", 1)).toBe("2027-01-01");
    expect(addDays("2026-03-01", -1)).toBe("2026-02-28");
  });
  it("rejects unsafe citation protocols", () => {
    expect(safeUrl("javascript:alert(1)")).toBeUndefined();
    expect(safeUrl("https://example.com/a")).toBe("https://example.com/a");
  });
});
