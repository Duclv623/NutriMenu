"""Interpret settings the connected daily and weekly planner can actually use."""
import re
from datetime import date, timedelta

from rag_app.retrieval import fold


CREATE_MENU = re.compile(
    r"\b(?:tao|sinh|lap|len|xay dung|goi y|soan)(?: (?:lai|giup|cho|minh|toi|em|mot|moi|1|cai))* "
    r"(?:thuc don|menu|ke hoach (?:bua an|an uong))\b"
)
WEEKDAY = re.compile(r"\bthu (hai|ba|tu|nam|sau|bay|[2-7])\b|\bchu nhat\b")
WEEK_DURATION = re.compile(r"\b(?:mot|ca|1) tuan\b")
TYPE_2 = re.compile(r"\b(tieu duong|dai thao duong|dtd) (?:tip|tuyp|tiep|type|loai) 2\b")
MEDICAL_MENU = re.compile(r"\b(?:benh ly|kiem tra gi/gl|tieu duong|dai thao duong|kiem soat duong huyet)\b")
UNSUPPORTED_CONDITION = re.compile(
    r"\b(?:(?:tieu duong|dai thao duong|dtd) (?:tip|tuyp|tiep|type|loai) 1|"
    r"tieu duong thai ky|dai thao duong thai ky|tang huyet ap|roi loan mo mau|gout|suy than|benh than man)\b"
)


def plan_date(text, today):
    match = re.search(r"\b(\d{4})-(\d{1,2})-(\d{1,2})\b", text)
    if match:
        return date(*map(int, match.groups()))
    match = re.search(r"\b(\d{1,2})/(\d{1,2})(?:/(\d{4}))?\b(?!\s*(?:suat|phan|bat|chen)\b)", text)
    if match:
        day, month, year = match.groups()
        return date(int(year or today.year), int(month), int(day))
    weekdays = {"hai": 0, "2": 0, "ba": 1, "3": 1, "tu": 2, "4": 2, "nam": 3, "5": 3, "sau": 4, "6": 4, "bay": 5, "7": 5}
    weekday = WEEKDAY.search(text)
    next_week = re.search(r"\btuan (?:toi|sau)\b", text)
    if weekday:
        index = weekdays[weekday[1]] if weekday[1] else 6
        offset = 7 - today.weekday() + index if next_week else (index - today.weekday()) % 7
        return today + timedelta(days=offset)
    if next_week:
        return today + timedelta(days=7 - today.weekday())
    if re.search(r"\bhom qua\b", text):
        return today - timedelta(days=1)
    if re.search(r"\b(?:ngay kia|ngay mot)\b", text):
        return today + timedelta(days=2)
    if re.search(r"\bmai\b", text):
        return today + timedelta(days=1)
    if re.search(r"\b(?:hom nay|sang nay|trua nay|toi nay)\b", text):
        return today
    return None


DATE_TOKEN = r"(?:\d{4}-\d{1,2}-\d{1,2}|\d{1,2}/\d{1,2}(?:/\d{4})?)"
DATE_RANGE = re.compile(rf"\b({DATE_TOKEN})\s*(?:den(?: het)?|toi|[-–—])\s*(?:ngay )?({DATE_TOKEN})\b")
NUMBER_WORDS = {"mot": 1, "hai": 2, "ba": 3, "bon": 4, "tu": 4, "nam": 5,
                "sau": 6, "bay": 7, "tam": 8, "chin": 9, "muoi": 10}


def generation_settings(message, today, previous=None):
    text = fold(message)
    if UNSUPPORTED_CONDITION.search(text):
        return None, "Chế độ Bệnh lý chỉ hỗ trợ đái tháo đường típ 2. Yêu cầu vừa nêu nằm ngoài phạm vi tạo thực đơn."
    # The 2 in "típ 2 ngày mai" names the condition, not the number of days.
    text = TYPE_2.sub("dai thao duong", text)
    text = re.sub(r"(?<!thu )\b(" + "|".join(NUMBER_WORDS) + r")(?= (?:ngay|bua|phut|nguoi)\b)",
                  lambda m: str(NUMBER_WORDS[m[1]]), text)
    draft = dict(previous or {})
    interval = DATE_RANGE.search(text)
    try:
        requested_date = plan_date(interval[1] if interval else text, today)
        if interval:
            end = plan_date(interval[2], requested_date)
            if (end < requested_date and interval[2].count("/") == 1
                    and requested_date.month == 12 and end.month == 1):
                end = end.replace(year=end.year + 1)
            draft["days"] = (end - requested_date).days + 1
    except ValueError:
        return None, "Ngày bạn nhập chưa hợp lệ. Bạn muốn bắt đầu ngày nào (ngày/tháng/năm)?"
    if requested_date:
        draft["date"] = requested_date.isoformat()
    if count := re.search(r"\b(\d+) ngay\b", text):
        if interval and draft["days"] != int(count[1]):
            return None, "Số ngày và khoảng ngày bạn chọn chưa khớp. Bạn muốn tạo cho khoảng nào?"
        draft["days"] = int(count[1])
    elif not interval and (WEEK_DURATION.search(text) or (
        not WEEKDAY.search(text) and re.search(r"\btuan (?:toi|sau|nay)\b", text)
    )):
        draft["days"] = 7
    if target := re.search(r"\b(\d{1,2}(?:[., ]\d{3})|\d+)\s*(?:kcal|calo)\b", text):
        value = int(re.sub(r"\D", "", target[1]))
        if not 1000 <= value <= 3500:
            draft.pop("target", None)
            return draft, "Bộ tạo thực đơn nhận mục tiêu từ 1.000 đến 3.500 kcal/ngày. Bạn muốn nhập mục tiêu nào trong khoảng này?"
        draft["target"] = value
    if re.search(r"\b(?:pho thong|tham khao chung)\b", text):
        draft["planningMode"] = "GENERAL_REFERENCE"
    elif MEDICAL_MENU.search(text):
        draft["planningMode"] = "MEDICAL"
    if draft.get("days", 1) not in (1, 7):
        draft.pop("days", None)
        return draft, "Hệ thống tạo được 1 ngày hoặc 7 ngày liên tiếp. Bạn muốn chọn khoảng nào?"
    if re.search(r"\b(?:re|tiet kiem|ngan sach|gia tien|\d+\s*(?:k|nghin|ngan|dong|vnd))\b", text):
        return None, "Danh mục món hiện chưa có giá, nên mình chưa thể tạo thực đơn theo ngân sách. Bạn có muốn chọn ngày và mục tiêu kcal thay cho giới hạn chi phí không?"
    restrictions = re.sub(r"\b(?:4 bua|bon bua|(?:tranh|khong) lap mon trong ngay)\b", "", text)
    if re.search(r"\b(?:chay|khong (?:an|dung|chua)|khong (?:co |can )?bua phu|bo bua|tranh|di ung|\d+ (?:phut|bua|nguoi)|it muoi|it duong)\b", restrictions):
        return None, ("Mẫu đang tạo gồm bữa sáng, trưa, tối và bữa phụ. Điều kiện loại trừ món và dị ứng lấy từ hồ sơ đã lưu. "
                      "Mình chưa thể áp dụng đầy đủ điều kiện riêng bạn vừa nêu qua chat. Bạn có thể cập nhật hồ sơ hoặc điều chỉnh yêu cầu.")
    draft.setdefault("date", today.isoformat())
    draft.setdefault("days", 1)
    return draft, None
