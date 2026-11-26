"""Summarize real AI vessel detections and current Kotlin replay; no API calls."""
import csv
import json
from pathlib import Path
import statistics

ROOT=Path(__file__).resolve().parents[1]
OUT=ROOT/'data/private/ar/vessel-replay-2026-11-18'


if __name__=='__main__':
    manifest=json.loads((OUT/'manifest.json').read_text(encoding='utf-8'))
    truth={s['sampleId']:s['truthGrams'] for s in manifest['samples']}
    rows=list(csv.DictReader((OUT/'replay.tsv').open(encoding='utf-8'),delimiter='\t'))
    assert len(rows)==33
    responses=[json.loads(p.read_text(encoding='utf-8')) for p in OUT.glob('*__vessel.json')]
    assert len(responses)==11
    summary={'samples':rows,'conditions':{},'calls':len(responses),'errors':sum('error' in r for r in responses),
             'eligibleDetections':sum(r.get('detection',{}).get('usable',False) for r in responses)}
    for mode in ['manual_reference','before_auto','after_auto']:
        subset=[r for r in rows if r['case']==mode]
        valid=[r for r in subset if r['status']=='ESTIMATE']
        summary['conditions'][mode]={'valid':len(valid),'total':len(subset),
            'maeGrams':statistics.mean(abs(float(r['grams'])-truth[r['sampleId']]) for r in valid) if valid else None,
            'medianRelativeErrorPct':statistics.median(abs(float(r['grams'])-truth[r['sampleId']])/truth[r['sampleId']]*100 for r in valid) if valid else None}
        print(mode,summary['conditions'][mode])
    attempts=[r for r in rows if r['case']=='after_auto' and r['applied']=='true']
    summary['correctionPassedGeometry']=sum(r['status']!='FAILED' for r in attempts)
    summary['correctionProducedWeight']=sum(r['status']=='ESTIMATE' for r in attempts)
    summary['correctionFailures']=[{'sampleId':r['sampleId'],'checkLine':r['checkLine'],'reason':r['reason']} for r in attempts if r['status']=='FAILED']
    summary['inputTokens']=sum(r.get('response',{}).get('usage',{}).get('input_tokens',0) for r in responses)
    summary['outputTokens']=sum(r.get('response',{}).get('usage',{}).get('output_tokens',0) for r in responses)
    summary['estimatedUsdNoCacheDiscount']=summary['inputTokens']*.15/1e6+summary['outputTokens']*.60/1e6
    summary['meanElapsedMs']=statistics.mean(r['elapsedMs'] for r in responses)
    (OUT/'summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2),encoding='utf-8')
    for r in rows:
        if r['case']=='after_auto': print(r['sampleId'],r['vesselType'],r['confidence'],r['status'],r['grams'],r['checkLine'])
    print('geometry passed',summary['correctionPassedGeometry'],'corrected weights',summary['correctionProducedWeight'])
    print('usage',summary['inputTokens'],summary['outputTokens'],summary['estimatedUsdNoCacheDiscount'])
