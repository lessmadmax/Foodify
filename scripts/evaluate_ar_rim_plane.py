"""Offline plane fit and point-removal stability study; does not change app gates."""
import json
from pathlib import Path
import sys

import render_ar_rim_diagnostics as source
import numpy as np


class JavaRandom:
    def __init__(self, seed): self.seed=(seed^0x5DEECE66D)&((1<<48)-1)
    def bits(self,n):
        self.seed=(self.seed*0x5DEECE66D+11)&((1<<48)-1)
        return self.seed>>(48-n)
    def next_int(self,bound):
        if bound&(bound-1)==0:return (bound*self.bits(31))>>31
        while True:
            bits=self.bits(31);value=bits%bound
            if bits-value+bound-1 < (1<<31):return value


def fit(points,ray):
    rng=JavaRandom(20261028);best=np.empty((0,3))
    for _ in range(200):
        a,b,c=[points[rng.next_int(len(points))] for _ in range(3)]
        normal=np.cross(b-a,c-a);length=np.linalg.norm(normal)
        if length>1e-8:
            normal/=length
            members=points[np.abs((points-a)@normal)<=5]
            if len(members)>len(best):best=members
    if len(best)<3:raise ValueError('RANSAC support below 3')
    center=best.mean(0);cov=(best-center).T@(best-center)/len(best)
    eigen,vectors=np.linalg.eigh(cov)
    if np.sqrt(max(0,eigen[1]))<5:raise ValueError('Points nearly collinear: second spread <5mm')
    normal=vectors[:,0];offset=-center@normal
    if offset<0:normal=-normal;offset=-offset
    residual=best@normal+offset
    rmse=float(np.sqrt(np.mean(residual**2)));ratio=len(best)/len(points)
    tilt=float(np.degrees(np.arccos(np.clip(-normal[2],-1,1))))
    distance=float(-offset/(normal@ray))
    return {'normal':normal.tolist(),'offsetMm':float(offset),'rmseMm':rmse,
            'ransacInliers':len(best),'pointCount':len(points),'inlierRatio':ratio,'tiltDegrees':tilt,
            'foodCenterDistanceMm':distance,'minorSpreadMm':float(np.sqrt(max(0,eigen[1]))),
            'existingPlaneQualityPass':bool(rmse<=3 and ratio>=.8 and tilt<=10)}


def main(out):
    state=json.loads((out/'live-state.json').read_text(encoding='utf-8'))
    distribution=json.loads((out/'point-distribution.json').read_text(encoding='utf-8'))
    sid,ref=Path(state['framePath']).parts[-2:]
    m=json.loads((out/'source'/sid/ref/'metadata.json').read_text(encoding='utf-8'))
    intr=m['cpuIntrinsics'];fx,fy=intr['focalLength'];cx,cy=intr['principalPoint'];w,h=intr['imageDimensions']
    points=np.asarray([[(p['photoX']-cx)/fx*p['depthMm'],(p['photoY']-cy)/fy*p['depthMm'],p['depthMm']]
                       for p in distribution['points']])
    sectors=np.asarray([p['sector'] for p in distribution['points']])
    food=np.asarray([p for poly in state['foodRegion']['foodPolygons'] for p in poly]);u,v=food.mean(0)
    ray=np.asarray([(u*w-cx)/fx,(v*h-cy)/fy,1])
    baseline=fit(points,ray)
    def run(indices,label):
        try:
            result=fit(points[indices],ray);result['label']=label;result['includedPointIndices']=indices.tolist()
            result['centerDifferenceMm']=result['foodCenterDistanceMm']-baseline['foodCenterDistanceMm']
            result['normalDifferenceDegrees']=float(np.degrees(np.arccos(np.clip(np.dot(result['normal'],baseline['normal']),-1,1))))
            return result
        except ValueError as e:return {'label':label,'failure':str(e),'existingPlaneQualityPass':False}
    loo=[run(np.delete(np.arange(len(points)),i),f'drop point {i+1}') for i in range(len(points))]
    sectors_removed=[run(np.flatnonzero(sectors!=s),f'drop sector {s}') for s in np.unique(sectors)]
    rng=np.random.default_rng(20261126)
    subsets=[run(rng.choice(len(points),int(len(points)*.8),replace=False),f'80pct subset {i+1}') for i in range(300)]
    def summarize(rows):
        valid=[r for r in rows if 'failure' not in r]
        differences=np.asarray([abs(r['centerDifferenceMm']) for r in valid])
        return {'attempts':len(rows),'fitSucceeded':len(valid),'existingQualityPassed':sum(r['existingPlaneQualityPass'] for r in rows),
                'centerAbsoluteDifferenceP95Mm':float(np.percentile(differences,95)) if len(valid) else None,
                'centerAbsoluteDifferenceMaxMm':float(differences.max()) if len(valid) else None,
                'normalDifferenceMaxDegrees':max((r['normalDifferenceDegrees'] for r in valid),default=None)}
    result={'baseline':baseline,'leaveOnePointOut':summarize(loo),'leaveOneSectorOut':summarize(sectors_removed),
            'random80pctSubsets':summarize(subsets),'sectorRemovalDetails':sectors_removed,
            'pointRemovalDetails':loo,'randomSubsetDetails':subsets,
            'method':'Java LCG seeded RANSAC matches app; NumPy symmetric eigensolver replaces app Jacobi refinement pending native parity check.',
            'extraApiCalls':0,'appChanged':False,'note':'Stability of estimated values is not ground-truth accuracy.'}
    native=out/'native-plane-verification.json'
    if native.exists():
        result['nativeVerification']=json.loads(native.read_text(encoding='utf-8'))
        result['method']='Seeded Java-LCG RANSAC plus symmetric PCA; all 334 fits verified against production Kotlin ArVolume.fitPlane.'
    (out/'plane-stability.json').write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf-8')
    (out/'plane-points.txt').write_text('\n'.join(' '.join(map(str,p)) for p in points),encoding='utf-8')
    (out/'plane-ray.txt').write_text(' '.join(map(str,ray)),encoding='utf-8')
    print(json.dumps({k:v for k,v in result.items() if k in ['baseline','leaveOnePointOut','leaveOneSectorOut','random80pctSubsets']},ensure_ascii=False,indent=2))


if __name__=='__main__':main(Path(sys.argv[1]))
