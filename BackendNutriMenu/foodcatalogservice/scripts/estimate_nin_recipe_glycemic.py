"""Audit every NIN recipe. Calculations here are research estimates, never solver inputs."""

import argparse
import csv
import hashlib
import json
import re
import unicodedata
from collections import Counter, defaultdict
from decimal import Decimal, ROUND_HALF_UP
from pathlib import Path

ROOT = Path(__file__).resolve().parents[3]
CATALOG = ROOT / "BackendNutriMenu/foodcatalogservice/src/main/resources/catalog"
BULK = CATALOG / "nin-bulk-20261126"
STRUCTURED = ROOT / "ai-service/data/structured"
ATKINSON = "https://doi.org/10.1093/ajcn/nqab233"
CHAN = "https://doi.org/10.1038/sj.ejcn.1601265"
FCT = "https://www.fao.org/fileadmin/templates/food_composition/documents/pdf/VTN_FCT_2007.pdf"
NIN_FOODS = "https://viendinhduong.vn"
NRI = "https://viendinhduongtphcm.org/Media/Tai_lieu_chuyen_mon/Dinh_duong_noi_khoa/GI_GL.pdf"

# (Exact Vietnamese aliases, preparation, supplementary Table 1 sample numbers, compatible weighed basis).
# A cooked GI test does not imply that the reported test weight is cooked.
SAMPLE_MATCHES = (
    ("Ổi|Ổi tươi", "raw", (1131,), True),
    ("Đu đủ|Đu đủ chín", "raw", (1153,), True),
    ("Dưa hấu", "raw", (1145, 1146, 1147, 1148), True),
    ("Lê", "raw", (1160, 1161), True),
    ("Nho|Nho ngọt|Nho tươi", "raw", (1133, 1134, 1135), True),
    ("Đào|Đào tươi", "raw", (1155,), True),
    ("Dứa|Dứa tươi|Thơm tươi|Khóm", "raw", (1164,), True),
    ("Na|Quả na", "raw", (1098,), True),
    ("Vải|Vải tươi", "raw", (1138,), True),
    ("Quýt", "raw", (1140,), True),
    ("Chuối tây|Chuối tiêu|Chuối chín", "raw", (1088, 1089, 1090, 1091), True),
    ("Cà rốt|Cà rốt luộc", "boiled", (1804,), True),
    ("Bí đỏ|Bí ngô|Bí đỏ luộc", "boiled", (1799, 1800), True),
    ("Khoai lang|Khoai lang luộc|Củ khoai lang luộc", "boiled", (1889, 1893, 1895), True),
    ("Khoai lang|Khoai lang nướng|Khoai lang mật nướng", "roasted", (1874, 1875, 1876), True),
    ("Chuối xanh|Chuối xanh luộc", "boiled", (1790,), True),
    ("Khoai môn|Khoai môn luộc", "boiled", (1923,), True),
    ("Sữa bò tươi|Sữa tươi nguyên kem", "plain", (937,), True),
    ("Sữa chua không đường|Sữa chua không đường TH True Yogurt", "plain", (1046, 1047), True),
    ("Bánh mì|Bánh mỳ|Bánh mì trắng|Bánh mỳ trắng", "plain", (235, 240, 245, 264, 265), True),
    ("Cơm tẻ|Cơm trắng|Cơm", "plain", (634, 605, 614), False),
    ("Cơm tấm", "plain", (666,), False),
    ("Bún tươi|Bún gạo tươi|Bún", "plain", (1464,), False),
    ("Bún gạo khô|Bún khô", "dry", (1463, 1987), True),
    ("Miến đậu xanh", "dry", (1493,), True),
    ("Bỏng ngô|Bắp rang bơ", "plain", (1568, 1570, 1571), True),
    ("Đường|Đường kính|Đường trắng|Đường cát trắng", "plain", (1768, 1769, 1770, 1771, 1772), True),
)

# Same food class for research only. These values do not supply a carbohydrate density.
OTHER_GI = (
    ("Cam|Cam tươi", "raw", (43,), "https://doi.org/10.2337/dc08-1239", "Table 1, orange, raw"),
    ("Táo tây|Táo tây tươi", "raw", (36,), "https://doi.org/10.2337/dc08-1239", "Table 1, apple, raw"),
    ("Xoài|Xoài chín", "raw", (51,), "https://doi.org/10.2337/dc08-1239", "Table 1, mango, raw"),
    ("Sầu riêng", "raw", (49,), "https://apjcn.nhri.org.tw/server/APJCN/17/1/35.pdf", "Robert 2008, Tables 1–2"),
    ("Gạo nếp|Gạo nếp cái", "dry", (94,), CHAN, "Tables 1–2, glutinous rice"),
)

# Secondary Vietnamese source. These records supply GI but no carbohydrate density.
NRI_MATCHES = (
    ("Sắn luộc|Khoai mì luộc", "boiled", 46, "Khoai mì, luộc"),
    ("Khoai sọ|Khoai sọ luộc", "boiled", 55, "Khoai sọ, luộc"),
    ("Khoai mỡ|Khoai mỡ luộc", "boiled", 54, "Khoai mỡ, luộc"),
    ("Khoai từ|Khoai từ luộc", "boiled", 37, "Khoai từ, luộc"),
    ("Bắp Mỹ luộc|Bắp Mỹ", "boiled", 54, "Bắp Mỹ, luộc"),
    ("Khoai tây|Khoai tây luộc", "boiled", 78, "Khoai tây, luộc"),
    ("Khoai tây|Khoai tây chiên", "fried", 63, "Khoai tây, chiên"),
    ("Bánh phở|Bánh phở tươi", "plain", 40, "Bánh phở"),
    ("Bánh ướt", "plain", 38.7, "Bánh ướt"),
    ("Miến đậu xanh|Miến đậu xanh đã trụng", "plain", 39, "Miến đậu xanh đã trụng"),
    ("Cà rốt", "raw", 16, "Cà rốt, sống"),
    ("Đậu gà|Đậu gà luộc", "boiled", 28, "Đậu gà, luộc"),
    ("Đậu Hà Lan luộc|Hạt đậu Hà Lan", "boiled", 22, "Đậu Hà lan (hạt), luộc"),
    ("Đậu nành luộc|Hạt đậu nành luộc", "boiled", 18, "Đậu nành, luộc"),
    ("Đậu trắng luộc", "boiled", 14, "Đậu trắng, luộc (Đậu Tây)"),
    ("Bưởi|Bưởi tươi", "raw", 25, "Bưởi"),
    ("Kiwi|Quả kiwi", "raw", 53, "Kiwi"),
    ("Dâu tây", "raw", 40, "Dâu tây, Úc"),
    ("Quả anh đào|Anh đào", "raw", 63, "Quả anh đào chín"),
    ("Chà là tươi", "raw", 42, "Chà là tươi"),
    ("Nho khô không hạt", "dry", 56, "Nho khô không hạt"),
    ("Đào khô", "dry", 35, "Đào khô"),
    ("Mơ khô", "dry", 30, "Mơ khô"),
    ("Sữa bột tách béo|Sữa bột gầy", "plain", 37, "Sữa bột gầy"),
)

NO_CARB = {"nước", "nước lọc", "nước đun sôi", "dầu tv", "dầu ăn", "dầu thực vật", "dầu hỗn hợp", "muối", "muối ăn"}


def key(name):
    return " ".join(unicodedata.normalize("NFC", name).casefold().split())


def load(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def dec(value):
    return Decimal(str(value))


def rounded(value):
    return float(value.quantize(Decimal("0.01"), rounding=ROUND_HALF_UP))


def names(text):
    return (key(name) for name in text.split("|"))


def preparation(text):
    text = key(text)
    for terms, form in ((r"ép|xay|sinh tố|nước cốt", "processed"), (r"chiên|rán|xào", "fried"),
                        (r"nướng|quay", "roasted"), (r"luộc", "boiled"), (r"hấp|đồ chín", "steamed"),
                        (r"khô", "dry"), (r"muối chua|đóng hộp|ngâm đường", "processed")):
        if re.search(rf"\b(?:{terms})\b", text):
            return form
    return "unspecified"


def index_nutrients():
    foods = defaultdict(list)
    for row in load(STRUCTURED / "nin_foods_2026-10-06/foods_full.json"):
        foods[key(row["name_vi"])].append(row)
    fct = defaultdict(list)
    for row in load(STRUCTURED / "fct2007/foods.json"):
        fct[key(row["name"])].append(row)
    return foods, fct


def observed_carbs(name_key, foods, fct):
    matches = foods.get(name_key, [])
    if len(matches) == 1:
        food = matches[0]
        nutrients = {row["key"]: row["value"] for row in food["nutrition"] if row["unit"] == "g"}
        carb, fibre = nutrients.get("carbohydrate-by-difference"), nutrients.get("fibre-total-dietary")
        source = f"{NIN_FOODS} (bản dữ liệu thực phẩm NIN 06/10/2026, mã {food['code']})"
        if carb == 0 or (carb is not None and fibre is not None and 0 <= fibre <= carb <= 100):
            density = dec(carb) - dec(fibre or 0)
            return density, "NIN_CARB_BY_DIFFERENCE_MINUS_TOTAL_DIETARY_FIBRE", [source]
    matches = fct.get(name_key, [])
    if len(matches) == 1:
        food = matches[0]
        glucid = next((v for v in food["nutrients"] if v["name"] == "Glucid (Carbohydrate)"), None)
        if glucid and glucid["value"] == 0 and glucid["raw_value"] in {"0", "0.0", "0.00"}:
            return Decimal(0), "FCT2007_EXPLICIT_NUMERIC_ZERO", [f"{FCT}#page={food['page']}"]
    return None, None, []


def sample_index():
    samples = {}
    for path in ("atkinson-2021-reference.json", "source-import.json"):
        for dish in load(CATALOG / "published-gi" / path)["dishes"]:
            study = json.loads(dish["qualityJson"]).get("study") or {}
            if study.get("item") and dish["code"] == f"GI_PUBLISHED_ATK21_{study['item']:04d}":
                samples[study["item"]] = {**study, "url": dish["sourceUrl"]}
    rules = defaultdict(list)
    for aliases, form, identities, compatible in SAMPLE_MATCHES:
        for alias in names(aliases):
            picks = [samples[i] for i in identities if i in samples]
            if picks:
                rules[alias].append((form, picks, compatible))
    for aliases, form, gi_values, url, locator in OTHER_GI:
        for alias in names(aliases):
            rules[alias].append((form, [{"gi": gi, "url": url, "sourceLocator": locator} for gi in gi_values], False))
    for aliases, form, gi, title in NRI_MATCHES:
        for alias in names(aliases):
            rules[alias].append((form, [{"gi": gi, "url": NRI, "sourceLocator": f"Bảng GI/GL, mục {title}"}], False))
    return rules


def review_lookup(study_dir):
    if not study_dir:
        return None, {}, {}
    from audit_glycemic_bulk import SearchIndex, SOURCE_URLS, ingredient_translations, plain, references

    studies = list(references(study_dir, BULK / "published-glycemic-samples.json"))
    index = SearchIndex(studies)
    translations = ingredient_translations()
    staging = CATALOG / "nin-bulk-staging-20261125"
    source = load(staging / load(staging / "latest-complete-source.json")["path"])
    english_names = {row["_id"]: row.get("name_en") or "" for row in source}

    def lookup(label, english=""):
        vi, _, bilingual = label.partition("/")
        english = english or bilingual.strip() or translations.get(" ".join(plain(vi)), "")
        if plain(english) == plain(vi):
            english = ""
        matches = []
        for _, idx, reason in index.rank(english, vi):
            result = studies[idx]
            matches.append({"food": result["name"], "sourceGi": result["publishedGi"], "match": reason,
                            "source": result.get("sourceUrl") or SOURCE_URLS[result["source"]], "locator": result["entry"]})
        return matches

    return lookup, english_names, {"studyCount": len(studies), "sourceUrls": list(SOURCE_URLS.values())}


def find_samples(name, state, rules):
    for form, candidates, compatible in rules.get(name, []):
        allowed = ("unspecified", "raw") if form == "raw" else ("unspecified",) if form == "plain" else (form,)
        if state in allowed or (form == "dry" and name.startswith("gạo ") and state == "unspecified"):
            return candidates, compatible
    return [], False


def calculate_component(item, dish, single, rules, foods, fct, lookup):
    label = item["nameSourceText"]
    vi = label.partition("/")[0].strip()
    alias = key(vi)
    state = preparation(f"{vi} {item.get('preparationSourceText') or ''}")
    dish_state = preparation(dish["nameVi"])
    if state == "unspecified" and (single or dish_state != "unspecified"):
        state = dish_state
    amount = item.get("numericQuantity")
    grams = dec(amount) if amount is not None and amount > 0 and item.get("unitSourceText") == "g" else None
    sources, compatible = find_samples(alias, state, rules)
    carb, carb_method, carb_sources = observed_carbs(alias, foods, fct)
    if state not in {"unspecified", "raw"} and state != preparation(alias):
        carb, carb_method, carb_sources = None, None, []
    if alias in NO_CARB and state == "unspecified":
        carb, carb_method, carb_sources = Decimal(0), "PLAIN_WATER_OIL_OR_SALT", [FCT]
    observations = []
    if grams is not None and carb == 0:
        observations = [(Decimal(0), Decimal(0))]
    elif grams is not None:
        for sample in sources:
            density = carb
            if compatible and sample.get("grams") and sample.get("availableCarbG"):
                density = dec(sample["availableCarbG"]) * 100 / dec(sample["grams"])
                carb_method = "MATCHED_FOOD_CLASS_STUDY_PORTION_PROXY"
            if density is not None and 0 <= density <= 100:
                carbs = grams * density / 100
                observations.append((carbs, carbs * dec(sample["gi"]) / 100))
    blockers = []
    if grams is None:
        blockers.append("WEIGHT_MISSING_OR_NOT_GRAMS")
    if carb != 0 and not sources:
        blockers.append("PREPARATION_MATCHED_GI_MISSING")
    if carb is None and not (compatible and any(s.get("grams") and s.get("availableCarbG") for s in sources)):
        blockers.append("AVAILABLE_CARB_WEIGHT_BASIS_MISSING")
    carb_estimate = None
    if observations:
        carb_estimate = rounded(sum(v[0] for v in observations) / len(observations))
    elif grams is not None and carb is not None:
        carb_estimate = rounded(grams * carb / 100)
    evidence = {"ingredient": label, "preparation": state, "grams": float(grams) if grams is not None else None,
                "carbMethod": carb_method, "carbSources": carb_sources, "giReferences": sources, "blockers": blockers,
                "availableCarbG": carb_estimate,
                "glContribution": rounded(sum(v[1] for v in observations) / len(observations)) if observations else None,
                "studyLeadsForReview": lookup(label) if lookup and not sources and carb != 0 else []}
    return evidence, observations


def recipe_result(dish, rules, foods, fct, lookup, english_names):
    quality = json.loads(dish["qualityJson"])
    recipe = quality.get("originalRecipe") or []
    nutrition = dish["nutrition"]
    is_single = len(recipe) == 1
    components = [calculate_component(item, dish, is_single, rules, foods, fct, lookup) for item in recipe]
    blockers = set()
    if not recipe:
        blockers.add("RECIPE_UNAVAILABLE")
    if not dish.get("portionEvidenceComplete"):
        blockers.add("PORTION_EVIDENCE_INCOMPLETE")
    if quality.get("blockingOcrUncertainties") and quality.get("ingredientListReview", {}).get("imageSha256") != quality.get("imageSha256"):
        blockers.add("OCR_REVIEW_PENDING")
    if quality.get("nonQuantifiedSourceAnnotations"):
        blockers.add("UNQUANTIFIED_RECIPE_COMPONENT")
    catalog_evidence = quality.get("glycemicEvidence", {})
    status = catalog_evidence.get("status", "MISSING")
    estimates = {"carb": None, "gi": None, "gl": None, "glMaxAcrossSamples": None, "glMinAcrossSamples": None}
    category = "UNRESOLVED"
    grade = "D"
    if quality.get("medicalEligible") and status in {"NOT_APPLICABLE_ZERO_CARBOHYDRATE", "MATCHED_MEASURED_GI"}:
        category, grade = "CURRENT_VERIFIED", "A"
    elif recipe and not blockers and all(observations for _, observations in components):
        carb = sum((sum(c for c, _ in options) / len(options) for _, options in components), Decimal(0))
        gl = sum((sum(gl for _, gl in options) / len(options) for _, options in components), Decimal(0))
        if carb or nutrition.get("netCarbG") == 0:
            category, grade = "RECIPE_ESTIMATE", "C"
            estimates.update(carb=rounded(carb), gi=rounded(100 * gl / carb) if carb else None, gl=rounded(gl),
                             glMinAcrossSamples=rounded(sum(min(x[1] for x in options) for _, options in components)),
                             glMaxAcrossSamples=rounded(sum(max(x[1] for x in options) for _, options in components)))
            if carb and nutrition.get("netCarbG") is not None:
                glucid = dec(nutrition["netCarbG"])
                estimates["carbVsSourceGlucidDifferenceG"] = rounded(carb - glucid)
                if abs(carb - glucid) > max(Decimal(5), glucid / 4):
                    blockers.add("ESTIMATED_CARB_AND_NIN_GLUCID_DIVERGE")
        else:
            blockers.add("ESTIMATED_ZERO_CARB_NOT_SUPPORTED_BY_SOURCE")
    elif is_single and not blockers and nutrition.get("netCarbG") is not None and nutrition["netCarbG"] > 0:
        references = components[0][0]["giReferences"]
        if references and components[0][0]["grams"] is not None:
            category, grade = "NIN_GLUCID_SCENARIO", "C"
            gi_values = [dec(row["gi"]) for row in references]
            # Explicit scenario only. NIN Glucid has not been established as available carbohydrate.
            g = dec(nutrition["netCarbG"])
            estimates["scenarioGi"] = rounded(sum(gi_values) / len(gi_values))
            estimates["scenarioGl"] = rounded(sum(gi_values) / len(gi_values) * g / 100)
    if category != "CURRENT_VERIFIED":
        blockers.update(reason for evidence, options in components if not options for reason in evidence["blockers"])
    matched = [(evidence, options) for evidence, options in components if options]
    leads = lookup(dish["nameVi"], english_names.get(dish["sourceRecordId"], "")) if lookup else []
    if not leads and not matched and not blockers and category == "UNRESOLVED":
        blockers.add("NO_ESTIMATE_FOR_RECIPE")
    return {"code": dish["code"], "name": dish["nameVi"], "role": dish["dishRole"], "source": dish["sourceUrl"],
            "category": category, "grade": grade, "generalEligible": quality.get("generalEligible", False),
            "medicalEligible": quality.get("medicalEligible", False), "catalogGi": nutrition.get("estimatedGi"),
            "catalogGl": nutrition.get("glycemicLoad"), "sourceGlucid": nutrition.get("netCarbG"),
            "catalogStatus": status, "catalogGlycemicEvidence": catalog_evidence,
            "estimates": estimates, "dishStudyLeadsForReview": leads,
            "matchedComponents": len(matched), "components": [evidence for evidence, _ in components], "blockers": sorted(blockers)}


def main(output, study_dir):
    foods, fct = index_nutrients()
    rules = sample_index()
    source = BULK / "nin-source-import.json"
    dishes = load(source)["dishes"]
    lookup, english_names, study_sources = review_lookup(study_dir)
    results = [recipe_result(dish, rules, foods, fct, lookup, english_names) for dish in dishes]
    if len({r["code"] for r in results}) != len(dishes):
        raise ValueError("Duplicate dish code in source catalog")
    for row in results:
        if row["category"] == "RECIPE_ESTIMATE" and row["matchedComponents"] != len(row["components"]):
            raise ValueError(f"Incomplete estimate for {row['code']}")
    summary = {"sourceSha256": hashlib.sha256(source.read_bytes()).hexdigest(), "dishCount": len(results),
               "categories": dict(Counter(row["category"] for row in results)),
               "dishesWithPartialComponents": sum(row["category"] == "UNRESOLVED" and row["matchedComponents"] > 0 for row in results),
               "dishesWithStudyLeads": sum(bool(row["dishStudyLeadsForReview"] or row["catalogGlycemicEvidence"].get("reference")
                                               or any(p["studyLeadsForReview"] for p in row["components"])) for row in results),
               "studySearch": study_sources,
               "blockers": dict(Counter(b for row in results for b in row["blockers"])),
               "limitation": "Research estimates and NIN Glucid scenarios only. No estimated value is written to solver inputs."}
    output.mkdir(parents=True, exist_ok=True)
    with (output / "NutriMenu2_GI_GL_1023_NIN.json").open("w", encoding="utf-8") as out:
        json.dump({"summary": summary, "dishes": results}, out, ensure_ascii=False, indent=2)
    with (output / "NutriMenu2_GI_GL_1023_NIN.csv").open("w", encoding="utf-8-sig", newline="") as out:
        writer = csv.writer(out)
        writer.writerow(["Mã món", "Tên món", "Vai trò", "Kết quả", "Mức bằng chứng", "Carb khả dụng ước tính (g/suất)",
                         "GI ước tính", "GL ước tính / suất", "GL thấp theo mẫu tham chiếu", "GL cao theo mẫu tham chiếu",
                         "Glucid NIN (g/suất)", "GI tham chiếu cho kịch bản Glucid", "GL giả định Glucid / suất",
                         "GI trong catalog", "GL trong catalog", "Bằng chứng GI trong catalog", "Đủ điều kiện bệnh lý hiện tại", "Thành phần tính được",
                         "Tổng thành phần", "Còn thiếu", "Nguyên liệu cần rà soát", "Số gợi ý nguồn GI cần duyệt", "Nguồn món"])
        for row in results:
            e = row["estimates"]
            writer.writerow([row["code"], row["name"], row["role"], row["category"], row["grade"],
                             e["carb"], e["gi"], e["gl"], e["glMinAcrossSamples"], e["glMaxAcrossSamples"], row["sourceGlucid"],
                             e.get("scenarioGi"), e.get("scenarioGl"), row["catalogGi"], row["catalogGl"], row["catalogStatus"], row["medicalEligible"],
                             row["matchedComponents"], len(row["components"]), " | ".join(row["blockers"]),
                             " | ".join(part["ingredient"] for part in row["components"] if part["blockers"]),
                             len(row["dishStudyLeadsForReview"]) + int(bool(row["catalogGlycemicEvidence"].get("reference")))
                             + sum(len(p["studyLeadsForReview"]) for p in row["components"]), row["source"]])
    print(json.dumps(summary, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", type=Path, required=True, help="Directory for the CSV and JSON reports")
    parser.add_argument("--study-dir", type=Path, help="Optional cached PDF/HTML inputs for audit_glycemic_bulk.py")
    args = parser.parse_args()
    main(args.output, args.study_dir)
