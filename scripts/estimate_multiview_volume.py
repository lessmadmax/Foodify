"""Exploratory volume from sparse image-based geometry. No weight truth, AR depth, or vessel-size input."""
import hashlib
import json
from pathlib import Path
import sys

import test_multiview_food as recon
import numpy as np
import cv2
from PIL import Image,ImageDraw,ImageFont


def integral_triangle(xy,height):
    # Integrate linear height over the portion where height >= 0, in mm^3.
    polygon=[np.r_[p,h] for p,h in zip(xy,height)];clipped=[]
    for a,b in zip(polygon,polygon[1:]+polygon[:1]):
        if a[2]>=0:clipped.append(a)
        if (a[2]>=0)!=(b[2]>=0):clipped.append(a+(b-a)*(a[2]/(a[2]-b[2])))
    total=0.0
    for i in range(1,len(clipped)-1):
        a,b,c=clipped[0],clipped[i],clipped[i+1]
        area=abs(np.linalg.det(np.stack([b[:2]-a[:2],c[:2]-a[:2]])))/2
        total+=area*(a[2]+b[2]+c[2])/3
    return total


def robust_fit(a,y):
    coef=np.linalg.lstsq(a,y,rcond=None)[0]
    for _ in range(30):
        residual=a@coef-y;weights=np.minimum(1,3/np.maximum(np.abs(residual),1e-9))
        coef=np.linalg.lstsq(a*np.sqrt(weights[:,None]),y*np.sqrt(weights),rcond=None)[0]
    return coef


def main(reconstruction,source_dir,out):
    assert np.isclose(integral_triangle(np.array([[0,0],[10,0],[0,10]]),[2,2,2]),100)
    assert np.isclose(integral_triangle(np.array([[0,0],[10,0],[0,10]]),[-1,-1,-1]),0)
    assert np.isclose(integral_triangle(np.array([[0,0],[10,0],[0,10]]),[1,-1,-1]),50/12)
    assert np.allclose(robust_fit(np.array([[.2],[.4],[.6],[.8]]),np.array([6,12,18,24])),[30])
    out.mkdir(parents=True,exist_ok=False)
    summary=json.loads((reconstruction/'summary.json').read_text(encoding='utf-8'))
    assert not summary['depthFilesRead'] and not summary['vesselDimensionsUsed']
    state=json.loads((source_dir/'live-state.json').read_text(encoding='utf-8'))
    geometry=json.loads((reconstruction/'geometry-summary.json').read_text(encoding='utf-8'))
    tracks=json.loads((reconstruction/'tracks.json').read_text(encoding='utf-8'))
    sid,ref=Path(state['framePath']).parts[-2:]
    m=json.loads((source_dir/'source'/sid/ref/'metadata.json').read_text(encoding='utf-8'))
    fx,fy=m['cpuIntrinsics']['focalLength'];cx,cy=m['cpuIntrinsics']['principalPoint'];w,h=m['cpuIntrinsics']['imageDimensions']
    food=state['foodRegion']['foodPolygons'];rim=state['vesselReference']['rimPoints']
    plane=geometry['rimBands'][1]['plane'];n=np.asarray(plane['normal']);offset=plane['offsetMm']
    e1=np.array([1.,0,0])-n[0]*n;e1/=np.linalg.norm(e1);e2=np.cross(n,e1)
    def unique(region):
        rows=[t for t in tracks if t['region']==region and t['stableThreeViewDiagnostic']]
        rows.sort(key=lambda t:(-t['views'],t['heldoutMaxPx'],t['leaveViewOutMaxShiftMm'],t['maxReprojectionPx']))
        cells={}
        for t in rows:cells.setdefault(tuple(np.floor(np.asarray(t['photoXY'])/2).astype(int)),t)
        return list(cells.values())
    def arrays(rows):
        uv=np.asarray([t['photoXY'] for t in rows]);z=np.asarray([t['cameraZmm'] for t in rows])
        xyz=np.stack([(uv[:,0]-cx)/fx*z,(uv[:,1]-cy)/fy*z,z],1)
        return uv,xyz,np.stack([xyz@e1,xyz@e2],1),xyz@n+offset
    rows=unique('food');vrows=unique('vessel');uv,xyz,xy,heights=arrays(rows);vuv,vxyz,vxy,vheights=arrays(vrows)
    # Infer outer rim dimensions from reconstructed camera scale; no measured diameter.
    rimuv=np.asarray(rim)*[w,h];rays=np.c_[(rimuv[:,0]-cx)/fx,(rimuv[:,1]-cy)/fy,np.ones(len(rimuv))]
    rimxyz=rays*(-offset/(rays@n))[:,None];rimxy=np.stack([rimxyz@e1,rimxyz@e2],1)
    fit=np.linalg.lstsq(np.c_[2*rimxy,np.ones(len(rimxy))],(rimxy**2).sum(1),rcond=None)[0]
    center=fit[:2];radius=np.sqrt(fit[2]+center@center)
    r2=((xy-center)**2).sum(1)/radius**2;vr2=((vxy-center)**2).sum(1)/radius**2
    visible=(vr2>.04)&(vr2<.98**2);b=1-vr2[visible];depth=-vheights[visible]
    definitions=[]
    for name,mat,power in [('parabolic_visible_vessel',b[:,None],1),('quartic_visible_vessel',(b*b)[:,None],2),
                           ('two_term_visible_vessel',np.c_[b,b*b],0)]:
        coef=robust_fit(mat,depth)
        if power:bottom=-(coef[0]*(1-r2)**power);predicted=mat@coef;center_depth=float(coef[0])
        else:bottom=-(coef[0]*(1-r2)+coef[1]*(1-r2)**2);predicted=mat@coef;center_depth=float(coef.sum())
        monotone=bool(coef[0]>=0 and (power!=0 or coef[0]+2*coef[1]>=0))
        definitions.append({'name':name,'coefficientsMm':coef.tolist(),'bottomAtFoodPointsMm':bottom,
            'centerDepthMm':center_depth,'shapePlausible':bool(monotone and 0<center_depth<=150),
            'visiblePlateMedianAbsResidualMm':float(np.median(np.abs(predicted-depth))),
            'bottomIsExtrapolation':True})
    # Alternative lower-envelope assumptions: explicitly NOT measured/identified vessel floors.
    for name,z in [('visible_vessel_lower_5pct',float(np.percentile(vheights,5))),
                   ('food_surface_lower_5pct',float(np.percentile(heights,5)))]:
        definitions.append({'name':name,'bottomAtFoodPointsMm':np.full(len(rows),z),'centerDepthMm':-z,
                            'shapePlausible':True,'bottomIsExtrapolation':True,'assumption':'lower visible points approximate a flat floor; unverified'})
    subdiv=cv2.Subdiv2D((0,0,w,h))
    for point in uv:subdiv.insert(tuple(map(float,point)))
    triangles=[]
    for raw in subdiv.getTriangleList().reshape(-1,3,2):
        ids=[]
        for p in raw:
            distance=np.linalg.norm(uv-p,axis=1);i=int(np.argmin(distance))
            if distance[i]>.001:break
            ids.append(i)
        if len(ids)!=3 or len(set(ids))!=3:continue
        p=uv[ids];tests=[p.mean(0),*(.5*(p+np.roll(p,1,axis=0)))]
        if not all(recon.inside(q[0]/w,q[1]/h,food) for q in tests):continue
        longest=max(np.linalg.norm(a-b) for a,b in zip(p,np.roll(p,1,axis=0)))
        photoarea=abs(np.linalg.det(np.stack([p[1]-p[0],p[2]-p[0]])))/2
        q=xy[ids];area=abs(np.linalg.det(np.stack([q[1]-q[0],q[2]-q[0]])))/2
        # Avoid inverted/overfolded footprints; signed photo and upward-plane areas have opposite signs.
        orientation=np.linalg.det(np.stack([p[1]-p[0],p[2]-p[0]]))*np.linalg.det(np.stack([q[1]-q[0],q[2]-q[0]]))
        if orientation>=0:continue
        triangles.append({'indices':ids,'maxEdgePx':float(longest),'photoAreaPx2':float(photoarea),'projectedAreaMm2':float(area)})
    foodpixels=sum(abs(sum(a[0]*b[1]-b[0]*a[1] for a,b in zip(p,p[1:]+p[:1])))/2 for p in food)*w*h
    density=.63;experiments=[]
    for edge in [10,15,20]:
        mesh=[t for t in triangles if t['maxEdgePx']<=edge];coverage=sum(t['photoAreaPx2'] for t in mesh)/foodpixels
        used=sorted({i for t in mesh for i in t['indices']})
        for definition in definitions:
            hgt=heights-definition['bottomAtFoodPointsMm'];below=float((hgt[used]<-5).mean()) if used else 1
            volume=sum(integral_triangle(xy[t['indices']],hgt[t['indices']]) for t in mesh)/1000
            signed=sum(t['projectedAreaMm2']*hgt[t['indices']].mean() for t in mesh)/1000
            experiments.append({'floorModel':definition['name'],'maxTriangleEdgePx':edge,'triangleCount':len(mesh),
                'observedPhotoAreaFraction':coverage,'projectedMeshAreaCm2':sum(t['projectedAreaMm2'] for t in mesh)/100,
                'foodPointsOver5mmBelowAssumedFloorFraction':below,'modelShapePlausible':definition['shapePlausible'],
                'observedClippedVolumeMl':float(volume),'signedVolumeMl':float(signed),
                'observedMassGrams':float(volume*density),
                'uniformMissingAreaExtrapolatedVolumeMl':float(volume/coverage) if coverage else None,
                'uniformMissingAreaExtrapolatedMassGrams':float(volume/coverage*density) if coverage else None,
                'passesExistingBelowFloorCheck':bool(below<=.2),'validated':False})
    models=[{k:v for k,v in d.items() if k!='bottomAtFoodPointsMm'} for d in definitions]
    result={'session':sid,'foodSurfacePoints':len(rows),'visibleVesselPoints':len(vrows),'profileFitVisiblePoints':int(visible.sum()),
        'profileFitObservedRadiusRange':np.sqrt(vr2[visible]).min().item() if visible.any() else None,
        'profileFitObservedRadiusMax':np.sqrt(vr2[visible]).max().item() if visible.any() else None,
        'inferredOuterDiameterCm':float(radius/5),'diameterWasMeasuredOrProvided':False,
        'rimPlane':plane,'foodSignedHeightFromRimMm':{str(p):float(np.percentile(heights,p)) for p in [0,5,50,95,100]},
        'floorModels':models,'densityGPerMl':density,'densityBasis':'Existing Foodify NUT group 0.63 g/mL; not sample-specific measured density',
        'experiments':experiments,'groundTruthWeightUsedInInference':False,'depthFilesUsed':False,'aiCalls':0,
        'warning':'All floor models are unverified. Clipping negative heights and uniform missing-area extrapolation are explicit diagnostic assumptions, not accepted mass measurements.'}
    (out/'predictions.json').write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf-8')
    (out/'triangles.json').write_text(json.dumps(triangles,indent=2),encoding='utf-8')
    (out/'surface.json').write_text(json.dumps({'photoXY':uv.tolist(),'cameraXYZmm':xyz.tolist(),'planeXYmm':xy.tolist(),'heightFromRimMm':heights.tolist()},indent=2),encoding='utf-8')
    # Visual mesh coverage; holes are left empty.
    im=Image.open(source_dir/'source'/sid/ref/'analysis.jpg').convert('RGB').resize((1280,960));draw=ImageDraw.Draw(im)
    for t in triangles:
        if t['maxEdgePx']<=15:
            p=[tuple(uv[i]*2) for i in t['indices']];draw.line(p+p[:1],fill='#00dfb0',width=1)
    canvas=Image.new('RGB',(1280,1060),'#111827');canvas.paste(im,(0,50));d=ImageDraw.Draw(canvas);font=ImageFont.truetype('C:/Windows/Fonts/malgun.ttf',23)
    d.text((15,10),'사진 기반 복원점의 음식 표면 삼각망 · 빈 영역은 미관측',font=font,fill='white')
    d.text((15,1020),'음식 밑바닥은 가려져 있음: 바닥 모델에 따른 부피·중량 민감도 시험',font=font,fill='white');canvas.save(out/'surface-mesh.png')
    print(json.dumps({k:result[k] for k in ['foodSurfacePoints','profileFitVisiblePoints','profileFitObservedRadiusRange','floorModels']},ensure_ascii=False,indent=2))
    print(json.dumps([r for r in experiments if r['maxTriangleEdgePx']==15],ensure_ascii=False,indent=2))


if __name__=='__main__':main(Path(sys.argv[1]),Path(sys.argv[2]),Path(sys.argv[3]))
