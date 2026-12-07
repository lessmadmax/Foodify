"""Offline circular-rim hypothesis: automatic image contours + recorded camera poses.

No depth, plate dimensions, truth weights or network. This is not the app pipeline.
"""
import argparse
import hashlib
import json
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[1]
sys.path[:0] = [str(ROOT/'data/private/report-tools'), str(ROOT/'data/private/mobile-sam/python')]
import cv2
import numpy as np
import test_multiview_food as poses


def detect(image, threshold):
    binary = cv2.threshold(image, threshold, 255, cv2.THRESH_BINARY)[1]
    contours = cv2.findContours(binary, cv2.RETR_EXTERNAL, cv2.CHAIN_APPROX_NONE)[0]
    h, w = image.shape
    candidates = []
    for contour in contours:
        area = cv2.contourArea(contour)
        if not .015*w*h < area < .3*w*h or len(contour) < 20:
            continue
        ellipse = cv2.fitEllipse(contour)
        (x, y), (a, b), _ = ellipse
        if not .15*w < x < .85*w or not .12*h < y < .88*h or min(a,b)/max(a,b) < .7:
            continue
        hull_area = cv2.contourArea(cv2.convexHull(contour))
        if area/max(hull_area,1) < .95:
            continue
        candidates.append((area, contour[:,0,:].astype(float), ellipse))
    if len(candidates) != 1:
        raise ValueError(f'Expected one unambiguous white circular region, found {len(candidates)}')
    _, contour, ellipse = candidates[0]
    return contour[np.linspace(0,len(contour)-1,96).astype(int)], ellipse


def model_matrix(parameters, frame):
    c = parameters[:3]*100
    radius = parameters[3]*100
    nx, ny = parameters[4:]
    normal = np.array([nx,ny,-1.]);normal /= np.linalg.norm(normal)
    u = np.array([1.,0,nx]);u /= np.linalg.norm(u)
    v = np.cross(normal,u)
    basis = np.column_stack([radius*u,radius*v,c])
    rotation, translation = frame['relativeR'], frame['relativeTmm']
    target = rotation@basis
    target[:,2] += translation
    return frame['K']@target, normal


def residual(parameters, frames):
    values = []
    for frame in frames:
        homography,_ = model_matrix(parameters,frame)
        try:
            inverse=np.linalg.inv(homography)
        except np.linalg.LinAlgError:
            return np.full(sum(len(f['contour']) for f in frames),1e6)
        conic=inverse.T@np.diag([1.,1.,-1.])@inverse
        homogeneous=np.c_[frame['contour'],np.ones(len(frame['contour']))]
        derivatives=homogeneous@conic
        numerator=np.sum(homogeneous*derivatives,axis=1)
        values.extend(numerator/np.maximum(2*np.linalg.norm(derivatives[:,:2],axis=1),1e-15))
    return np.asarray(values)


def fit(frames, initial, iterations=100):
    parameters=np.array(initial,dtype=float)
    damping=.01
    low=np.array([-10.,-10.,1.,.2,-.7,-.7])
    high=np.array([10.,10.,15.,3.,.7,.7])
    def objective(r):
        a=np.abs(r)
        return np.mean(np.where(a<=3,.5*r*r,3*(a-1.5)))
    for _ in range(iterations):
        r=residual(parameters,frames)
        jacobian=np.column_stack([(residual(parameters+np.eye(6)[j]*1e-5,frames)-r)/1e-5 for j in range(6)])
        weight=np.minimum(1.,3/np.maximum(np.abs(r),1e-12))
        normal=jacobian.T@(weight[:,None]*jacobian)
        gradient=jacobian.T@(weight*r)
        try:
            step=np.linalg.solve(normal+damping*np.diag(np.maximum(np.diag(normal),1e-6)), -gradient)
        except np.linalg.LinAlgError:
            break
        candidate=np.clip(parameters+step,low,high)
        if objective(residual(candidate,frames)) < objective(r):
            change=np.linalg.norm(candidate-parameters)
            parameters=candidate;damping=max(damping/3,1e-10)
            if change<1e-8:break
        else:
            damping=min(damping*10,1e12)
            if damping>=1e12:break
    return parameters,objective(residual(parameters,frames))


def stats(parameters,frames):
    rows=[]
    for frame in frames:
        error=np.abs(residual(parameters,[frame]))
        rows.append({'frame':frame['id'],'meanAbsPx':float(error.mean()),'p95AbsPx':float(np.percentile(error,95))})
    n=np.array([parameters[4],parameters[5],-1.]);n/=np.linalg.norm(n)
    return {'centerMm':(parameters[:3]*100).tolist(),'diameterMm':float(parameters[3]*200),
            'normalReferenceCamera':n.tolist(),'tiltDegrees':float(np.degrees(np.arccos(-n[2]))),
            'meanAbsPx':float(np.mean(np.abs(residual(parameters,frames)))),'perFrame':rows}


def identifiability(parameters,frames):
    r=residual(parameters,frames)
    jacobian=np.column_stack([(residual(parameters+np.eye(6)[j]*1e-6,frames)-
                               residual(parameters-np.eye(6)[j]*1e-6,frames))/2e-6 for j in range(6)])
    singular=np.linalg.svd(jacobian,compute_uv=False)
    return {'singularValuesScaledParameters':singular.tolist(),
            'rank':int(np.sum(singular>singular[0]*1e-7)),
            'condition':float(singular[0]/singular[-1]) if singular[-1]>1e-12 else None}


def initializations(frames):
    ref=next((f for f in frames if f.get('isReference')),frames[0])
    (x,y),(a,b),_=ref['ellipse']
    for z in [250.,400.,600.,900.,1200.]:
        # Ellipse size only initializes the unknown radius; no real plate size is supplied.
        camera_center=np.array([(x-ref['K'][0,2])/ref['K'][0,0]*z,
                                (y-ref['K'][1,2])/ref['K'][1,1]*z,z])
        center=ref['relativeR'].T@(camera_center-ref['relativeTmm'])
        radius=np.sqrt(a*b)/2*z/np.sqrt(ref['K'][0,0]*ref['K'][1,1])
        yield np.r_[center/100,radius/100,0.,0.]


def best_fit(frames):
    fits=[fit(frames,p) for p in initializations(frames)]
    return min(fits,key=lambda x:x[1]),fits


def synthetic_check():
    truth=np.array([.15,-.1,5.2,.8,.04,-.03])
    k=np.array([[530.,0,320],[0,530.,240],[0,0,1]])
    frames=[];theta=np.linspace(0,2*np.pi,96,endpoint=False)
    circle=np.array([np.cos(theta),np.sin(theta),np.ones(len(theta))])
    for i,t in enumerate([[-35,0,0],[0,20,3],[35,-15,-2],[10,-30,0]]):
        f={'id':str(i),'K':k,'relativeR':np.eye(3),'relativeTmm':np.array(t)}
        h,_=model_matrix(truth,f);p=h@circle;p=(p[:2]/p[2]).T
        f['contour']=p;f['ellipse']=cv2.fitEllipse(p.astype(np.float32).reshape(-1,1,2));frames.append(f)
    prediction,cost=fit(frames,truth+np.array([.1,.05,.4,.08,.02,-.02]))
    assert np.linalg.norm(prediction[:3]-truth[:3])*100<.01,(prediction,cost)
    assert abs(prediction[3]-truth[3])*200<.01
    static=[{**f,'relativeTmm':np.zeros(3)} for f in frames]
    assert identifiability(truth,static)['rank']<6
    return {'maxCenterErrorMm':float(np.linalg.norm(prediction[:3]-truth[:3])*100),
            'diameterErrorMm':float(abs(prediction[3]-truth[3])*200),
            'staticCameraScaleAmbiguityDetected':True}


def run(source, reference, output):
    output.mkdir(parents=True,exist_ok=False)
    cv2.setNumThreads(4)
    hashes={};frames=[]
    for folder in sorted(source.glob('frame-*')):
        mpath=folder/'metadata.json';ypath=folder/'camera-y.u8'
        for path in [mpath,ypath]:hashes[str(path)]=hashlib.sha256(path.read_bytes()).hexdigest()
        meta=json.loads(mpath.read_text(encoding='utf-8'))
        assert meta['trackingState']=='TRACKING'
        assert abs(int(meta['frameTimestampNs'])-int(meta['cameraTimestampNs']))/1e6<=50
        w,h=meta['cpuIntrinsics']['imageDimensions']
        image=np.frombuffer(ypath.read_bytes(),np.uint8).reshape(h,w)
        contour,ellipse=detect(image,180)
        frames.append({'id':folder.name,'image':image,'contour':contour,'ellipse':ellipse,'isReference':folder.name==reference,**poses.camera(meta)})
    ref=next(f for f in frames if f['id']==reference)
    for f in frames:
        f['relativeR']=f['R']@ref['R'].T
        f['relativeTmm']=(f['t']-f['relativeR']@ref['t'])*1000
    baseline=max(np.linalg.norm(a['C']-b['C'])*1000 for a in frames for b in frames)
    assert len(frames)>=3 and baseline>=5,'Three views and >=5mm camera translation required'
    (parameters,cost),starts=best_fit(frames)
    base=stats(parameters,frames)
    holdout=[]
    for excluded in frames:
        kept=[f for f in frames if f is not excluded]
        (p,_),_=best_fit(kept)
        holdout.append({'excluded':excluded['id'],'prediction':stats(p,[excluded]),
            'centerChangeMm':float(np.linalg.norm(p[:3]-parameters[:3])*100),
            'diameterChangeMm':float(abs(p[3]-parameters[3])*200)})
    sensitivity=[]
    for threshold in [160,170,190,200]:
        altered=[]
        try:
            for f in frames:
                contour,ellipse=detect(f['image'],threshold)
                altered.append({**f,'contour':contour,'ellipse':ellipse})
            (p,_),_=best_fit(altered)
            sensitivity.append({'threshold':threshold,'fit':stats(p,altered),
                'centerChangeMm':float(np.linalg.norm(p[:3]-parameters[:3])*100),
                'diameterChangeMm':float(abs(p[3]-parameters[3])*200)})
        except ValueError as error:sensitivity.append({'threshold':threshold,'failure':str(error)})
    result={'sourceSession':source.name,'reference':reference,'maxBaselineMm':float(baseline),
        'syntheticCheck':synthetic_check(),'identifiability':identifiability(parameters,frames),
        'fit':base,'multiStartFits':[stats(p,frames) for p,_ in starts],
        'leaveFrameOut':holdout,'thresholdSensitivity':sensitivity,
        'assumptions':['Single white approximately circular outer rim','Recorded camera poses/metric scale are accurate enough','Image outer boundary approximates rim plane'],
        'readHashes':hashes,'depthRead':False,'knownDimensionsUsed':False,'weightUsed':False,
        'rimGroundTruthValidated':False,'floorDepthEstimated':False,'appChanged':False,'apiCalls':0,
        'method':'OpenCV intensity contour prototype, not MobileSAM app integration'}
    (output/'result.json').write_text(json.dumps(result,ensure_ascii=False,indent=2),encoding='utf-8')
    tile=[]
    circle=np.array([np.cos(np.linspace(0,2*np.pi,180)),np.sin(np.linspace(0,2*np.pi,180)),np.ones(180)])
    for f in frames:
        im=cv2.cvtColor(f['image'],cv2.COLOR_GRAY2BGR)
        cv2.polylines(im,[f['contour'].astype(np.int32).reshape(-1,1,2)],True,(0,220,0),1)
        h,_=model_matrix(parameters,f);pred=h@circle;pred=(pred[:2]/pred[2]).T
        cv2.polylines(im,[pred.astype(np.int32).reshape(-1,1,2)],True,(0,0,255),1)
        cv2.putText(im,f['id'],(10,25),cv2.FONT_HERSHEY_SIMPLEX,.65,(0,255,255),1)
        tile.append(im)
    while len(tile)%2:tile.append(np.zeros_like(tile[0]))
    cv2.imwrite(str(output/'contour-fit.png'),np.vstack([np.hstack(tile[i:i+2]) for i in range(0,len(tile),2)]))
    print(json.dumps({'fit':base,'leaveFrameOut':holdout,'thresholdSensitivity':sensitivity},ensure_ascii=False,indent=2))


if __name__=='__main__':
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source',type=Path);parser.add_argument('reference');parser.add_argument('output',type=Path)
    args=parser.parse_args();run(args.source,args.reference,args.output)
