"""Review all current NutriMenu2 dishes against published GI sources.

Source files are unmodified downloads from SOURCE_URLS. Output is a review ledger.
Keep measured study samples, matches awaiting review, and solver eligibility distinct.
"""
import argparse
import hashlib
import html.parser
import json
import math
import re
import unicodedata
from collections import Counter, defaultdict
from decimal import Decimal, ROUND_HALF_UP
from pathlib import Path

from pypdf import PdfReader


ROOT = Path(__file__).resolve().parents[3]
CATALOG = ROOT / 'BackendNutriMenu/foodcatalogservice/src/main/resources/catalog'
SOURCE_URLS = {
    'atkinson-table1.pdf': 'https://nutritotal.com.br/pro/wp-content/uploads/2021/09/Tabela1_IG.pdf',
    'atkinson-table2.pdf': 'https://nutritotal.com.br/pro/wp-content/uploads/sites/3/2021/09/Tabela2_IG.pdf',
    'sydney.html': 'https://glycemicindex.com/gi-search/',
    'non-western.html': 'https://pmc.ncbi.nlm.nih.gov/articles/PMC7791047/',
    'nri-vn.pdf': 'https://viendinhduongtphcm.org/Media/Tai_lieu_chuyen_mon/Dinh_duong_noi_khoa/GI_GL.pdf',
    'chan-vn-alt.pdf': 'https://www.naturaleater.com/science-articles/GI-Vietnamese.pdf',
    'robert-fruits.pdf': 'https://apjcn.nhri.org.tw/server/APJCN/17/1/35.pdf',
}
EVIDENCE_TYPES = {
    'atkinson-table1.pdf': 'ISO_CONSISTENT_COMPENDIUM',
    'atkinson-table2.pdf': 'PROTOCOL_DEVIATION_OR_WIDE_VARIABILITY',
    'sydney.html': 'PUBLIC_GI_DATABASE',
    'non-western.html': 'REGIONAL_RESEARCH_REVIEW',
    'nri-vn.pdf': 'VIETNAMESE_SECONDARY_SUMMARY',
    'chan-vn-alt.pdf': 'PRIMARY_STUDY',
    'robert-fruits.pdf': 'PRIMARY_STUDY',
    'published-glycemic-samples.json': 'PROJECT_STUDY_LEDGER',
}
STOP = set('with and of the a in to for cooked prepared made served containing based style size regular '
           'one serving from or no not without ns mean food using grams g ml added plain'
           .split())
FORMS = {
    'boiled': 'boil', 'simmered': 'boil', 'steamed': 'steam', 'raw': 'raw', 'fresh': 'fresh',
    'fried': 'fry', 'stirfried': 'fry', 'grilled': 'grill', 'roasted': 'roast', 'baked': 'bake',
    'dried': 'dry', 'canned': 'canned', 'instant': 'instant', 'porridge': 'porridge', 'congee': 'porridge',
    'juice': 'juice', 'smoothie': 'smoothie', 'soup': 'soup', 'broth': 'soup', 'tea': 'tea',
}
EXCLUSIVE_FORMS = set('boil steam raw fry grill roast bake dry canned instant juice smoothie soup tea porridge'.split())
WORD_ALIASES = {
    'noodles': 'noodle', 'vermicelli': 'noodle', 'bananas': 'banana', 'apples': 'apple',
    'carrots': 'carrot', 'potatoes': 'potato', 'pears': 'pear', 'rolls': 'roll',
    'cakes': 'cake', 'buns': 'bun', 'beans': 'bean', 'grapes': 'grape', 'breads': 'bread',
    'peas': 'pea', 'oranges': 'orange', 'strawberries': 'strawberry', 'yoghurt': 'yogurt',
    'lychees': 'lychee', 'mangoes': 'mango', 'fries': 'fry', 'biscuits': 'biscuit',
}


def load(path):
    return json.loads(path.read_text('utf-8'))


class TableRows(html.parser.HTMLParser):
    def __init__(self):
        super().__init__()
        self.rows = []
        self.row = None
        self.cell = None
        self.depth = 0

    def handle_starttag(self, tag, attrs):
        if tag == 'table':
            self.depth += 1
        elif self.depth and tag == 'tr':
            self.row = []
        elif self.row is not None and tag in {'td', 'th'}:
            self.cell = []

    def handle_data(self, data):
        if self.cell is not None:
            self.cell.append(data)

    def handle_endtag(self, tag):
        if tag == 'table':
            self.depth -= 1
        if tag in {'td', 'th'} and self.cell is not None:
            self.row.append(' '.join(' '.join(self.cell).split()))
            self.cell = None
        elif tag == 'tr' and self.row is not None:
            self.rows.append(self.row)
            self.row = None


def table_rows(path):
    parser = TableRows()
    parser.feed(path.read_text('utf-8'))
    return parser.rows


def number(text):
    m = re.fullmatch(r'(\d+(?:[.,]\d+)?)\s*(?:±\s*\d+(?:[.,]\d+)?)?', text.strip())
    if not m:
        return None
    v = float(m[1].replace(',', '.'))
    return int(v) if v.is_integer() else v


def published(file, locator, name, gi, *, region='', carb=None, mass=None, volume=None,
              nominal_gl=None, reference='', vietnamese_alias=None):
    sample_gl = None
    if carb is not None:
        sample_gl = float((Decimal(str(gi)) * Decimal(str(carb)) / 100)
                          .quantize(Decimal('0.01'), rounding=ROUND_HALF_UP))
    return {'source': file, 'entry': locator, 'name': name, 'publishedGi': gi, 'region': region,
            'studyCarbG': carb, 'studyPortionG': mass, 'studyPortionMl': volume, 'studyGl': sample_gl,
            'publishedNominalGl': nominal_gl, 'reference': reference, 'evidenceType': EVIDENCE_TYPES[file],
            'vietnameseAlias': vietnamese_alias}


def supplement(path):
    start = re.compile(r'^\s*(\d{1,4}) {2,}\S')
    for page, pdf_page in enumerate(PdfReader(path).pages, 1):
        current = None
        lines = pdf_page.extract_text(extraction_mode='layout').splitlines()
        for line_no, line in enumerate(lines):
            if m := start.match(line):
                cells = re.split(r' {2,}', line.strip())
                # The first columns are item, label, country, year, GI, GL, subjects, available carb, mass.
                if len(cells) < 9 or number(cells[4]) is None or not re.search(r'\d{4}', cells[3]):
                    current = None
                    continue
                gi = number(cells[4])
                if not 0 < gi <= 200:
                    current = None
                    continue
                name_start = line.index(cells[1], m.end(1))
                name_end = line.index(cells[2], name_start + len(cells[1]))
                carb = number(cells[7])
                mass = number(cells[8])
                # These tables record the empirical test amount, which differs from their nominal GL basis.
                if carb is not None and (carb <= 0 or (mass is not None and mass < carb)):
                    carb = None
                name = cells[1]
                if line_no and name.startswith(('from ', 'with ', 'and ')):
                    previous = lines[line_no - 1]
                    if not previous[:name_start].strip():
                        leading = previous[name_start:name_end].strip()
                        if leading:
                            name = leading + ' ' + name
                current = published(path.name, f'item {cells[0]}, p. {page}', name, gi,
                                    region=cells[2], carb=carb, mass=mass, nominal_gl=number(cells[5]),
                                    reference='Atkinson et al. 2021, supplemental table '+('1' if 'table1' in path.name else '2'))
                yield current
            elif current is not None and line.strip():
                prefix = line[:name_start]
                continuation = line[name_start:name_end].strip()
                if not prefix.strip() and continuation and len(line) - len(line.lstrip()) <= name_start + 3:
                    looks_like_heading = len(continuation.split()) < 3 and continuation[0].isupper()
                    if not looks_like_heading and not continuation.startswith(('Average', 'Supplemental', 'Food Number')):
                        current['name'] += ' ' + continuation


def chan_samples():
    # Mean GI across the groups from Table 2, with the test amounts from Table 1.
    # The weight basis (e.g. uncooked vs cooked) stays as stated in the publication.
    foods = (
        ('Dried rice noodles', 'Bún gạo khô', 'Thailand', 61, 61.3),
        ('Fresh rice noodles', 'Bún tươi', 'Australia', 40, 110),
        ('Mung bean noodles LungKow', 'Miến đậu xanh', 'China', 39, 60.4),
        ('Glutinous rice', 'Gạo nếp', 'Thailand', 94, 65.5),
        ('Long grain jasmine rice', 'Gạo thơm Jasmine', 'Thailand', 109, 63.2),
        ('Broken rice', 'Gạo tấm', 'Thailand', 86, 63.2),
        ('Canned lychee, drained', 'Vải đóng hộp', 'China', 79, 292.4),
        ('Fresh custard apple', 'Na', 'Australia', 58, 316.5),
        ('Full-cream sweetened condensed milk', 'Sữa đặc có đường', 'Australia', 61, 90.2),
    )
    for n, (name, alias, region, gi, mass) in enumerate(foods, 1):
        sample = published('chan-vn-alt.pdf', f'Tables 1–2, food {n}', name, gi,
                           region=region, carb=50, mass=mass, vietnamese_alias=alias,
                           reference='Chan et al. 2001, DOI 10.1038/sj.ejcn.1601265')
        sample['sourceUrl'] = 'https://doi.org/10.1038/sj.ejcn.1601265'
        yield sample


def robert_samples():
    # Tables 1 and 2. The paper derives available carbohydrate from composition tables.
    foods = (
        ('Durian (Durio zibethinus)', 'Sầu riêng', 49, 207),
        ('Papaya (Carica papaya)', 'Đu đủ', 58, 943),
        ('Pineapple (Ananas comosa)', 'Dứa ta', 82, 543),
        ('Watermelon (red variety)', 'Dưa hấu', 55, 893),
    )
    for name, alias, gi, mass in foods:
        yield published('robert-fruits.pdf', 'Tables 1–2', name, gi, region='Malaysia', carb=50, mass=mass,
                        vietnamese_alias=alias, reference='Robert et al. 2008, PMID 18364324')


def references(folder, studies_path):
    for file in ('atkinson-table1.pdf', 'atkinson-table2.pdf'):
        yield from supplement(folder / file)
    for row in table_rows(folder / 'sydney.html'):
        if len(row) == 13 and (gi := number(row[1])) is not None and 0 < gi <= 200:
            # Sydney's “average carbohydrate portion” is the database's category standard.
            yield published('sydney.html', row[0], row[0], gi, region=row[4],
                            nominal_gl=number(row[7]), reference=row[8])
    for row in table_rows(folder / 'non-western.html'):
        if len(row) == 10 and row[0].isdigit() and (gi := number(row[4])) is not None and 0 < gi <= 200:
            carb, mass = number(row[7]), number(row[6])
            if carb is not None and (carb <= 0 or (mass is not None and carb > mass)):
                carb = None
            yield published('non-western.html', 'Table 1, row ' + row[0], row[3], gi, region=row[2],
                            carb=carb, mass=mass, reference='Se et al. 2021, reference '+row[1])
    for page, pdf_page in enumerate(PdfReader(folder / 'nri-vn.pdf').pages, 1):
        for line in pdf_page.extract_text(extraction_mode='layout').splitlines():
            match = re.fullmatch(r'\s*(.+?)\s*\(([1-5])\) {2,}(\d+(?:[.,]\d+)?)\s*', line)
            if match:
                yield published('nri-vn.pdf', f'p. {page}, reference {match[2]}', match[1].strip(), number(match[3]),
                                reference='Bảng tổng hợp Viện Nghiên cứu Dinh dưỡng TP.HCM')
    yield from chan_samples()
    yield from robert_samples()
    for sample in load(studies_path)['samples']:
        portion = sample['studyPortion']
        item = published('published-glycemic-samples.json', sample['sourceLocator'], sample['nameVi'],
                         sample['glucoseScaleGi'], carb=portion['availableCarbG'],
                         mass=portion['quantity'] if portion['unit'] == 'g' else None,
                         volume=portion['quantity'] if portion['unit'] == 'mL' else None)
        item['sourceUrl'] = sample['sourceUrl']
        yield item


def plain(text):
    text = unicodedata.normalize('NFD', text.casefold().replace('đ', 'd'))
    return [w for w in re.findall(r'[a-z]+', ''.join(c for c in text if not unicodedata.combining(c)))]


def key(text):
    words = plain(text)
    return frozenset(FORMS.get(w, WORD_ALIASES.get(w, w)) for w in words if w not in STOP and len(w) > 1)


class SearchIndex:
    def __init__(self, studies):
        self.studies = studies
        self.inverted = defaultdict(set)
        self.viet_keys = defaultdict(list)
        self.terms = {}
        for idx, row in enumerate(studies):
            name = row['name']
            if row['vietnameseAlias']:
                self.viet_keys[' '.join(plain(row['vietnameseAlias']))].append(idx)
            if row['source'] in {'nri-vn.pdf', 'published-glycemic-samples.json'}:
                self.viet_keys[' '.join(plain(name))].append(idx)
                continue
            terms = key(re.sub(r'\b(?:in|with) (?:boiling |hot |tap )?water\b', '', name, flags=re.I))
            self.terms[idx] = terms
            for term in terms:
                self.inverted[term].add(idx)
        self.weights = {w: max(1, math.log((len(studies) + 1) / len(rows)))
                        for w, rows in self.inverted.items()}

    def rank(self, english, vietnamese):
        tokens = key(english)
        anchors = tokens - EXCLUSIVE_FORMS - {'fresh', 'white', 'red', 'green', 'black', 'sweet', 'traditional'}
        variants = self.viet_keys.get(' '.join(plain(vietnamese)), ())
        scored = [(2.1 if self.studies[idx]['evidenceType'] == 'PRIMARY_STUDY' else 2.0, idx, 'SAME_TEXT')
                  for idx in variants]
        if anchors:
            candidates = set().union(*(self.inverted.get(w, set()) for w in anchors))
            total_weight = sum(self.weights.get(w, 5) for w in tokens)
            for i in candidates:
                terms = self.terms[i]
                if not anchors.issubset(terms):
                    continue
                forms, tested_forms = tokens & EXCLUSIVE_FORMS, terms & EXCLUSIVE_FORMS
                if tested_forms and not (forms & tested_forms) and (forms or tested_forms & {'instant', 'dry', 'canned', 'juice', 'smoothie', 'soup'}):
                    continue
                overlap = sum(self.weights[w] for w in tokens & terms)
                coverage = overlap / total_weight
                if coverage < (0.72 if len(tokens) > 2 else 0.80):
                    continue
                precision = overlap / sum(self.weights[w] for w in terms)
                if precision < (0.23 if len(tokens) == 1 else 0.28):
                    continue
                score = 0.72 * coverage + 0.28 * precision
                # A fuller table row is preferred when the name overlap is otherwise comparable.
                score += 0.005 if self.studies[i]['source'] == 'atkinson-table1.pdf' else 0
                same = ' '.join(plain(english)) == ' '.join(plain(self.studies[i]['name']))
                scored.append((score + (0.8 if same else 0), i, 'SAME_TEXT' if same else 'SIMILAR_NAME'))
        identities = set()
        selected = []
        for score, idx, how in sorted(scored, key=lambda x: (-x[0], x[1])):
            row = self.studies[idx]
            unique = (' '.join(plain(row['name'])), row['publishedGi'])
            if unique in identities:
                continue
            identities.add(unique)
            selected.append((score, idx, how))
            if len(selected) == 2:
                break
        return selected


def ingredient_translations():
    catalog = load(ROOT / 'ai-service/data/structured/nin_foods_2026-10-06/foods_full.json')
    terms = defaultdict(set)
    for row in catalog:
        if row['name_en']:
            terms[' '.join(plain(row['name_vi']))].add(row['name_en'])
    return {k: sorted(v)[0] for k, v in terms.items() if len(v) == 1}


def evidence_rows(dish, source, index, translations):
    query = source['name_en']
    if plain(query) == plain(source['name_vi']):
        query = ''
    whole = index.rank(query, source['name_vi'])
    ingredients = []
    for ingredient in json.loads(dish['qualityJson']).get('originalRecipe', []):
        name = ingredient['nameSourceText']
        vi, _, en = name.partition('/')
        english = en.strip() or translations.get(' '.join(plain(vi)), '')
        if picks := index.rank(english, vi):
            score, idx, _ = picks[0]
            ingredients.append((score, idx, vi))
    parts = []
    seen = set()
    for _, idx, name in sorted(ingredients, key=lambda v: (-v[0], v[1], v[2])):
        normalized = ' '.join(plain(name))
        if normalized not in seen:
            seen.add(normalized)
            parts.append({'study': idx, 'component': name})
    return [{'study': idx, 'overlap': how} for _, idx, how in whole], parts


def main(folder, output):
    nin = CATALOG / 'nin-bulk-20261126'
    sources = CATALOG / 'nin-bulk-staging-20261125'
    pointer = load(sources / 'latest-complete-source.json')
    source_rows = {row['_id']: row for row in load(sources / pointer['path'])}
    current_catalog = load(nin / 'nin-source-import.json')['dishes']
    approved = load(CATALOG / 'published-gi/source-import.json')['dishes']
    approved_codes = {dish['code'] for dish in approved}
    study_catalog = load(CATALOG / 'published-gi/atkinson-2021-reference.json')['dishes']
    # The production catalog loads approved versions in place of study-only copies.
    all_dishes = current_catalog + approved + [dish for dish in study_catalog if dish['code'] not in approved_codes]
    studies = list(references(folder, nin / 'published-glycemic-samples.json'))
    index = SearchIndex(studies)
    translations = ingredient_translations()
    ledger_indexes = defaultdict(list)
    for idx, study in enumerate(studies):
        if study['source'] == 'published-glycemic-samples.json':
            ledger_indexes[study['sourceUrl']].append(idx)
    rows = []
    for dish in all_dishes:
        n = dish['nutrition']
        q = json.loads(dish['qualityJson'])
        evidence = q.get('glycemicEvidence') or {}
        gi = evidence.get('status')
        source_locator = (evidence.get('reference') or {}).get('sourceLocator')
        if source := source_rows.get(dish['sourceRecordId']):
            whole, components = evidence_rows(dish, source, index, translations)
        else:
            whole, components = [
                {'study': idx, 'overlap': 'PUBLISHED_LOOKUP'} for idx in ledger_indexes[dish['sourceUrl']]
            ], []
        if gi == 'MATCHED_MEASURED_GI':
            status = 'VERIFIED_MEASUREMENT'
        elif gi == 'NOT_APPLICABLE_ZERO_CARBOHYDRATE':
            status = 'VERIFIED_ZERO_CARBOHYDRATE'
        elif whole and any(x['overlap'] == 'SAME_TEXT' for x in whole):
            status = 'SAME_TEXT_NEEDS_VERIFICATION'
        elif whole:
            status = 'SIMILAR_FOOD_NEEDS_VERIFICATION'
        elif components:
            status = 'INGREDIENT_ONLY'
        else:
            status = 'NO_CANDIDATE_FOUND'
        rows.append(dict(code=dish['code'], nameVi=dish['nameVi'], nameEn=source_rows.get(dish['sourceRecordId'], {}).get('name_en', ''),
                         role=dish['dishRole'], status=status, catalogGi=n.get('estimatedGi'), catalogGl=n.get('glycemicLoad'),
                         datasetId=q.get('datasetId'), medicalEligible=q.get('medicalEligible') is True,
                         carbAsStoredG=n.get('netCarbG'), carbDefinition=q.get('carbohydrateDefinition'),
                         servingBasis=q.get('servingBasis'),
                         sourceUrl=dish['sourceUrl'], sourceLocator=source_locator,
                         wholeFoodMatches=whole, ingredientMatches=components))
    if len(rows) != len({row['code'] for row in rows}):
        raise ValueError('Duplicate dish codes in current source catalogs')
    used = {m['study'] for r in rows for m in r['wholeFoodMatches'] + r['ingredientMatches']}
    for i in used:
        studies[i].setdefault('sourceUrl', SOURCE_URLS.get(studies[i]['source']))
    result = {'coverage': len(rows), 'statusCounts': dict(Counter(r['status'] for r in rows)),
              'medicalEligibleCount': sum(row['medicalEligible'] for row in rows),
              'indexedReferences': dict(Counter(s['source'] for s in studies)),
              'sources': {f: {'url': url, 'sha256': hashlib.sha256((folder/f).read_bytes()).hexdigest()}
                          for f, url in SOURCE_URLS.items()},
              'dishes': rows, 'references': {str(i):studies[i] for i in sorted(used)}}
    output.write_text(json.dumps(result, ensure_ascii=False, indent=2)+'\n', encoding='utf-8')
    print(json.dumps({k:result[k] for k in ('coverage','statusCounts','medicalEligibleCount','indexedReferences')}, ensure_ascii=False))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--sources', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    main(args.sources, args.output)

