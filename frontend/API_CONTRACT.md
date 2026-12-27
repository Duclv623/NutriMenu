# Frontend integration contract

Frontend calls Java Gateway on /api. Authentication uses User Service CSRF + JWT;
frontend adapts fullName and the wrapped login response. Profile, catalog and meal-plan screens use separate domain endpoints. Gateway verifies the JWT before forwarding protected requests.
RAG uses /api/chatbot/* -> chatbot /api/*. See ../BackendNutriMenu/gateway/README.md.
Favorite removal and explicit versioned regeneration are supported. Arbitrary savePlan is not exposed.

`planningMode` is required when generating: `GENERAL_REFERENCE` or `MEDICAL`.
`POST /meal-plans/generate-weekly` accepts the same input as daily generation; `date` is the first day.
It returns seven `Plan` objects, preserves the source profile version and writes the week in one transaction.
All seven dates must be empty. Weekly creation rejects replacement intent and never overwrites existing days.
`replacementConfirmed` is optional for new plans and defaults to `false`; it must be `true` for replacement.
`GET /meal-plans/capabilities` includes `weeklyGeneration`; the personal planner shows 1/7-day choices when enabled.
The weekly request timeout is 90 seconds; the Java gateway allows 95 seconds.
Regeneration additionally requires `replacePlanId`, `baseVersion` and `replacementConfirmed=true`.
The optimizer archives the previous revision atomically; locked/completed items block replacement.
`PUT /me/meal-logs` returns the refreshed `Plan`, including its new version.
Source nutrients, serving weights and ingredient grams can be `null`; unknowns stay unknown.
`ingredientBasis="source"` and `sourceAmountText` preserve the original source units/quantity notes.
New production choices use `NIN_BULK_*`; historical foods remain readable through their IDs.

Navigation retains an account-scoped in-memory resource cache. Personal resources are fresh for 30 seconds,
catalog data for 5 minutes; expired cached pages stay visible while revalidation runs. Missing resources
are loaded once with concurrent request deduplication, and remaining page datasets are warmed after first paint.
Mutations update the cache and invalidate older reads; login/logout clears the account cache. A late 401
for a previous JWT cannot clear the current JWT session. Explicit reload forces a refresh.
Display categories and allergen labels are Vietnamese; raw `Food.role` and allergen codes stay unchanged for API rules.

## Personal plan, profile and catalog fields

| JSON field | Type | Unit | Nullability and meaning |
|---|---|---|---|
| energyKcal | number | kcal | Required in UI nutrition. Energy per catalog serving or per complete plan item. |
| netCarbG | number or null | g | Carbohydrate value used by the optimizer. For NIN dishes of unspecified Glucid definition, this retains the full source value. |
| totalCarbG | number or null | g | Catalog detail only. See source quality metadata for the definition of a reported NIN value. |
| carbohydrateDefinition | string or null | none | Metadata for plan items. Values starting with UNSPECIFIED_SOURCE_GLUCID are labeled Glucid theo nguồn NIN. |
| proteinG, fatG, fiberG | number or null | g | Unknown values remain null. |
| sodiumMg | number or null | mg | Unknown values remain null. |
| dishId | string | identifier | Required on plan items and swap requests. References the catalog dish. |
| servingMultiplier | number | standard servings | Required. Swap accepts 0.5 to 12 in half-serving units, within the dish’s min, max and step rules. Item nutrition already includes this factor. |
| locked | boolean | none | Required. Whether this item is locked. |
| activityLevel | string | enum | sedentary, light, moderate, active, very_active. Empty string for an unset profile. |
| excludedFoods | string[] | user terms | Profile response uses an array. Terms may identify dishes or ingredients. |
| meal | string | enum | breakfast, lunch, dinner, snack in the personal plan. |
| profileVersion | integer | revision | Required. Profile revision used to generate the plan. |
| version, baseVersion | integer | revision | Personal plan revision and the revision supplied for edits, respectively. |

The chatbot snapshot uses its existing Python contract. Its carbohydrateG receives netCarbG and its recipeId receives dishId.

## Quy ước

- API mặc định `/api`, proxy dev tới gateway 8080. Frontend không gọi thẳng RAG 8000 hoặc Java.
- JSON UTF-8, camelCase; enum theo `src/types.ts`.
- Xác thực qua cookie HttpOnly hoặc bearer JWT do backend cấp. Không dùng danh tính demo để xác thực server.
- Đơn vị dinh dưỡng: `energyKcal` kcal, `netCarbG/proteinG/fatG/fiberG` g, `sodiumMg` mg. `Food.nutrition` cho **một khẩu phần công thức**. Không trộn số liệu trên 100g với số liệu mỗi phần.
- `Food.ingredients[].grams` là gram cho một khẩu phần. `PlanItem.servingMultiplier` là hệ số phần; gram và dinh dưỡng nhân cùng hệ số này. Phải chuẩn hóa trạng thái sống/chín trên backend. Schema UI hiện chỉ dùng dữ liệu đã đủ, không thay giá trị thiếu bằng 0.
- Lỗi `{ "message": "..." }`, hoặc `{ "detail": "..." }` / `{ "detail": { "code": "...", "message": "..." } }`.
- 401 hết phiên; 403 không có quyền; 409 xung đột phiên bản; 422 không hợp lệ; 429 quá hạn mức; 503 dịch vụ chưa sẵn sàng.
- Frontend timeout thông thường 30 giây, chat 90 giây. Hợp đồng hiện chờ solver đồng bộ. Nếu giải lâu, backend/frontend cần bổ sung job API, polling và hủy job; chưa triển khai luồng này.

## Gateway

| Method | Path | Dữ liệu / kết quả |
|---|---|---|
| POST | `/auth/login` | `{email,password}` → `{user,accessToken?}` |
| POST | `/auth/register` | `{name,email,password}` → `{user,accessToken?}` |
| POST | `/auth/logout` | Hủy phiên server, 204 |
| GET | `/me/profile` | Profile |
| GET | `/foods`, `/foods/:id` | Catalog dishes with recipe and nutritional details |
| GET | `/me/favorites`, `/me/shopping-list`, `/me/check-ins` | Account-specific lists |
| GET | `/meal-plans`, `/meal-plans/capabilities` | Owned plans with item completion status, or available operations |
| PUT | `/me/profile` | `Profile` → `Profile` có version mới; kiểm tra version hiện tại |
| POST | `/meal-plans/generate` | `{date,target,snacks,maxMinutes,excludeRepeat,profileVersion}` → `Plan` |
| POST | `/meal-plans/:id/swap-preview` | `{baseVersion,itemId,dishId,servingMultiplier,profileVersion}` → `Plan` có `changeSignature`, `validationPassed`; chưa lưu |
| POST | `/meal-plans/:id/swap` | `{baseVersion,itemId,dishId,servingMultiplier,profileVersion,previewSignature}` → `Plan` đã kiểm tra/giải lại |
| DELETE | `/meal-plans/:id` | 204 |
| PATCH | `/meal-plans/:id/items/:itemId/lock` | `{baseVersion,locked}` → Plan từ Optimizer |
| PUT/DELETE | `/me/favorites/:dishId` | 204 |
| PUT | `/me/meal-logs` | `{key,completed}`; key UI là `planId:itemId` |
| PUT | `/me/shopping-list` | `{checkedIds:string[]}`; key là `planId:ingredientId` |
| POST | `/me/check-ins` | `CheckIn` → `CheckIn` |
| DELETE | `/me/check-ins/:id` | 204 |

Frontend nạp tài nguyên theo từng trang. Khi mở thực đơn cũ, frontend lấy thêm chi tiết của các món đã rời danh mục hoạt động.

Backend chịu trách nhiệm tính mục tiêu hợp lệ, xử lý mọi dị ứng/hạn chế và xác nhận phạm vi. `target` frontend gửi là mong muốn, không phải chỉ định được chấp nhận mặc định. Giữ món phải được gửi hoặc đọc từ plan hiện tại theo ngày; backend không bỏ ràng buộc bắt buộc khi vô nghiệm. API swap nhận ID món + số phần như một yêu cầu; server quyết định có chấp nhận hay giải lại, không lưu trực tiếp số client tự tính.

## Kết quả CP-SAT

```json
{
  "id": "plan-123",
  "date": "2026-11-10",
  "profileVersion": 3,
  "version": 1,
  "dataMode": "api",
  "solverStatus": "FEASIBLE",
  "target": 1800,
  "createdAt": "2026-11-10T12:00:00Z",
  "notes": [],
  "items": [{ "id": "item-1", "dishId": "food-1", "meal": "breakfast", "servingMultiplier": 1, "locked": false }]
}
```

Ví dụ chỉ minh họa cấu trúc; target không phải khuyến nghị. `INFEASIBLE`, `UNKNOWN`, `MODEL_INVALID` có thể trả `items: []` và lý do trong `notes`. UI không hiển thị chúng như thực đơn dùng được. `NOT_RUN` dành cho fixture. `OPTIMAL`/`FEASIBLE` chỉ được dùng khi backend thật trả về sau kiểm tra. Mọi dishId trong plan phải có trong danh sách món đã tải; thiếu món phải báo lỗi thay vì coi dinh dưỡng bằng 0.

Schema hiện có của chatbot dùng `MealSnapshot` khác schema UI này: `energyKcal`, `carbohydrateG`, `mealType=BREAKFAST`, `amount`, `unit`, phiên bản catalog và nguồn. Backend/adapter phải ánh xạ rõ đơn vị, trường và ID; **không gán nguyên JSON MealSnapshot vào Plan của UI**. Hợp đồng chatbot gốc: `../ai-service/contracts/meal-service.schema.json`.

## RAG đã có

Prefix RAG của frontend là `/api/chatbot`, qua gateway tới FastAPI `http://127.0.0.1:8000/api`. Phiên được gateway xác thực; chatbot dùng API nội bộ xác minh owner và đọc MealSnapshot.

| Method | Path | Mục đích |
|---|---|---|
| GET | `/status` | Kiểm tra chỉ mục, provider và kết nối thực đơn |
| GET | `/meal-context` | Hồ sơ/thực đơn theo danh tính backend |
| POST | `/chat` | `{message,session_id?,save_history,local_date?,meal_context?:{plan_id,plan_version?,item_id?}}` |
| POST | `/feedback` | `{message_id,rating:"helpful"\|"not_helpful"}` |
| DELETE | `/sessions/:id` | Xóa hội thoại theo owner |
| GET | `/sessions` | Danh sách hội thoại đã lưu thuộc owner |
| GET | `/sessions/:id` | Các lượt `{id,question,response,created_at}` của hội thoại |
| GET | `/documents/:id/...` | Xem tài liệu qua URL trả trong citation |

Response chat giữ snake_case như chatbot hiện tại: `session_id,message_id,answer,citations,warnings`. Adapter ánh xạ về kiểu UI, giữ session để hỏi tiếp. Chỉ gửi plan_id từ backend thật; không gửi id fixture. Citation được render bằng text React, không chèn HTML tùy ý; chỉ mở URL http/https. Khi lưu chat bật, server còn áp dụng retention và owner của riêng chatbot.

Không triển khai refresh-token hoặc thay đổi mật khẩu trong frontend này vì nhóm chưa thống nhất hợp đồng tương ứng. Khi backend trả 401, UI đưa người dùng về đăng nhập. Backend production vẫn phải xác minh JWT và phân quyền độc lập.

## Chi tiết hợp đồng hiện đang dùng cho đổi món và chatbot

Plan.version là version Optimizer + 1; profileVersion vẫn từ User Service và metadata gắn lúc tạo. Preview trả `changeSignature` và `validationPassed`; apply nhận `previewSignature`. Chỉ phía server quyết định tính hợp lệ. Năng lượng/macro là mục tiêu mềm của solver, không được hiểu validationPassed là đạt đúng từng gram hoặc đã được thẩm định y khoa. Plan cũ thiếu policy bị 409 yêu cầu tạo lại. Xem schema upgrade và hướng dẫn restart trong gateway/README.md.

Food có `role`, `servingRules: {min,max,step}` theo số suất, `steps` và `preparationGuideKind`. Giá trị method_based là gợi ý từ nguyên liệu/phương pháp, không phải công thức hoàn chỉnh đã kiểm chứng. Không có thời gian nấu thì minutes=null.

`GET /api/chatbot/meal-context?plan_id=...` xuất `{dataMode:"http", profile, plan}`. `dataMode` camelCase khác trường Python nội bộ `data_mode`. Frontend chỉ cho hỏi thực đơn thật khi mode=http và plan.id trùng lựa chọn; không dùng data mock để vượt qua lỗi kết nối.
## Handoff từ chat sang bảng chỉnh sửa

Trong chế độ HTTP, yêu cầu tạo trả về `meal_result.view="generate"` và bản nháp `generation:{date,days,target?,planningMode?}`. Ngày tương đối dùng `local_date` của trình duyệt. Người dùng kiểm tra thiết lập và xác nhận ngay trong chat qua biểu mẫu dùng chung với trang Thực đơn. Biểu mẫu gọi `POST /api/meal-plans/generate` cho một ngày hoặc `POST /api/meal-plans/generate-weekly` cho bảy ngày. Việc tạo thẻ không ghi thực đơn. Sau khi máy chủ trả kết quả, chat chọn thực đơn vừa lưu để hỏi tiếp.

Thẻ đổi món có thể mang thêm `keepDish`, `servingDirection`, `servingFactor`, `nutrientDirections` và `wholeDay`. Client lọc món và khẩu phần, rồi đối chiếu số liệu xem trước từ máy chủ trước khi cho lưu.

`meal_result.editor` có `{planId,baseVersion,itemIds,instruction,excludedTerms?,preferredTerms?,requestedServings?}`. `preferredTerms` lọc tên món thay thế theo yêu cầu, giữ dấu để phân biệt cá và cà; không tự chọn hoặc lưu món. Không dùng trường này như một proposal đã được solver kiểm tra. Client phải khớp đúng plan/version, chọn catalog item/khẩu phần và dùng `/swap-preview` rồi `/swap` với previewSignature như luồng Meal Planner. Không gọi endpoint apply-swap cũ cho thẻ editor này. `meal_edit_cancelled=true` hủy thẻ/proposal cũ trên UI. Các cảnh báo vẫn được giữ trong phần Lưu ý có thể mở rộng.

Request chat hỗ trợ AbortSignal; hủy chờ không giữ trạng thái busy hoặc cho phản hồi cũ ghi đè hội thoại mới. Lỗi 429 giữ Retry-After để hiển thị thời gian gửi lại. Kiểm tra meal-context có bucket rate limit riêng với câu hỏi.
