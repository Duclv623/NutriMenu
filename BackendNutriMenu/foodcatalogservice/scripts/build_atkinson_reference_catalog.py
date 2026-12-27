"""Build browseable GI study samples from Atkinson 2021, Supplemental Table 1.

The catalog treats each row as its own tested sample. Only the study's GI,
test-portion mass, and available carbohydrate are used. Other nutrients and
allergens stay unknown; these samples cannot enter a solver pool.
"""
import argparse
import hashlib
import json
import re
from collections import Counter
from decimal import Decimal, ROUND_HALF_UP
from pathlib import Path

from pypdf import PdfReader

from audit_glycemic_bulk import CATALOG, SOURCE_URLS, number

SOURCE_URL = SOURCE_URLS["atkinson-table1.pdf"]
ARTICLE_DOI = "https://doi.org/10.1093/ajcn/nqab233"
OUTPUT = CATALOG / "published-gi/atkinson-2021-reference.json"

# Offer samples from food categories usable in a meal or snack. Categories
# for beverages, infant formulas, supplements and sweeteners are excluded.
FOOD_CATEGORIES = {
    "BAKERY PRODUCTS": "SNACK",
    "BREADS": "MAIN_STARCH",
    "BREAKFAST CEREALS": "COMPOSITE_DISH",
    "CEREAL GRAINS": "MAIN_STARCH",
    "COOKIES": "SNACK",
    "CRACKERS": "SNACK",
    "DAIRY PRODUCTS AND ALTERNATIVES": "SNACK",
    "FRUIT AND FRUIT PRODUCTS": "SNACK",
    "LEGUMES": "PROTEIN_DISH",
    "NUTS": "SNACK",
    "PASTA AND NOODLES": "MAIN_STARCH",
    "SNACK FOODS AND CONFECTIONERY": "SNACK",
    "SOUPS": "SOUP",
    "VEGETABLES": "VEGGIE_DISH",
    "REGIONAL OR TRADITIONAL FOODS": "COMPOSITE_DISH",
}
OTHER_CATEGORIES = {
    "BEVERAGES", "INFANT FORMULA AND WEANING FOODS", "SUGARS AND SYRUPS",
    "MEAL REPLACEMENT & WEIGHT MANAGEMENT PRODUCTS", "NUTRITIONAL SUPPORT PRODUCTS",
    "FRUIT AND VEGETABLE JUICES",
}


def extract_spans(page):
    spans = []

    def visitor(text, _cm, tm, _font, _size):
        if value := " ".join(text.split()):
            spans.append((tm[4], tm[5], value))

    page.extract_text(visitor_text=visitor)
    return spans


def extract_samples(pdf):
    category = None
    for page_number, page in enumerate(PdfReader(pdf).pages, 1):
        if page_number == 1:
            continue
        spans = extract_spans(page)
        indexes = [i for i, (x, y, value) in enumerate(spans)
                   if 44 <= x <= 60 and 0 < y < 500 and value.isdecimal()]
        previous = 0
        for begin, end in zip(indexes, indexes[1:] + [len(spans)]):
            for x, _, text in spans[previous:begin]:
                if 69 < x < 90 and text.upper() in (FOOD_CATEGORIES.keys() | OTHER_CATEGORIES):
                    category = text.upper()
            previous = begin + 1
            if category not in FOOD_CATEGORIES:
                continue

            _, y, item = spans[begin]
            fields = spans[begin + 1:end]
            country_index = next((i for i, (x, baseline, _) in enumerate(fields)
                                  if 275 < x < 335 and abs(y - baseline) < 16), None)
            if not country_index or not 73 <= fields[0][0] <= 80:
                continue

            name = " ".join(value for _, _, value in fields[:country_index])
            name = re.sub(r" +([®™,)])|\( +", lambda m: m[1] or "(", name)
            _, last_baseline, last_fragment = fields[country_index - 1]
            if last_baseline > y + 1.5 and last_fragment.isdigit():
                name = re.sub(r" +(1[0-9]|2[0-9]|[1-9])$", "", name)
            country = fields[country_index][2]
            columns = fields[country_index + 1:]

            def cell(left, right):
                return next((value for x, baseline, value in columns
                             if left <= x <= right and abs(y - baseline) < 3), "")

            gi = number(cell(380, 415))
            participants = re.fullmatch(r"Normal,?\s+(\d+)", cell(435, 495))
            carb = number(cell(496, 524))
            grams = number(cell(527, 565))
            reference = cell(567, 624)
            if not (name and len(name) <= 200 and gi and 0 < gi <= 55 and carb in {25, 50}
                    and grams is not None and carb <= grams < 10000 and participants
                    and int(participants[1]) >= 10 and reference == "Glucose, 2h"):
                continue
            year = next((value[:4] for x, baseline, value in columns
                         if 336 <= x <= 380 and abs(y - baseline) < 10
                         and re.fullmatch(r"\d{4}[-*]?", value)), None)
            if not year:
                continue
            yield dict(item=int(item), page=page_number, name=name, country=country, year=int(year),
                       category=category, gi=gi, grams=grams, availableCarbG=carb)


def study_gl(gi, carb):
    return float((Decimal(str(gi)) * Decimal(str(carb)) / 100)
                 .quantize(Decimal("0.01"), rounding=ROUND_HALF_UP))


def dish(sample):
    item = sample["item"]
    gram_label = str(sample["grams"]).replace(".", ",")
    location = f"Atkinson 2021, phụ lục 1, mục {item}, trang PDF {sample['page']}"
    url = f"{SOURCE_URL}#page={sample['page']}"
    fields = {}
    for key, method in (
        ("estimatedGi", "MATCHED_MEASURED_GI"),
        ("netCarbG", "PUBLISHED_TEST_PORTION"),
        ("glycemicLoad", "MEASURED_GI_X_VERIFIED_AVAILABLE_CARBOHYDRATE_DIV100"),
    ):
        fields[key] = dict(method=method, sourceUrl=url, sourceLocator=location)
    quality = dict(
        datasetId="published-gi", generalEligible=False, medicalEligible=False,
        browseStudyReference=True, carbohydrateDefinition="VERIFIED_AVAILABLE_CARBOHYDRATE",
        study=dict(sample, sourceLocator=location, articleUrl=ARTICLE_DOI),
        servingBasis=f"{gram_label} g theo cột khối lượng phần thử trong phụ lục",
        glycemicEvidence=dict(status="MATCHED_MEASURED_GI", reference=dict(
            sourceUrl=url, sourceLocator=location, referenceFood=sample["name"])),
        perFieldEvidence=fields,
    )
    return dict(
        code=f"GI_PUBLISHED_ATK21_{item:04d}", nameVi=sample["name"], imageUrl="",
        sourceRecordId=f"ATK21-T1-{item:04d}", sourceUrl=url,
        nutritionBasis="PUBLISHED_GI_TEST_PORTION",
        qualityJson=json.dumps(quality, ensure_ascii=False, separators=(",", ":")),
        cookingMethod="AS_TESTED", dishRole=FOOD_CATEGORIES[sample["category"]],
        mealSlots=[], householdUnitLabel=f"Phần thử trong nghiên cứu ({gram_label} g)",
        solverEligible=False, allergenEvidenceComplete=False, portionEvidenceComplete=True,
        minServingScaledX2=2, maxServingScaledX2=2, stepServingScaledX2=2,
        nutrition=dict(netCarbG=sample["availableCarbG"], estimatedGi=sample["gi"],
                       glycemicLoad=study_gl(sample["gi"], sample["availableCarbG"])),
        recipeItems=[],
    )


def fixture(pdf):
    selected = {}
    ids = set()
    for sample in extract_samples(pdf):
        if sample["item"] in ids:
            raise ValueError(f"Repeated item number {sample['item']}")
        ids.add(sample["item"])
        # The full lab report for GIL-1747 is already represented in source-import.json.
        if "holista" in sample["name"].casefold() and sample["gi"] == 38:
            continue
        identity = (re.sub(r"\W+", "", sample["name"].casefold()), sample["country"].casefold())
        previous = selected.get(identity)
        if previous is None or sample["year"] > previous["year"]:
            selected[identity] = sample
    if not selected:
        raise ValueError("No study samples found in Supplemental Table 1")
    ordered = sorted(selected.values(), key=lambda sample: sample["item"])
    return {"schemaVersion": 1, "datasetId": "published-gi", "ingredients": [],
            "dishes": [dish(sample) for sample in ordered]}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("supplement", type=Path)
    parser.add_argument("--output", type=Path, default=OUTPUT)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    # Pin the source edition because the coordinate parser is specific to these pages.
    if hashlib.sha256(args.supplement.read_bytes()).hexdigest() != SOURCE_SHA256:
        parser.error("This parser requires the archived Atkinson 2021 Supplemental Table 1")
    data = fixture(args.supplement)
    output = json.dumps(data, ensure_ascii=False, indent=2) + "\n"
    if args.check:
        if args.output.read_text("utf-8") != output:
            parser.error("The checked-in study sample catalog differs from the current build")
    else:
        args.output.write_text(output, "utf-8")
    print(len(data["dishes"]), dict(Counter(row["dishRole"] for row in data["dishes"])))


SOURCE_SHA256 = "e930c4a090697abd4f7331a64837b524cf4701513cbb9865a739f4f9fb131061"

if __name__ == "__main__":
    main()
