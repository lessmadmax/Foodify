"""Export private Android AR sources and render local diagnostic overlays. No API calls."""
import argparse
import hashlib
import json
import re
from pathlib import Path
import subprocess
import sys
import tarfile

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'data/private/mobile-sam/python'))
import numpy as np
from PIL import Image, ImageDraw, ImageFont

ADB = str(Path.home() / 'AppData/Local/Android/Sdk/platform-tools/adb.exe')


def prepare(out):
    state = json.loads((out / 'live-state.json').read_text(encoding='utf-8'))
    session, reference = Path(state['framePath']).parts[-2:]
    assert len(session) == 36 and reference.startswith('frame-')
    archive = out / 'session.tar'
    if not archive.exists():
        result = subprocess.run([ADB, '-s', 'R3CW20JY6JN', 'exec-out', 'run-as', 'com.example.foodify',
                                 'tar', '-C', 'files/ar-diagnostics', '-cf', '-', session], check=True, capture_output=True)
        with archive.open('xb') as stream:
            stream.write(result.stdout)
    source = out / 'source'
    source.mkdir(exist_ok=True)
    if not (source / session).exists():
        with tarfile.open(archive) as tar:
            tar.extractall(source, filter='data')
    frames = out / 'frames'
    frames.mkdir(exist_ok=True)
    hashes = {}
    for folder in sorted((source / session).glob('frame-*'))[:10]:
        m = json.loads((folder / 'metadata.json').read_text(encoding='utf-8'))
        intr = m['cpuIntrinsics']
        d = np.fromfile(folder / 'depth.u16le', dtype='<u2')
        c = np.fromfile(folder / 'confidence.u8', dtype='u1')
        lines = [
            ' '.join(map(str, [m['depthWidth'], m['depthHeight'], *intr['imageDimensions'], *intr['focalLength'],
                              *intr['principalPoint'], int(m['trackingState'] == 'TRACKING'), m['frameTimestampNs'],
                              m['depthTimestampNs'], m['confidenceTimestampNs'], m['cameraTimestampNs'], 1])),
            ' '.join(map(str, m['depthNormalizedCorners'])),
            ' '.join(map(str, m['correspondingCpuImageNormalizedCorners'])),
            ' '.join(map(str, [*m['translationMetres'], *m['rotationQuaternionXyzw']])),
            ' '.join(map(str, d)), ' '.join(map(str, c)),
        ]
        (frames / (folder.name + '.txt')).write_text('\n'.join(lines), encoding='utf-8')
        for file in folder.iterdir():
            if file.is_file():
                hashes[str(file.relative_to(source))] = hashlib.sha256(file.read_bytes()).hexdigest()
    (out / 'source-hashes.json').write_text(json.dumps(hashes, indent=2), encoding='utf-8')
    polygons = state['foodRegion']['foodPolygons']
    (out / 'food.txt').write_text(';'.join('|'.join(f'{x},{y}' for x, y in p) for p in polygons), encoding='utf-8')
    v = state['vesselReference']
    (out / 'vessel.txt').write_text('\n'.join([v['vesselType'], v['confidence'],
        '|'.join(f'{x},{y}' for x, y in v['rimPoints'])]), encoding='utf-8')
    (out / 'reference.txt').write_text(reference, encoding='utf-8')
    print('Exported', session, reference, 'without modifying device sources')


def inside(u, v, polygons):
    result = np.zeros(np.broadcast(u, v).shape, dtype=bool)
    for poly in polygons:
        hit = np.zeros_like(result)
        px, py = poly[-1]
        for x, y in poly:
            if py != y:
                hit ^= ((py > v) != (y > v)) & (u < (x-px)*(v-py)/(y-py)+px)
            px, py = x, y
        result |= hit
    return result


def rim_distance(u, v, rim, w, h):
    best = np.full(np.broadcast(u, v).shape, np.inf)
    for a, b in zip(rim, rim[1:]+rim[:1]):
        dx, dy = (b[0]-a[0])*w, (b[1]-a[1])*h
        px, py = (u-a[0])*w, (v-a[1])*h
        t = np.clip((px*dx+py*dy)/(dx*dx+dy*dy), 0, 1)
        best = np.minimum(best, np.hypot(px-t*dx, py-t*dy))
    return best


def band(u, v, rim, w, h):
    best = rim_distance(u, v, rim, w, h)
    return (best <= w*.008) & ((best <= 1e-6) | inside(u, v, [rim]))


def map_depth(m):
    w, h = m['depthWidth'], m['depthHeight']
    s = np.asarray(m['depthNormalizedCorners']).reshape(4, 2)
    t = np.asarray(m['correspondingCpuImageNormalizedCorners']).reshape(4, 2)
    yy, xx = np.mgrid[:h, :w]
    xy = np.stack([(xx+.5)/w, (yy+.5)/h], -1)
    ab = (xy-s[0]) @ np.linalg.inv(np.stack([s[1]-s[0], s[2]-s[0]], 1)).T
    mapped = t[0] + ab[..., :1]*(t[1]-t[0]) + ab[..., 1:]*(t[2]-t[0])
    return mapped[..., 0].ravel(), mapped[..., 1].ravel()


def render(out):
    state = json.loads((out/'live-state.json').read_text(encoding='utf-8'))
    replay = json.loads((out/'replay.json').read_text(encoding='utf-8'))
    session, ref = Path(state['framePath']).parts[-2:]
    source = out/'source'/session/ref
    m = json.loads((source/'metadata.json').read_text(encoding='utf-8'))
    photo = Image.open(source/'analysis.jpg').convert('RGB')
    w, h = photo.size
    food = state['foodRegion']['foodPolygons'];rim = state['vesselReference']['rimPoints']
    u, v = map_depth(m)
    region = band(u,v,rim,w,h) & ~inside(u,v,food)
    raw = np.fromfile(source/'depth.u16le', dtype='<u2')
    conf = np.fromfile(source/'confidence.u8', dtype='u1')
    fused = np.asarray(replay['depth']);fc = np.asarray(replay['confidence'])
    features = np.asarray(replay['featureUv'], dtype=float).reshape(-1,2)
    fb = band(features[:,0],features[:,1],rim,w,h) & ~inside(features[:,0],features[:,1],food)
    yi,xi=np.mgrid[:h,:w];pixelband=band((xi+.5)/w,(yi+.5)/h,rim,w,h)
    def count(depth,confidence):
        return {'allValid':int((depth>0).sum()),'allHighConfidence':int(((depth>0)&(confidence>=128)).sum()),
                'bandValid':int(((depth>0)&region).sum()),'bandHighConfidence':int(((depth>0)&(confidence>=128)&region).sum())}
    summary={'session':session,'reference':ref,'liveFailure':state['message'],'raw':count(raw,conf),
             'fused':count(fused,fc),'featuresInFrontOfCamera':len(features),'featuresInBand':int(fb.sum()),
             'fusionSourceIds':replay['sourceIds'],'conflicts':replay['conflicts'],
             'replayedFailure':replay['failure'],'coordinates':'production Kotlin fusion and feature transforms; metadata affine depth-to-photo mapping',
             'apiCalls':0,'imageSha256':hashlib.sha256((source/'analysis.jpg').read_bytes()).hexdigest()}
    summary['raw']['maxConfidenceInBand']=int(conf[region].max())
    summary['fused']['maxConfidenceInBand']=int(fc[region].max())
    # Diagnostic sensitivity only: does not change app settings or validate a plane.
    fd=rim_distance(features[:,0],features[:,1],rim,w,h)
    fi=inside(features[:,0],features[:,1],[rim]) & ~inside(features[:,0],features[:,1],food)
    dd=rim_distance(u,v,rim,w,h)
    di=inside(u,v,[rim]) & ~inside(u,v,food)
    summary['diagnosticBandSensitivity']=[{'widthPx':round(width,2),
        'features':int(((fd<=width)&fi).sum()),
        'rawHighConfidence':int(((dd<=width)&di&(raw>0)&(conf>=128)).sum()),
        'fusedHighConfidence':int(((dd<=width)&di&(fused>0)&(fc>=128)).sum())}
        for width in [w*.008,w*.016,w*.024]]
    # Verify the replay and rendering explain the same point-count failure as the live app.
    assert 'RIM_POINT_COUNT' in replay['failure']
    assert replay['failure']==state['message']
    assert summary['imageSha256']==state['preview']['imageFingerprint']
    hashes=json.loads((out/'source-hashes.json').read_text(encoding='utf-8'))
    assert all(hashlib.sha256((out/'source'/name).read_bytes()).hexdigest()==digest for name,digest in hashes.items())
    assert summary['fused']['bandHighConfidence']==int(re.search(r'깊이 점 (\d+)개',replay['failure']).group(1))
    assert summary['featuresInBand']==int(re.search(r'현재 특징점 (\d+)개',replay['failure']).group(1))
    (out/'summary.json').write_text(json.dumps(summary,ensure_ascii=False,indent=2),encoding='utf-8')
    fontpath='C:/Windows/Fonts/malgun.ttf'
    font=ImageFont.truetype(fontpath,23);small=ImageFont.truetype(fontpath,17)
    scale=1.5;pw,ph=int(w*scale),int(h*scale)
    def panel(title,depth=None,confidence=None,feature=False):
        im=photo.copy().convert('RGBA')
        overlay=np.zeros((h,w,4),dtype=np.uint8);overlay[pixelband]=[255,60,210,180]
        im=Image.alpha_composite(im,Image.fromarray(overlay))
        draw=ImageDraw.Draw(im)
        if depth is not None:
            for high in [False,True]:
                idx=np.flatnonzero((depth>0)&((confidence>=128) if high else (confidence<128)))
                for i in idx:
                    x,y=u[i]*w,v[i]*h
                    draw.ellipse((x-1,y-1,x+1,y+1),fill=(70,255,100,255) if high else (70,135,255,140))
        if feature:
            for i,(uu,vv) in enumerate(features):
                x,y=uu*w,vv*h
                draw.ellipse((x-3,y-3,x+3,y+3),fill=(255,70,210,255) if fb[i] else (255,220,40,255),outline='black')
        for poly in food:
            pts=[(x*w,y*h) for x,y in poly];draw.line(pts+pts[:1],fill=(0,255,80),width=2)
        pts=[(x*w,y*h) for x,y in rim];draw.line(pts+pts[:1],fill=(0,230,255),width=2)
        canvas=Image.new('RGB',(pw,ph+55),'#111827')
        canvas.paste(im.convert('RGB').resize((pw,ph)),(0,55))
        ImageDraw.Draw(canvas).text((15,12),title,font=font,fill='white')
        return canvas
    a=panel('① 실제 음식 윤곽·그릇 경계·안쪽 검색 띠')
    b=panel(f'② 선택 프레임 깊이: 띠 안 신뢰 점 {summary["raw"]["bandHighConfidence"]}개',raw,conf)
    c=panel(f'③ 앱 결합 깊이: 띠 안 신뢰 점 {summary["fused"]["bandHighConfidence"]}개',fused,fc)
    d=panel(f'④ 앱 특징점 {len(features)}개: 띠 안 {int(fb.sum())}개',feature=True)
    sheet=Image.new('RGB',(pw*2,(ph+55)*2+130),'#111827')
    for p,(x,y) in zip([a,b,c,d],[(0,0),(pw,0),(0,ph+55),(pw,ph+55)]):sheet.paste(p,(x,y))
    draw=ImageDraw.Draw(sheet);bottom=(ph+55)*2
    draw.text((20,bottom+15),'초록 선: 음식 | 하늘 선: SAM 그릇 경계 | 분홍 띠: 그릇 안쪽 5.12px 검색 영역',font=font,fill='white')
    draw.text((20,bottom+50),'파란 점: 낮은 신뢰 깊이 | 초록 점: 신뢰도 128 이상 깊이 | 노란 점: AR 특징점',font=font,fill='white')
    draw.text((20,bottom+90),f'{session} / {ref} · 실제 앱 입력 재사용 · 외부 API 0회',font=small,fill='#cbd5e1')
    sheet.save(out/'diagnostic-contact.png')
    a.save(out/'boundary-overlay.png')
    print(json.dumps(summary,ensure_ascii=False,indent=2))


if __name__=='__main__':
    parser=argparse.ArgumentParser();parser.add_argument('action',choices=['prepare','render']);parser.add_argument('output',type=Path)
    args=parser.parse_args()
    (prepare if args.action=='prepare' else render)(args.output)
