"""Plot the exact fused rim observations and equal-perimeter sectors; no inference/API."""
import json
import hashlib
from pathlib import Path
import sys

import render_ar_rim_diagnostics as r
import numpy as np
from PIL import Image, ImageDraw, ImageFont, ImageOps


def main(out):
    state=json.loads((out/'live-state.json').read_text(encoding='utf-8'))
    replay=json.loads((out/'replay.json').read_text(encoding='utf-8'))
    sid,ref=Path(state['framePath']).parts[-2:]
    source=out/'source'/sid/ref
    meta=json.loads((source/'metadata.json').read_text(encoding='utf-8'))
    im=Image.open(source/'analysis.jpg').convert('RGB');w,h=im.size
    assert hashlib.sha256((source/'analysis.jpg').read_bytes()).hexdigest()==state['preview']['imageFingerprint']
    hashes=json.loads((out/'source-hashes.json').read_text(encoding='utf-8'))
    assert all(hashlib.sha256((out/'source'/name).read_bytes()).hexdigest()==digest for name,digest in hashes.items())
    food=state['foodRegion']['foodPolygons'];rim=state['vesselReference']['rimPoints']
    u,v=r.map_depth(meta);depth=np.asarray(replay['depth']);confidence=np.asarray(replay['confidence'])
    selected=(depth>0)&(confidence>=128)&r.band(u,v,rim,w,h)&~r.inside(u,v,food)
    indices=np.flatnonzero(selected);xy=np.stack([u[indices]*w,v[indices]*h],1)
    # Match Kotlin RimBand's closest-segment and equal-arc-length partition exactly.
    lengths=np.asarray([np.hypot((b[0]-a[0])*w,(b[1]-a[1])*h) for a,b in zip(rim,rim[1:]+rim[:1])])
    prefixes=np.r_[0,np.cumsum(lengths)];perimeter=lengths.sum()
    best=np.full(len(indices),np.inf);along=np.zeros(len(indices))
    for i,(a,b) in enumerate(zip(rim,rim[1:]+rim[:1])):
        start=np.asarray(a)*[w,h];delta=(np.asarray(b)-a)*[w,h]
        t=np.clip(((xy-start)*delta).sum(1)/(lengths[i]**2),0,1)
        distance=np.linalg.norm(xy-start-t[:,None]*delta,axis=1)
        better=distance<best
        along[better]=prefixes[i]+t[better]*lengths[i];best[better]=distance[better]
    sectors=np.clip((along/perimeter*12).astype(int),0,11)
    counts=np.bincount(sectors,minlength=12)
    assert len(indices)==27 and np.count_nonzero(counts)==6
    assert '깊이 점 27개·테두리 6/12구간' in replay['failure']
    rows=[{'point':j+1,'photoX':float(x),'photoY':float(y),'depthMm':int(depth[i]),
           'confidence':int(confidence[i]),'sector':int(sector)+1}
          for j,(i,(x,y),sector) in enumerate(zip(indices,xy,sectors))]
    summary={'session':sid,'reference':ref,'points':rows,'sectorCounts':counts.tolist(),
             'occupiedSectors':(np.flatnonzero(counts)+1).tolist(),
             'emptySectors':(np.flatnonzero(counts==0)+1).tolist(),
             'sectorNumbering':'1-based equal perimeter length, from first SAM rim vertex in its polygon order',
             'bandWidthPx':w*.008,'planeFitReached':False,'extraApiCalls':0}
    (out/'point-distribution.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2),encoding='utf-8')
    def perimeter_point(fraction):
        target=fraction*perimeter;i=min(len(lengths)-1,int(np.searchsorted(prefixes[1:],target,side='right')))
        t=(target-prefixes[i])/lengths[i]
        return (np.asarray(rim[i])*(1-t)+np.asarray(rim[(i+1)%len(rim)])*t)*[w,h]
    font='C:/Windows/Fonts/malgun.ttf'
    ftitle=ImageFont.truetype(font,30);ftext=ImageFont.truetype(font,23);fsmall=ImageFont.truetype(font,18)
    full=im.copy();draw=ImageDraw.Draw(full)
    for poly in food:
        pts=[(x*w,y*h) for x,y in poly];draw.line(pts+pts[:1],fill='#00ff70',width=2)
    # Explicit source-photo crop, not a new segmentation or extrapolated plane.
    rimxy=np.asarray(rim)*[w,h];center=rimxy.mean(0)
    side=max(np.ptp(rimxy[:,0]),np.ptp(rimxy[:,1]))+70
    box=(int(center[0]-side/2),int(center[1]-side/2),int(center[0]+side/2),int(center[1]+side/2))
    zoom=im.crop(box).resize((620,620),Image.Resampling.LANCZOS);zd=ImageDraw.Draw(zoom)
    def zp(p):return ((p[0]-box[0])*620/(box[2]-box[0]),(p[1]-box[1])*620/(box[3]-box[1]))
    for sector in range(12):
        color='#00ae78' if counts[sector] else '#8b95a5'
        segment=[perimeter_point((sector+t/60)/12) for t in range(61)]
        draw.line([tuple(p) for p in segment],fill=color,width=2)
        zd.line([zp(p) for p in segment],fill=color,width=5)
        boundary=perimeter_point(sector/12);radial=boundary-center;radial/=np.linalg.norm(radial)
        a=zp(boundary-radial*2);b=zp(boundary+radial*6);zd.line([a,b],fill='white',width=3)
        p=perimeter_point((sector+.5)/12);radial=p-center;radial/=np.linalg.norm(radial)
        lx,ly=zp(p+radial*15)
        label=str(sector+1);zd.text((lx,ly),label,font=ftext,anchor='mm',fill='white',stroke_width=3,stroke_fill='#111827')
    for x,y in xy:
        draw.ellipse((x-2,y-2,x+2,y+2),fill='#ff2345',outline='white')
        zx,zy=zp((x,y));zd.ellipse((zx-5,zy-5,zx+5,zy+5),fill='#ff2345',outline='white',width=1)
    sheet=Image.new('RGB',(1480,960),'#111827');sd=ImageDraw.Draw(sheet)
    sd.text((25,18),'실패 촬영의 실제 깊이 점 27개 · 관측 구간 6/12',font=ftitle,fill='white')
    overview=ImageOps.contain(full,(780,620));sheet.paste(overview,(10,75+(620-overview.height)//2))
    sheet.paste(zoom,(840,75))
    sd.text((25,710),'빨강: 깊이 점 | 초록 경계: 점 있음 | 회색 경계: 점 없음',font=ftext,fill='white')
    sd.text((25,750),'구간 번호는 SAM 경계 시작점부터 둘레 길이를 12등분한 순서',font=fsmall,fill='#cbd5e1')
    for sector,count in enumerate(counts):
        left=25+sector*120;top=790
        sd.rounded_rectangle((left,top,left+108,top+90),radius=8,fill='#075e4a' if count else '#374151')
        sd.text((left+54,top+22),f'{sector+1}구간',font=fsmall,anchor='mm',fill='white')
        sd.text((left+54,top+60),f'{count}개',font=ftext,anchor='mm',fill='white')
    sd.text((25,908),'실제 앱 결합 깊이 재생 · 음식/배경 제외 · 신뢰도 128 이상 · 평면 검증 결과는 아님',font=fsmall,fill='#cbd5e1')
    sheet.save(out/'rim-27-points.png')
    print(json.dumps({'sectorCounts':counts.tolist(),'emptySectors':summary['emptySectors']},ensure_ascii=False))


if __name__=='__main__':main(Path(sys.argv[1]))
