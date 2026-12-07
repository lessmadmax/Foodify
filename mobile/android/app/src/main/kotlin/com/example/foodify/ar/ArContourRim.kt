package com.example.foodify.ar

import org.opencv.android.OpenCVLoader
import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import org.json.JSONObject
import java.io.File
import kotlin.math.*

/** MobileSAM reference anchor + intensity-independent edges in every view. Circular vessels only. */
object ArContourRim {
    data class Result(val geometry:ArContourGeometry.Result,val frameIds:List<String>,val rejectedFrames:List<String>,val elapsedMs:Long) {
        fun evidence():Map<String,Any> = geometry.evidence()+mapOf("frameIds" to frameIds,"rejectedFrames" to rejectedFrames,"elapsedMs" to elapsedMs)
    }
    private data class Outline(val points:List<Pair<Double,Double>>,val center:Pair<Double,Double>,val radius:Double,val area:Double)
    private fun outlines(image:Mat):List<Outline> {
        val blurred=Mat();val edges=Mat();val closed=Mat();val hierarchy=Mat()
        val kernel=Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE,Size(3.0,3.0));val contours=mutableListOf<MatOfPoint>()
        try {
            Imgproc.GaussianBlur(image,blurred,Size(3.0,3.0),0.0)
            Imgproc.Canny(blurred,edges,40.0,100.0)
            Imgproc.morphologyEx(edges,closed,Imgproc.MORPH_CLOSE,kernel)
            Imgproc.findContours(closed,contours,hierarchy,Imgproc.RETR_LIST,Imgproc.CHAIN_APPROX_NONE)
            return contours.mapNotNull {contour->
                val points=contour.toArray();val area=Imgproc.contourArea(contour)
                if(points.size<40||area !in image.cols()*image.rows()*.005..image.cols()*image.rows()*.5)return@mapNotNull null
                val floatPoints=MatOfPoint2f(*points)
                val ellipse=try {Imgproc.fitEllipse(floatPoints)}finally {floatPoints.release()}
                val a=ellipse.size.width/2;val b=ellipse.size.height/2
                if(min(a,b)/max(a,b)<.7||min(a,b)<8)return@mapNotNull null
                val center=ellipse.center
                // Reject clipped objects, elongated clutter and contours inconsistent with an ellipse.
                if(center.x-max(a,b)<2||center.y-max(a,b)<2||center.x+max(a,b)>=image.cols()-2||center.y+max(a,b)>=image.rows()-2)return@mapNotNull null
                val angle=Math.toRadians(ellipse.angle);val cos=cos(angle);val sin=sin(angle)
                val error=points.map {p->val x=p.x-center.x;val y=p.y-center.y
                    abs(sqrt(((x*cos+y*sin)/a).pow(2)+((-x*sin+y*cos)/b).pow(2))-1)*min(a,b)}.sorted()
                if(error[((error.size-1)*.95).roundToInt()]>2||area/(PI*a*b) !in .85..1.1)return@mapNotNull null
                Outline(List(72) {i->points[i*points.size/72].let {it.x to it.y}},center.x to center.y,sqrt(a*b),area)
            }
        }finally {contours.forEach {it.release()};blurred.release();edges.release();closed.release();hierarchy.release();kernel.release()}
    }
    fun reconstruct(reference:File,folders:List<File>,referenceRim:List<Pair<Double,Double>>):Result {
        val started=System.nanoTime()
        require(folders.size in 5..10&&referenceRim.size>=8) {"[CONTOUR_VIEWS] 원형 테두리와 사진 5장 이상이 필요합니다."}
        val loaded=try {OpenCVLoader.initLocal()}catch(e:LinkageError) {false}
        require(loaded) {"[CONTOUR_LIBRARY] 윤곽 복원 모듈을 불러오지 못했습니다."}
        val ref=ArMultiview.readCamera(reference)
        val refCenter=Pair(referenceRim.map {it.first}.average()*ref.width,referenceRim.map {it.second}.average()*ref.height)
        val area=abs(referenceRim.indices.sumOf {i->val a=referenceRim[i];val b=referenceRim[(i+1)%referenceRim.size];a.first*b.second-b.first*a.second})/2
        val refRadius=sqrt(area*ref.width*ref.height/PI)
        val views=mutableListOf<ArContourGeometry.View>();val rejected=mutableListOf<String>();val timestamps=mutableSetOf<Long>()
        for(folder in folders) {
            try {
                val c=ArMultiview.readCamera(folder)
                val time=JSONObject(File(folder,"metadata.json").readText()).getString("cameraTimestampNs").toLong()
                require(timestamps.add(time)) {"사진 시각 중복"}
                val pixels=File(folder,"camera-y.u8").readBytes();require(pixels.size==c.width*c.height)
                val image=Mat(c.height,c.width,CvType.CV_8UC1)
                val candidates=try {image.put(0,0,pixels);outlines(image)}finally {image.release()}
                val projections=(100..1000 step 25).mapNotNull {depth->
                    val z=depth.toDouble();val q=ArVolume.V((refCenter.first-ref.cx)/ref.fx*z,(refCenter.second-ref.cy)/ref.fy*z,z)
                    val world=ref.pose.world(q);val target=c.pose.camera(world)
                    c.project(world)?.let {Pair(it,refRadius*z/sqrt(ref.fx*ref.fy)*sqrt(c.fx*c.fy)/target.z)}
                }
                val eligible=candidates.filter {candidate->projections.any {(center,radius)->
                    hypot(candidate.center.first-center.first,candidate.center.second-center.second)<=max(12.0,radius*.3)&&candidate.radius/radius in .8..1.2}}
                require(eligible.isNotEmpty()) {"선명한 원형 테두리 없음"}
                // Inner/outer edges of one rim are clustered; unrelated vessels are not silently selected.
                val largest=eligible.maxBy {it.area}
                require(eligible.all {hypot(it.center.first-largest.center.first,it.center.second-largest.center.second)<max(5.0,largest.radius*.08)}) {"서로 다른 그릇 후보가 겹침"}
                views.add(ArContourGeometry.View(c,largest.points,largest.center,largest.radius))
            }catch(e:Exception) {rejected.add("${folder.name}: ${e.message}")}
        }
        require(views.any {it.camera.id==ref.id}) {"[CONTOUR_REFERENCE] 기준 사진에서 원형 테두리를 확인하지 못했습니다. ${rejected.joinToString()}"}
        require(views.size>=5) {"[CONTOUR_VIEWS] 테두리가 선명한 사진=${views.size}장(필요 5장). ${rejected.joinToString()}"}
        val result=ArContourGeometry.reconstruct(views,ref)
        return Result(result,views.map {it.camera.id},rejected,(System.nanoTime()-started)/1_000_000)
    }
}
