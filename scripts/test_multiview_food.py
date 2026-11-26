"""Sparse metric reconstruction using images+camera poses ONLY; no depth/size/weight input."""
import hashlib
import json
from pathlib import Path
import sys

ROOT=Path(__file__).resolve().parents[1]
sys.path.insert(0,str(ROOT/'data/private/mobile-sam/python'))
import cv2
import numpy as np
from PIL import Image,ImageDraw,ImageFont


def rotation(q):
    x,y,z,w=np.asarray(q)/np.linalg.norm(q)
    return np.array([[1-2*(y*y+z*z),2*(x*y-z*w),2*(x*z+y*w)],
                     [2*(x*y+z*w),1-2*(x*x+z*z),2*(y*z-x*w)],
                     [2*(x*z-y*w),2*(y*z+x*w),1-2*(x*x+y*y)]])


def camera(meta):
    intr=meta['cpuIntrinsics'];fx,fy=intr['focalLength'];cx,cy=intr['principalPoint']
    k=np.array([[fx,0,cx],[0,fy,cy],[0,0,1.]])
    center=np.asarray(meta['translationMetres'],dtype=float)
    r=np.diag([1.,-1.,-1.])@rotation(meta['rotationQuaternionXyzw']).T
    t=-r@center
    return {'K':k,'R':r,'t':t,'C':center,'P':k@np.c_[r,t]}


def project(c,xyz):
    q=np.asarray(xyz)@c['R'].T+c['t']
    homogeneous=q@c['K'].T
    return homogeneous[...,:2]/homogeneous[...,2:],q[...,2]


def triangulate(cameras,observations):
    a=[]
    for c,(x,y) in zip(cameras,observations):
        p=c['P'];a.extend([x*p[2]-p[0],y*p[2]-p[1]])
    _,_,v=np.linalg.svd(np.asarray(a))
    if abs(v[-1,3])<1e-12:return np.full(3,np.nan)
    return v[-1,:3]/v[-1,3]


def inside(u,v,polys):
    for poly in polys:
        hit=False;px,py=poly[-1]
        for x,y in poly:
            if (py>v)!=(y>v) and u<(x-px)*(v-py)/(y-py)+px:hit=not hit
            px,py=x,y
        if hit:return True
    return False


def selfcheck():
    meta={'cpuIntrinsics':{'focalLength':[430,430],'principalPoint':[320,240]},
          'translationMetres':[0,0,0],'rotationQuaternionXyzw':[0,0,0,1]}
    cams=[camera({**meta,'translationMetres':[x,0,0]}) for x in [0,.03,.06]]
    for point in [[0,0,-.4],[.02,.03,-.5],[-.04,-.02,-.35]]:
        uv=[project(c,np.asarray(point))[0] for c in cams]
        assert np.allclose(triangulate(cams,uv),point,atol=1e-8)


def main(source_out,destination):
    selfcheck();destination.mkdir(parents=True,exist_ok=False)
    cv2.setNumThreads(4);cv2.setRNGSeed(20261126)
    allowed={'metadata.json','camera-y.u8','live-state.json'}
    read_files={}
    def read(path):
        assert path.name in allowed, f'Forbidden input: {path}'
        data=path.read_bytes();read_files[str(path)]=hashlib.sha256(data).hexdigest();return data
    state=json.loads(read(source_out/'live-state.json'))
    sid,refid=Path(state['framePath']).parts[-2:]
    source=source_out/'source'/sid
    food=state['foodRegion']['foodPolygons'];rim=state['vesselReference']['rimPoints']
    sift=cv2.SIFT_create(nfeatures=4000,contrastThreshold=.015,edgeThreshold=15)
    frames=[]
    for folder in sorted(source.glob('frame-*')):
        meta=json.loads(read(folder/'metadata.json'))
        w,h=meta['cpuIntrinsics']['imageDimensions']
        y=np.frombuffer(read(folder/'camera-y.u8'),dtype=np.uint8).reshape(h,w)
        kp,des=sift.detectAndCompute(y,None)
        frames.append({'id':folder.name,'meta':meta,'image':y,'kp':kp,'des':des,**camera(meta)})
    assert len(frames)==8
    ref=next(f for f in frames if f['id']==refid);w,h=ref['meta']['cpuIntrinsics']['imageDimensions']
    baselines=[np.linalg.norm(a['C']-b['C']) for a in frames for b in frames]
    def sampson(f,a,b):
        ah=np.c_[a,np.ones(len(a))];bh=np.c_[b,np.ones(len(b))]
        fa=ah@f.T;fb=bh@f
        return np.abs(np.sum(bh*fa,1))/np.sqrt(fa[:,0]**2+fa[:,1]**2+fb[:,0]**2+fb[:,1]**2+1e-20)
    pair_rows=[];edges=[];matcher=cv2.BFMatcher(cv2.NORM_L2)
    for i,a in enumerate(frames):
        for j in range(i+1,len(frames)):
            b=frames[j];base=np.linalg.norm(a['C']-b['C'])
            forward=matcher.knnMatch(a['des'],b['des'],k=2);back=matcher.knnMatch(b['des'],a['des'],k=2)
            reverse={m.queryIdx:m.trainIdx for m,n in back if m.distance<.7*n.distance}
            good=[m for m,n in forward if m.distance<.7*n.distance and reverse.get(m.trainIdx)==m.queryIdx]
            if not good:continue
            pa=np.array([a['kp'][m.queryIdx].pt for m in good]);pb=np.array([b['kp'][m.trainIdx].pt for m in good])
            relative_r=b['R']@a['R'].T;relative_t=b['R']@(a['C']-b['C'])
            tx,ty,tz=relative_t;cross=np.array([[0,-tz,ty],[tz,0,-tx],[-ty,tx,0]])
            fundamental=np.linalg.inv(b['K']).T@cross@relative_r@np.linalg.inv(a['K'])
            epi=sampson(fundamental,pa,pb)
            accepted=0;geometric=0
            for m,ua,ub,error in zip(good,pa,pb,epi):
                if base<.005 or error>1.5:continue
                geometric+=1
                xyz=triangulate([a,b],[ua,ub])
                if not np.isfinite(xyz).all():continue
                va,za=project(a,xyz);vb,zb=project(b,xyz)
                if not (.1<=za<=3 and .1<=zb<=3):continue
                residual=max(np.linalg.norm(va-ua),np.linalg.norm(vb-ub))
                da=xyz-a['C'];db=xyz-b['C']
                angle=np.degrees(np.arccos(np.clip(da@db/(np.linalg.norm(da)*np.linalg.norm(db)),-1,1)))
                if residual>2 or angle<1:continue
                accepted+=1;edges.append((float(residual),i,m.queryIdx,j,m.trainIdx))
            pair_rows.append({'frames':[a['id'],b['id']],'baselineCm':float(base*100),'mutualRatioMatches':len(good),
                              'knownPoseEpipolarInliers':geometric,'triangulatedPairs':accepted,
                              'poseEpipolarMedianPx':float(np.median(epi))})
    # One observation per frame per track. Reject ambiguous repeated-pattern merges.
    parent={};members={};conflicting_merges=0
    def root(node):
        if node not in parent:parent[node]=node;members[node]={node[0]:node[1]}
        if parent[node]!=node:parent[node]=root(parent[node])
        return parent[node]
    for error,i,ki,j,kj in sorted(edges):
        x,y=root((i,ki)),root((j,kj))
        if x==y:continue
        if any(f in members[y] and members[y][f]!=k for f,k in members[x].items()):conflicting_merges+=1;continue
        parent[y]=x;members[x].update(members.pop(y))
    tracks=[]
    for observations in list(members.values()):
        if len(observations)<2:continue
        ids=sorted(observations);cams=[frames[i] for i in ids];uv=[frames[i]['kp'][observations[i]].pt for i in ids]
        xyz=triangulate(cams,uv)
        if not np.isfinite(xyz).all():continue
        errors=[];depths=[]
        for c,p in zip(cams,uv):
            q,z=project(c,xyz);errors.append(float(np.linalg.norm(q-p)));depths.append(float(z))
        if max(errors)>2 or min(depths)<.1 or max(depths)>3:continue
        q,z=project(ref,xyz)
        if not (.1<z<3 and 0<=q[0]<w and 0<=q[1]<h):continue
        region='food' if inside(q[0]/w,q[1]/h,food) else 'vessel' if inside(q[0]/w,q[1]/h,[rim]) else 'background'
        heldout=[];delta=[]
        if len(ids)>=3:
            for k in range(len(ids)):
                p=triangulate(cams[:k]+cams[k+1:],uv[:k]+uv[k+1:])
                if not np.isfinite(p).all():heldout.append(1e6);delta.append(1e6);continue
                projected,zz=project(cams[k],p)
                heldout.append(float(np.linalg.norm(projected-uv[k])) if zz>0 else 1e6)
                delta.append(float(np.linalg.norm(p-xyz)*1000))
        stable=len(ids)>=3 and max(heldout)<=3 and max(delta)<=10
        tracks.append({'worldMetres':xyz.tolist(),'photoXY':q.tolist(),'cameraZmm':float(z*1000),'views':len(ids),
                       'frameIds':[frames[i]['id'] for i in ids],'region':region,'maxReprojectionPx':max(errors),
                       'heldoutMaxPx':max(heldout) if heldout else None,'leaveViewOutMaxShiftMm':max(delta) if delta else None,
                       'stableThreeViewDiagnostic':bool(stable)})
    def statistics(rows):
        return {'count':len(rows),'threePlusViews':sum(t['views']>=3 for t in rows),'stableThreeViewDiagnostic':sum(t['stableThreeViewDiagnostic'] for t in rows),
                'medianCameraZmm':float(np.median([t['cameraZmm'] for t in rows])) if rows else None,
                'medianReprojectionPx':float(np.median([t['maxReprojectionPx'] for t in rows])) if rows else None}
    regions={region:statistics([t for t in tracks if t['region']==region]) for region in ['food','vessel','background']}
    accepted_food=[t for t in tracks if t['region']=='food' and t['stableThreeViewDiagnostic']]
    # Bounding-box grid coverage is a diagnostic of sparse surface support, not volume accuracy.
    fp=np.asarray([p for poly in food for p in poly]);lo=fp.min(0);hi=fp.max(0);grid=12
    eligible={(x,y) for y in range(grid) for x in range(grid) if inside(*(lo+(np.array([x,y])+.5)/grid*(hi-lo)),food)}
    occupied=set()
    for t in accepted_food:
        c=np.floor((np.asarray(t['photoXY'])/[w,h]-lo)/(hi-lo)*grid).astype(int)
        if tuple(c) in eligible:occupied.add(tuple(c))
    summary={'session':sid,'frames':len(frames),'featuresPerFrame':[{'id':f['id'],'keypoints':len(f['kp'])} for f in frames],
        'maxCameraBaselineCm':float(max(baselines)*100),'pairStatistics':pair_rows,'regions':regions,
        'totalTracks':len(tracks),'conflictingTrackMergesRejected':conflicting_merges,
        'stableFoodGridCoverage':{'occupied':len(occupied),'eligible':len(eligible),'fraction':len(occupied)/len(eligible) if eligible else None},
        'readFileHashes':read_files,'depthFilesRead':False,'vesselDimensionsUsed':False,'groundTruthWeightUsed':False,
        'thresholds':{'ratio':.7,'knownPoseEpipolarPx':1.5,'reprojectionPx':2,'minParallaxDegrees':1,'minBaselineMm':5,
                      'heldoutPx':3,'leaveViewOutMaxShiftMm':10,'cameraZRangeMetres':[.1,3]},
        'note':'Sparse metric reconstruction scale inherits AR camera pose estimates. Diagnostic gates are provisional, not validated accuracy.',
        'apiCalls':0,'appChanged':False,'volumeEstimated':False}
    (destination/'summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2),encoding='utf-8')
    (destination/'tracks.json').write_text(json.dumps(tracks,ensure_ascii=False,indent=2),encoding='utf-8')
    with (destination/'sparse.ply').open('w') as f:
        f.write('ply\nformat ascii 1.0\nelement vertex '+str(len(tracks))+'\nproperty float x\nproperty float y\nproperty float z\nend_header\n')
        for t in tracks:f.write(' '.join(map(str,t['worldMetres']))+'\n')
    image=Image.fromarray(ref['image']).convert('RGB').resize((1280,960));d=ImageDraw.Draw(image)
    for poly,color in [(rim,'#00ddff')]+[(p,'#00ff70') for p in food]:
        xy=[(u*1280,v*960) for u,v in poly];d.line(xy+xy[:1],fill=color,width=3)
    for t in tracks:
        x,y=np.asarray(t['photoXY'])*2
        color='#ffdf00' if t['stableThreeViewDiagnostic'] else '#ff4e66'
        d.ellipse((x-3,y-3,x+3,y+3),fill=color)
    canvas=Image.new('RGB',(1280,1080),'#111827');canvas.paste(image,(0,60));cd=ImageDraw.Draw(canvas)
    font=ImageFont.truetype('C:/Windows/Fonts/malgun.ttf',24)
    cd.text((15,15),'사진+카메라 자세만 사용한 희소 3D 복원',font=font,fill='white')
    cd.text((15,1030),'노랑: 3시점 안정성 진단 통과 | 빨강: 2시점 또는 안정성 미달 | 부피·중량 결과 아님',font=font,fill='white')
    canvas.save(destination/'reconstruction-overlay.png')
    print(json.dumps({k:summary[k] for k in ['frames','maxCameraBaselineCm','regions','totalTracks','stableFoodGridCoverage']},ensure_ascii=False,indent=2))


if __name__=='__main__':main(Path(sys.argv[1]),Path(sys.argv[2]))
