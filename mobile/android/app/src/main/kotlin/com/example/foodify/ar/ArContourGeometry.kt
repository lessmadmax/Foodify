package com.example.foodify.ar

import kotlin.math.*

/** A circular-rim hypothesis from image outlines and poses, never an inner-floor estimate. Units mm. */
object ArContourGeometry {
    data class View(val camera:ArMultiviewGeometry.Camera,val points:List<Pair<Double,Double>>,
                    val center:Pair<Double,Double>,val radiusPixels:Double)
    data class Result(val reference:ArMultiviewGeometry.Camera,val center:ArVolume.V,val normal:ArVolume.V,
                      val radiusMm:Double,val views:Int,val meanErrorPx:Double,val maxHeldoutP95Px:Double,
                      val maxCenterChangeMm:Double,val maxDiameterChangeMm:Double,val maxNormalChangeDegrees:Double) {
        // Analytic model plane: rmse/inliers are not measured 3D-point statistics and must not be published.
        val plane get()=ArVolume.Plane(normal,-normal.dot(center),0.0,1.0)
        fun boundary():List<Pair<Double,Double>> {
            val u=ArVolume.V(1.0,0.0,-normal.x/normal.z).let {it*(1/it.length())};val v=normal.cross(u)
            return List(24) {i->val a=2*PI*i/24;val p=center+u*(radiusMm*cos(a))+v*(radiusMm*sin(a))
                Pair((p.x/p.z*reference.fx+reference.cx)/reference.width,(p.y/p.z*reference.fy+reference.cy)/reference.height)}
        }
        fun evidence():Map<String,Any> = mapOf("version" to "circle_contour_pose_v1","frames" to views,
            "meanErrorPx" to meanErrorPx,"maxHeldoutP95Px" to maxHeldoutP95Px,
            "maxCenterChangeMm" to maxCenterChangeMm,"maxDiameterChangeMm" to maxDiameterChangeMm,
            "maxNormalChangeDegrees" to maxNormalChangeDegrees,"circularRimAssumed" to true,
            "floorDepthInferred" to false,"volumeValidated" to false)
    }
    private data class Fit(val p:DoubleArray,val cost:Double)
    private fun normal(p:DoubleArray)=ArVolume.V(p[4],p[5],-1.0).let {it*(1/it.length())}
    private fun center(p:DoubleArray)=ArVolume.V(p[0]*100,p[1]*100,p[2]*100)
    private fun percentile(values:DoubleArray,f:Double):Double {val s=values.sorted();return s[((s.size-1)*f).roundToInt()]}
    internal fun residual(p:DoubleArray,views:List<View>,reference:ArMultiviewGeometry.Camera):DoubleArray {
        val c=center(p);val n=normal(p);val u=ArVolume.V(1.0,0.0,p[4]).let {it*(1/it.length())};val v=n.cross(u);val radius=p[3]*100
        val rows=DoubleArray(views.sumOf {it.points.size});var index=0
        for(view in views) {
            fun camera(point:ArVolume.V)=view.camera.pose.camera(reference.pose.world(point))
            val origin=camera(c);val a=camera(c+u*radius)-origin;val b=camera(c+v*radius)-origin
            fun pixel(q:ArVolume.V)=ArVolume.V(view.camera.fx*q.x+view.camera.cx*q.z,view.camera.fy*q.y+view.camera.cy*q.z,q.z)
            val h0=pixel(a);val h1=pixel(b);val h2=pixel(origin)
            // Rows of adjugate(H); its common determinant cancels from Sampson distance.
            val l0=h1.cross(h2);val l1=h2.cross(h0);val l2=h0.cross(h1)
            for((x,y) in view.points) {
                val pixel=ArVolume.V(x,y,1.0);val aa=l0.dot(pixel);val bb=l1.dot(pixel);val cc=l2.dot(pixel)
                val gx=2*(aa*l0.x+bb*l1.x-cc*l2.x);val gy=2*(aa*l0.y+bb*l1.y-cc*l2.y)
                rows[index++]=(aa*aa+bb*bb-cc*cc)/max(hypot(gx,gy),1e-20)
            }
        }
        return rows
    }
    private fun objective(r:DoubleArray)=r.sumOf {val a=abs(it);if(a<=3).5*it*it else 3*(a-1.5)}/r.size
    private fun solve(matrix:Array<DoubleArray>,rhs:DoubleArray):DoubleArray? {
        val a=Array(rhs.size) {i->matrix[i].copyOf(rhs.size+1).also {it[rhs.size]=rhs[i]}}
        for(i in rhs.indices) {
            val pivot=(i until rhs.size).maxBy {abs(a[it][i])};if(abs(a[pivot][i])<1e-16)return null
            val old=a[i];a[i]=a[pivot];a[pivot]=old;val value=a[i][i]
            for(j in i..rhs.size)a[i][j]/=value
            for(k in rhs.indices)if(k!=i) {val factor=a[k][i];for(j in i..rhs.size)a[k][j]-=factor*a[i][j]}
        }
        return DoubleArray(rhs.size) {a[it][rhs.size]}
    }
    private fun fit(views:List<View>,reference:ArMultiviewGeometry.Camera,initial:DoubleArray):Fit {
        var p=initial.copyOf();var damping=.01
        val lower=doubleArrayOf(-10.0,-10.0,1.0,.15,-.7,-.7);val upper=doubleArrayOf(10.0,10.0,15.0,2.5,.7,.7)
        repeat(90) {
            val r=residual(p,views,reference)
            val columns=Array(6) {j->val q=p.copyOf();q[j]+=1e-5;val next=residual(q,views,reference);DoubleArray(r.size) {(next[it]-r[it])/1e-5}}
            val matrix=Array(6) {DoubleArray(6)};val rhs=DoubleArray(6)
            for(k in r.indices) {
                val weight=min(1.0,3/max(abs(r[k]),1e-12))
                for(i in 0..5) {rhs[i]-=columns[i][k]*weight*r[k]
                    for(j in 0..5)matrix[i][j]+=columns[i][k]*weight*columns[j][k]}
            }
            for(i in 0..5)matrix[i][i]+=damping*max(matrix[i][i],1e-6)
            val step=solve(matrix,rhs) ?: return Fit(p,objective(r))
            val next=DoubleArray(6) {(p[it]+step[it]).coerceIn(lower[it],upper[it])}
            if(objective(residual(next,views,reference))<objective(r)) {
                val change=sqrt(p.indices.sumOf {(p[it]-next[it]).pow(2)});p=next;damping=max(damping/3,1e-10)
                if(change<1e-8)return Fit(p,objective(residual(p,views,reference)))
            }else {damping=min(damping*10,1e12);if(damping>=1e12)return Fit(p,objective(r))}
        }
        return Fit(p,objective(residual(p,views,reference)))
    }
    private fun starts(views:List<View>,reference:ArMultiviewGeometry.Camera):List<DoubleArray> {
        val view=views.firstOrNull {it.camera.id==reference.id} ?: views.first()
        return listOf(250.0,500.0,900.0).map {z->
            val q=ArVolume.V((view.center.first-view.camera.cx)/view.camera.fx*z,(view.center.second-view.camera.cy)/view.camera.fy*z,z)
            val p=reference.pose.camera(view.camera.pose.world(q))
            doubleArrayOf(p.x/100,p.y/100,p.z/100,view.radiusPixels*z/sqrt(view.camera.fx*view.camera.fy)/100,0.0,0.0)
        }
    }
    /** Associate edge layers across views before applying every existing 3D stability gate. */
    fun reconstructCandidates(candidates:List<List<View>>,reference:ArMultiviewGeometry.Camera):Pair<Result,List<View>> {
        require(candidates.size in 5..10&&candidates.all {it.isNotEmpty()}) {"[CONTOUR_VIEWS] 실제 경계가 관측된 사진 5장 이상이 필요합니다."}
        val accepted=mutableListOf<Pair<Result,List<View>>>();val seen=mutableSetOf<List<Int>>();val failures=mutableListOf<String>()
        val nextSelection=mutableMapOf<List<View>,List<View>>()
        for(rank in 0..2) {
            var selected=candidates.map {it[min(rank,it.lastIndex)]}
            if(candidates.any {it.size>1}) {
                for(iteration in 0 until 4) {
                    val next=nextSelection.getOrPut(selected) {
                        val hypothesis=starts(selected,reference).map {fit(selected,reference,it)}.minBy {it.cost}
                        candidates.map {options->options.minBy {v->
                            val r=residual(hypothesis.p,listOf(v),reference).map(::abs)
                            r.average()+percentile(r.toDoubleArray(),.95)}}
                    }
                    if(next==selected)break
                    selected=next
                }
            }
            val signature=selected.mapIndexed {i,v->candidates[i].indexOf(v)}
            if(!seen.add(signature))continue
            try {accepted.add(reconstruct(selected,reference) to selected)}catch(e:IllegalArgumentException) {failures.add(e.message.orEmpty())}
        }
        require(accepted.isNotEmpty()) {"[CONTOUR_ASSOCIATION] 사진 간 동일 경계 조합이 기준면 검사를 통과하지 못했습니다. ${failures.joinToString(" / ")}"}
        // Prefer the outermost *fully validated* layer; no predicted outline replaces image observations.
        val outer=accepted.maxBy {it.first.radiusMm}
        require(accepted.all {(r,_)->
            val delta=r.center-outer.first.center
            val sideways=(delta-outer.first.normal*delta.dot(outer.first.normal)).length()
            val angle=Math.toDegrees(acos(r.normal.dot(outer.first.normal).coerceIn(-1.0,1.0)))
            sideways<=5&&angle.isFinite()&&angle<=2
        }) {"[CONTOUR_AMBIGUOUS] 서로 다른 중심 또는 평면의 경계 조합이 함께 맞아 대상 테두리를 확정하지 못했습니다."}
        return outer
    }
    fun reconstruct(views:List<View>,reference:ArMultiviewGeometry.Camera):Result {
        require(views.size in 5..10&&views.map {it.camera.id}.distinct().size==views.size) {"[CONTOUR_VIEWS] 안정성 검사를 위해 서로 다른 사진 5장 이상이 필요합니다. 확보=${views.size}장."}
        require(views.all {v->v.points.size in 32..200&&v.radiusPixels>0&&v.points.all {it.first.isFinite()&&it.second.isFinite()}}) {"[CONTOUR_INPUT] 유효한 테두리 좌표가 부족합니다."}
        val baseline=views.maxOf {a->views.maxOf {b->(a.camera.center-b.camera.center).length()}}
        require(baseline>=5) {"[CONTOUR_BASELINE] 카메라 이동 폭이 5mm 미만이어서 실제 크기를 분리할 수 없습니다."}
        val fits=starts(views,reference).map {fit(views,reference,it)}
        val best=fits.minBy {it.cost};val p=best.p;val c=center(p);val n=normal(p);val diameter=p[3]*200
        require(c.z in 100.0..1000.0&&diameter in 30.0..500.0&&-n.z>=cos(Math.toRadians(10.0))) {"[CONTOUR_SHAPE] 원형 테두리의 거리·지름·기울기를 안정적으로 구하지 못했습니다."}
        require(fits.all {(center(it.p)-c).length()<=3&&abs(it.p[3]-p[3])*200<=2}) {"[CONTOUR_SCALE] 시작 거리마다 결과가 달라 실제 축척을 확정할 수 없습니다."}
        val errors=residual(p,views,reference).map(::abs).toDoubleArray();val mean=errors.average()
        val viewErrors=views.map {it.camera.id to percentile(residual(p,listOf(it),reference).map(::abs).toDoubleArray(),.95)}
        val worst=viewErrors.maxBy {it.second}
        require(mean<=1.5&&worst.second<=4) {"[CONTOUR_REPROJECTION] 사진 간 테두리가 같은 원형 평면에 맞지 않습니다. 평균 오차=${"%.2f".format(java.util.Locale.ROOT,mean)}px(허용 1.50), 최대 사진 P95=${"%.2f".format(java.util.Locale.ROOT,worst.second)}px(허용 4.00), 해당 사진=${worst.first}."}
        var maxCenter=0.0;var maxDiameter=0.0;var maxNormal=0.0;var maxHeldout=0.0
        for(excluded in views) {
            val kept=views.filter {it!==excluded}
            val check=(listOf(p)+starts(kept,reference)).map {fit(kept,reference,it)}.minBy {it.cost}.p
            maxCenter=max(maxCenter,(center(check)-c).length());maxDiameter=max(maxDiameter,abs(check[3]-p[3])*200)
            maxNormal=max(maxNormal,Math.toDegrees(acos(normal(check).dot(n).coerceIn(-1.0,1.0))))
            maxHeldout=max(maxHeldout,percentile(residual(check,listOf(excluded),reference).map(::abs).toDoubleArray(),.95))
        }
        require(maxCenter<=5&&maxDiameter<=max(2.0,diameter*.02)&&maxNormal<=2&&maxHeldout<=3) {
            "[CONTOUR_UNSTABLE] 사진 한 장을 빼면 기준면이 흔들립니다. 위치 변화=${"%.2f".format(java.util.Locale.ROOT,maxCenter)}mm(허용 5), 지름 변화=${"%.2f".format(java.util.Locale.ROOT,maxDiameter)}mm, 제외 사진 오차=${"%.2f".format(java.util.Locale.ROOT,maxHeldout)}px(허용 3)."
        }
        return Result(reference,c,n,p[3]*100,views.size,mean,maxHeldout,maxCenter,maxDiameter,maxNormal)
    }
}
