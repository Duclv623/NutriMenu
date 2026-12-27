"""Build a new, source-only demonstration catalog from completed OCR evidence.

No QA dish fallback. Observed source numbers win; optional unknowns remain null.
Mechanical OCR checks are disclosed, not independent clinical validation.
"""
from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from decimal import Decimal, ROUND_HALF_UP
import hashlib

import json
from pathlib import Path
import re

from collect_nin_bulk import CORE, FIELDS, image_container, nutrient_audit, normalize, source_url

REPO_ROOT = Path(__file__).resolve().parents[3]
ROOT = REPO_ROOT / "BackendNutriMenu"
STAGING = ROOT / "foodcatalogservice/src/main/resources/catalog/nin-bulk-staging-20261125"
OLD = ROOT / "foodcatalogservice/src/main/resources/catalog/nin-real-20261123"
OUTPUT = ROOT / "foodcatalogservice/src/main/resources/catalog/nin-bulk-20261126"
PAGE = "https://viendinhduong.vn/vi/cong-cu-va-tien-ich/gia-tri-dinh-duong-mon-an"
ALLERGENS = ("ALLERGEN_EGG", "ALLERGEN_SOY", "ALLERGEN_SEAFOOD", "ALLERGEN_PEANUT", "ALLERGEN_DAIRY", "ALLERGEN_FISH", "ALLERGEN_NUT", "ALLERGEN_WHEAT")
ENERGY_TOLERANCE = Decimal("0.11")
NUTRITION_BASIS = "SOURCE_SERVING_OCR_INFERRED"
GLYCEMIC_REVIEW = OUTPUT / "glycemic-reference-review.json"
NO_CARB_SOURCE = "https://glycemicindex.com/2006/06/feedback-your-faqs-answered-17/"
MEDICAL_FIELDS = ("caloriesKcal", "netCarbG", "fiberG", "proteinG", "fatG", "sodiumMg", "cholesterolMg", "glycemicLoad")
# The complete ingredient panel is visible on this exact source image.
INGREDIENT_LIST_REVIEWS = {
    "VPF-000092": {
        "imageSha256": "129aa735d5cad2ba74e7dd1437443bc3e56762c58827c3c24baaff5d9aa154f7",
        "ingredientNames": ["Thịt bò bắp"],
    },
}


def load(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def sha(data):
    return hashlib.sha256(data).hexdigest()


def write(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    # The import fixture is committed byte-for-byte and uses CRLF.
    newline = "\r\n" if path.name == "nin-source-import.json" else "\n"
    path.write_text(json.dumps(value, ensure_ascii=False, indent=2) + "\n", encoding="utf-8", newline=newline)


def audit_database_boundaries(fixture):
    """Check real JPA field limits before exporting, including noneligible rows."""
    base = ROOT / "foodcatalogservice/src/main/java/com/example/foodcatalogservice/entity"
    specs, metadata = {}, {}
    for entity in ("Dish", "Ingredient", "DishIngredient"):
        path = base / (entity + ".java")
        text = path.read_text(encoding="utf-8")
        fields = {}
        for annotation, field in re.findall(r"@Column\(([^)]*)\)\s*private\s+\w+\s+(\w+)\s*[;=]", text, flags=re.S):
            length = re.search(r"\blength\s*=\s*(\d+)", annotation)
            precision = re.search(r"\bprecision\s*=\s*(\d+)", annotation)
            scale = re.search(r"\bscale\s*=\s*(\d+)", annotation)
            fields[field] = {"length": int(length[1]) if length else None,
                "precision": int(precision[1]) if precision else None, "scale": int(scale[1]) if scale else None}
        specs[entity] = fields; metadata[entity] = {"path": path.relative_to(ROOT).as_posix(), "sha256": sha(path.read_bytes())}
    maxima, rounded = {}, []

    def check(entity, record, identity):
        for field, value in record.items():
            spec = specs[entity].get(field)
            if value is None or not spec: continue
            key = entity + "." + field
            if isinstance(value, str) and spec["length"]:
                maxima[key] = max(maxima.get(key, 0), len(value))
                if len(value) > spec["length"]:
                    raise ValueError(f"Database string limit exceeded {identity}/{key}: {len(value)} > {spec['length']}")
            if isinstance(value, (float, int)) and not isinstance(value, bool) and spec["precision"]:
                decimal = Decimal(str(value))
                if not decimal.is_finite() or abs(decimal) >= Decimal(10) ** (spec["precision"] - spec["scale"]):
                    raise ValueError(f"Database numeric range exceeded {identity}/{key}")
                if max(0, -decimal.as_tuple().exponent) > spec["scale"]:
                    rounded.append({"code": identity, "field": key, "sourceValue": value, "databaseScale": spec["scale"], "rawSourcePreservedInQualityJson": True})
    for row in fixture["ingredients"]:
        check("Ingredient", {"vfcCode": row["code"], "nameVi": row["nameVi"], "nameNormalized": normalize(row["nameVi"]), "ingredientGroup": row["group"]}, row["code"])
    for row in fixture["dishes"]:
        check("Dish", {**row, **row["nutrition"], "nameNormalized": normalize(row["nameVi"]), "dishRole": row["dishRole"]}, row["code"])
        for item in row["recipeItems"]: check("DishIngredient", item, row["code"])
    return {"entitySchemas": metadata, "maximumExportedStringLengths": maxima, "sourceValuesExceedingDatabaseScale": rounded}


def checked_file(root, relative, expected_hash):
    path = (root / relative).resolve()
    if not path.is_relative_to(root.resolve()) or not path.is_file():
        raise ValueError(f"Missing or unsafe evidence path: {relative}")
    content = path.read_bytes()
    if sha(content) != expected_hash:
        raise ValueError(f"Evidence hash mismatch: {relative}")
    return path, content


def image_energy(text):
    if not isinstance(text, str):
        return None
    found = re.findall(r"(\d+(?:[.,]\d+)?)\s*k?cal", text, flags=re.I)
    return Decimal(found[0].replace(",", ".")) if len(found) == 1 else None


def blocking_uncertainties(notes):
    result = []
    for text in notes:
        n = normalize(text)
        # Do not discard source observations for a disclosed sub-kcal sum/round
        # difference. This never changes the image/API energy match requirement.
        if any(token in n for token in ("clipped", "truncated", "unreadable", "off-image", "cut off", "omitted", "no printed quantity", "blank weight", "no amount", "depicts", "twice", "both rows")):
            result.append(text); continue
        if "two spaces" in n or "double space" in n:
            continue
        numeric_kcal = [Decimal(x.replace(",", ".")) for x in re.findall(r"(\d+(?:[.,]\d+)?)\s*kcal", text, flags=re.I)]
        small = len(numeric_kcal) >= 2 and abs(numeric_kcal[0] - numeric_kcal[1]) <= Decimal("0.5")
        if small and any(word in n for word in ("sum", "rounding", "differs slightly", "table energy")):
            continue
        # A blank per-ingredient kcal cell does not conceal a source quantity;
        # only the image/API dish energy is used, never invented row energies.
        if ("energy" in n or "nang luong" in n) and any(word in n for word in ("blank", "empty", "de trong")) and not any(word in n for word in ("weight", "quantity", "trong luong", "dinh luong")):
            continue
        result.append(text)
    return result


def validate_ocr(value, code, image_hash):
    fields = {"code", "imageSha256", "ingredientListStatus", "servingHeadingText", "imageEnergyText", "ingredients", "uncertainties", "reviewStatus"}
    if not isinstance(value, dict) or set(value) != fields or value["code"] != code or value["imageSha256"] != image_hash:
        raise ValueError("OCR schema or source identity/hash mismatch")
    if value["ingredientListStatus"] not in {"PRESENT", "ABSENT", "ILLEGIBLE"} or not isinstance(value["ingredients"], list):
        raise ValueError("Invalid ingredient-list status")
    if value["reviewStatus"] != "PENDING_INDEPENDENT_REVIEW" or not isinstance(value["uncertainties"], list) or not all(isinstance(x, str) for x in value["uncertainties"]):
        raise ValueError("Invalid OCR review status/uncertainties")
    for field in ("servingHeadingText", "imageEnergyText"):
        if value[field] is not None and not isinstance(value[field], str):
            raise ValueError("Invalid OCR source heading/energy text")
    ingredient_fields = {"nameSourceText", "amountSourceText", "numericQuantity", "unitSourceText", "preparationSourceText", "certainty"}
    for item in value["ingredients"]:
        if not isinstance(item, dict) or set(item) != ingredient_fields or not isinstance(item["nameSourceText"], str) or not item["nameSourceText"].strip():
            raise ValueError("Invalid OCR ingredient schema")
        if item["certainty"] not in {"CLEAR", "UNCERTAIN", "ILLEGIBLE"}:
            raise ValueError("Invalid ingredient certainty")
        if item["numericQuantity"] is not None and (isinstance(item["numericQuantity"], bool) or not isinstance(item["numericQuantity"], (float, int)) or not Decimal(str(item["numericQuantity"])).is_finite()):
            raise ValueError("Invalid ingredient numeric amount")
        for field in ("amountSourceText", "unitSourceText", "preparationSourceText"):
            if item[field] is not None and not isinstance(item[field], str):
                raise ValueError("Invalid ingredient source text")


def old_recipe_to_ocr(recipe, image_hash):
    return {"code": recipe["code"], "imageSha256": image_hash,
        "ingredientListStatus": "PRESENT" if recipe.get("ingredients") else "ABSENT",
        "servingHeadingText": recipe.get("serving_basis", {}).get("source_text"),
        "imageEnergyText": str(recipe.get("source_nutrition", {}).get("energy_kcal_on_image")) + " kcal",
        "ingredients": [{"nameSourceText": r["name_vi"], "amountSourceText": r.get("source_text"),
            "numericQuantity": r.get("quantity_g"), "unitSourceText": "g" if r.get("quantity_g") is not None else None,
            "preparationSourceText": None, "certainty": "CLEAR" if r.get("visual_certainty") == "high" else "UNCERTAIN"}
            for r in recipe.get("ingredients", [])],
        "uncertainties": recipe.get("evidence", {}).get("uncertainties", []), "reviewStatus": "PENDING_INDEPENDENT_REVIEW"}


def ingredient_name(name):
    # English gloss is retained in originalRecipe; the Vietnamese identity alone
    # permits an exact, auditable join. Do not strip cooking words or infer a cut.
    return name.split("/", 1)[0].strip()


def ingredient_group(name):
    n = normalize(ingredient_name(name))
    if re.search(r"\b(trung|egg)\b", n): return "EGG"
    if any(x in n for x in ("dau phu", "dau nanh", "dau tuong", "soy", "tao pho")): return "SOY_TOFU"
    if any(x in n for x in ("sua", "pho mai", "phomai", "phomat", "cheese", "milk")): return "MILK_DAIRY"
    fish = re.search(r"\b(tom|cua|muc|oc|ngao|hen|so|hau|tep|trai|luon)\b", n) or (n.startswith("ca ") and not n.startswith(("ca chua", "ca rot", "ca tim", "ca phao", "ca bat", "ca na")))
    if fish: return "FISH_SEAFOOD"
    if re.search(r"\b(lon|heo|gio lua|lap xuong|xuc xich|pate|nem|cha lon)\b", n): return "PORK"
    if re.search(r"\b(ga|vit|chim|ngan)\b", n): return "POULTRY"
    if re.search(r"\b(bo|be|trau|de)\b", n) and n != "bo": return "BEEF"
    if any(x in n for x in ("gao", "com", "xoi")): return "RICE_GRAIN"
    if any(x in n for x in ("bun", "banh pho", "mien", "my", "mi ", "khoai", "san ", "ngo ", "bot")): return "NOODLE_TUBER"
    if any(x in n for x in ("lac", "vung", "hat dieu", "hat sen")): return "NUT_SEED"
    if n.startswith(("dau an", "dau tv", "dau thuc vat", "mo ", "dau lac", "dau me", "dau vung")): return "OIL_FAT"
    if n.startswith(("rau ", "cai ", "bap cai", "ngon ", "la ")): return "LEAFY_VEG"
    if n.startswith(("ca chua", "ca rot", "su hao", "su su", "bau", "bi ", "gia ", "nam", "dua chuot", "muop", "dau co ve", "cu ", "mang")): return "ROOT_FRUIT_VEG"
    if n.startswith(("muoi", "duong", "nuoc", "mam", "tieu", "hanh", "toi", "ot", "sa", "rieng", "gieng", "mi chinh", "hat nem", "bot nem", "gia vi")): return "CONDIMENT"
    if any(n.startswith(x) for x in ("cam", "tao", "buoi", "chuoi", "du du", "xoai", "oi ", "le ", "dao", "hong", "dau tay", "sau rieng", "dua hau", "dua ta", "dua chuot")): return "FRUIT"
    return "MIXED"


def role_for(source, ingredients):
    raw = re.sub(r"\s+", " ", (source["name_vi"] or "").strip().lower())
    n = normalize(source["name_vi"]); category = normalize(source.get("category_name", ""))
    if "trai cay" in category: return "SNACK", "SOURCE_FRUIT_CATEGORY"
    if raw.startswith("cánh gà"): return "PROTEIN_DISH", "PROTEIN_DISH_NAME"
    if n.startswith(("canh ", "sup ")): return "SOUP", "DISH_NAME_SOUP"
    if n.startswith(("com ", "xoi ", "chao trang")):
        animal = any(ingredient_group(i["nameSourceText"]) in {"PORK", "BEEF", "POULTRY", "FISH_SEAFOOD", "EGG"} for i in ingredients)
        mixed = re.search(r"\b(suat|rang|chien|pate|thit|gio|cha|ca|tom|suon)\b", n) or "lap xuong" in n
        return ("COMPOSITE_DISH", "RICE_MIXED_MEAL_WITH_PROTEIN") if animal or mixed else ("MAIN_STARCH", "STARCH_DISH_IDENTITY")
    if n.startswith(("khoai lang luoc", "khoai lang mat nuong", "ngo luoc", "san luoc", "bun tuoi")):
        return "MAIN_STARCH", "PLAIN_STARCH_IDENTITY"
    if n.startswith(("bun ", "bún ", "pho ", "chao ", "mien ", "mi ", "my ", "hu tieu", "banh canh", "banh da ", "banh my", "banh mi", "hamburger", "burger", "pizza", "sushi", "sui cao", "hoanh thanh", "banh cuon", "banh bao", "banh gio", "banh chung", "banh tet", "banh xeo", "set ")):
        return "COMPOSITE_DISH", "COMPLETE_STARCH_BASED_DISH_NAME"
    if raw.startswith("gỏi ") or n.startswith(("rau ", "cai ", "bap cai", "su hao", "su su", "gia do", "dau cove", "dau co ve", "dau dua", "bi do ", "bi xanh", "cu cai", "ot do xao", "nam xao", "muop", "ngon ", "ca phao", "ca tim", "ca chua", "ca rot", "dua cai", "dua chuot", "mang ", "nom ", "cu su ", "salad ")):
        return "VEGGIE_DISH", "VEGETABLE_DISH_NAME"
    if n.startswith(("ca phe ", "che ", "kem", "sua", "caramen", "tao pho", "thach", "tra ", "nuoc ", "banh ", "khoai ", "hat ", "lac ", "bong", "quay", "pho mai", "nha dam", "chuoi", "hong", "dao", "le ", "xoai", "sau rieng", "tao ", "cu ", "qua ", "hoa ", "sui din", "keo ", "bim bim", "socola", "phong tom", "vang sua")):
        return "SNACK", "SNACK_OR_DESSERT_IDENTITY"
    if raw.startswith("cá ") or n.startswith(("thit ", "tom ", "trung ", "dau phu", "ga ", "bo ", "suon ", "vit ", "oc ", "muc ", "nem ", "cha ", "long ", "chan ", "canh ga", "dui ", "gan ", "chim ", "hạt", "hau ", "cua ", "so ", "ngaо ", "ngao", "pha lau", "doi ", "bi lon", "bi bo", "be ", "luon ", "de ", "tai ", "tim ", "trach ", "nhong ", "ech ", "tiet ", "xuc xich", "da day luoc", "duoi lon luoc", "ghe hap", "luoi lon luoc")):
        return "PROTEIN_DISH", "PROTEIN_DISH_NAME"
    return "SNACK", "UNRESOLVED_ROLE_BROWSING_ONLY"


def cooking(name, role):
    n = normalize(name)
    for token, method in (("luoc", "BOILED"), ("hap", "STEAMED"), ("xao", "STIR_FRIED"),
        ("kho", "BRAISED"), ("rim", "BRAISED"), ("chien", "PAN_FRIED"), ("ran", "PAN_FRIED"), ("nuong", "GRILLED")):
        if token in n.split(): return method
    return "SOUP_SIMMERED" if role == "SOUP" or n.startswith(("pho ", "bun ", "chao ")) else "RAW" if role == "SNACK" and not n.startswith(("banh", "che", "kem")) else "STEAMED"


def allergen_evidence(items, complete, code, image_hash):
    names = [normalize(ingredient_name(i["nameSourceText"])) for i in items]
    # Only explicit simple ingredient identities support a negative finding for the
    # additional groups. Compound products and unidentified oils remain unknown.
    simple = {"cơm tẻ", "gạo tẻ", "gạo nếp", "cơm trắng", "khoai lang", "khoai lang luộc",
              "thịt bò", "thịt bò bắp", "thịt bò thăn", "thịt bê",
              "thịt gà", "thịt gà (cả xương)", "ức gà", "thịt đùi gà", "thịt vịt", "thịt vịt (cả xương)",
              "thịt lợn", "thịt lợn nạc", "thịt nạc băm", "thịt nạc vai", "thịt lợn nạc vai",
              "thịt lợn mông", "thịt lợn mông sấn", "thịt lợn ba chỉ", "thịt lợn thăn",
              "thịt ba chỉ", "sườn lợn (cả xương)", "sườn lợn bỏ xương",
              "gan lợn", "tim lợn", "tai lợn",
              "trứng gà", "trứng gà ta", "trứng gà ta 1 quả", "trứng gà công nghiệp", "trứng vịt", "trứng vịt (2 quả)", "trứng vịt lộn luộc",
              "cá thu", "cá ngừ", "cá diếc", "cá rô đồng", "cá rô đồng (nguyên con)", "cá rô phi", "cá lóc (cả xương)", "cá trê (cả xương)",
              "tôm biển (đã bỏ vỏ)", "tôm biển (phần ăn được)", "tôm biển (nguyên con)", "thịt tôm",
              "mực tươi", "mực ống", "cua đồng (nguyên con)", "trai (cả vỏ)", "thịt ếch", "nhộng",
              "đậu phụ", "đậu đũa", "đậu cove", "đậu cô ve", "đỗ xanh", "giá đỗ", "giá đậu xanh",
              "bắp cải", "rau muống", "rau ngót", "rau mùng tơi", "rau mồng tơi", "ngọn su su",
              "cải xanh", "rau cải", "rau cải ngọt", "cải ngọt", "cải xoong", "cải chíp",
              "rau nhút", "rau rút", "bầu", "mướp", "mướp đắng", "bí đỏ", "bí ngô", "bí xanh", "bí đao",
              "cà rốt", "cà chua", "cà tím", "su hào", "củ cải", "củ cải trắng", "măng chua", "dưa cải",
              "hành lá", "hành tây", "dưa chuột", "rau xà lách", "rau sà lách", "rau mùi", "rau mùi tàu", "mùi tàu",
              "hành khô", "hành củ", "tỏi", "tỏi ta", "gừng", "sả", "riềng", "ớt", "ớt ngọt", "ớt đỏ", "lá chanh", "lá xương xông",
              "ngải cứu", "thì là", "rau thìa là", "rau răm", "rau húng", "rau giền", "rau diếp cá", "cần tây",
              "nấm", "mộc nhĩ", "dọc mùng", "cùi dừa", "cùi dừa già", "chuối xanh", "chuối tiêu xanh", "khế xanh",
              "hạt sen", "hạt tiêu", "chanh", "đường", "đường kính", "muối", "nước", "nước đá",
              "bưởi", "cam", "quýt", "lê", "táo", "táo tây", "táo ta", "táo mèo", "nho ngọt", "dứa", "dứa ta",
              "ổi", "chuối", "chuối tây", "chuối tiêu", "đu đủ", "đu đủ xanh", "xoài", "xoài chín", "xoài xanh",
              "dưa hấu", "dưa hấu (phần ruột đỏ để ép)", "dưa lê", "mận cơm", "chôm chôm", "nhãn", "na", "mít dai", "vải thiều", "thanh long", "kiwi",
              "đào", "hồng xiêm", "măng cụt", "bơ vỏ xanh", "sầu riêng",
              "sắn", "sắn luộc", "củ sắn luộc (3 miếng)", "củ sắn luộc (củ nguyên)", "củ từ", "củ từ luộc",
              "khoai tây", "khoai lang nướng", "khoai lang luộc (củ nguyên)", "khoai lang luộc (củ thái lát)",
              "sữa chua", "sữa chua không đường th true yogurt"}
    original = [ingredient_name(i["nameSourceText"]).strip().lower() for i in items]
    seafood_pattern = re.compile(
        r"(?<!diếp )\b(cá|tôm|cua|ghẹ|mực|bạch tuộc|ngao|nghêu|sò|hàu|ốc|hến|trai|tép|lươn|trạch|bào ngư|mắm|fish|shellfish)\b"
    )
    new_groups = {
        "ALLERGEN_FISH": r"(?<!diếp )\b(cá|fish|lươn|trạch|nước mắm)\b",
        "ALLERGEN_NUT": r"\b(hạt điều|hạt dẻ|óc chó|hạnh nhân|mắc ca|hạt sen|hạt bí|vừng|mè)\b",
        "ALLERGEN_WHEAT": r"\b(lúa mì|lúa mỳ|bột mì|bột mỳ|wheat)\b",
    }
    present = {
        "ALLERGEN_EGG": lambda n: bool(re.search(r"\b(trung|egg)\b", n)),
        "ALLERGEN_SOY": lambda n: any(x in n for x in ("dau phu", "dau nanh", "dau tuong", "soy", "tao pho", "xi dau")),
        "ALLERGEN_PEANUT": lambda n: bool(re.search(r"\b(lac|dau phong|peanut)\b", n)),
        "ALLERGEN_DAIRY": lambda n: (any(x in n for x in ("sua", "pho mai", "phomai", "phomat", "cheese", "milk")) and not any(x in n for x in ("sua dau nanh", "sua dau tuong", "sua lac", "sua dua", "nuoc cot dua"))) or n == "bo",
    }
    # These names do not enumerate their own ingredients. No negative allergen
    # claim can be made from a dish/condiment label alone.
    compounds = ("sot", "nuoc cham", "nuoc dung", "nuoc tron", "nuoc thit", "nuoc canh", "canh ", "nuoc mam pha", "hat nem", "bot nem", "bot canh", "gia vi", "huong lieu", "mayonnaise", "pate", "xuc xich", "lap xuong", "gio lua", "cha ", "nem ", "banh mi", "banh my", "caramen", "kem ", "mien tron", "com rang", "bot chien", "chao ", "xoi khuc", "banh bao", "ruoc ")
    simple_folded = {normalize(x) for x in simple}
    ambiguous = [items[index]["nameSourceText"] for index, n in enumerate(names) if any(x in n for x in compounds)
        or (ingredient_group(n) == "MIXED" and n not in simple_folded) or n in {"bot", "dau", "bo thuc vat", "sua bot"} or any(x in n for x in ("thap cam", "tam bot", "nuoc uop"))
        or re.search(r"\b(xào|kho|hầm|chiên|rán|rang|phi)\b", ingredient_name(items[index]["nameSourceText"]).lower())]
    result = {}
    for tag in ALLERGENS:
        if tag == "ALLERGEN_SEAFOOD":
            matches = [item["nameSourceText"] for item, name in zip(items, original) if seafood_pattern.search(name)]
            # A folded name alone is insufficient to confirm presence or absence.
            extra = [item["nameSourceText"] for item, name, folded in zip(items, original, names)
                     if name not in simple and (ingredient_group(folded) == "FISH_SEAFOOD" or "mam" in folded.split())]
        elif tag in new_groups:
            matches = [item["nameSourceText"] for item, name in zip(items, original) if re.search(new_groups[tag], name)]
            extra = [item["nameSourceText"] for item, name in zip(items, original) if name not in simple]
        else:
            matches = [item["nameSourceText"] for item, name in zip(items, names) if present[tag](name)]
            extra = []
        if tag in {"ALLERGEN_SOY", "ALLERGEN_PEANUT"}:
            extra = [items[index]["nameSourceText"] for index, n in enumerate(names)
                if n in {"dau tv", "dau thuc vat", "dau an", "vegetable oil"}]
        if tag == "ALLERGEN_PEANUT":
            extra += [items[index]["nameSourceText"] for index, n in enumerate(names) if n == "muoi vung"]
        if tag in {"ALLERGEN_SOY", "ALLERGEN_EGG", "ALLERGEN_DAIRY"}:
            extra += [items[index]["nameSourceText"] for index, n in enumerate(names) if re.search(r"\b(mi|my)\b", n) and not n.startswith("mi chinh")]
        status = "PRESENT" if matches else "UNKNOWN" if not complete or ambiguous or extra else "ABSENT_CONFIRMED"
        result[tag] = {"status": status, "matchedIngredients": matches,
            "unresolvedIngredients": sorted(set(ambiguous + extra)),
            "reason": "EXPLICIT_NAMED_SOURCE_INGREDIENT" if matches else "COMPLETE_READABLE_SOURCE_LIST_NAMED_IDENTITIES; NOT_A_CROSS_CONTACT_OR_MANUFACTURER_CERTIFICATE" if status == "ABSENT_CONFIRMED" else "INCOMPLETE_LIST_OR_UNDECLARED_COMPOUND_COMPOSITION",
            "sourceRecordId": code, "sourceImageSha256": image_hash}
    return result


FCT2007_JSON = ROOT.parent / "ai-service/data/structured/fct2007/foods.json"
FOODS_FULL_JSON = ROOT.parent / "ai-service/data/structured/nin_foods_2026-10-06/foods_full.json"

SINGLE_FCT2007_MAP = {normalize(k): v for k, v in {
    "bưởi": ("5001", {"fatG": "Lipid (Fat)", "cholesterolMg": "Cholesterol"}),
    "quýt": ("5047", {"fatG": "Lipid (Fat)", "cholesterolMg": "Cholesterol"}),
    "nho ngọt": ("5037", {"fatG": "Lipid (Fat)", "cholesterolMg": "Cholesterol"}),
    "chôm chôm": ("5004", {"fatG": "Lipid (Fat)", "cholesterolMg": "Cholesterol"}),
    "đu đủ": ("5017", {"fatG": "Lipid (Fat)", "cholesterolMg": "Cholesterol"}),
    "na": ("5034", {"fatG": "Lipid (Fat)", "cholesterolMg": "Cholesterol"}),
    "ổi": ("5040", {"fatG": "Lipid (Fat)", "cholesterolMg": "Cholesterol"}),
}.items()}

SINGLE_FOODS_FULL_MAP = {(normalize(dk), normalize(ik)): v for (dk, ik), v in {
    ("ngọn su su luộc", "ngọn su su"): ("4110002", {"fatG": "total-lipid-fat"}, "PER_100G_BOILED_EDIBLE"),
    ("sắn luộc", "sắn luộc"): ("2004", {"fiberG": "fibre-total-dietary"}, "PER_100G_RAW_EDIBLE_RETENTION_1"),
}.items()}

PURE_PLANT_OR_MINERAL_INGREDIENTS = {normalize(x) for x in {
    "bơ vỏ xanh", "bưởi", "cam", "quýt", "lê", "táo", "táo tây", "táo ta", "nho ngọt",
    "dứa", "dứa ta", "ổi", "chuối", "chuối tây", "chuối tiêu", "đu đủ", "đu đủ xanh",
    "xoài", "xoài chín", "xoài xanh", "dưa hấu", "dưa lê", "mận cơm", "chôm chôm", "nhãn", "na",
    "mít dai", "vải thiều", "thanh long", "kiwi", "đào", "hồng xiêm", "măng cụt", "sầu riêng",
    "sắn", "sắn luộc", "củ sắn luộc (3 miếng)", "củ sắn luộc (củ nguyên)", "củ từ", "củ từ luộc",
    "khoai lang", "khoai lang luộc", "khoai lang nướng", "khoai tây",
    "bí đỏ", "bí xanh", "bí đao", "ngọn su su", "rau ngót", "rau mùng tơi", "rau mồng tơi",
    "rau muống", "rau giền", "đậu phụ", "đậu đũa", "đậu cove", "đậu cô ve", "đỗ xanh", "giá đỗ",
    "bắp cải", "rau bắp cải", "su hào", "cà rốt", "củ cải", "củ cải trắng", "cải xanh", "cải ngọt",
    "rau cải ngọt", "cải xoong", "cải chíp", "rau bí", "rau khoai lang", "mướp", "lạc hạt",
    "hành lá", "hành khô", "hành củ", "tỏi", "tỏi khô", "tỏi ta", "hạt sen tươi", "hạt sen",
    "dầu tv", "dầu thực vật", "nước", "nước đá", "muối", "đường", "đường kính", "mì chính",
}}

PURE_ZERO_FIBER_ANIMAL_DAIRY = {normalize(x) for x in {
    "thịt lợn ba chỉ", "thịt lợn ba chỉ xiên nướng", "thịt lợn nạc vai", "thịt lợn nạc", "thịt lợn thăn",
    "thịt lợn mông", "thịt ba chỉ", "sườn lợn bỏ xương", "thịt bò bắp", "thịt bò thăn", "thịt bò",
    "thịt gà", "thịt gà (cả xương)", "thịt đùi gà", "thịt vịt", "thịt vịt (cả xương)", "tai lợn",
    "trứng gà", "trứng gà công nghiệp", "trứng gà ta", "trứng gà ta 1 quả", "trứng vịt", "trứng vịt (2 quả)",
    "cá thu", "cá trắm cỏ", "tôm biển (phần ăn được)", "tôm biển (đã bỏ vỏ)",
    "sữa chua", "sữa chua không đường th true yogurt", "sữa chua có đường ba vì", "sữa đặc",
    "sữa bột", "sữa bột nguyên kem ducth lady", "dầu tv", "dầu ăn", "nước", "nước mắm", "mắm", "muối", "đường", "đường kính",
}}

LOW_CARB_EXCLUDED_GI_CODES = {"VPF-000063", "VPF-000402"}


def load_fct_lookups():
    fct2007 = {row["code"]: row for row in load(FCT2007_JSON)}
    foods_full = {row["code"]: row for row in load(FOODS_FULL_JSON)}
    return fct2007, foods_full


def apply_fct_and_biological_fills(dish_name, items, recipe_complete, nutrition, field_evidence, fct2007, foods_full):
    if not recipe_complete or not items:
        return
    dish_norm = normalize(dish_name)
    raw_names = [normalize(ingredient_name(i["nameSourceText"])) for i in items]

    if len(items) == 1 and all(i.get("unitSourceText") == "g" and i.get("numericQuantity") is not None for i in items):
        ing_norm = raw_names[0]
        grams = Decimal(str(items[0]["numericQuantity"]))
        if ing_norm in SINGLE_FCT2007_MAP:
            fct_code, mapping = SINGLE_FCT2007_MAP[ing_norm]
            fct_row = fct2007.get(fct_code)
            if fct_row:
                by_name = {n["name"]: n["value"] for n in fct_row["nutrients"] if n.get("value") is not None}
                for field, nutrient_key in mapping.items():
                    if nutrition.get(field) is None and nutrient_key in by_name:
                        per100 = Decimal(str(by_name[nutrient_key]))
                        nutrition[field] = float((per100 * grams / 100).quantize(Decimal(".01"), rounding=ROUND_HALF_UP))
                        field_evidence[field] = {
                            "method": "EXACT_SINGLE_FOOD_FCT2007_COMPOSITION",
                            "sourceCode": fct_code,
                            "sourceName": fct_row["name"],
                            "page": fct_row["page"],
                            "referenceUrl": "https://www.fao.org/fileadmin/templates/food_composition/documents/pdf/VTN_FCT_2007.pdf",
                            "basis": "PER_100G_EDIBLE_VTN_FCT_2007",
                        }
        if (dish_norm, ing_norm) in SINGLE_FOODS_FULL_MAP:
            ff_code, mapping, basis = SINGLE_FOODS_FULL_MAP[(dish_norm, ing_norm)]
            ff_row = foods_full.get(ff_code)
            if ff_row:
                by_key = {n["key"]: n["value"] for n in ff_row.get("nutrition", []) if n.get("value") is not None}
                for field, nutrient_key in mapping.items():
                    if nutrition.get(field) is None and nutrient_key in by_key:
                        per100 = Decimal(str(by_key[nutrient_key]))
                        nutrition[field] = float((per100 * grams / 100).quantize(Decimal(".01"), rounding=ROUND_HALF_UP))
                        field_evidence[field] = {
                            "method": "EXACT_SINGLE_FOOD_NIN_FCT_COMPOSITION",
                            "sourceCode": ff_code,
                            "sourceName": ff_row["name_vi"],
                            "referenceUrl": "https://viendinhduong.vn/vi/cong-cu-va-tien-ich/gia-tri-dinh-duong-thuc-pham",
                            "basis": basis,
                        }

    if nutrition.get("cholesterolMg") is None and all(n in PURE_PLANT_OR_MINERAL_INGREDIENTS for n in raw_names):
        nutrition["cholesterolMg"] = 0.0
        field_evidence["cholesterolMg"] = {
            "method": "BIOLOGICAL_PLANT_ONLY_ZERO_CHOLESTEROL",
            "rationale": "Công thức chỉ gồm nguyên liệu thực vật, nước/muối/đường hoặc dầu thực vật thuần; thực vật không tổng hợp cholesterol.",
        }

    if nutrition.get("fiberG") is None and all(n in PURE_ZERO_FIBER_ANIMAL_DAIRY for n in raw_names):
        nutrition["fiberG"] = 0.0
        field_evidence["fiberG"] = {
            "method": "BIOLOGICAL_ANIMAL_OR_PLAIN_DAIRY_ZERO_FIBER",
            "rationale": "Công thức chỉ gồm thịt, cá, hải sản, trứng, sữa nguyên chất và muối/nước/dầu/đường tinh luyện; không có nguyên liệu thực vật chứa chất xơ.",
        }


def build(staging=STAGING, output=OUTPUT, check=False):
    pointer = load(staging / "latest-complete-source.json")
    source_path, source_bytes = checked_file(staging, pointer["path"], pointer["sha256"])
    sources = json.loads(source_bytes)
    images = load(staging / "image-collection.json")["records"]
    photos = load(staging / "dish-photos/manifest.json")["records"]
    old_recipes = {r["code"]: r for r in load(OLD / "extracted-recipes.json")["recipes"]}
    approved_old = {d["sourceRecordId"]: d for d in load(OLD / "nin-source-import.json")["dishes"]}
    glycemic_review = load(GLYCEMIC_REVIEW)
    fct2007, foods_full = load_fct_lookups()
    source_ids = {row["code"]: row["_id"] for row in sources}
    for code, review in glycemic_review.items():
        if source_ids.get(code) != review["sourceRecordId"]:
            raise ValueError(f"Glycemic reference no longer matches source identity: {code}")
    ingredient_refs = {normalize(r["sourceName"]): r for r in load(OLD / "ingredient-model-links.json")["ingredients"]}
    identities, dishes, audit_rows, input_files = {}, [], [], [source_path, staging / "latest-complete-source.json",
        staging / "image-collection.json", staging / "dish-photos/manifest.json",
        OLD / "extracted-recipes.json", OLD / "nin-source-import.json", OLD / "ingredient-model-links.json",
        GLYCEMIC_REVIEW, FCT2007_JSON, FOODS_FULL_JSON]
    for source in sorted(sources, key=lambda s: s["code"]):
        code, identity = source["code"], source["_id"]
        record = images[code]; official_url = source_url(source["image"])
        if record["imageUrl"] != official_url:
            raise ValueError(f"Image URL identity mismatch {code}")
        original_path, original_bytes = checked_file(staging, record["localPath"], record["sha256"])
        image_container(original_bytes)
        photo = photos[code]
        if photo["sourceRecordId"] != identity or photo["originalImageSha256"] != record["sha256"]:
            raise ValueError(f"Crop source identity mismatch {code}")
        crop_path, crop_bytes = checked_file(staging, photo["croppedImagePath"], photo["croppedImageSha256"])
        image_container(crop_bytes)
        bounds = photo["cropBoxPixels"]
        bounds_ok = len(bounds) == 4 and 0 <= bounds[0] < bounds[2] <= photo["originalWidth"] and 0 <= bounds[1] < bounds[3] <= photo["originalHeight"]
        input_files.extend([original_path, crop_path])
        response_path = staging / "ocr-responses" / (code + ".json")
        old = old_recipes.get(code)
        if response_path.is_file():
            response = load(response_path); validate_ocr(response, code, record["sha256"])
            recipe_evidence = "GEMINI_OCR_HASH_SCHEMA_VALIDATED_PENDING_INDEPENDENT_REVIEW"
            input_files.append(response_path)
        elif old and old["source_id"] == identity and old["image"]["sha256"] == record["sha256"]:
            response = old_recipe_to_ocr(old, record["sha256"])
            recipe_evidence = "PRIOR_VISUALLY_REVIEWED_SOURCE_RECIPE_EXACT_IMAGE_HASH"
        else:
            response = {"ingredients": [], "ingredientListStatus": "ABSENT", "servingHeadingText": None, "imageEnergyText": None, "uncertainties": []}
            recipe_evidence = "NO_SOURCE_INGREDIENT_LIST"
        items = response["ingredients"]
        nutrition, observations, issues = nutrient_audit(source)
        nutrition.update({"netCarbG": nutrition["totalCarbG"], "glycemicLoad": None})
        field_evidence = {k: {"method": "NIN_SOURCE_UNMODIFIED", **v} for k, v in observations.items() if nutrition.get(k) is not None}
        if nutrition["netCarbG"] is not None:
            field_evidence["netCarbG"] = {"method": "FULL_SOURCE_GLUCID_CONSERVATIVE_NO_FIBRE_SUBTRACTION"}
        recipe_items, unresolved_items, aggregated = [], [], {}
        for index, item in enumerate(items):
            name = ingredient_name(item["nameSourceText"])
            key = normalize(item["nameSourceText"]) + "|prep=" + normalize(item.get("preparationSourceText") or "")
            ingredient_code = "NIN_BULK_I_" + sha(key.encode())[:16].upper()
            identities.setdefault(ingredient_code, {"code": ingredient_code, "nameVi": name, "group": ingredient_group(name)})
            valid = item.get("certainty") == "CLEAR" and item.get("unitSourceText") == "g" and item.get("numericQuantity") is not None and item["numericQuantity"] > 0
            if not valid:
                unresolved_items.append(item)
                continue
            source_text = " | ".join(str(item.get(x) or "") for x in ("nameSourceText", "amountSourceText", "unitSourceText", "preparationSourceText"))
            if ingredient_code in aggregated:
                aggregate = aggregated[ingredient_code]
                aggregate["rawWeightG"] = float(Decimal(str(aggregate["rawWeightG"])) + Decimal(str(item["numericQuantity"])))
                aggregate["sourceAmountText"] += " ; " + source_text
            else:
                aggregate = {"ingredientCode": ingredient_code, "rawWeightG": item["numericQuantity"],
                    "mainIngredient": False, "sourceAmountText": source_text}
                aggregated[ingredient_code] = aggregate
                recipe_items.append(aggregate)
        role, role_method = role_for(source, items)
        if recipe_items:
            target_group = {"MAIN_STARCH": {"RICE_GRAIN", "NOODLE_TUBER"}, "PROTEIN_DISH": {"PORK", "POULTRY", "BEEF", "FISH_SEAFOOD", "SOY_TOFU", "EGG"},
                "VEGGIE_DISH": {"LEAFY_VEG", "ROOT_FRUIT_VEG"}, "SNACK": {"FRUIT"}}.get(role, set())
            candidates = [r for r in recipe_items if identities[r["ingredientCode"]]["group"] in target_group] or recipe_items
            max(candidates, key=lambda r: r["rawWeightG"])["mainIngredient"] = True
        recipe_complete = bool(items) and response["ingredientListStatus"] == "PRESENT" and not unresolved_items
        prior_approved = identity in approved_old and approved_old[identity]["imageUrl"] == official_url
        # Known source annotation exceptions stay visible; no fictitious grams.
        if prior_approved and unresolved_items and all(ingredient_name(x["nameSourceText"]) in {"Nước canh", "Gia vị*", "Muối trong dưa cải bẹ*"} for x in unresolved_items):
            recipe_complete = True
        energy = image_energy(response.get("imageEnergyText"))
        energy_match = energy is not None and nutrition["caloriesKcal"] is not None and abs(energy - Decimal(str(nutrition["caloriesKcal"]))) <= ENERGY_TOLERANCE
        heading = response.get("servingHeadingText")
        portion_complete = bool(recipe_complete and heading and energy_match)
        blockers = []
        if not recipe_complete: blockers.append("INCOMPLETE_OR_NON_GRAM_RECIPE_ITEMS")
        if not portion_complete: blockers.append("SOURCE_PORTION_HEADING_OR_ENERGY_MATCH_UNVERIFIED")
        if role_method == "UNRESOLVED_ROLE_BROWSING_ONLY": blockers.append("ROLE_UNRESOLVED")
        for field in CORE:
            if nutrition[field] is None: blockers.append("MISSING_SOURCE_" + field)
        if nutrition["caloriesKcal"] == 0: blockers.append("ZERO_SOURCE_ENERGY")
        if issues: blockers.append("SOURCE_NUTRIENT_QUALITY_FLAGS")
        unresolved_notes = blocking_uncertainties(response.get("uncertainties", []))
        if unresolved_notes and not prior_approved: blockers.append("OCR_UNCERTAINTY_PENDING_REVIEW")
        # Only exact named identities and relevant unprepared forms may fill a
        # missing field from the approved ingredient snapshot. Never copy a dish.
        if recipe_complete:
            for field in ("fiberG", "cholesterolMg", "fatG", "totalCarbG"):
                if nutrition[field] is not None: continue
                total = Decimal(0); components = []; complete = True
                for item in items:
                    ref = ingredient_refs.get(normalize(ingredient_name(item["nameSourceText"])))
                    if item.get("preparationSourceText") and normalize(item["preparationSourceText"]) not in {"raw", "tuoi", "song"}:
                        ref = None  # Do not apply a raw-form reference to a cooked/processed item.
                    value = ref.get("nutrients", {}).get(field) if ref else None
                    fraction = ref.get("edibleFraction") if ref else None
                    if not ref or value is None or (value != 0 and fraction is None) or item.get("unitSourceText") != "g" or item.get("numericQuantity") is None:
                        complete = False; break
                    total += Decimal(str(value)) * Decimal(str(item["numericQuantity"])) * Decimal(str(fraction if fraction is not None else 1)) / 100
                    components.append({"sourceName": item["nameSourceText"], "referenceCode": ref["code"], "per100g": value, "grams": item["numericQuantity"], "edibleFraction": fraction, "evidence": ref["perFieldEvidence"][field]})
                if complete and components:
                    nutrition[field] = float(total.quantize(Decimal(".01"), rounding=ROUND_HALF_UP))
                    field_evidence[field] = {"method": "EXACT_INGREDIENT_IDENTITY_RECIPE_ESTIMATE", "reference": "nin-real-20261123/ingredient-model-links.json", "retention": "assumed1_not_measured", "components": components}
            apply_fct_and_biological_fills(source["name_vi"], items, recipe_complete, nutrition, field_evidence, fct2007, foods_full)
            blockers = [b for b in blockers if not (b.startswith("MISSING_SOURCE_") and nutrition.get(b[len("MISSING_SOURCE_"):]) is not None)]
            nutrition["netCarbG"] = nutrition["totalCarbG"]
            if nutrition["netCarbG"] is not None and "netCarbG" not in field_evidence:
                field_evidence["netCarbG"] = {"method": "FULL_ESTIMATED_CARBOHYDRATE_NO_FIBRE_SUBTRACTION", "carbohydrateEvidenceField": "totalCarbG"}
        gi_reference = glycemic_review.get(code)
        screening = None
        zero_carb_review = gi_reference.get("verifiedZeroCarb") if gi_reference else None
        gi_status = "SOURCE_GI_REQUIRES_PORTION_CARB_REVIEW" if nutrition["estimatedGi"] is not None else "MISSING"
        if gi_reference and gi_reference.get("verifiedDish") is not None:
            apply_measured_glycemic_data(code, nutrition, field_evidence, gi_reference, record["sha256"])
            gi_status = "MATCHED_MEASURED_GI"
        previous = approved_old.get(identity)
        if prior_approved:
            old_quality = json.loads(previous["qualityJson"])
            old_gi = old_quality["perFieldEvidence"].get("estimatedGi", {})
            # A previously reviewed single-ingredient recipe can resolve GI
            # applicability only if the source recipe and its preparation match.
            same_reviewed_recipe = old and response == old_recipe_to_ocr(old, record["sha256"])
            if (gi_status != "MATCHED_MEASURED_GI" and same_reviewed_recipe
                    and len(items) == 1 and role == "PROTEIN_DISH"
                    and portion_complete and nutrition["netCarbG"] == 0
                    and old_quality.get("imageSha256") == record["sha256"]
                    and old_gi.get("method") == "NOT_APPLICABLE_ZERO_CARBOHYDRATE"):
                gi_status = "NOT_APPLICABLE_ZERO_CARBOHYDRATE"
                nutrition["estimatedGi"] = None
                nutrition["glycemicLoad"] = 0
                field_evidence.pop("estimatedGi", None)
                field_evidence["glycemicLoad"] = {"method": gi_status, "sourceUrl": NO_CARB_SOURCE,
                    "carbohydrateEvidence": field_evidence["totalCarbG"]}
                if "MISSING_SOURCE_totalCarbG" in blockers:
                    blockers.remove("MISSING_SOURCE_totalCarbG")
            elif (gi_reference is None and old_quality.get("imageSha256") == record["sha256"]
                    and old_gi.get("giStatus") == "ESTIMATED_NOT_MEASURED"):
                gi_reference = {"sourceRecordId": identity, "previousCatalogCode": previous["code"],
                    "referenceGi": previous["nutrition"]["estimatedGi"],
                    "sourceUrl": old_gi["ingredientGiReference"],
                    "limitation": "Ước tính nguyên liệu của bộ NIN cũ; cần rà lại đối chiếu công thức và carbohydrate theo suất."}
        if zero_carb_review:
            expected_ingredients = zero_carb_review.get("ingredients") or [zero_carb_review["ingredient"]]
            expected_methods = set(zero_carb_review.get("allowedMethods", ["BOILED"]))
            dish_method = cooking(source["name_vi"], role)
            if (zero_carb_review["sourceImageSha256"] != record["sha256"]
                    or zero_carb_review.get("sourceRecordId", identity) != identity
                    or [item["nameSourceText"] for item in items] != expected_ingredients
                    or not portion_complete or role != "PROTEIN_DISH"
                    or dish_method not in expected_methods
                    or not zero_carb_review["sourceUrl"].startswith("https://")
                    or nutrition["estimatedGi"] is not None
                    or any(nutrition[field] not in (0, None) for field in ("totalCarbG", "netCarbG", "fiberG"))):
                raise ValueError(f"Zero-carbohydrate review conflicts with the current recipe: {code}")
            gi_status = "NOT_APPLICABLE_ZERO_CARBOHYDRATE"
            for field in ("totalCarbG", "netCarbG", "fiberG", "glycemicLoad"):
                nutrition[field] = 0
                field_evidence[field] = {"method": gi_status, "sourceUrl": zero_carb_review["sourceUrl"],
                                         "sourceLocator": zero_carb_review["sourceLocator"]}
            blockers = [blocker for blocker in blockers if blocker != "MISSING_SOURCE_totalCarbG"]
        if gi_reference is not None and gi_status == "MISSING":
            gi_status = "REFERENCE_PENDING_MATCH"
        if (gi_status in {"MISSING", "REFERENCE_PENDING_MATCH"}
                and code not in glycemic_review
                and not blockers
                and all(nutrition[field] is not None for field in MEDICAL_FIELDS if field != "glycemicLoad")
                and nutrition["netCarbG"] is not None and 0 < nutrition["netCarbG"] <= 5.0
                and code not in LOW_CARB_EXCLUDED_GI_CODES
                and not normalize(source["name_vi"]).startswith("sushi")):
            gi_status = "LOW_CARB_GL_SCREENING"
            nutrition["estimatedGi"] = None
            screening = {
                "assumedGi": 100,
                "sourceGlucidG": nutrition["netCarbG"],
                "screeningGl": float(Decimal(str(nutrition["netCarbG"])).quantize(Decimal(".01"), rounding=ROUND_HALF_UP)),
                "carbohydrateBasis": "SOURCE_GLUCID_UNVERIFIED_AS_AVAILABLE",
            }
        general_eligible = not blockers
        medical_blockers = blockers + ["MISSING_" + field for field in MEDICAL_FIELDS if nutrition[field] is None]
        if gi_status not in {"NOT_APPLICABLE_ZERO_CARBOHYDRATE", "MATCHED_MEASURED_GI"}:
            # The original NIN cells remain in sourceNutritionUnmodified for review.
            nutrition["estimatedGi"] = None
            nutrition["glycemicLoad"] = None
            field_evidence.pop("estimatedGi", None)
            field_evidence.pop("glycemicLoad", None)
            medical_blockers.append("GI_AND_AVAILABLE_CARBOHYDRATE_EVIDENCE_PENDING")
        elif nutrition["estimatedGi"] is not None and nutrition["estimatedGi"] > 50:
            medical_blockers.append("GI_ABOVE_POLICY_THRESHOLD")
        medical_eligible = not medical_blockers
        allergens = allergen_evidence(items, recipe_complete, identity, record["sha256"])
        if zero_carb_review and len(items) == 1 and "ingredient" in zero_carb_review:
            allergens = {tag: {"status": "ABSENT_CONFIRMED", "sourceUrl": official_url,
                               "sourceRecordId": identity, "sourceImageSha256": record["sha256"],
                               "basis": "Thành phần theo ảnh NIN: thịt lợn tươi, luộc với nước."}
                         for tag in ALLERGENS}
        unit_status = "SOURCE_IMAGE_GRAMS_RAW_OR_COOKED_AS_NAMED_NOT_UNIFORMLY_RAW"
        quality = {"datasetId": "nin-bulk-20261126", "sourceCode": code, "generalEligible": general_eligible,
            "clinicalCompletenessClaimed": False, "medicalEligible": medical_eligible,
            "imageSha256": record["sha256"], "originalImageLocalPath": record["localPath"],
            "dishPhoto": {**photo, "boundsValidated": bounds_ok, "selectedVariant": "READY_CROP" if photo["status"] == "READY" and bounds_ok else "ORIGINAL_SOURCE_FALLBACK", "allOriginalSourceBytesRetained": True},
            "ocrEvidence": recipe_evidence, "ocrResponseSha256": sha(response_path.read_bytes()) if response_path.is_file() else None,
            "ocrUncertainties": response.get("uncertainties", []), "blockingOcrUncertainties": unresolved_notes,
            "ocrReviewStatus": "PENDING_INDEPENDENT_REVIEW" if not prior_approved else "PRIOR_SOURCE_VISUAL_REVIEW",
            "originalRecipe": items, "nonQuantifiedSourceAnnotations": [{**i, "name_vi": i["nameSourceText"], "source_text": " | ".join(str(i.get(k) or "") for k in ("nameSourceText", "amountSourceText", "unitSourceText"))} for i in unresolved_items],
            "ingredientQuantityBasis": unit_status, "cookedWeightStatus": "UNKNOWN_NOT_SUM_OF_RECIPE_GRAMS",
            "cookingMethodStatus": "INFERRED_FROM_DISH_NAME_NOT_SOURCE_COOKING_INSTRUCTIONS",
            "mealSlotEvidence": "GENERAL_REFERENCE_ROLE_COMPATIBILITY_NOT_SOURCE_MEAL_TIME",
            "recipeAggregationMethod": "ADD_ONLY_GRAM_ROWS_WITH_IDENTICAL_FULL_SOURCE_NAME_AND_PREPARATION; ORIGINAL_ROWS_RETAINED_VERBATIM",
            "servingBasis": {"sourceHeading": heading, "sourceImageEnergyText": response.get("imageEnergyText"),
                "apiEnergyKcal": nutrition["caloriesKcal"], "energyMatchToleranceKcal": float(ENERGY_TOLERANCE), "energyMatches": energy_match,
                "method": "SOURCE_SERVING_INFERRED_FROM_IMAGE_RECIPE_HEADING_AND_MATCHING_ENERGY", "quantityG": None,
                "limitation": "Generic ingredients heading does not independently prove every nutrient serving basis. Demonstration inference only; no 100g assumption or cooked mass inferred."},
            "sourceNutritionUnmodified": {"total_energy": source.get("total_energy"), "nutritional_components": source["nutritional_components"]},
            "carbohydrateDefinition": "UNSPECIFIED_SOURCE_GLUCID_FULL_AMOUNT_NO_FIBRE_SUBTRACTION",
            "perFieldEvidence": field_evidence, "unknownFields": [k for k, v in nutrition.items() if v is None],
            "sourceNumericIssues": issues, "generalEligibilityBlockers": blockers,
            "perAllergenEvidence": allergens, "allergenEvidenceScope": "NAMED_SOURCE_RECIPE_INGREDIENTS_ONLY_NOT_CROSS_CONTACT_CERTIFICATION",
            "roleEvidence": role_method, "sourceEnumerationComplete": pointer.get("sourceEnumerationComplete", False),
            "sourceCompletenessWarning": pointer.get("sourceCompletenessWarning")}
        if gi_status != "MISSING":
            quality["glycemicEvidence"] = {"status": gi_status}
            if gi_reference is not None:
                quality["glycemicEvidence"]["reference"] = gi_reference
            if screening is not None:
                quality["glycemicEvidence"]["screening"] = screening
        if ingredient_review := INGREDIENT_LIST_REVIEWS.get(code):
            if (ingredient_review["imageSha256"] != record["sha256"] or unresolved_items
                    or [item["nameSourceText"] for item in items] != ingredient_review["ingredientNames"]):
                raise ValueError(f"Ingredient list review conflicts with the current source: {code}")
            quality["ingredientListReview"] = {**ingredient_review, "sourceUrl": official_url}
        sushi = normalize(source["name_vi"]).startswith("sushi")
        slots = ["MORNING_SNACK", "AFTERNOON_SNACK"] if role == "SNACK" else ["BREAKFAST", "LUNCH", "DINNER"]
        row = {"code": "NIN_BULK_" + code.replace("-", "_"), "nameVi": source["name_vi"], "imageUrl": official_url,
            "sourceRecordId": identity, "sourceUrl": PAGE, "nutritionBasis": NUTRITION_BASIS,
            "qualityJson": json.dumps(quality, ensure_ascii=False), "cookingMethod": cooking(source["name_vi"], role),
            "dishRole": role, "mealSlots": slots, "householdUnitLabel": "1 miếng theo ảnh nguồn" if sushi else "1 khẩu phần theo ảnh nguồn (cơ sở có suy luận)",
            "solverEligible": general_eligible, "allergenEvidenceComplete": all(v["status"] != "UNKNOWN" for v in allergens.values()),
            "portionEvidenceComplete": portion_complete, "minServingScaledX2": 2 if sushi else 1,
            "maxServingScaledX2": 24 if sushi else 8 if role == "SNACK" else 6, "stepServingScaledX2": 2 if sushi else 1,
            "sourceRawPortionWeightG": None, "nutrition": nutrition, "recipeItems": recipe_items}
        dishes.append(row)
        audit_rows.append({"code": row["code"], "sourceCode": code, "nameVi": row["nameVi"], "role": role,
            "generalEligible": general_eligible, "blockers": blockers, "unknownFields": quality["unknownFields"],
            "medicalEligible": medical_eligible, "medicalBlockers": medical_blockers, "glycemicStatus": gi_status,
            "perAllergenStatus": {k: v["status"] for k, v in allergens.items()}, "ocrEvidence": recipe_evidence,
            "cropStatus": photo["status"], "cropBoundsValid": bounds_ok, "sourceImageSha256": record["sha256"]})
    general = [d for d in audit_rows if d["generalEligible"]]
    medical = [d for d in audit_rows if d["medicalEligible"]]
    egg_soy = [d for d in general if all(d["perAllergenStatus"][k] == "ABSENT_CONFIRMED" for k in ("ALLERGEN_EGG", "ALLERGEN_SOY"))]
    report = {"schemaVersion": 1, "datasetId": "nin-bulk-20261126", "sourceCount": len(sources), "exportedBrowsableCount": len(dishes),
        "generalEligibleCount": len(general), "generalPendingCount": len(dishes) - len(general), "clinicalCompletenessClaimed": False,
        "medicalEligibleCount": len(medical), "medicalRoleCounts": dict(Counter(d["role"] for d in medical)),
        "glycemicStatusCounts": dict(Counter(d["glycemicStatus"] for d in audit_rows)),
        "generalRoleCounts": dict(Counter(d["role"] for d in general)),
        "eggSoyAbsenceConfirmedGeneralCount": len(egg_soy), "eggSoyAbsenceConfirmedRoleCounts": dict(Counter(d["role"] for d in egg_soy)),
        "blockerCounts": dict(Counter(b for d in audit_rows for b in d["blockers"])),
        "unknownFieldCounts": dict(Counter(f for d in audit_rows for f in d["unknownFields"])),
        "imageHashValidatedCount": len(dishes), "cropHashValidatedCount": len(dishes),
        "cropBoundsValidatedCount": sum(d["cropBoundsValid"] for d in audit_rows),
        "sourceEnumerationComplete": pointer.get("sourceEnumerationComplete", False), "apiReportedTotal": pointer.get("apiReportedTotal"),
        "rawSourceRows": pointer.get("rawRowCount"), "qaFallbackUsed": False, "runtimeDatabaseApplied": False,
        "original40Modified": False, "dishes": audit_rows}
    fixture = {"schemaVersion": 1, "datasetId": "nin-bulk-20261126", "ingredients": sorted(identities.values(), key=lambda i: i["code"]), "dishes": dishes}
    database_audit = audit_database_boundaries(fixture)
    artifacts = {"nin-source-import.json": fixture, "integration-readiness.json": report,
        "database-boundary-audit.json": database_audit,
        "input-provenance.json": {"sourceSnapshotSha256": sha(source_bytes), "sourcePointer": pointer,
            "inputFiles": [{"path": p.relative_to(ROOT).as_posix() if p.is_relative_to(ROOT) else "../" + p.relative_to(ROOT.parent).as_posix(),
                            "sha256": sha(p.read_bytes())} for p in sorted(set(input_files))],
            "builderSha256": sha(Path(__file__).read_bytes()), "approvedIngredientReferenceSha256": sha((OLD / "ingredient-model-links.json").read_bytes())}}
    for name, value in artifacts.items():
        if check:
            if load(output / name) != value: raise ValueError(f"Stale generated output {name}")
        else: write(output / name, value)
    print(json.dumps({k: v for k, v in report.items() if k not in {"dishes", "blockerCounts", "unknownFieldCounts"}}, ensure_ascii=True))
    return artifacts


def apply_measured_glycemic_data(code, nutrition, evidence, reference, image_hash):
    verified = reference["verifiedDish"]
    if verified.get("availableCarbBasis") != "VERIFIED_AVAILABLE_CARBOHYDRATE":
        raise ValueError(f"Measured GI admission requires a verified available carbohydrate basis: {code}")
    if (verified["sourceImageSha256"] != image_hash
            or not all(isinstance(value, str) and value.startswith("https://")
                       for value in (reference["sourceUrl"], verified["availableCarbSourceUrl"]))
            or not reference["referenceFood"].strip() or not verified["matchRationale"].strip()):
        raise ValueError(f"Verified GI evidence does not match the current NIN recipe: {code}")
    gi = Decimal(str(reference["referenceGi"]))
    carbs = Decimal(str(verified["availableCarbPerServingG"]))
    if not gi.is_finite() or not 0 < gi <= 100 or not carbs.is_finite() or carbs <= 0:
        raise ValueError(f"Invalid measured GI or available carbohydrate: {code}")
    if nutrition["netCarbG"] is None or carbs != Decimal(str(nutrition["netCarbG"])):
        raise ValueError(f"Verified available carbohydrate differs from the NIN serving: {code}")
    if nutrition["estimatedGi"] is not None and gi != Decimal(str(nutrition["estimatedGi"])):
        raise ValueError(f"Verified measured GI conflicts with the original source: {code}")
    nutrition["estimatedGi"] = float(gi)
    nutrition["glycemicLoad"] = float((gi * carbs / 100).quantize(Decimal(".01"), rounding=ROUND_HALF_UP))
    evidence["estimatedGi"] = {"method": "MATCHED_MEASURED_GI", "sourceUrl": reference["sourceUrl"],
        "referenceFood": reference["referenceFood"], "matchRationale": verified["matchRationale"]}
    evidence["netCarbG"] = {"method": "VERIFIED_AVAILABLE_CARBOHYDRATE_PER_SOURCE_SERVING",
        "sourceUrl": verified["availableCarbSourceUrl"], "valueG": float(carbs)}
    evidence["glycemicLoad"] = {"method": "MEASURED_GI_X_VERIFIED_AVAILABLE_CARBOHYDRATE_DIV100"}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--staging", type=Path, default=STAGING)
    parser.add_argument("--output", type=Path, default=OUTPUT)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    build(args.staging, args.output, args.check)
