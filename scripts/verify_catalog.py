"""Validate the packaged NIN catalog, immutable local photos and RAG source hashes."""
from collections import Counter
from decimal import Decimal, ROUND_HALF_UP
from pathlib import Path
import argparse
import hashlib
import json

ROOT = Path(__file__).resolve().parents[1]
def digest(path): return hashlib.sha256(path.read_bytes()).hexdigest()

def audit_published_glycemic_samples(path, catalog_path):
    evidence = json.loads(path.read_text('utf-8'), parse_float=Decimal)
    assert evidence['schemaVersion'] == 1
    observed = set()
    counts = Counter()
    published = json.loads(catalog_path.read_text('utf-8'), parse_float=Decimal)
    assert published['schemaVersion'] == 1
    approved = {dish['code']: dish for dish in published['dishes']}
    imported_codes = set()
    for sample in evidence['samples']:
        assert sample['id'] not in observed, sample['id']
        observed.add(sample['id'])
        assert sample['sourceUrl'].startswith('https://') and sample['sourceLocator'].strip(), sample['id']
        gi = Decimal(sample['glucoseScaleGi'])
        assert gi.is_finite() and gi > 0, sample['id']
        portion = sample['studyPortion']
        if portion['quantity'] is not None:
            assert portion['unit'] in {'g', 'mL'} and portion['quantity'] > 0, sample['id']
        else:
            assert portion['unit'] is None, sample['id']
        carbs = portion['availableCarbG']
        if carbs is not None:
            assert 0 < carbs and (portion['unit'] != 'g' or carbs <= portion['quantity']), sample['id']
            study_gl = (gi * Decimal(carbs) / 100).quantize(Decimal('0.01'), rounding=ROUND_HALF_UP)
            assert Decimal(portion['calculatedGl']) == study_gl, sample['id']
            counts['withCalculatedStudyGl'] += 1
        else:
            assert portion['calculatedGl'] is None, sample['id']
        assert sample['missingEvidence'] or sample.get('matchedProductEvidence'), sample['id']
        if gi <= 50:
            counts['withinCatalogGiLimit'] += 1
        if code := sample.get('catalogCode'):
            assert code.startswith('GI_PUBLISHED_') and code not in imported_codes, code
            dish = approved[code]
            values = dish['nutrition']
            assert dish['sourceUrl'] == sample['sourceUrl'] and dish['dishRole'] == sample['role'], code
            assert dish['portionEvidenceComplete'] and dish['solverEligible'], code
            assert carbs is not None and values['estimatedGi'] == gi and values['netCarbG'] == carbs, code
            assert Decimal(values['glycemicLoad']) == study_gl, code
            assert all(values[field] is not None for field in (
                'caloriesKcal', 'fiberG', 'sodiumMg', 'cholesterolMg', 'proteinG', 'fatG')), code
            if composition := sample.get('compositionEvidence'):
                quality = json.loads(dish['qualityJson'], parse_float=Decimal)
                assert quality['compositionEvidence'] == composition and composition['sourceUrl'].startswith('https://'), code
                for field, per_100g in composition['valuesPer100g'].items():
                    scaled = (Decimal(per_100g) * Decimal(portion['quantity']) / 100).quantize(
                        Decimal('0.01'), rounding=ROUND_HALF_UP)
                    assert values[field] == scaled, (code, field)
                    assert quality['perFieldEvidence'][field]['method'] == 'SCALED_REFERENCE_COMPOSITION', (code, field)
            imported_codes.add(code)
    assert imported_codes == approved.keys() and len(imported_codes) == len(published['dishes'])
    return {'total': len(observed), **counts, 'importedCatalogDishes': len(imported_codes),
            'sourceFileSha256': digest(path), 'catalogFileSha256': digest(catalog_path)}


def audit_external_study_catalog(path):
    catalog = json.loads(path.read_text('utf-8'), parse_float=Decimal)
    assert catalog['schemaVersion'] == 1 and catalog['datasetId'] == 'published-gi'
    assert not catalog['ingredients']
    counts = Counter()
    codes = set()
    for dish in catalog['dishes']:
        code = dish['code']
        quality = json.loads(dish['qualityJson'], parse_float=Decimal)
        sample = quality['study']
        n = dish['nutrition']
        assert code not in codes and code == f"GI_PUBLISHED_ATK21_{sample['item']:04d}", code
        codes.add(code)
        assert dish['sourceRecordId'] == f"ATK21-T1-{sample['item']:04d}", code
        assert dish['sourceUrl'].startswith('https://') and dish['sourceUrl'].endswith(f"#page={sample['page']}"), code
        assert set(n) == {'estimatedGi', 'netCarbG', 'glycemicLoad'} and n['netCarbG'] in {25, 50}, code
        assert 0 < n['estimatedGi'] == sample['gi'] <= 55 and n['netCarbG'] == sample['availableCarbG'] <= sample['grams'], code
        expected_gl = (Decimal(n['estimatedGi']) * Decimal(n['netCarbG']) / 100).quantize(Decimal('0.01'), rounding=ROUND_HALF_UP)
        assert n['glycemicLoad'] == expected_gl, code
        assert (quality['browseStudyReference'] and dish['portionEvidenceComplete'] and not dish['solverEligible']
                and not quality['generalEligible'] and not quality['medicalEligible']
                and not dish['allergenEvidenceComplete'] and not dish['mealSlots'] and not dish['recipeItems']), code
        assert quality['glycemicEvidence']['status'] == 'MATCHED_MEASURED_GI', code
        counts[dish['dishRole']] += 1
    return {'sampleCount': len(codes), 'roleCounts': dict(counts), 'catalogFileSha256': digest(path)}


def verify(legacy_root=None):
    folder = ROOT / 'BackendNutriMenu/foodcatalogservice/src/main/resources/catalog/nin-bulk-20261126'
    catalog_path = folder / 'nin-source-import.json'
    catalog = json.loads(catalog_path.read_text('utf-8'))
    readiness = json.loads((folder / 'integration-readiness.json').read_text('utf-8'))
    dishes = catalog['dishes']
    codes = {dish['code'] for dish in dishes}
    assert len(codes) == len(dishes) == readiness['sourceCount']
    assert all(code.startswith('NIN_BULK_') for code in codes)
    glycemic_counts = Counter(
        json.loads(dish['qualityJson']).get('glycemicEvidence', {}).get('status', 'MISSING') for dish in dishes)
    assert glycemic_counts == readiness['glycemicStatusCounts'], 'Glycemic evidence counts do not match'
    text = (ROOT / 'frontend/src/data/ninImages.ts').read_text('utf-8')
    images = json.loads(text.split('export const ninImages:', 1)[1].split(' = ',1)[1].strip().removesuffix(';'))
    assert codes <= images.keys(), 'A catalog dish has no image mapping'
    for code, asset in images.items():
        file = ROOT / 'frontend/public' / asset['localAssetPath'].lstrip('/')
        assert file.is_relative_to(ROOT / 'frontend/public') and file.is_file(), f'Missing image: {code}'
        assert digest(file) == asset['sha256'], f'Image hash mismatch: {code}'
    manifest = json.loads((ROOT / 'ai-service/config/sources.json').read_text('utf-8'))
    verified_sources = 0
    for source in manifest['sources']:
        if source.get('enabled') is False: continue
        if source.get('sha256'):
            assert digest(ROOT / 'ai-service/data' / source['filename']) == source['sha256'], source['id']
        if source.get('original_raw_file'):
            original = ROOT / 'ai-service/data/collected' / source.get('original_collection','rag_supplements_2026-10-08') / source['original_raw_file']
            assert digest(original) == source['original_sha256'], source['id']
        verified_sources += 1
    if legacy_root:
        original = Path(legacy_root) / 'foodcatalogservice/src/main/resources/catalog/nin-bulk-20261126/nin-source-import.json'
        assert digest(original) == digest(catalog_path), 'Catalog changed during port'
    result = {'dataset':catalog['datasetId'],'dishes':len(dishes),'generalEligible':readiness['generalEligibleCount'],
              'medicalEligible':readiness['medicalEligibleCount'],'glycemicStatusCounts':dict(glycemic_counts),
              'imageMappings':len(images),
              'uniqueImageFiles':len({a['localAssetPath'] for a in images.values()}),
              'ragSourcesVerified':verified_sources,'catalogSha256':digest(catalog_path)}
    approved_path = folder.parent / 'published-gi/source-import.json'
    reference_path = folder.parent / 'published-gi/atkinson-2021-reference.json'
    result['publishedResearchSamples'] = audit_published_glycemic_samples(
        folder / 'published-glycemic-samples.json', approved_path)
    result['externalStudyCatalog'] = audit_external_study_catalog(reference_path)
    approved = json.loads(approved_path.read_text('utf-8'), parse_float=Decimal)['dishes']
    reference = {dish['code']: dish for dish in json.loads(reference_path.read_text('utf-8'))['dishes']}
    promoted = [dish for dish in approved if dish['code'] in reference]
    for dish in promoted:
        sample = reference[dish['code']]
        quality = json.loads(dish['qualityJson'], parse_float=Decimal)
        assert dish['sourceRecordId'] == sample['sourceRecordId'] and dish['sourceUrl'] == sample['sourceUrl'], dish['code']
        assert all(dish['nutrition'][key] == value for key, value in sample['nutrition'].items()), dish['code']
        if match := quality.get('matchedProductEvidence'):
            carbs = match['labelNutrientsPer100g']['availableCarbG'] * quality['study']['grams'] / 100
            assert abs(carbs - dish['nutrition']['netCarbG']) <= Decimal('0.02'), dish['code']
        else:
            assert quality['compositionEvidence']['valuesPer100g'], dish['code']
    result['externalStudyCatalog']['promotedSampleCount'] = len(promoted)
    result['activeCatalogDishes'] = (len(dishes) + result['publishedResearchSamples']['importedCatalogDishes']
                                    + result['externalStudyCatalog']['sampleCount'] - len(promoted))
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return result

if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('--legacy-root', type=Path)
    args = parser.parse_args()
    verify(args.legacy_root)
