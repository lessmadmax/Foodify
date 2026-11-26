"""Summarize native Kotlin candidate selection and cached-AR replay; no API."""
import csv
import json
from pathlib import Path
import statistics

ROOT=Path(__file__).resolve().parents[1]
OUT=ROOT/'data/private/ar/sam-vessel-2026-11-19'


if __name__=='__main__':
    boundaries=list(csv.DictReader((OUT/'boundaries.tsv').open(encoding='utf-8'),delimiter='\t'))
    weights=list(csv.DictReader((OUT/'weights.tsv').open(encoding='utf-8'),delimiter='\t'))
    manifest=json.loads((OUT/'manifest.json').read_text(encoding='utf-8'))
    old=json.loads((ROOT/'data/private/ar/vessel-replay-2026-11-18/manifest.json').read_text(encoding='utf-8'))
    truth={s['sampleId']:s['truthGrams'] for s in old['samples']}
    assert len(boundaries)==11 and len(weights)==22
    for s in manifest:
        lines=(OUT/'candidates'/str(s['index'])/'production-prompts.txt').read_text().splitlines()
        actual=[[[float(v) for v in point.split('|')] for point in line.split(';')] for line in lines]
        assert len(actual)==len(s['prompts'])
        assert all(abs(a-b)<1e-12 for p,q in zip(actual,s['prompts']) for x,y in zip(p,q) for a,b in zip(x,y))
    summary={'boundaries':boundaries,'weights':weights,'boundaryCandidates':sum(b['found']=='true' for b in boundaries),
             'extraApiCalls':0,'classificationBasis':'Cached 2026-11-18 classifications; new classification-only API not invoked.',
             'promptParity':'Python and production Kotlin prompts match within 1e-12','conditions':{}}
    for mode in ('before_auto','sam_after'):
        subset=[r for r in weights if r['case']==mode];valid=[r for r in subset if r['status']=='ESTIMATE']
        summary['conditions'][mode]={'valid':len(valid),'total':len(subset),
            'maeGrams':statistics.mean(abs(float(r['grams'])-truth[r['sampleId']]) for r in valid) if valid else None,
            'medianRelativeErrorPct':statistics.median(abs(float(r['grams'])-truth[r['sampleId']])/truth[r['sampleId']]*100 for r in valid) if valid else None}
    attempts=[r for r in weights if r['case']=='sam_after' and r['applied']=='true']
    summary['correctionAttempts']=len(attempts)
    summary['correctedWeights']=sum(r['status']=='ESTIMATE' for r in attempts)
    summary['geometryPassed']=sum(r['status']!='FAILED' for r in attempts)
    summary['encoderMsMedian']=statistics.median(s['encoderMs'] for s in manifest)
    summary['allDecoderMsMedian']=statistics.median(sum(c['decoderMs'] for c in s['candidates']) for s in manifest)
    (OUT/'summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2),encoding='utf-8')
    print(json.dumps({k:v for k,v in summary.items() if k not in ['boundaries','weights']},ensure_ascii=False,indent=2))
