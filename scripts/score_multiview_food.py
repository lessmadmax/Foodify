"""Assess sparse multi-view reconstruction coverage and rim-plane stability, no depth inputs."""
import json
from pathlib import Path
import sys

import test_multiview_food as recon
from evaluate_ar_rim_plane import fit
import numpy as np


def main(result_dir,source_dir):
    tracks=json.loads((result_dir/'tracks.json').read_text(encoding='utf-8'))
    state=json.loads((source_dir/'live-state.json').read_text(encoding='utf-8'))
    sid,ref=Path(state['framePath']).parts[-2:]
    m=json.loads((source_dir/'source'/sid/ref/'metadata.json').read_text(encoding='utf-8'))
    fx,fy=m['cpuIntrinsics']['focalLength'];cx,cy=m['cpuIntrinsics']['principalPoint'];w,h=m['cpuIntrinsics']['imageDimensions']
    rim=state['vesselReference']['rimPoints'];food=state['foodRegion']['foodPolygons']
    center=np.asarray([p for poly in food for p in poly]).mean(0);ray=np.asarray([(center[0]*w-cx)/fx,(center[1]*h-cy)/fy,1])
    def unique(region):
        rows=[t for t in tracks if t['region']==region and t['stableThreeViewDiagnostic']]
        rows.sort(key=lambda t:(-t['views'],t['heldoutMaxPx'],t['leaveViewOutMaxShiftMm'],t['maxReprojectionPx']))
        cells={}
        for t in rows:cells.setdefault(tuple(np.floor(np.asarray(t['photoXY'])/2).astype(int)),t)
        return list(cells.values())
    def xyz(rows):
        return np.asarray([[(t['photoXY'][0]-cx)/fx*t['cameraZmm'],(t['photoXY'][1]-cy)/fy*t['cameraZmm'],t['cameraZmm']] for t in rows])
    lengths=np.asarray([np.hypot((b[0]-a[0])*w,(b[1]-a[1])*h) for a,b in zip(rim,rim[1:]+rim[:1])])
    prefix=np.r_[0,np.cumsum(lengths)];perimeter=lengths.sum()
    def sector_distance(t):
        point=np.asarray(t['photoXY']);best=float('inf');along=0
        for i,(a,b) in enumerate(zip(rim,rim[1:]+rim[:1])):
            start=np.asarray(a)*[w,h];delta=(np.asarray(b)-a)*[w,h]
            fraction=np.clip((point-start)@delta/(lengths[i]**2),0,1)
            distance=np.linalg.norm(point-start-fraction*delta)
            if distance<best:best=distance;along=prefix[i]+fraction*lengths[i]
        return min(11,int(along/perimeter*12)),best
    food_rows=unique('food');vessel_rows=unique('vessel')
    results=[]
    for width in [w*.008,w*.016,w*.024]:
        rows=[t for t in vessel_rows if sector_distance(t)[1]<=width]
        sectors=np.asarray([sector_distance(t)[0] for t in rows]);points=xyz(rows)
        base=fit(points,ray) if len(points)>=3 else None
        final_inliers=(np.abs(points@np.asarray(base['normal'])+base['offsetMm'])<=5) if base else np.zeros(len(points),dtype=bool)
        removals=[]
        if base:
            for sector in np.unique(sectors):
                sample=points[sectors!=sector]
                try:
                    p=fit(sample,ray)
                    p['centerDistanceDifferenceMm']=p['foodCenterDistanceMm']-base['foodCenterDistanceMm']
                    p['normalDifferenceDegrees']=float(np.degrees(np.arccos(np.clip(np.dot(p['normal'],base['normal']),-1,1))))
                    p['removedSector']=int(sector)+1;removals.append(p)
                except ValueError as e:removals.append({'removedSector':int(sector)+1,'failure':str(e)})
        results.append({'widthPx':width,'uniquePoints':len(rows),'sectorCounts':np.bincount(sectors,minlength=12).tolist(),
            'refinedPlaneInlierCount':int(final_inliers.sum()),'refinedPlaneInlierSectors':len(np.unique(sectors[final_inliers])),
            'plane':base,'passesOldCountAndSectorGate':bool(len(rows)>=20 and len(np.unique(sectors))>=8),
            'leaveSectorOut':removals,
            'leaveSectorOutMaxCenterChangeMm':max((abs(p['centerDistanceDifferenceMm']) for p in removals if 'failure' not in p),default=None),
            'leaveSectorOutMaxNormalChangeDegrees':max((p['normalDifferenceDegrees'] for p in removals if 'failure' not in p),default=None)})
    def range_stats(rows,key):
        return {'median':float(np.median([t[key] for t in rows])),'p95':float(np.percentile([t[key] for t in rows],95)),'max':max(t[key] for t in rows)} if rows else None
    fp=np.asarray([p for poly in food for p in poly]);lo=fp.min(0);hi=fp.max(0)
    eligible={(x,y) for y in range(12) for x in range(12) if recon.inside(*(lo+(np.array([x,y])+.5)/12*(hi-lo)),food)}
    occupied={tuple(np.floor((np.asarray(t['photoXY'])/[w,h]-lo)/(hi-lo)*12).astype(int)) for t in food_rows}&eligible
    result={'uniqueStableFoodPoints2px':len(food_rows),'uniqueStableVesselPoints2px':len(vessel_rows),
        'foodBoxGridCoverage':{'occupied':len(occupied),'eligible':len(eligible),'fraction':len(occupied)/len(eligible)},
        'foodLeaveViewOutShiftMm':range_stats(food_rows,'leaveViewOutMaxShiftMm'),
        'foodHeldoutReprojectionPx':range_stats(food_rows,'heldoutMaxPx'),
        'rimBands':results,'volumeCalculated':False,'massCalculated':False,
        'note':'Rim widths are exploratory diagnostics. None of these values is ground-truth accuracy.'}
    (result_dir/'geometry-summary.json').write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf-8')
    print(json.dumps({**{k:v for k,v in result.items() if k!='rimBands'},'rimBands':[{k:v for k,v in p.items() if k!='leaveSectorOut'} for p in results]},ensure_ascii=False,indent=2))


if __name__=='__main__':main(Path(sys.argv[1]),Path(sys.argv[2]))
