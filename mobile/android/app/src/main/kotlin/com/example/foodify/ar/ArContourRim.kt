package com.example.foodify.ar

import org.opencv.android.OpenCVLoader
import org.opencv.core.*
import org.opencv.imgproc.Imgproc
import org.json.JSONObject
import java.io.File
import kotlin.math.*

/** MobileSAM reference anchor + intensity-independent edges in every view. Circular vessels only. */
object ArContourRim {
    data class Result(val geometry:ArContourGeometry.Result,val frameIds:List<String>,val rejectedFrames:List<String>,val elapsedMs:Long,
                      val edgeMethod:String="closed_canny_contour_v1",val edgeEvidence:List<Map<String,Any>> = emptyList()) {
        fun evidence():Map<String,Any> = geometry.evidence()+mapOf("frameIds" to frameIds,"rejectedFrames" to rejectedFrames,"elapsedMs" to elapsedMs,
            "edgeMethod" to edgeMethod,"edgeEvidence" to edgeEvidence)
    }
    internal data class Outline(val points:List<Pair<Double,Double>>,val center:Pair<Double,Double>,val radius:Double,val area:Double,
                               val evidence:Map<String,Any> = emptyMap())
    private data class OuterEdges(val seeds:List<ArRimEdges.Ellipse>,val edges:List<ArRimEdges.Edge>,val width:Int,val height:Int)
    private data class FitKey(val reference:String,val outer:Boolean,val candidates:List<List<ArContourGeometry.View>>)
    internal class Cache {
        private val cameras=mutableMapOf<File,ArMultiviewGeometry.Camera>()
        private val closed=mutableMapOf<File,List<Outline>>()
        private val outer=mutableMapOf<File,OuterEdges>()
        private var cachedEdgeCount=0
        private val refined=mutableMapOf<Triple<File,ArRimEdges.Ellipse,Double>,Outline?>()
        private val fits=mutableMapOf<FitKey,kotlin.Result<Pair<ArContourGeometry.Result,List<ArContourGeometry.View>>>>()

        fun camera(frame:File)=cameras.getOrPut(frame) {ArMultiview.readCamera(frame)}
        fun closed(frame:File)=closed.getOrPut(frame) {image(frame,camera(frame),::outlines)}
        fun outside(frame:File,priors:List<Pair<Pair<Double,Double>,Double>>):List<Outline> {
            val data=outer[frame] ?: image(frame,camera(frame),::outerEdges).also {
                // Keep the cache bounded even in photos with dense background detail.
                if(it.edges.size<=120_000-cachedEdgeCount) {
                    outer[frame]=it
                    cachedEdgeCount+=it.edges.size
                }
            }
            return outerOutlines(data,priors) {seed,minimum->
                val key=Triple(frame,seed,minimum)
                if(key !in refined)refined[key]=refine(data,seed,minimum)
                refined[key]
            }
        }
        fun fit(reference:ArMultiviewGeometry.Camera,outer:Boolean,candidates:List<List<ArContourGeometry.View>>) =
            fits.getOrPut(FitKey(reference.id,outer,candidates)) {
                runCatching {
                    if(outer)ArContourGeometry.reconstructCandidates(candidates,reference)
                    else candidates.map {it.single()}.let {views->ArContourGeometry.reconstruct(views,reference) to views}
                }
            }.getOrThrow()
    }
    private fun <T> image(frame:File,c:ArMultiviewGeometry.Camera,read:(Mat)->T):T {
        val pixels=File(frame,"camera-y.u8").readBytes()
        require(pixels.size==c.width*c.height)
        val image=Mat(c.height,c.width,CvType.CV_8UC1)
        try {image.put(0,0,pixels);return read(image)}finally {image.release()}
    }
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
    /** Broken outer edges are grouped by angle, rather than closing through a painted leaf. */
    private fun outerEdges(image:Mat):OuterEdges {
        val blurred=Mat();val strong=Mat();val weak=Mat();val closed=Mat();val hierarchy=Mat();val gx=Mat();val gy=Mat()
        val kernel=Imgproc.getStructuringElement(Imgproc.MORPH_ELLIPSE,Size(3.0,3.0));val contours=mutableListOf<MatOfPoint>()
        try {
            Imgproc.GaussianBlur(image,blurred,Size(3.0,3.0),0.0)
            Imgproc.Canny(blurred,strong,40.0,100.0);Imgproc.Canny(blurred,weak,10.0,30.0)
            Imgproc.Sobel(blurred,gx,CvType.CV_32F,1,0);Imgproc.Sobel(blurred,gy,CvType.CV_32F,0,1)
            Imgproc.morphologyEx(strong,closed,Imgproc.MORPH_CLOSE,kernel)
            Imgproc.findContours(closed,contours,hierarchy,Imgproc.RETR_LIST,Imgproc.CHAIN_APPROX_NONE)
            val seeds=contours.mapNotNull {contour->
                val area=Imgproc.contourArea(contour);if(contour.rows()<40||area !in image.cols()*image.rows()*.005..image.cols()*image.rows()*.5)return@mapNotNull null
                val p=MatOfPoint2f(*contour.toArray());val e=try {Imgproc.fitEllipse(p)}finally {p.release()}
                val q=ArRimEdges.Ellipse(e.center.x,e.center.y,e.size.width/2,e.size.height/2,Math.toRadians(e.angle))
                if(min(q.a,q.b)/max(q.a,q.b)<.7||min(q.a,q.b)<8)return@mapNotNull null
                if(q.x-max(q.a,q.b)<2||q.y-max(q.a,q.b)<2||q.x+max(q.a,q.b)>=image.cols()-2||q.y+max(q.a,q.b)>=image.rows()-2)return@mapNotNull null
                q
            }.sortedByDescending {it.radius}
            val width=image.cols();val height=image.rows();val mask=ByteArray(width*height);val dx=FloatArray(mask.size);val dy=FloatArray(mask.size)
            weak.get(0,0,mask);gx.get(0,0,dx);gy.get(0,0,dy)
            val edges=mask.indices.filter {(mask[it].toInt() and 255)!=0}.map {ArRimEdges.Edge((it%width).toDouble(),(it/width).toDouble(),dx[it].toDouble(),dy[it].toDouble())}
            return OuterEdges(seeds,edges,width,height)
        }finally {contours.forEach {it.release()};listOf(blurred,strong,weak,closed,hierarchy,gx,gy,kernel).forEach {it.release()}}
    }
    private fun outerOutlines(data:OuterEdges,priors:List<Pair<Pair<Double,Double>,Double>>,
                              refine:(ArRimEdges.Ellipse,Double)->Outline?):List<Outline> {
        val seeds=data.seeds.asSequence().filter {q->priors.any {(center,radius)->
            hypot(q.x-center.first,q.y-center.second)<=max(12.0,radius*.3)&&q.radius/radius in .8..1.2
        }}.take(3).toList()
        if(seeds.isEmpty())return emptyList()
        val minimum=seeds.first().radius*.98
        return seeds.mapNotNull {seed->refine(seed,minimum)}
    }
    private fun refine(data:OuterEdges,seed:ArRimEdges.Ellipse,minimum:Double):Outline? {
        val r=ArRimEdges.refine(data.edges,seed,minimum) ?: return null
        val q=r.ellipse
        if(q.x-max(q.a,q.b)<2||q.y-max(q.a,q.b)<2||q.x+max(q.a,q.b)>=data.width-2||q.y+max(q.a,q.b)>=data.height-2)return null
        return Outline(r.observed.map {it.x to it.y},q.x to q.y,q.radius,PI*q.a*q.b,r.evidence())
    }
    /** Initial central-vessel hint only; SAM and full 3D checks still decide validity. */
    internal fun reviewOuterEdges(frame:File,rim:List<Pair<Double,Double>>):Map<String,Any> {
        require(OpenCVLoader.initLocal())
        val cache=Cache();val c=cache.camera(frame)
        val center=rim.map {it.first}.average()*c.width to rim.map {it.second}.average()*c.height
        val area=abs(rim.indices.sumOf {i->val a=rim[i];val b=rim[(i+1)%rim.size];a.first*b.second-b.first*a.second})/2
        val radius=sqrt(area*c.width*c.height/PI)
        val updated=cache.outside(frame,listOf(center to radius))
        return mapOf("closedCandidates" to cache.closed(frame).size,"outerCandidates" to updated.size,
            "candidates" to updated.map {it.evidence+mapOf("center" to listOf(it.center.first,it.center.second),"radiusPx" to it.radius,
                "observedPixels" to it.points.map {p->listOf(p.first,p.second)})})
    }
    fun anchor(frame:File):List<Pair<Double,Double>>? = anchor(frame,Cache())
    internal fun anchor(frame:File,cache:Cache):List<Pair<Double,Double>>? {
        if(!OpenCVLoader.initLocal())return null
        val c=cache.camera(frame)
        val candidates=cache.closed(frame)
        val central=candidates.filter {hypot((it.center.first-c.width/2.0)/c.width,(it.center.second-c.height/2.0)/c.height)<.2}
        val best=central.maxByOrNull {it.area} ?: return null
        if(central.any {hypot(it.center.first-best.center.first,it.center.second-best.center.second)>max(5.0,best.radius*.08)})return null
        return List(24) {i->best.points[i*best.points.size/24].let {it.first/c.width to it.second/c.height}}
    }
    fun reconstruct(reference:File,folders:List<File>,referenceRim:List<Pair<Double,Double>>):Result =
        reconstruct(reference,folders,referenceRim,Cache())

    private fun reconstruct(reference:File,folders:List<File>,referenceRim:List<Pair<Double,Double>>,cache:Cache):Result {
        return try {reconstructPath(reference,folders,referenceRim,false,cache)}catch(original:Exception) {
            try {reconstructPath(reference,folders,referenceRim,true,cache)}catch(failure:Exception) {
                throw IllegalArgumentException("[CONTOUR_PATHS] 기존 경계: ${original.message}\n바깥 띠 경계: ${failure.message}",failure)
            }
        }
    }
    internal fun reconstructFood(reference:File,folders:List<File>,referenceRim:List<Pair<Double,Double>>,
                                 food:List<List<Pair<Double,Double>>>,cache:Cache):Result {
        return try {reconstruct(reference,folders,referenceRim,cache)}catch(original:IllegalArgumentException) {
            val edge=anchor(reference,cache) ?: throw original
            // The independent contour must still enclose the measured food and pass every multiview gate.
            val region=listOf(edge)
            if(food.isEmpty()||food.any {polygon->polygon.any {(u,v)->!ArVolume.mask(u,v,region)}})throw original
            try {reconstruct(reference,folders,edge,cache)}catch(failure:IllegalArgumentException) {
                throw IllegalArgumentException("[CONTOUR_FOOD_ANCHOR] 음식 영역을 감싼 윤곽으로 다시 확인했습니다.\n${failure.message}",failure)
            }
        }
    }
    private fun reconstructPath(reference:File,folders:List<File>,referenceRim:List<Pair<Double,Double>>,outer:Boolean,cache:Cache):Result {
        val started=System.nanoTime()
        require(folders.size in 5..10&&referenceRim.size>=8) {"[CONTOUR_VIEWS] 원형 테두리와 사진 5장 이상이 필요합니다."}
        val loaded=try {OpenCVLoader.initLocal()}catch(e:LinkageError) {false}
        require(loaded) {"[CONTOUR_LIBRARY] 윤곽 복원 모듈을 불러오지 못했습니다."}
        val ref=cache.camera(reference)
        val refCenter=Pair(referenceRim.map {it.first}.average()*ref.width,referenceRim.map {it.second}.average()*ref.height)
        val area=abs(referenceRim.indices.sumOf {i->val a=referenceRim[i];val b=referenceRim[(i+1)%referenceRim.size];a.first*b.second-b.first*a.second})/2
        val refRadius=sqrt(area*ref.width*ref.height/PI)
        val views=mutableListOf<ArContourGeometry.View>();val rejected=mutableListOf<String>();val timestamps=mutableSetOf<Long>()
        val alternatives=mutableListOf<List<ArContourGeometry.View>>()
        val observations=mutableMapOf<ArContourGeometry.View,Map<String,Any>>()
        for(folder in folders) {
            try {
                val c=cache.camera(folder)
                val time=JSONObject(File(folder,"metadata.json").readText()).getString("cameraTimestampNs").toLong()
                require(timestamps.add(time)) {"사진 시각 중복"}
                val projections=(100..1000 step 25).mapNotNull {depth->
                    val z=depth.toDouble();val q=ArVolume.V((refCenter.first-ref.cx)/ref.fx*z,(refCenter.second-ref.cy)/ref.fy*z,z)
                    val world=ref.pose.world(q);val target=c.pose.camera(world)
                    c.project(world)?.let {Pair(it,refRadius*z/sqrt(ref.fx*ref.fy)*sqrt(c.fx*c.fy)/target.z)}
                }
                val candidates=if(outer)cache.outside(folder,projections)else cache.closed(folder)
                val eligible=candidates.filter {candidate->projections.any {(center,radius)->
                    hypot(candidate.center.first-center.first,candidate.center.second-center.second)<=max(12.0,radius*.3)&&candidate.radius/radius in .8..1.2}}
                require(eligible.isNotEmpty()) {if(outer)"[OUTER_EDGE_SUPPORT] 바깥 띠의 경계 방향·36구간 중 32구간·구간 제외 검사를 통과한 선 부족"else "선명한 원형 테두리 없음"}
                // Inner/outer edges of one rim are clustered; unrelated vessels are not silently selected.
                val largest=eligible.maxBy {it.area}
                // The legacy path rejects ambiguity in one view. Outer-edge alternatives are resolved
                // jointly, with a separate cross-view distinct-object guard in reconstructCandidates.
                if(!outer)require(eligible.all {hypot(it.center.first-largest.center.first,it.center.second-largest.center.second)<max(5.0,largest.radius*.08)}) {"서로 다른 그릇 후보가 겹침"}
                if(outer) {
                    val options=eligible.sortedByDescending {it.area}.map {o->
                        val view=ArContourGeometry.View(c,o.points,o.center,o.radius)
                        observations[view]=o.evidence+mapOf("frame" to folder.name);view}
                    alternatives.add(options)
                }
                views.add(ArContourGeometry.View(c,largest.points,largest.center,largest.radius))
            }catch(e:Exception) {rejected.add("${folder.name}: ${e.message}")}
        }
        require(views.any {it.camera.id==ref.id}) {"[CONTOUR_REFERENCE] 기준 사진에서 원형 테두리를 확인하지 못했습니다. ${rejected.joinToString()}"}
        require(views.size>=5) {"[CONTOUR_VIEWS] 테두리가 선명한 사진=${views.size}장(필요 5장). ${rejected.joinToString()}"}
        val (result,selectedViews)=try {
            cache.fit(ref,outer,if(outer)alternatives else views.map {listOf(it)})
        }catch(e:IllegalArgumentException) {
            if(!outer)throw e
            throw IllegalArgumentException("${e.message}\n바깥 경계 2D 검출 ${views.size}/${folders.size}장; 3D 기준면은 미통과.",e)
        }
        return Result(result,selectedViews.map {it.camera.id},rejected,(System.nanoTime()-started)/1_000_000,
            if(outer)"outer_edge_consensus_v1"else "closed_canny_contour_v1",
            if(outer)selectedViews.map {observations.getValue(it)}else emptyList())
    }
}
