package com.example.foodify.ar

import kotlin.math.*

/** Metric rays from CPU images and AR camera poses. No scene depth or weight input. */
object ArMultiviewGeometry {
    data class Camera(val id:String,val pose:ArFusion.Pose,val width:Int,val height:Int,
                      val fx:Double,val fy:Double,val cx:Double,val cy:Double) {
        init {require(width>0&&height>0&&listOf(fx,fy,cx,cy).all {it.isFinite()}&&fx>0&&fy>0)}
        val center=pose.world(ArVolume.V(0.0,0.0,0.0))
        val axisX=pose.world(ArVolume.V(1.0,0.0,0.0))-center
        val axisY=pose.world(ArVolume.V(0.0,1.0,0.0))-center
        val axisZ=pose.world(ArVolume.V(0.0,0.0,1.0))-center
        fun ray(p:Pair<Double,Double>)=axisX*((p.first-cx)/fx)+axisY*((p.second-cy)/fy)+axisZ
        fun project(world:ArVolume.V):Pair<Double,Double>? {
            val p=pose.camera(world)
            if(!p.z.isFinite()||p.z !in 100.0..3000.0)return null
            return Pair(p.x/p.z*fx+cx,p.y/p.z*fy+cy)
        }
    }
    data class Observation(val camera:Camera,val xy:Pair<Double,Double>)
    data class Point(val world:ArVolume.V,val views:Int,val reprojectionPx:Double,
                     val heldoutPx:Double,val shiftMm:Double)
    private fun distance(a:Pair<Double,Double>,b:Pair<Double,Double>)=hypot(a.first-b.first,a.second-b.second)
    fun epipolar(a:Observation,b:Observation):Double {
        val baseline=b.camera.center-a.camera.center
        val da=a.camera.ray(a.xy);val db=b.camera.ray(b.xy)
        val cross=baseline.cross(da)
        val residual=db.dot(cross)
        val derivatives=doubleArrayOf(db.dot(baseline.cross(a.camera.axisX))/a.camera.fx,
            db.dot(baseline.cross(a.camera.axisY))/a.camera.fy,
            b.camera.axisX.dot(cross)/b.camera.fx,b.camera.axisY.dot(cross)/b.camera.fy)
        val den=sqrt(derivatives.sumOf {it*it})
        return if(den>1e-12)abs(residual)/den else Double.POSITIVE_INFINITY
    }
    fun hasParallax(observations:List<Observation>):Boolean {
        for(i in observations.indices)for(j in i+1 until observations.size) {
            val a=observations[i];val b=observations[j]
            if((a.camera.center-b.camera.center).length()<5.0)continue
            val da=a.camera.ray(a.xy);val db=b.camera.ray(b.xy)
            val angle=acos((da.dot(db)/(da.length()*db.length())).coerceIn(-1.0,1.0))
            if(angle>=Math.toRadians(1.0))return true
        }
        return false
    }
    /** Least-squares intersection of calibrated world rays, in mm. */
    fun triangulate(observations:List<Observation>):ArVolume.V? {
        if(observations.size<2||!hasParallax(observations))return null
        val a=Array(3) {DoubleArray(4)}
        for(o in observations) {
            val ray=o.camera.ray(o.xy);val unit=ray*(1.0/ray.length())
            val d=doubleArrayOf(unit.x,unit.y,unit.z)
            val c=doubleArrayOf(o.camera.center.x,o.camera.center.y,o.camera.center.z)
            for(i in 0..2)for(j in 0..2) {
                val v=(if(i==j)1.0 else 0.0)-d[i]*d[j]
                a[i][j]+=v;a[i][3]+=v*c[j]
            }
        }
        for(i in 0..2) {
            val pivot=(i..2).maxBy {abs(a[it][i])}
            if(abs(a[pivot][i])<1e-9)return null
            val old=a[i];a[i]=a[pivot];a[pivot]=old
            val v=a[i][i];for(j in i..3)a[i][j]/=v
            for(k in 0..2)if(k!=i) {val factor=a[k][i];for(j in i..3)a[k][j]-=factor*a[i][j]}
        }
        val p=ArVolume.V(a[0][3],a[1][3],a[2][3])
        return p.takeIf {listOf(it.x,it.y,it.z).all(Double::isFinite)}
    }
    fun stable(observations:List<Observation>):Point? {
        if(observations.size<3||observations.map {it.camera.id}.distinct().size!=observations.size)return null
        val world=triangulate(observations) ?: return null
        var error=0.0;var heldout=0.0;var shift=0.0
        for((i,o) in observations.withIndex()) {
            val projected=o.camera.project(world) ?: return null
            error=max(error,distance(projected,o.xy))
            if(error>2.0)return null
            val remaining=observations.filterIndexed {j,_->i!=j}
            val check=triangulate(remaining) ?: return null
            val uv=o.camera.project(check) ?: return null
            heldout=max(heldout,distance(uv,o.xy));shift=max(shift,(world-check).length())
            if(heldout>3.0||shift>10.0)return null
        }
        return Point(world,observations.size,error,heldout,shift)
    }
}
