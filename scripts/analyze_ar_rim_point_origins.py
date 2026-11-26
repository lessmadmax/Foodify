"""Trace fused rim cells back to raw observations; source/curve/error hypotheses only."""
import hashlib
import json
from pathlib import Path
import sys

import render_ar_rim_diagnostics as r
from analyze_ar_rim_observations import rotation
from evaluate_ar_rim_plane import fit
import numpy as np
from PIL import Image, ImageDraw, ImageFont


def main(out):
    state=json.loads((out/'live-state.json').read_text(encoding='utf-8'))
    replay=json.loads((out/'replay.json').read_text(encoding='utf-8'))
    distribution=json.loads((out/'point-distribution.json').read_text(encoding='utf-8'))
    sid,reference=Path(state['framePath']).parts[-2:];source=out/'source'/sid
    ref=json.loads((source/reference/'metadata.json').read_text(encoding='utf-8'))
    rr=rotation(ref['rotationQuaternionXyzw']);rt=np.asarray(ref['translationMetres'])*1000
    intr=ref['cpuIntrinsics'];fx,fy=intr['focalLength'];cx,cy=intr['principalPoint'];iw,ih=intr['imageDimensions']
    rw,rh=ref['depthWidth'],ref['depthHeight'];rim=state['vesselReference']['rimPoints'];food=state['foodRegion']['foodPolygons']
    ru,rv=r.map_depth(ref);reference_band=r.band(ru,rv,rim,iw,ih)&~r.inside(ru,rv,food)
    foodcenter=np.asarray([p for poly in food for p in poly]).mean(0)
    comparison_ray=np.asarray([(foodcenter[0]*iw-cx)/fx,(foodcenter[1]*ih-cy)/fy,1])
    # Exact metadata mapping: CPU image -> depth grid.
    s=np.asarray(ref['depthNormalizedCorners']).reshape(4,2);t=np.asarray(ref['correspondingCpuImageNormalizedCorners']).reshape(4,2)
    def grid(u,v):
        xy=np.stack([u,v],1);ab=(xy-t[0])@np.linalg.inv(np.stack([t[1]-t[0],t[2]-t[0]],1)).T
        uv=s[0]+ab[:,:1]*(s[1]-s[0])+ab[:,1:]*(s[2]-s[0])
        return np.floor(uv[:,0]*rw).astype(int),np.floor(uv[:,1]*rh).astype(int)
    samples={};frame_rows=[];seen=set();latest_features={}
    folders=sorted(source.glob('frame-*'),key=lambda p:(p.name!=reference,p.name))
    for folder in folders:
        m=json.loads((folder/'metadata.json').read_text(encoding='utf-8'))
        times=[int(m[k]) for k in ['frameTimestampNs','depthTimestampNs','confidenceTimestampNs','cameraTimestampNs']]
        age=(times[0]-times[1])/1e6
        accepted=m['trackingState']=='TRACKING' and min(times)>0 and abs(times[0]-times[3])/1e6<=50 and -5<=age<=1500
        accepted=accepted and min(abs(times[2]-times[3]),abs(times[2]-times[1]))/1e6<=50 and times[1] not in seen
        if accepted:seen.add(times[1])
        d=np.fromfile(folder/'depth.u16le',dtype='<u2');c=np.fromfile(folder/'confidence.u8',dtype='u1')
        u,v=r.map_depth(m);si=m['cpuIntrinsics'];sx,sy=si['focalLength'];scx,scy=si['principalPoint'];sw,sh=si['imageDimensions']
        xyz=np.stack([(u*sw-scx)/sx*d,(v*sh-scy)/sy*d,d],1)
        pose=rotation(m['rotationQuaternionXyzw']);trans=np.asarray(m['translationMetres'])*1000
        points=(((xyz*[1,-1,-1])@pose.T+trans-rt)@rr)*[1,-1,-1]
        pu=(points[:,0]/np.maximum(points[:,2],1e-9)*fx+cx)/iw;pv=(points[:,1]/np.maximum(points[:,2],1e-9)*fy+cy)/ih
        xx,yy=grid(pu,pv)
        valid=(d>0)&(c>=128)&(u>=0)&(u<=1)&(v>=0)&(v<=1)&(points[:,2]>0)&(points[:,2]<=65535)&(xx>=0)&(xx<rw)&(yy>=0)&(yy<rh)
        pf={}
        for i in np.flatnonzero(valid):
            key=int(yy[i]*rw+xx[i]);value={'frame':folder.name,'rawPixel':int(i),'rawX':float(u[i]*sw),'rawY':float(v[i]*sh),
                'referenceU':float(pu[i]),'referenceV':float(pv[i]),'zMm':float(points[i,2]),'confidence':int(c[i]),'rawZmm':int(d[i]),
                'sourceAgeMs':age}
            if key not in pf or value['zMm']<pf[key]['zMm']:pf[key]=value
        if accepted:
            for key,value in pf.items():samples.setdefault(key,[]).append(value)
        single_depth=np.zeros(rw*rh,dtype=int)
        for key,value in pf.items():single_depth[key]=int(np.floor(value['zMm']+.5))
        chosen=reference_band&(single_depth>0)
        xyz=np.stack([(ru[chosen]*iw-cx)/fx*single_depth[chosen],(rv[chosen]*ih-cy)/fy*single_depth[chosen],single_depth[chosen]],1)
        try:single_fit=fit(xyz,comparison_ray) if len(xyz)>=3 else None
        except ValueError as e:single_fit={'failure':str(e)}
        frame_rows.append({'frame':folder.name,'accepted':accepted,'sourceAgeMs':age,'cameraTiltDegrees':m['cameraTiltDegrees'],
                           'singleFrameRimPoints':len(xyz),'singleFrameRimPlane':single_fit})
        # Feature fallback iterates original filename order; process separately below.
    fused=np.zeros(rw*rh,dtype=int);conf=np.zeros_like(fused);conflicts=0
    for key,values in samples.items():
        zs=[a['zMm'] for a in values]
        if max(zs)-min(zs)>10:conflicts+=1;continue
        fused[key]=int(np.floor(np.median(zs)+.5));conf[key]=min(a['confidence'] for a in values)
    assert np.array_equal(fused,replay['depth']) and np.array_equal(conf,replay['confidence'])
    assert conflicts==replay['conflicts']
    for folder in sorted(source.glob('frame-*')):
        cloud=np.fromfile(folder/'point-cloud.f32le',dtype='<f4').reshape(-1,4);ids=np.fromfile(folder/'point-cloud-ids.i32le',dtype='<i4')
        for p,idx in zip(cloud,ids):
            if p[3]>=.1 and np.isfinite(p[:3]).all():latest_features[int(idx)]=p[:3]*1000
    features=((np.asarray(list(latest_features.values()))-rt)@rr)*[1,-1,-1]
    features=features[features[:,2]>0];fu=(features[:,0]/features[:,2]*fx+cx)/iw;fv=(features[:,1]/features[:,2]*fy+cy)/ih
    assert np.allclose(np.stack([fu,fv],1),replay['featureUv'])
    feature_inside=r.inside(fu,fv,[rim]);feature_food=r.inside(fu,fv,food)
    rows=[]
    for point in distribution['points']:
        x,y=grid(np.asarray([point['photoX']/iw]),np.asarray([point['photoY']/ih]));key=int(y[0]*rw+x[0]);values=samples[key]
        assert fused[key]==point['depthMm']
        pu=np.asarray([a['referenceU'] for a in values]);pv=np.asarray([a['referenceV'] for a in values])
        outside=~r.inside(pu,pv,[rim]);isfood=r.inside(pu,pv,food)
        for a,o,f in zip(values,outside,isfood):a['outsideSamRim']=bool(o);a['insideFood']=bool(f)
        dist=r.rim_distance(pu,pv,rim,iw,ih)
        z=np.asarray([a['zMm'] for a in values])
        row={**point,'sourceObservations':values,'sourceCount':len(values),'sourceZRangeMm':float(np.ptp(z)),
             'sourceOutsideRimCount':int(outside.sum()),'sourceInsideFoodCount':int(isfood.sum()),
             'maxDistanceFromSamRimPx':float(dist.max())}
        # Nearby cloud points are an independent AR observation, NOT a ground-truth ruler.
        distances=np.hypot(fu*iw-point['photoX'],fv*ih-point['photoY'])
        nearest=int(np.argmin(distances));row['nearestFeatureDistancePx']=float(distances[nearest]);row['nearestFeatureZmm']=float(features[nearest,2])
        rows.append(row)
    points=np.asarray([[(p['photoX']-cx)/fx*p['depthMm'],(p['photoY']-cy)/fy*p['depthMm'],p['depthMm']] for p in rows])
    center=np.asarray([p for poly in food for p in poly]).mean(0);ray=np.asarray([(center[0]*iw-cx)/fx,(center[1]*ih-cy)/fy,1])
    def fitted(mask):
        if mask.sum()<3:return {'count':int(mask.sum()),'fit':None}
        try:return {'count':int(mask.sum()),'fit':fit(points[mask],ray)}
        except ValueError as e:return {'count':int(mask.sum()),'failure':str(e)}
    single=np.asarray([p['sourceCount']==1 for p in rows]);outside=np.asarray([p['sourceOutsideRimCount']>0 for p in rows])
    foodmix=np.asarray([p['sourceInsideFoodCount']>0 for p in rows])
    inner_features=features[feature_inside&~feature_food]
    feature_summary={'total':len(features),'insideSamVesselOutsideFood':len(inner_features),
        'food':int(feature_food.sum()),'outsideSamVessel':int((~feature_inside).sum()),
        'plateOutsideFoodMedianZmm':float(np.median(inner_features[:,2])) if len(inner_features) else None}
    summary={'pointCount':len(rows),'singleFrameSupportedCells':int(single.sum()),'multiFrameSupportedCells':int((~single).sum()),
        'cellsWithAnySourceOutsideSamRim':int(outside.sum()),'cellsWithAnyFoodSource':int(foodmix.sum()),
        'depthZMinMaxMm':[int(min(p['depthMm'] for p in rows)),int(max(p['depthMm'] for p in rows))],
        'allPoints':fitted(np.ones(len(rows),dtype=bool)),'multiFrameOnly':fitted(~single),
        'noOutsideSource':fitted(~outside&~foodmix),'multiFrameNoOutside':fitted(~single&~outside&~foodmix),
        'features':feature_summary,'frameMetadata':frame_rows,'pointDetails':rows,'currentFusionMatchesKotlin':True,
        'extraApiCalls':0,'appChanged':False,'groundTruthAvailable':False}
    # Comparative estimates only: full depth has no raw-confidence image of its own.
    full=np.fromfile(source/reference/'full-depth.u16le',dtype='<u2')
    assert len(full)==rw*rh
    fullpoints=[];fullpairs=[]
    for p in rows:
        xx,yy=grid(np.asarray([p['photoX']/iw]),np.asarray([p['photoY']/ih]));z=int(full[int(yy[0]*rw+xx[0])])
        fullpairs.append({'point':p['point'],'rawFusedZmm':p['depthMm'],'fullSingleZmm':z})
        fullpoints.append([(p['photoX']-cx)/fx*z,(p['photoY']-cy)/fy*z,z])
    summary['fullDepthAtSameCells']={'pairs':fullpairs,'fit':fit(np.asarray(fullpoints),ray),
        'note':'Smoothed/interpolated comparison, no independent per-pixel confidence or ground truth.'}
    # Manually reviewed photo rectangles: visible tabletop, excluding dishes/food/scale/phone.
    rectangles=[(130,220,205,300),(230,65,275,90),(440,170,480,300),(260,340,440,400)]
    u,v=r.map_depth(ref);x,y=u*iw,v*ih;patchmask=np.zeros(len(u),dtype=bool)
    for a,b,c,d in rectangles:patchmask|=(x>=a)&(x<=c)&(y>=b)&(y<=d)
    raw=np.fromfile(source/reference/'depth.u16le',dtype='<u2');rc=np.fromfile(source/reference/'confidence.u8',dtype='u1')
    table=[]
    for name,dz,allowed in [('raw_high_confidence',raw,rc>=128),('full_depth',full,np.ones(len(full),dtype=bool))]:
        mask=patchmask&allowed&(dz>0)
        xyz=np.stack([(x[mask]-cx)/fx*dz[mask],(y[mask]-cy)/fy*dz[mask],dz[mask]],1)
        try:result=fit(xyz,ray)
        except ValueError as e:result={'failure':str(e)}
        table.append({'method':name,'count':int(mask.sum()),'fit':result})
    summary['tabletopPatchComparison']={'manualPhotoRectangles':rectangles,'results':table,
        'note':'Visual tabletop selection, not surveyed plane ground truth.'}
    (out/'point-origin-analysis.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2),encoding='utf-8')
    # Depth labels on a zoomed photo; cyan labels have >=2 independent source frames.
    photo=Image.open(source/reference/'analysis.jpg').convert('RGB')
    rx=np.asarray(rim)*[iw,ih];lo=rx.min(0)-25;hi=rx.max(0)+25
    box=tuple(map(int,[lo[0],lo[1],hi[0],hi[1]]));zoom=photo.crop(box).resize((1000,1000));draw=ImageDraw.Draw(zoom)
    font=ImageFont.truetype('C:/Windows/Fonts/malgun.ttf',24)
    def loc(x,y):return ((x-box[0])*1000/(box[2]-box[0]),(y-box[1])*1000/(box[3]-box[1]))
    line=[loc(x*iw,y*ih) for x,y in rim];draw.line(line+line[:1],fill='#00ff80',width=4)
    for p in rows:
        x,y=loc(p['photoX'],p['photoY']);color='#00ffff' if p['sourceCount']>=2 else '#ffcc00'
        draw.ellipse((x-4,y-4,x+4,y+4),fill=color,outline='black')
    canvas=Image.new('RGB',(1440,1120),'#111827');d=ImageDraw.Draw(canvas)
    d.text((15,15),'깊이 점 출처 · 노랑: 1프레임 / 하늘: 2프레임 이상',font=font,fill='white')
    for j,sector in enumerate(sorted(set(p['sector'] for p in rows))):
        group=[p for p in rows if p['sector']==sector];z=[p['depthMm'] for p in group]
        x,y=loc(np.mean([p['photoX'] for p in group]),np.mean([p['photoY'] for p in group]))
        draw.text((x-30,y-38),f'S{sector}',font=font,fill='white',stroke_width=2,stroke_fill='black')
        top=110+j*140
        d.text((1020,top),f'S{sector}: {len(group)}개',font=font,fill='white')
        d.text((1020,top+40),f'Z {min(z)}~{max(z)} mm',font=font,fill='white')
        d.text((1020,top+80),f'복수 프레임 지지 {sum(p["sourceCount"]>=2 for p in group)}개',font=font,fill='#a5f3fc')
    canvas.paste(zoom,(0,70))
    d.text((15,1080),'AR 추정값이며 실측 높이·거리 정답이 아님',font=font,fill='white');canvas.save(out/'point-depth-origins.png')
    context=photo.copy();cd=ImageDraw.Draw(context)
    for i,rect in enumerate(rectangles):
        cd.rectangle(rect,outline='#ff0000',width=2)
        cd.text((rect[0],rect[1]),str(i+1),fill='red')
    context.save(out/'tabletop-patches.png')
    hashes=json.loads((out/'source-hashes.json').read_text(encoding='utf-8'))
    assert all(hashlib.sha256((out/'source'/p).read_bytes()).hexdigest()==v for p,v in hashes.items())
    print(json.dumps({k:v for k,v in summary.items() if k not in ['pointDetails','frameMetadata']},ensure_ascii=False,indent=2))


if __name__=='__main__':main(Path(sys.argv[1]))
