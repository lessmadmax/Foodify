"""Existing 11 records: exact app vessel prompt, one paid call each, raw AR replay inputs."""
import argparse
import concurrent.futures
import hashlib
import json
import os
from pathlib import Path
import re
import sys
import time
import urllib.request
import urllib.error

sys.path.insert(0, str(Path(__file__).resolve().parent))
import compare_api_weight as source
import compare_area_coverage_depth as exporter

OUT = source.AR / 'vessel-replay-2026-11-18'
DEPTHS = {'rice_bowl':5.8, 'flat_plate':.8, 'soup_bowl':3., 'deep_plate':3.5}


def prompt(name):
    java=source.JAVA.read_text(encoding='utf-8')
    method=java[java.index('public Map<String,Object> locateVessel'):]
    text=method[method.index('String prompt='):method.index('return VesselReference.normalize')]
    text=text.replace('foodName.replace("\'","")',json.dumps(name.replace("'",''),ensure_ascii=False))
    return ''.join(json.loads(literal) for literal in re.findall(r'"(?:[^"\\]|\\.)*"',text))


def normalize(root):
    text=''.join(c['text'] for m in root.get('output',[]) for c in m.get('content',[]) if c.get('type')=='output_text')
    o=json.loads(text)
    if root.get('status')!='completed': raise ValueError('incomplete')
    typ=o['vesselType'];conf=o['confidence'];points=o['rimPoints']
    if typ not in [*DEPTHS,'unknown'] or conf not in ['high','medium','low'] or len(points)>24: raise ValueError('invalid')
    rim=[]
    for p in points:
        x,y=p['x'],p['y']
        if not (isinstance(x,(int,float)) and isinstance(y,(int,float)) and 0<=x<=1 and 0<=y<=1): raise ValueError('coordinates')
        rim.append([x,y])
    usable=typ in DEPTHS and conf=='high' and len(rim)>=8
    return {'vesselType':typ,'confidence':conf,'rimPoints':rim,'usable':usable,
            'internalDepthCm':DEPTHS.get(typ) if usable else None, 'volumeValidated':False}


def prepare():
    OUT.mkdir(parents=True,exist_ok=True)
    source_manifest=json.loads((source.AR/'three-cases-2026-11-18/manifest.json').read_text(encoding='utf-8'))
    assert source_manifest['imageLeakReviewComplete']
    records=json.loads(source.RECORDS.read_text(encoding='utf-8'))
    old={s['sampleId']:s for s in source_manifest['samples']}
    point={'type':'object','additionalProperties':False,'properties':{'x':{'type':'number'},'y':{'type':'number'}},'required':['x','y']}
    schema={'type':'object','additionalProperties':False,'properties':{
        'vesselType':{'type':'string','enum':[*DEPTHS,'unknown']},
        'confidence':{'type':'string','enum':['high','medium','low']},
        'rimPoints':{'type':'array','items':point}},'required':['vesselType','confidence','rimPoints']}
    manifest={'maxApiCalls':11,'samples':[]}
    for r in records:
        s=old[r['portionGroup']]
        parts=s['requests']['api_photo']['input'][0]['content']
        image=next(p for p in parts if p['type']=='input_image')
        body={'model':'gpt-4o-mini','store':False,'max_output_tokens':1000,
              'input':[{'role':'user','content':[{'type':'input_text','text':prompt(r['foodName'])},image]}],
              'text':{'format':{'type':'json_schema','name':'foodify_ar_vessel','strict':True,'schema':schema}}}
        # Global instructions are copied from the production Java call below, not a new experiment prompt.
        java=source.JAVA.read_text(encoding='utf-8')
        body['instructions']=source.java_string(re.search(r'"instructions","((?:[^"\\]|\\.)*)"',java).group(1))
        assert r['foodName'].replace("'",'') in body['input'][0]['content'][0]['text']
        manifest['samples'].append({'sampleId':r['portionGroup'],'foodName':r['foodName'],'truthGrams':r['scaleGrams'],
            'maskedImage':s['maskedImage'],'maskedImageSha256':s['maskedImageSha256'],'request':body})
    dest=OUT/'manifest.json'
    if dest.exists(): assert json.loads(dest.read_text(encoding='utf-8'))==manifest
    else: dest.write_text(json.dumps(manifest,ensure_ascii=False,indent=1),encoding='utf-8')
    exporter.OUT=OUT
    exporter.records=lambda: iter(records)
    exporter.step_export()
    print('Prepared 11 requests and 11 raw replay groups. No API called.')


def one(s,key):
    dest=OUT/(s['sampleId']+'__vessel.json')
    if dest.exists(): return
    row={'sampleId':s['sampleId']};start=time.perf_counter()
    try:
        req=urllib.request.Request('https://api.openai.com/v1/responses',data=json.dumps(s['request'],ensure_ascii=False).encode(),
            headers={'Authorization':'Bearer '+key,'Content-Type':'application/json'})
        with urllib.request.urlopen(req,timeout=100) as response: root=json.load(response)
        row['response']=root;row['detection']=normalize(root)
    except urllib.error.HTTPError as error: row['error']='HTTP '+str(error.code)
    except (urllib.error.URLError,TimeoutError,ValueError,KeyError,TypeError) as error: row['error']=type(error).__name__
    row['elapsedMs']=round((time.perf_counter()-start)*1000)
    dest.write_text(json.dumps(row,ensure_ascii=False,indent=2),encoding='utf-8')
    d=row.get('detection',{'vesselType':'unknown','confidence':'low','usable':False,'rimPoints':[]})
    # Text format lets the Kotlin replay avoid JSON Android stubs.
    text=d['vesselType']+'\n'+d['confidence']+'\n'+';'.join(str(x)+'|'+str(y) for x,y in d['rimPoints'])
    (OUT/'kotlin'/s['sampleId']/'vessel.txt').write_text(text,encoding='utf-8')
    print(s['sampleId'],d['vesselType'],d['confidence'],len(d['rimPoints']),row.get('error',''),flush=True)


if __name__=='__main__':
    parser=argparse.ArgumentParser();parser.add_argument('mode',choices=['prepare','run']);args=parser.parse_args()
    if args.mode=='prepare': prepare()
    else:
        manifest=json.loads((OUT/'manifest.json').read_text(encoding='utf-8'))
        key=os.environ.get('OPENAI_API_KEY')
        if not key: raise SystemExit('API key missing')
        assert len(manifest['samples'])==11
        for s in manifest['samples']:
            assert hashlib.sha256(Path(s['maskedImage']).read_bytes()).hexdigest()==s['maskedImageSha256']
        with concurrent.futures.ThreadPoolExecutor(max_workers=3) as pool:
            fs=[pool.submit(one,s,key) for s in manifest['samples']]
            for f in concurrent.futures.as_completed(fs):f.result()
