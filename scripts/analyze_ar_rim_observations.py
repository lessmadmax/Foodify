"""Offline acquisition/region/fusion diagnosis; never changes measurement code or data."""
import hashlib
import json
from pathlib import Path
import sys

import render_ar_rim_diagnostics as r
import numpy as np
from PIL import Image, ImageDraw, ImageFont


def rotation(q):
    x,y,z,w=np.asarray(q)/np.linalg.norm(q)
    return np.array([[1-2*(y*y+z*z),2*(x*y-z*w),2*(x*z+y*w)],
                     [2*(x*y+z*w),1-2*(x*x+z*z),2*(y*z-x*w)],
                     [2*(x*z-y*w),2*(y*z+x*w),1-2*(x*x+y*y)]])


def main(out):
    state=json.loads((out/'live-state.json').read_text(encoding='utf-8'))
    replay=json.loads((out/'replay.json').read_text(encoding='utf-8'))
    session,reference=Path(state['framePath']).parts[-2:]
    source=out/'source'/session
    ref=json.loads((source/reference/'metadata.json').read_text(encoding='utf-8'))
    rr=rotation(ref['rotationQuaternionXyzw']);rt=np.asarray(ref['translationMetres'])*1000
    intr=ref['cpuIntrinsics'];fx,fy=intr['focalLength'];cx,cy=intr['principalPoint'];iw,ih=intr['imageDimensions']
    rim=state['vesselReference']['rimPoints'];food=state['foodRegion']['foodPolygons']
    frame_rows=[];samples={};latest_features={};translations=[];seen_depths=set();accepted_ids=[]
    for folder in sorted(source.glob('frame-*')):
        m=json.loads((folder/'metadata.json').read_text(encoding='utf-8'))
        d=np.fromfile(folder/'depth.u16le',dtype='<u2');c=np.fromfile(folder/'confidence.u8',dtype='u1')
        u,v=r.map_depth(m);si=m['cpuIntrinsics'];sx,sy=si['focalLength'];scx,scy=si['principalPoint'];sw,sh=si['imageDimensions']
        pose=rotation(m['rotationQuaternionXyzw']);trans=np.asarray(m['translationMetres'])*1000
        translations.append(trans)
        xyz=np.stack([(u*sw-scx)/sx*d,(v*sh-scy)/sy*d,d],1)
        world=(xyz*np.array([1,-1,-1]))@pose.T+trans
        points=((world-rt)@rr)*np.array([1,-1,-1])
        pu=(points[:,0]/np.maximum(points[:,2],1e-9)*fx+cx)/iw
        pv=(points[:,1]/np.maximum(points[:,2],1e-9)*fy+cy)/ih
        visible=(d>0)&(points[:,2]>0)&(pu>=0)&(pu<=1)&(pv>=0)&(pv<=1)
        plate=r.inside(pu,pv,[rim]);isfood=r.inside(pu,pv,food)
        band=r.band(pu,pv,rim,iw,ih)&~isfood
        confidence=lambda region:int((visible&region&(c>=128)).sum())
        nonfood=visible&plate&~isfood
        row={'frame':folder.name,'tiltDeg':m['cameraTiltDegrees'],'speedCmPerSec':m['cameraSpeedMps']*100,
             'sourceAgeMs':(int(m['frameTimestampNs'])-int(m['depthTimestampNs']))/1e6,
             'imageTimeDifferenceMs':(int(m['frameTimestampNs'])-int(m['cameraTimestampNs']))/1e6,
             'confidenceTimeDifferenceMs':(int(m['confidenceTimestampNs'])-int(m['cameraTimestampNs']))/1e6,
             'globalHighConfidence':int(((d>0)&(c>=128)).sum()),'plateHighConfidence':confidence(plate),
             'foodHighConfidence':confidence(isfood),'rimBandHighConfidence':confidence(band),
             'plateNonFoodMedianDepthMm':float(np.median(points[nonfood,2])) if nonfood.any() else None}
        reasons=[]
        if m['trackingState']!='TRACKING':reasons.append('tracking')
        times=[int(m[k]) for k in ['frameTimestampNs','depthTimestampNs','confidenceTimestampNs','cameraTimestampNs']]
        if any(t<=0 for t in times):reasons.append('timestamp')
        if abs(row['imageTimeDifferenceMs'])>50:reasons.append('image_time')
        if not -5<=row['sourceAgeMs']<=1500:reasons.append('depth_age')
        same=m.get('pairAcquisition')=='same_arcore_frame' or ('cameraPlanes' in m and 'gpuIntrinsics' in m)
        if same:
            if min(abs(times[2]-times[3]),abs(times[2]-times[1]))/1e6>50:reasons.append('confidence_time')
        elif times[1]!=times[2]:reasons.append('confidence_pair')
        if not reasons and times[1] in seen_depths:reasons.append('duplicate_depth')
        accepted=not reasons
        if accepted:seen_depths.add(times[1]);accepted_ids.append(folder.name)
        row['fusionRejectedReasons']=reasons
        frame_rows.append(row)
        # Reproduce the current Kotlin fusion: nearest per-cell point, reject >10mm conflicts, min confidence.
        s=np.asarray(ref['depthNormalizedCorners']).reshape(4,2);t=np.asarray(ref['correspondingCpuImageNormalizedCorners']).reshape(4,2)
        xy=np.stack([pu,pv],1)
        ab=(xy-t[0])@np.linalg.inv(np.stack([t[1]-t[0],t[2]-t[0]],1)).T
        uv=s[0]+ab[:,:1]*(s[1]-s[0])+ab[:,1:]*(s[2]-s[0])
        xx=np.floor(uv[:,0]*ref['depthWidth']).astype(int);yy=np.floor(uv[:,1]*ref['depthHeight']).astype(int)
        valid=visible&(xx>=0)&(xx<ref['depthWidth'])&(yy>=0)&(yy<ref['depthHeight'])&(points[:,2]<=65535)
        perframe={}
        for i in np.flatnonzero(valid):
            key=int(yy[i]*ref['depthWidth']+xx[i]);value=(float(points[i,2]),int(c[i]))
            if key not in perframe or value[0]<perframe[key][0]:perframe[key]=value
        if accepted:
            for key,value in perframe.items():samples.setdefault(key,[]).append(value)
        cloud=np.fromfile(folder/'point-cloud.f32le',dtype='<f4').reshape(-1,4)
        ids=np.fromfile(folder/'point-cloud-ids.i32le',dtype='<i4')
        for point,idx in zip(cloud,ids):
            if point[3]>=.1 and np.isfinite(point[:3]).all():latest_features[int(idx)]=point[:3]*1000
    def fuse(high_only=False,use_max=False):
        dz=np.zeros(ref['depthWidth']*ref['depthHeight'],dtype=int);cf=np.zeros_like(dz);conflicts=0
        for key,values in samples.items():
            values=[v for v in values if not high_only or v[1]>=128]
            if not values:continue
            depths=[v[0] for v in values]
            if max(depths)-min(depths)>10:conflicts+=1;continue
            dz[key]=int(np.floor(np.median(depths)+.5));cf[key]=(max if use_max else min)(v[1] for v in values)
        return dz,cf,conflicts
    baseline,bc,conflicts=fuse()
    assert accepted_ids==replay['sourceIds']
    assert np.array_equal(baseline,replay['depth']) and np.array_equal(bc,replay['confidence'])
    assert conflicts==replay['conflicts']
    ru,rv=r.map_depth(ref);rb=r.band(ru,rv,rim,iw,ih)&~r.inside(ru,rv,food)
    variants=[]
    for name,high,maximum in [('current',False,False),('filter_low_before_fusion',True,False),('max_confidence_of_agreeing_samples',False,True)]:
        dz,cf,clashes=fuse(high,maximum)
        variants.append({'method':name,'allHighConfidence':int(((dz>0)&(cf>=128)).sum()),
                         'bandHighConfidence':int(((dz>0)&(cf>=128)&rb).sum()),'conflicts':clashes})
    fp=((np.asarray(list(latest_features.values()))-rt)@rr)*[1,-1,-1]
    fp=fp[fp[:,2]>0];fu=(fp[:,0]/fp[:,2]*fx+cx)/iw;fv=(fp[:,1]/fp[:,2]*fy+cy)/ih
    assert np.allclose(np.stack([fu,fv],1),replay['featureUv'])
    dist=r.rim_distance(fu,fv,rim,iw,ih);plate=r.inside(fu,fv,[rim]);isfood=r.inside(fu,fv,food)
    feature_rows=[]
    for lo,hi in [(0,5.12),(5.12,15.36),(15.36,30.72),(30.72,61.44)]:
        selected=plate&~isfood&(dist>=lo)&(dist<hi)
        feature_rows.append({'insideDistanceRangePx':[lo,hi],'count':int(selected.sum()),
                             'medianCameraZmm':float(np.median(fp[selected,2])) if selected.any() else None})
    translations=np.asarray(translations)
    maxbaseline=max(np.linalg.norm(a-b) for a in translations for b in translations)
    # Depth field of view in CPU-photo coordinates; quadrilateral order is 0,1,3,2.
    corners=np.asarray(ref['correspondingCpuImageNormalizedCorners']).reshape(4,2)
    footprint=corners[[0,1,3,2]].tolist()
    total=0.0;outside=0.0
    for a,b in zip(rim,rim[1:]+rim[:1]):
        length=float(np.hypot((b[0]-a[0])*iw,(b[1]-a[1])*ih))
        ts=(np.arange(1000)+.5)/1000
        cu=a[0]+ts*(b[0]-a[0]);cv=a[1]+ts*(b[1]-a[1])
        total+=length;outside+=length*(~r.inside(cu,cv,[footprint])).mean()
    photo=Image.open(source/reference/'analysis.jpg').convert('RGBA')
    yy,xx=np.mgrid[:ih,:iw];outside_pixels=~r.inside((xx+.5)/iw,(yy+.5)/ih,[footprint])
    tint=np.zeros((ih,iw,4),dtype=np.uint8);tint[outside_pixels]=[240,30,30,120]
    photo=Image.alpha_composite(photo,Image.fromarray(tint))
    draw=ImageDraw.Draw(photo)
    poly=[(x*iw,y*ih) for x,y in footprint];draw.line(poly+poly[:1],fill='#ffff00',width=2)
    line=[(x*iw,y*ih) for x,y in rim];draw.line(line+line[:1],fill='#00e6ff',width=2)
    font=ImageFont.truetype('C:/Windows/Fonts/malgun.ttf',17)
    draw.text((10,8),'빨강: 깊이 영상 범위 밖',font=font,fill='white',stroke_width=1,stroke_fill='black')
    draw.text((10,ih-32),'노랑: 깊이 영상 범위 / 하늘색: 실제 SAM 경계',font=font,fill='white',stroke_width=1,stroke_fill='black')
    photo.convert('RGB').resize((iw*2,ih*2)).save(out/'depth-field-of-view.png')
    result={'frames':frame_rows,'maxCameraBaselineCm':maxbaseline/10,'fusionVariants':variants,
            'depthFovInCpuPhoto':footprint,'rimLengthOutsideDepthFovPct':outside/total*100,
            'featureRegionDepths':feature_rows,'pythonKotlinReplayParity':True,'extraApiCalls':0,
            'notes':['Widened regions and fusion variants are offline diagnostics, not validated replacement measurements.',
                     'Depth values are estimates, not ground truth.']}
    target=out/'observation-analysis.json'
    target.write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf-8')
    hashes=json.loads((out/'source-hashes.json').read_text(encoding='utf-8'))
    assert all(hashlib.sha256((out/'source'/name).read_bytes()).hexdigest()==digest for name,digest in hashes.items())
    print(json.dumps(result,ensure_ascii=False,indent=2))


if __name__=='__main__':main(Path(sys.argv[1]))
