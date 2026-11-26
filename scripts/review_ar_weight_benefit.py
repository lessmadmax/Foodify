"""Read saved results only; compare paired photo/AR errors by food group.

No API requests, inference, calibration, or production routing changes.
"""
import argparse
import hashlib
import json
import math
import statistics
from pathlib import Path


def valid(value):
    return (isinstance(value, (int, float)) and not isinstance(value, bool)
            and math.isfinite(value) and value > 0)


def metrics(rows, condition):
    available = [r for r in rows if r[condition] is not None]
    return {
        'available': len(available), 'total': len(rows),
        'maeGrams': statistics.mean(abs(r[condition] - r['truthGrams'])
                                    for r in available) if available else None,
        'medianRelativeErrorPct': statistics.median(
            abs(r[condition] - r['truthGrams']) / r['truthGrams'] * 100
            for r in available) if available else None,
    }


def summarize(rows):
    paired = [r for r in rows if r['photoGrams'] is not None and r['arGrams'] is not None]
    return {
        'photo': metrics(rows, 'photoGrams'), 'ar': metrics(rows, 'arGrams'),
        'pairedCount': len(paired),
        'arBetter': sum(r['arAbsoluteErrorGrams'] < r['photoAbsoluteErrorGrams'] for r in paired),
        'arWorse': sum(r['arAbsoluteErrorGrams'] > r['photoAbsoluteErrorGrams'] for r in paired),
        'equal': sum(r['arAbsoluteErrorGrams'] == r['photoAbsoluteErrorGrams'] for r in paired),
        'pairedPhoto': metrics(paired, 'photoGrams'), 'pairedAr': metrics(paired, 'arGrams'),
    }


def review(source):
    original = source.read_bytes()
    data = json.loads(original.decode('utf-8'))
    rows = []
    for sample in data['samples']:
        truth = sample['truthGrams']
        if not valid(truth):
            raise ValueError('Invalid truth: ' + sample['sampleId'])
        row = {'sampleId': sample['sampleId'], 'foodName': sample['foodName'],
               'truthGrams': truth}
        for key, name in [('api_photo', 'photo'), ('api_ar', 'ar')]:
            values = sample[key]['valuesGrams']
            if any(v is not None and not valid(v) for v in values):
                raise ValueError('Invalid prediction: ' + sample['sampleId'])
            numbers = [v for v in values if v is not None]
            median = statistics.median(numbers) if numbers else None
            if median != sample[key]['medianGrams']:
                raise ValueError('Saved median mismatch: ' + sample['sampleId'])
            row[name + 'Grams'] = median
            row[name + 'AvailableRepeats'] = len(numbers)
            row[name + 'RepeatRangeGrams'] = [min(numbers), max(numbers)] if numbers else None
            row[name + 'AbsoluteErrorGrams'] = abs(median - truth) if median is not None else None
        paired = row['photoGrams'] is not None and row['arGrams'] is not None
        row['arMinusPhotoAbsoluteErrorGrams'] = (
            row['arAbsoluteErrorGrams'] - row['photoAbsoluteErrorGrams'] if paired else None)
        rows.append(row)
    groups = {name: summarize([r for r in rows if r['foodName'] == name])
              for name in sorted({r['foodName'] for r in rows})}
    result = {
        'source': source.as_posix(), 'sourceSha256': hashlib.sha256(original).hexdigest(),
        'newApiCalls': 0, 'productionCodeChanged': False,
        'aggregation': 'Median of available matched repeats per sample; null stays missing',
        'independentEvaluation': False, 'groups': groups, 'overall': summarize(rows),
        'samples': rows,
        'decision': 'No food group has evidence to enable AR summaries automatically. '
                    'Photo-only is a comparison baseline, not validated accurate weight. '
                    'No rule is fitted to these truth values.',
    }
    if source.read_bytes() != original:
        raise RuntimeError('Source changed during analysis')
    return result


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('summary', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    result = review(args.summary)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open('x', encoding='utf-8') as handle:
        json.dump(result, handle, ensure_ascii=False, indent=2)
        handle.write('\n')
    print(json.dumps({'overall': result['overall'], 'groups': result['groups']},
                     ensure_ascii=False, indent=2))
