# Danh mục NIN mở rộng 2026-11-26

Fixture này chỉ dùng nguồn NIN mới và kết quả OCR/ảnh đã thu thập, không bù món QA cũ. Mã mới `NIN_BULK_*` giữ riêng với 40 món `NIN_REAL_*` để không đổi ID lịch sử.

| Trạng thái | Số món |
|---|---:|
| Món nguồn duy nhất, có ảnh và metadata | 1.023 |
| Đủ điều kiện dữ liệu cho chế độ phổ thông/tham khảo | 628 |
| Được giữ để xem nhưng chưa đủ điều kiện lập thực đơn | 395 |
| Trong 628 món, có bằng chứng thành phần không gồm trứng và đậu nành | 94 |
| Đủ điều kiện dữ liệu cho chế độ bệnh lý | 5 |
| Có GI đo từ mẫu đã đối chiếu với món và khẩu phần | 0 |
| GL bằng 0 đã đối chiếu, GI không áp dụng | 5 |
| GI và GL chưa có đủ bằng chứng đối chiếu | 1.018 |

975 phản hồi OCR đã hoàn thành, được kiểm tra schema và hash ảnh; 40 công thức dùng đối chiếu nguồn đã làm trước đó; 8 ảnh trước đó đã xác nhận không có danh sách nguyên liệu. Các món chờ điều kiện dữ liệu có thể thiếu định lượng, không có công thức trên ảnh, thiếu chỉ số chính, chưa khớp cơ sở khẩu phần, hoặc còn mâu thuẫn nguồn cần xem lại.

| Vai trò | Đủ điều kiện phổ thông | Đồng thời có bằng chứng không trứng/đậu nành |
|---|---:|---:|
| Món chính tổng hợp | 258 | 2 |
| Tinh bột | 24 | 16 |
| Món đạm | 140 | 29 |
| Món rau | 30 | 11 |
| Canh | 19 | 1 |
| Ăn phụ | 157 | 35 |

Không biến canh có nước dùng/gia vị chưa rõ thành món an toàn dị ứng để lấp chỗ trống. Hệ thống cần kiểm tra khả thi theo mẫu bữa và dị ứng thực tế. Chế độ phổ thông không thay thế tư vấn điều trị.

## Rà soát GI/GL

- Các món chưa đối chiếu được GI của mẫu và carbohydrate khả dụng cùng khẩu phần giữ GI và GL trống. Chỉ tính GL khi có GI theo phép đo đã đối chiếu và lượng carbohydrate khả dụng đã xác minh cho khẩu phần đó, theo công thức GI × số gram carbohydrate khả dụng / 100.
- Thịt bò bắp luộc và thịt gà luộc có công thức một nguyên liệu đã được đối chiếu theo ảnh nguồn và carbohydrate khả dụng bằng 0. Lưu GI là `null`, trạng thái `NOT_APPLICABLE_ZERO_CARBOHYDRATE` và GL bằng 0.
- Ảnh nguồn của thịt bò bắp luộc cho thấy toàn bộ bảng thành phần chỉ ghi thịt bò bắp 50 g. Bộ lọc món không ăn dùng lần đối chiếu danh sách này. Bằng chứng về cơ sở khối lượng sống/chín và số suất vẫn giữ nguyên trạng thái.
- `glycemic-reference-review.json` gắn kết quả tra cứu với mã nguồn NIN và lưu giới hạn đối chiếu. Các ước tính từ bộ 40 món trước đây được giữ làm tham chiếu khi ảnh và danh tính khớp. Các giá trị tham chiếu chưa được dùng làm số đo GI của món NIN hoặc để tính GL từ Glucid chưa rõ định nghĩa.
- 53 món có trạng thái `LOW_CARB_GL_SCREENING`. Giá trị sàng lọc từ Glucid theo nguồn NIN và kịch bản GI 100 chỉ lưu trong metadata. Tám món có GI đo của mẫu nguồn nhưng còn chờ xác minh mẫu hoặc carbohydrate khả dụng của khẩu phần NIN.
- Để nhập kết quả đã đối chiếu, thêm `verifiedDish` vào bản ghi tham chiếu. Ghi `sourceImageSha256`, `matchRationale`, `availableCarbPerServingG`, `availableCarbSourceUrl` và `availableCarbBasis: VERIFIED_AVAILABLE_CARBOHYDRATE`. Bản ghi cần `referenceGi` từ phép đo có nguồn. Builder kiểm tra ảnh và dữ liệu carbohydrate cùng suất trước khi tính GL, sau đó kiểm tra các ràng buộc dữ liệu khác. Nếu số liệu carbohydrate khác NIN, cần đối chiếu lại cơ sở khẩu phần trước khi nhập.
- `integration-readiness.json` kiểm kê trạng thái GI và lý do chưa đủ dữ liệu Bệnh lý cho cả 1.023 món NIN. Danh mục sinh thực đơn hiện kết hợp các món đủ điều kiện từ NIN và các mẫu nghiên cứu nhập riêng.

Chạy `BackendNutriMenu/foodcatalogservice/scripts/audit_glycemic_bulk.py` để đối chiếu GI/GL cho bộ NIN và bộ mẫu thử đã duyệt dùng cho lập thực đơn. Tải các tài liệu theo tên và URL trong `SOURCE_URLS`, rồi chạy từ thư mục gốc với Python có `pypdf`.

```powershell
python BackendNutriMenu/foodcatalogservice/scripts/audit_glycemic_bulk.py --sources .runtime/bulk-glycemic --output .runtime/bulk-glycemic/NutriMenu2_GI_GL_1024_mon.json
```

Hồ sơ ghi mẫu theo tên hoặc theo nguyên liệu, GI nguồn, GL tính cho phần thử khi có cơ sở và GL danh nghĩa theo nhóm. Kết quả dò tên cần kiểm tra với mẫu thử và cơ sở khẩu phần trước khi duyệt. Số dòng có thể lặp nghiên cứu giữa các bảng. Script xuất hồ sơ đối chiếu và đọc GI/GL đã duyệt từ fixture.

## Mẫu thử đã công bố để rà dữ liệu Bệnh lý

Danh mục cũng có mẫu tra cứu độc lập từ phụ lục 1 của Atkinson và cộng sự (2021). Mỗi mục giữ tên mẫu gốc, số mục và trang PDF. Bộ dữ liệu chọn các nhóm thực phẩm chính, có phép thử trên ít nhất 10 người, đối chứng glucose, GI tối đa 55 và phần thử ghi đủ gram khối lượng lẫn carbohydrate khả dụng. Với các mẫu trùng tên và nước sản xuất, dùng kết quả có năm thử mới hơn. [Phụ lục 1](https://nutritotal.com.br/pro/wp-content/uploads/2021/09/Tabela1_IG.pdf)

GL tra cứu tính cho đúng phần thử bằng GI × gram carbohydrate khả dụng ÷ 100. Giá trị này gắn với mẫu thử đã công bố. Mục tra cứu hiện thiếu các số liệu khác cần cho bộ giải hoặc thông tin dị ứng. Bộ giải chỉ nhận mẫu đã duyệt theo quy trình bên dưới.

```powershell
python BackendNutriMenu/foodcatalogservice/scripts/build_atkinson_reference_catalog.py .runtime/bulk-glycemic/atkinson-table1.pdf --check
```

- `published-glycemic-samples.json` ghi riêng tên mẫu, nguồn, vị trí trong bài, GI trên thang glucose, lượng carbohydrate khả dụng và GL tính cho đúng phần thử nếu có. Khối lượng trong nghiên cứu có thể là lượng cân trước nấu hoặc thể tích thử. Dòng dữ liệu lưu mô tả cơ sở của từng mẫu.
- Danh mục `../published-gi/source-import.json` nhận riêng mẫu có GI và dinh dưỡng theo cùng báo cáo. Hồ sơ GIL-1747 cung cấp GI 38, 25 g carbohydrate khả dụng cho 37,3 g mì cân trước luộc, và nhãn chất dinh dưỡng ở trang 14. GL theo phần thử là 9,5. Mẫu chứa trứng và lúa mì. Danh sách tránh dị ứng loại cả trường hợp chưa xác nhận.
- Hai mẫu Atkinson được bổ sung cùng mã tra cứu sau khi đối chiếu tên sản phẩm, cách chuẩn bị và lượng carbohydrate trên nhãn hiện hành. Đậu gà Edgell để ráo có GI 35 và GL 8,75 theo phần thử 131,6 g. Đậu Hà Lan McCain làm chín bằng lò vi sóng có GI 42 và GL 10,5 theo phần thử 238,1 g. Số chất khác được quy đổi từ nhãn về phần thử và ghi nguồn theo từng trường. Đối chiếu dị ứng dựa trên thành phần và cảnh báo công bố của sản phẩm. Hai mẫu là thực phẩm riêng có nguồn, không dùng các số này cho món NIN.
- Mẫu Bệnh lý của trang lập thực đơn có bốn bữa. Bữa trưa và bữa tối có từ 0 đến 1 món canh; các giới hạn GI, GL cùng các nhóm món còn lại giữ theo mẫu bốn bữa.
- Tổng danh mục cho bộ sinh Bệnh lý có 16 ứng viên, gồm 11 mẫu có GI đo và 5 món thịt luộc NIN có GL bằng 0. Thịt lợn ba chỉ luộc bổ sung bằng chứng carbohydrate và chất xơ từ PhilFCT. Thịt lợn nạc vai và thịt lợn thăn có bằng chứng từ USDA. Các số liệu đã ghi ở nguồn NIN như năng lượng và khối lượng thành phần được giữ theo ảnh nguồn.
- Các mẫu bổ sung gồm cháo yến mạch cắt hạt, chuối plantain xanh luộc, đu đủ chín cắt miếng và lê Williams còn giòn. Bằng chứng dị ứng ghi theo thành phần đã đối chiếu hoặc nhãn nhà sản xuất. Ví dụ, bằng chứng lúa mì của yến mạch giữ chưa xác nhận.
- GI và lượng carbohydrate khả dụng dùng kết quả theo phần thử. Các trường đánh dấu `SCALED_REFERENCE_COMPOSITION` dùng số liệu quy đổi từ bảng thành phần, có URL riêng trong `perFieldEvidence`. Ví dụ, natri của đậu lăng lấy từ mục đậu lăng luộc không muối của USDA. Hệ thống giữ rõ cơ sở của từng số và cách chuẩn bị theo mẫu.
- Mẫu được đưa vào danh mục sinh thực đơn sau khi xác định rõ danh tính, cách chế biến, khẩu phần, các chất solver cần và dị ứng. Các mục chưa duyệt giữ ở hồ sơ nghiên cứu. Một số mẫu có cùng nhãn hiệu nhưng khác công thức. Minh chứng GI gắn với từng công thức đã đo.
- Từ thư mục gốc, `python scripts/verify_catalog.py` kiểm tra danh tính, số liệu quy đổi và công thức GL. `SourceCatalogCandidateHttpTest#candidateEndpointHonorsEverySupportedCombinationOfAllergens` gọi API ứng viên cho 256 tổ hợp dị ứng. `WeeklyNinSourceTest#personalMedicalPlansUseRealFoodsAcrossAllergyProfiles` chạy luồng cá nhân cho các tập ứng viên khác nhau và kiểm tra số bộ món khác nhau trong tuần.

## Bằng chứng và giới hạn

- Giữ nguyên mọi số hợp lệ đã có trong nguồn. Mảng `nutritional_components` và `total_energy` gốc luôn có trong `qualityJson.sourceNutritionUnmodified`, kể cả đơn vị bất thường hoặc ô chưa biết.
- Giữ toàn bộ Glucid làm carbohydrate bảo thủ, không tự trừ chất xơ. Không tự điền 0 cho GI, GL, cholesterol, chất xơ, purine hay chất béo bão hòa còn thiếu.
- Chỉ dùng tham chiếu nguyên liệu đã duyệt trước đó khi tên và trạng thái thực phẩm khớp chính xác; không áp số liệu nguyên liệu sống cho thành phần ghi đã nấu. Nếu một thành phần chưa có tham chiếu phù hợp, phép cộng ước tính bị bỏ và ô vẫn chưa biết. Không dùng dinh dưỡng của món QA.
- Điều kiện phổ thông yêu cầu có công thức đọc được, lượng gram dương, đủ năng lượng/đạm/béo/carbohydrate/natri, ảnh nguồn có heading nguyên liệu/khẩu phần và năng lượng khớp API trong 0.11 kcal. Đây là suy luận cho demo từ nguồn, không phải phép đo xác nhận rằng mọi chỉ số đều có cùng cơ sở khẩu phần. Không mặc định 100 g.
- Một vài chênh lệch làm tròn nhỏ giữa tổng kcal dòng và kcal trên ảnh được giữ dưới dạng ghi chú, không sửa số nguồn. Ảnh bị cắt mất dòng, lượng chưa đọc được, trùng hàng đáng ngờ hoặc sai cơ sở khẩu phần vẫn bị chặn.
- `rawWeightG` là tên trường có sẵn của ứng dụng. Trong fixture này, nó biểu diễn **gram đúng như nguồn, sống hoặc chín như tên ghi**, không có nghĩa mọi thành phần đều sống. Không cộng các gram đó thành khối lượng món chín; khối lượng chín vẫn null.
- Nếu nhiều dòng có cùng toàn bộ tên nguồn và trạng thái chế biến, ledger lưu tổng gram để đáp ứng khóa duy nhất của database. Các dòng OCR gốc vẫn giữ nguyên. Khác tên/English gloss/trạng thái chế biến thì giữ danh tính riêng.
- Khẩu phần được nhân tuyến tính từ phần nguồn: món thông thường 0.5–3 phần, ăn phụ 0.5–4 phần, sushi 1–12 miếng nguồn. Không tự đổi một miếng thành một suất lớn.
- `perAllergenEvidence` ghi riêng `PRESENT`, `ABSENT_CONFIRMED` hoặc `UNKNOWN` cho từng loại trứng, đậu nành, hải sản, lạc và sữa. Nước dùng, sốt, gia vị pha, thực phẩm chế biến không rõ thành phần, bột pha chưa rõ và dầu thực vật chưa rõ loại được giữ chưa biết ở những dị ứng liên quan. Muối vừng chưa rõ công thức không được xác nhận không lạc. Cờ tổng quát không được ghi đè trạng thái chưa biết của từng dị ứng.
- Bằng chứng không có dị ứng chỉ nói về danh sách/thực phẩm đã đọc, không phải chứng nhận nhà sản xuất hoặc bảo đảm không nhiễm chéo.

## Ảnh

Đã xác minh hash của 1.023 ảnh gốc và 1.023 ảnh crop. Có 1.017 crop nằm trong giới hạn ảnh nguồn; crop `READY` và có bounds hợp lệ mới được chọn. Crop chưa duyệt hoặc bounds không hợp lệ dùng ảnh nguồn gốc. `imageUrl` vẫn là URL chính thức để giao diện khớp danh tính, không thay bằng ảnh không cùng món. Metadata crop và hash đều còn trong `qualityJson.dishPhoto`.

## Tái tạo và kiểm tra

```powershell
chatbot/.venv/Scripts/python.exe foodcatalogservice/scripts/build_nin_bulk_catalog.py
chatbot/.venv/Scripts/python.exe foodcatalogservice/scripts/build_nin_bulk_catalog.py --check
chatbot/.venv/Scripts/python.exe -m unittest discover -s foodcatalogservice/scripts/tests -p test_nin_bulk_catalog.py -v
```

Không cần mạng hoặc gọi LLM để dựng lại. `--check` so sánh các artifact đã xuất với các đầu vào/hash hiện tại.

- `nin-source-import.json`: fixture schema 1 cho importer, dataset ID `nin-bulk-20261126`.
- `integration-readiness.json`: điều kiện phổ thông, lý do chưa đủ, vai trò, chỉ số còn thiếu và bằng chứng dị ứng theo từng món.
- `input-provenance.json` lưu hash ảnh gốc/crop, phản hồi OCR, metadata và script dựng.
- `database-boundary-audit.json`: kiểm tra độ dài trường và miền số từ các annotation `@Column` thực tế; có kiểm thử hồi quy cho trường `nutrition_basis` tối đa 50 ký tự. Dinh dưỡng nguồn hiện không có giá trị vượt scale database.

Đợt API báo 1.024 dòng nhưng có một dòng trùng hoàn toàn, nên chỉ có 1.023 danh tính duy nhất. Tất cả phản hồi gốc và provenance vẫn ở staging; `sourceEnumerationComplete=false` giữ cảnh báo chưa chứng minh được đã liệt kê toàn bộ danh tính nguồn. Không bịa món thứ 1.024. Builder chỉ xuất file; trạng thái áp dụng database và chạy demo phải được kiểm tra riêng trên hệ thống đang chạy.
