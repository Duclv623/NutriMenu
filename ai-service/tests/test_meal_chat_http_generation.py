"""HTTP-mode meal generation handoff using an injected, offline backend transport."""
from contextlib import nullcontext
from datetime import date
from types import SimpleNamespace
from unittest.mock import MagicMock

import httpx
import pytest

from rag_app.config import Settings
from rag_app.history_store import PostgresHistory
from rag_app.meal_models import MealConfirmation
from rag_app.meal_gateway import HttpMealGateway
from rag_app.service import ChatService
from rag_app.store import Store
from rag_app.domain import ChatRequest


def service_for_missing_plan(tmp_path):
    calls = []

    def backend(request):
        calls.append(request)
        return httpx.Response(404, json={"code": "NOT_FOUND"})

    settings = Settings(
        _env_file=None,
        storage_dir=tmp_path,
        answer_mode="gemini",
        meal_service_mode="http",
        meal_api_base_url="http://meal.test/api/internal/",
    )
    gateway = HttpMealGateway(settings, httpx.MockTransport(backend))
    return ChatService(settings, Store(tmp_path), meal_gateway=gateway), gateway, calls


def test_chat_hands_off_daily_or_weekly_request_without_saving_a_plan(tmp_path):
    service, gateway, calls = service_for_missing_plan(tmp_path)
    owner = "generation-owner"
    auth = "Bearer fixture-token"
    try:
        first = service.chat(
            ChatRequest(
                message="Tạo thực đơn 7 ngày từ ngày 2026-12-01, 1800 kcal, phổ thông",
                local_date="2026-11-27",
                save_history=False,
            ),
            owner,
            auth,
        )
        generation = first.meal_result["generation"]
        assert first.meal_result["view"] == "generate"
        assert generation == {
            "date": "2026-12-01",
            "days": 7,
            "target": 1800,
            "planningMode": "GENERAL_REFERENCE",
        }
        assert "kiểm tra và xác nhận" in first.answer

        follow = service.chat(
            ChatRequest(
                message="2026-12-08, 1700 kcal",
                session_id=first.session_id,
                local_date="2026-11-27",
                save_history=False,
            ),
            owner,
            auth,
        )
        assert follow.meal_result["generation"] == {
            "date": "2026-12-08",
            "days": 7,
            "target": 1700,
            "planningMode": "GENERAL_REFERENCE",
        }
        # Chat produces a prefilled handoff only; no generation/apply API is called.
        assert all(call.method == "GET" for call in calls)
        assert calls and all(call.headers["authorization"] == auth for call in calls)
    finally:
        service.meals.close()
        gateway.close()


def test_chat_hands_off_type_2_generation_and_blocks_other_conditions(tmp_path):
    service, gateway, _ = service_for_missing_plan(tmp_path)
    try:
        supported = service.chat(
            ChatRequest(message="Tạo thực đơn cho người đái tháo đường típ 2 ngày mai", save_history=False),
            "generation-owner", "Bearer fixture-token",
        )
        assert supported.meal_result["generation"]["planningMode"] == "MEDICAL"
        outside = service.chat(
            ChatRequest(message="Tạo thực đơn cho người tiểu đường típ 2 kèm gout", save_history=False),
            "generation-owner", "Bearer fixture-token",
        )
        assert "ngoài phạm vi" in outside.answer
        assert "generation" not in outside.meal_result
    finally:
        service.meals.close()
        gateway.close()


def test_chat_clarifies_unavailable_budget_request_without_generation_card(tmp_path):
    service, gateway, calls = service_for_missing_plan(tmp_path)
    try:
        response = service.chat(
            ChatRequest(
                message="Tạo thực đơn bình dân khoảng 50k một ngày",
                local_date="2026-11-27",
                save_history=False,
            ),
            "generation-owner",
            "Bearer fixture-token",
        )
        assert response.status == "needs_clarification"
        assert response.meal_result is None or response.meal_result.get("generation") is None
        assert "giá" in response.answer or "ngân sách" in response.answer
        assert all(call.method == "GET" for call in calls)
    finally:
        service.meals.close()
        gateway.close()


@pytest.mark.parametrize(("message", "days", "start"), [
    ("Lên thực đơn bảy ngày từ 01/12/2026", 7, "2026-12-01"),
    ("Tạo thực đơn từ 29/12 đến 4/1", 7, "2026-12-29"),
    ("Tạo thực đơn từ 01/12 đến hết ngày 07/12", 7, "2026-12-01"),
    ("Tạo thực đơn cho ngày mai", 1, "2026-11-28"),
    ("Lên thực đơn một tuần bắt đầu từ thứ Hai", 7, "2026-11-30"),
    ("Tạo thực đơn cho cả tuần từ Chủ nhật", 7, "2026-11-29"),
    ("Tạo thực đơn cho thứ Hai tuần sau", 1, "2026-11-30"),
    ("Tạo thực đơn ba ngày", None, None),
    ("Tạo thực đơn hai bữa", None, None),
    ("Tạo thực đơn 7 ngày từ 01/12 đến 03/12", None, None),
])
def test_generation_interprets_vietnamese_duration_and_interval(tmp_path, message, days, start):
    service, gateway, calls = service_for_missing_plan(tmp_path)
    try:
        reply = service.chat(ChatRequest(message=message, local_date="2026-11-27"),
                             "owner", "Bearer test")
        card = (reply.meal_result or {}).get("generation")
        if days is None:
            assert reply.status == "needs_clarification" and card is None
        else:
            assert (card["days"], card["date"]) == (days, start)
        assert all(call.method == "GET" for call in calls)
    finally:
        gateway.close()


def test_correcting_duration_preserves_valid_settings(tmp_path):
    service, gateway, _ = service_for_missing_plan(tmp_path)
    try:
        first = service.chat(ChatRequest(message="Tạo thực đơn ba ngày từ 05/12, 1700 kcal, phổ thông",
                                         local_date="2026-11-27"), "owner", "Bearer test")
        assert "generation" not in first.meal_result
        second = service.chat(ChatRequest(message="Vậy bảy ngày nhé", session_id=first.session_id,
                                          local_date="2026-11-27"), "owner", "Bearer test")
        assert second.meal_result["generation"] == {"days": 7, "date": "2026-12-05",
                                                    "target": 1700, "planningMode": "GENERAL_REFERENCE"}
    finally:
        gateway.close()

def test_chat_refines_pending_weekday_and_planning_mode(tmp_path):
    service, gateway, calls = service_for_missing_plan(tmp_path)
    try:
        messages = ["Tạo thực đơn 7 ngày, 1800 kcal", "Bắt đầu từ thứ Hai nhé",
                    "Đổi sang chế độ phổ thông nhé"]
        session = None
        for message in messages:
            reply = service.chat(ChatRequest(message=message, session_id=session, local_date="2026-11-27"),
                                 "owner", "Bearer test")
            session = reply.session_id
        assert reply.meal_result["generation"] == {"days": 7, "date": "2026-11-30",
                                                   "target": 1800, "planningMode": "GENERAL_REFERENCE"}
        assert all(call.method == "GET" for call in calls)
    finally:
        gateway.close()


def test_saved_edit_replaces_action_and_duplicate_confirmation_is_idempotent(monkeypatch):
    db = MagicMock()
    history = PostgresHistory(None, "test")
    monkeypatch.setattr(history, "connect", lambda: nullcontext(db))
    response = {"answer": "Xem trước thay đổi", "meal_result": {"editor": {
        "planId": "42", "baseVersion": 2, "itemIds": ["i1"]}}}
    db.execute.return_value.fetchone.return_value = (response,)
    plan = SimpleNamespace(id="42", version=3, date=date(2026, 12, 1),
                           items=[SimpleNamespace(id="i1", name="Món đã lưu", amount=1.5, unit="serving")])
    receipt = MealConfirmation(plan_id="42", version=3, item_id="i1")
    history.confirm_meal("owner", "session", "message", plan, receipt)
    assert response["answer"] == "Đã lưu Món đã lưu, 1.5 suất."
    assert response["meal_edit_cancelled"] is True
    assert response["meal_result"]["context"] == {"plan_id": "42", "plan_version": 3}
    assert "editor" not in response["meal_result"]
    history.confirm_meal("owner", "session", "message", plan, receipt)
    updates = [call for call in db.execute.call_args_list if call.args[0].startswith("UPDATE")]
    assert len(updates) == 1


def test_saved_confirmation_rejects_missing_turn_and_stale_plan(monkeypatch):
    db = MagicMock()
    history = PostgresHistory(None, "test")
    monkeypatch.setattr(history, "connect", lambda: nullcontext(db))
    plan = SimpleNamespace(id="42", version=4)
    receipt = MealConfirmation(plan_id="42", version=3)
    db.execute.return_value.fetchone.return_value = None
    with pytest.raises(PermissionError):
        history.confirm_meal("owner", "session", "message", plan, receipt)
    db.execute.return_value.fetchone.return_value = ({"meal_result": {"generation": {"days": 1}}},)
    with pytest.raises(ValueError, match="Phiên bản"):
        history.confirm_meal("owner", "session", "message", plan, receipt)
    assert all("UPDATE messages" not in call.args[0] for call in db.execute.call_args_list)
