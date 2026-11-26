"""Compare frozen exploratory predictions with held-out scale weight; never refit geometry."""
import hashlib
import json
from pathlib import Path
import sys


def main(folder,truth):
    assert 0<truth<5000
    file=folder/'predictions.json';digest=hashlib.sha256(file.read_bytes()).hexdigest()
    p=json.loads(file.read_text(encoding='utf-8'));rows=[]
    for e in p['experiments']:
        grams=e['uniformMissingAreaExtrapolatedMassGrams']
        rows.append({'floorModel':e['floorModel'],'maxTriangleEdgePx':e['maxTriangleEdgePx'],
            'diagnosticGeometryChecksPass':e['modelShapePlausible'] and e['passesExistingBelowFloorCheck'],
            'coveredFraction':e['observedPhotoAreaFraction'],'observedMassGrams':e['observedMassGrams'],
            'extrapolatedMassGrams':grams,'signedErrorGrams':grams-truth if grams is not None else None,
            'absoluteRelativeErrorPct':abs(grams-truth)/truth*100 if grams is not None else None,'validated':False})
    result={'truthGrams':truth,'truthBasis':'User supplied scale weight for 2026-11-26 capture',
            'predictionSha256':digest,'predictionFileUnmodified':True,'noModelSelectedByTruth':True,'rows':rows,
            'warning':'All predictions depend on unobserved-floor and missing-surface assumptions; passing diagnostic checks is not validation.'}
    (folder/'comparison.json').write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf-8')
    assert hashlib.sha256(file.read_bytes()).hexdigest()==digest
    print(json.dumps([r for r in rows if r['maxTriangleEdgePx']==15],ensure_ascii=False,indent=2))


if __name__=='__main__':main(Path(sys.argv[1]),float(sys.argv[2]))
