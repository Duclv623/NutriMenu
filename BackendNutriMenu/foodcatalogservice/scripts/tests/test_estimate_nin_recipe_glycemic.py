import json
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import estimate_nin_recipe_glycemic as estimate


def ingredient(name, grams):
    return {"nameSourceText": name, "numericQuantity": grams, "unitSourceText": "g"}


def dish(name, recipe, glucid=20, portion=True):
    return {"code": "TEST", "nameVi": name, "dishRole": "SNACK", "sourceUrl": "https://example.org",
            "sourceRecordId": "test", "portionEvidenceComplete": portion, "nutrition": {"netCarbG": glucid},
            "qualityJson": json.dumps({"originalRecipe": recipe})}


def calculate(value, rules):
    return estimate.recipe_result(value, rules, {}, {}, None, {})


class RecipeGlycemicAuditTests(unittest.TestCase):
    def test_weighted_gl_and_gi_use_the_individual_ingredient_grams(self):
        rules = {"a": [("plain", [{"gi": 40, "grams": 100, "availableCarbG": 50}], True)],
                 "b": [("plain", [{"gi": 80, "grams": 100, "availableCarbG": 25}], True)]}
        row = calculate(dish("A và B", [ingredient("A", 20), ingredient("B", 20)]), rules)
        self.assertEqual(row["category"], "RECIPE_ESTIMATE")
        self.assertEqual(row["estimates"]["carb"], 15)
        self.assertEqual(row["estimates"]["gi"], 53.33)
        self.assertEqual(row["estimates"]["gl"], 8)
        self.assertFalse(row["medicalEligible"])

    def test_unmatched_sauce_leaves_the_dish_total_unknown(self):
        rules = {"a": [("plain", [{"gi": 40, "grams": 100, "availableCarbG": 50}], True)]}
        row = calculate(dish("A với sốt", [ingredient("A", 20), ingredient("Nước sốt", 20)]), rules)
        self.assertEqual(row["category"], "UNRESOLVED")
        self.assertEqual(row["matchedComponents"], 1)
        self.assertEqual(row["components"][0]["glContribution"], 4)
        self.assertIsNone(row["estimates"]["gl"])

    def test_cooked_weight_cannot_use_dry_density(self):
        rules = {"cơm trắng": [("plain", [{"gi": 50, "grams": 100, "availableCarbG": 80}], False)]}
        row = calculate(dish("Cơm trắng", [ingredient("Cơm trắng", 150)], glucid=30), rules)
        self.assertEqual(row["category"], "NIN_GLUCID_SCENARIO")
        self.assertIsNone(row["estimates"]["carb"])
        self.assertIsNone(row["estimates"]["gl"])
        self.assertEqual(row["estimates"]["scenarioGl"], 15)

    def test_unknown_source_glucid_cannot_corroborate_a_zero_recipe(self):
        row = calculate(dish("Nước lọc", [ingredient("Nước lọc", 100)], glucid=None), {})
        self.assertEqual(row["category"], "UNRESOLVED")
        self.assertIsNone(row["estimates"]["gl"])
        self.assertIn("ESTIMATED_ZERO_CARB_NOT_SUPPORTED_BY_SOURCE", row["blockers"])

    def test_unverified_serving_blocks_the_dish_total(self):
        rules = {"a": [("plain", [{"gi": 40, "grams": 100, "availableCarbG": 50}], True)]}
        row = calculate(dish("A", [ingredient("A", 20)], portion=False), rules)
        self.assertEqual(row["category"], "UNRESOLVED")
        self.assertIsNone(row["estimates"]["gl"])
        self.assertIn("PORTION_EVIDENCE_INCOMPLETE", row["blockers"])


if __name__ == "__main__":
    unittest.main()
