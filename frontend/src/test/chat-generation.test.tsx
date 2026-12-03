import { beforeEach, expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { MemoryRouter } from "react-router-dom";
import { createDemoData } from "../data/seed";
import { ChatPage } from "../features/chatbot/pages/ChatPage";
import type { Plan } from "../types";

const mocks = vi.hoisted(() => ({
  chat: vi.fn(),
  confirmMeal: vi.fn(),
  loadConversation: vi.fn(),
  generate: vi.fn(),
  update: vi.fn(),
  toast: vi.fn(),
}));
let workspace = createDemoData();
let generatedPlan: Plan;

vi.mock("../store/UserDataProvider", () => ({
  useApp: () => ({
    userData: workspace,
    update: mocks.update,
    toast: mocks.toast,
    user: undefined,
    reload: vi.fn(),
  }),
}));
vi.mock("../lib/config", () => ({ API_MODE: "api", RAG_ENABLED: true }));
vi.mock("../features/chatbot/services/chatService", async (importOriginal) => ({
  ...await importOriginal<typeof import("../features/chatbot/services/chatService")>(),
  rag: {
    sessions: vi.fn().mockResolvedValue([]),
    chat: mocks.chat,
    confirmMeal: mocks.confirmMeal,
    context: vi.fn(),
  },
  demoReply: vi.fn(),
  loadConversation: mocks.loadConversation,
  ragDocumentUrl: vi.fn(),
}));
vi.mock("../features/meals/services/mealPlanService", () => ({
  mealPlanService: { generate: mocks.generate },
}));

beforeEach(() => {
  vi.clearAllMocks();
  workspace = structuredClone(createDemoData());
  workspace.plans = [];
  workspace.foods.forEach((food) => {
    food.recipeSource = `NIN_REAL_TEST_${food.id}`;
    food.solverEligible = true;
  });
  workspace.capabilities = {
    generate: true,
    weeklyGeneration: true,
    swap: true,
    favoriteRemoval: true,
    cookingTime: false,
    atomicVersions: true,
  };
  generatedPlan = {
    ...structuredClone(createDemoData().plans[0]),
    id: "generated-plan",
    date: "2030-01-02",
    target: 1700,
    planningMode: "GENERAL_REFERENCE",
    dataMode: "api",
    solverStatus: "FEASIBLE",
  };
  mocks.chat.mockResolvedValue({
    history_saved: true,
    session_id: "session-1",
    message_id: "message-1",
    answer: "Mình đã chuẩn bị thông số thực đơn để bạn kiểm tra.",
    citations: [],
    warnings: [],
    meal_result: {
      view: "generate",
      generation: {
        date: "2030-01-02",
        days: 1,
        target: 1700,
        planningMode: "GENERAL_REFERENCE",
      },
    },
  });
  mocks.generate.mockResolvedValue(generatedPlan);
});

it("opens the planner with chatbot settings, saves only after submit, and returns to chat", async () => {
  render(
    <MemoryRouter>
      <ChatPage />
    </MemoryRouter>,
  );

  fireEvent.click(screen.getByRole("checkbox", { name: "Lưu hội thoại" }));
  fireEvent.change(screen.getByRole("textbox", { name: "Nhập câu hỏi" }), {
    target: { value: "Tạo thực đơn cho mình" },
  });
  fireEvent.click(screen.getByRole("button", { name: "Gửi câu hỏi" }));
  await screen.findByText("Mình đã chuẩn bị thông số thực đơn để bạn kiểm tra.");
  fireEvent.click(
    screen.getByRole("button", { name: "Kiểm tra và tạo thực đơn" }),
  );

  const dialog = screen.getByRole("dialog");
  expect(within(dialog).getByRole("combobox", { name: "Chế độ thực đơn" })).toHaveValue("GENERAL_REFERENCE");
  expect(within(dialog).getByRole("combobox", { name: "Số ngày tạo thực đơn" })).toHaveValue("1");
  expect(within(dialog).getByLabelText("Ngày thực đơn")).toHaveValue("2030-01-02");
  expect(within(dialog).getByRole("spinbutton", { name: /Mục tiêu năng lượng/ })).toHaveValue(1700);
  expect(mocks.generate).not.toHaveBeenCalled();
  const updatesBeforeSubmit = mocks.update.mock.calls.length;
  expect(
    mocks.update.mock.calls.every(([updater]) =>
      (updater as (state: typeof workspace) => typeof workspace)(workspace)
        .plans.length === 0,
    ),
  ).toBe(true);

  fireEvent.click(within(dialog).getByRole("button", { name: "Tạo bằng bộ tối ưu" }));
  await waitFor(() => expect(mocks.generate).toHaveBeenCalledWith(
    expect.objectContaining({
      date: "2030-01-02",
      target: 1700,
      planningMode: "GENERAL_REFERENCE",
    }),
    workspace.profile.version,
  ));
  await waitFor(() =>
    expect(mocks.update.mock.calls.length).toBeGreaterThan(updatesBeforeSubmit),
  );
  const resultingState = mocks.update.mock.calls
    .slice(updatesBeforeSubmit)
    .map(([updater]) =>
      (updater as (state: typeof workspace) => typeof workspace)(workspace),
    )
    .find((state) => state.plans.some((plan) => plan.id === generatedPlan.id));
  expect(mocks.confirmMeal).toHaveBeenCalledWith("session-1", "message-1", generatedPlan.id, generatedPlan.version, undefined);
  expect(resultingState?.plans).toContainEqual(generatedPlan);
  expect(screen.queryByRole("dialog")).not.toBeInTheDocument();
  expect(screen.getByText(/Đã lưu thực đơn/)).toBeInTheDocument();
});

it("reopens the saved thread after a reload without repeating the generation action", async () => {
  mocks.loadConversation.mockResolvedValue({
    id: "session-1", sessionId: "session-1", title: "Thực đơn", loaded: true,
    messages: [{ id: "message-1", role: "assistant", text: "Đã lưu thực đơn ngày 02/01/2030.", historySaved: true }],
  });
  render(<MemoryRouter initialEntries={["/tro-ly?session=session-1"]}><ChatPage /></MemoryRouter>);
  expect(await screen.findByText("Đã lưu thực đơn ngày 02/01/2030.")).toBeVisible();
  expect(screen.queryByRole("button", { name: "Kiểm tra và tạo thực đơn" })).toBeNull();
  expect(mocks.generate).not.toHaveBeenCalled();
});

it("shows food clarification and submits a candidate ID in the same conversation", async () => {
  mocks.chat.mockResolvedValueOnce({
    session_id: "session-1",
    message_id: "food-1",
    answer: "Bạn chọn loại phở cần tra nhé.",
    clarification_question: "Bạn thường ăn tô cỡ nào?",
    citations: [],
    warnings: [],
    food_result: {
      unresolved: [{ candidates: [{ id: "nin_dishes:15067", name: "Phở bò", dataset: "nin_dishes" }] }],
    },
  }).mockResolvedValueOnce({
    session_id: "session-1",
    message_id: "food-2",
    answer: "Đây là số liệu theo bản ghi bạn chọn.",
    citations: [],
    warnings: [],
  });
  render(<MemoryRouter><ChatPage /></MemoryRouter>);
  fireEvent.change(screen.getByRole("textbox", { name: "Nhập câu hỏi" }), {
    target: { value: "Phở có nhiều calo không?" },
  });
  fireEvent.click(screen.getByRole("button", { name: "Gửi câu hỏi" }));
  expect(await screen.findByText("Bạn thường ăn tô cỡ nào?")).toBeVisible();
  fireEvent.click(screen.getByRole("button", { name: "Phở bò" }));
  expect(await screen.findByText("Đây là số liệu theo bản ghi bạn chọn.")).toBeVisible();
  expect(mocks.chat.mock.calls[1].slice(0, 2)).toEqual(["nin_dishes:15067", "session-1"]);
  expect(screen.getByText("Phở bò")).toBeVisible();
  expect(screen.queryByRole("button", { name: "Phở bò" })).toBeNull();
});
