"""Local MobileSAM decoder-equivalent candidates for 11 saved images; no paid API."""
import hashlib
import json
from pathlib import Path
import sys
import time

ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'data/private/mobile-sam/python'))
sys.path.insert(0,str(ROOT/'data/private/mobile-sam/source'))
sys.path.insert(0,str(ROOT/'scripts'))
import numpy as np
import torch
from PIL import Image
from mobile_sam import sam_model_registry
from mobile_sam.utils.onnx import SamOnnxModel
import compare_api_weight as source

OUT=source.AR/'sam-vessel-2026-11-19'


def inside(u,v,polygons):
    for poly in polygons:
        hit=False;px,py=poly[-1]
        for x,y in poly:
            if (py>v)!=(y>v) and u<(x-px)*(v-py)/(y-py)+px:hit=not hit
            px,py=x,y
        if hit:return True
    return False


def prompts(food):
    pts=[p for poly in food for p in poly];xs,ys=zip(*pts)
    x0,x1,y0,y1=min(xs),max(xs),min(ys),max(ys);cx,cy=(x0+x1)/2,(y0+y1)/2
    bg=[(x,y,0) for x,y in [( .01,.01),(.99,.01),(.99,.99),(.01,.99)] if not inside(x,y,food)]
    result=[]
    for fraction,minimum in [(.08,.015),(.25,.03),(.6,.06)]:
        dx,dy=max((x1-x0)*fraction,minimum),max((y1-y0)*fraction,minimum)
        seeds=[(x,y,1) for x,y in [(x0-dx,cy),(x1+dx,cy),(cx,y0-dy),(cx,y1+dy)]
               if .02<=x<=.98 and .02<=y<=.98 and not inside(x,y,food)]
        result.extend([[p]+bg for p in seeds])
        if len(seeds)>=2:result.append(seeds+bg)
    return result[:15]


def main():
    OUT.mkdir(parents=True,exist_ok=True)
    manifest=json.loads((source.AR/'three-cases-2026-11-18/manifest.json').read_text(encoding='utf-8'))
    records={r['portionGroup']:r for r in json.loads(source.RECORDS.read_text(encoding='utf-8'))}
    torch.set_num_threads(4)
    weights=ROOT/'data/private/mobile-sam/source/weights/mobile_sam.pt'
    model=sam_model_registry['vit_t']()
    model.load_state_dict(torch.load(weights,map_location='cpu',weights_only=True));model.eval()
    decoder=SamOnnxModel(model,return_single_mask=True)
    entries=[]
    for index,s in enumerate(manifest['samples']):
        target=OUT/'candidates'/str(index);target.mkdir(parents=True,exist_ok=True)
        meta=target/'metadata.json'
        if meta.exists():entries.append(json.loads(meta.read_text(encoding='utf-8')));continue
        im=Image.open(s['maskedImage']).convert('RGB');w,h=im.size;factor=1024/max(w,h)
        nw,nh=int(w*factor+.5),int(h*factor+.5)
        rgb=np.asarray(im.resize((nw,nh),Image.Resampling.BILINEAR),dtype=np.float32)
        normalized=(rgb-np.array([123.675,116.28,103.53],dtype=np.float32))/np.array([58.395,57.12,57.375],dtype=np.float32)
        canvas=np.zeros((1,3,1024,1024),dtype=np.float32);canvas[0,:,:nh,:nw]=normalized.transpose(2,0,1)
        start=time.perf_counter()
        with torch.inference_mode():embedding=model.image_encoder(torch.from_numpy(canvas))
        encoder_ms=round((time.perf_counter()-start)*1000)
        ps=prompts(records[s['sampleId']]['foodRegion']['foodPolygons'])
        entry={'index':index,'sampleId':s['sampleId'],'image':s['maskedImage'],'encoderMs':encoder_ms,
               'width':w,'height':h,'prompts':ps,'candidates':[]}
        for n,points in enumerate(ps):
            coords=np.array([[[u*w*factor,v*h*factor] for u,v,_ in points]+[[0,0]]],dtype=np.float32)
            labels=np.array([[label for _,_,label in points]+[-1]],dtype=np.float32)
            start=time.perf_counter()
            with torch.inference_mode():
                mask,score,_=decoder(embedding,torch.from_numpy(coords),torch.from_numpy(labels),
                    torch.zeros(1,1,256,256),torch.zeros(1),torch.tensor([h,w],dtype=torch.float32))
            binary=(mask[0,0].numpy()>0).astype(np.uint8);file=target/f'{n:02d}.u8';file.write_bytes(binary.tobytes())
            entry['candidates'].append({'file':str(file),'score':float(score.flatten()[0]),'decoderMs':round((time.perf_counter()-start)*1000)})
        # Tab format for the production Kotlin geometry implementation.
        lines=[str(w)+' '+str(h)]
        lines += [str(c['score'])+' '+Path(c['file']).name for c in entry['candidates']]
        (target/'masks.txt').write_text('\n'.join(lines),encoding='utf-8')
        meta.write_text(json.dumps(entry,ensure_ascii=False,indent=2),encoding='utf-8');entries.append(entry)
        print(index,s['sampleId'],len(ps),'candidates',encoder_ms,'encoder ms',flush=True)
    (OUT/'manifest.json').write_text(json.dumps(entries,ensure_ascii=False,indent=2),encoding='utf-8')
    (OUT/'weights-sha256.txt').write_text(hashlib.sha256(weights.read_bytes()).hexdigest(),encoding='utf-8')


if __name__=='__main__':main()
