package com.example.foodify.ar

import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/** Post-capture preflight on the writer worker. Does not call an AI API or store a vessel. */
object ArCaptureQuality {
    const val EMPTY="empty_vessel"
    const val FOOD="food_measurement"
    const val PHOTO="photo"
    fun purpose(value:String)=value.takeIf {it in setOf(EMPTY,FOOD,PHOTO)} ?: throw IllegalArgumentException("지원하지 않는 촬영 목적입니다.")
    fun sample(folder:File):ArCapturePolicy.Sample {
        val m=JSONObject(File(folder,"metadata.json").readText());val p=m.getJSONArray("translationMetres")
        return ArCapturePolicy.Sample(folder.name,m.optString("trackingState")=="TRACKING",m.optDouble("cameraTiltDegrees",Double.NaN),
            if(m.isNull("cameraSpeedMps"))null else m.optDouble("cameraSpeedMps",Double.NaN),
            m.getString("frameTimestampNs").toLong(),m.getString("cameraTimestampNs").toLong(),
            ArVolume.V(p.getDouble(0)*1000,p.getDouble(1)*1000,p.getDouble(2)*1000),m.optInt("pointCloudPoints"))
    }
    @Suppress("UNCHECKED_CAST")
    private fun polygons(value:Any?):List<List<Pair<Double,Double>>> =
        (value as? List<*>).orEmpty().map {p->(p as List<*>).map {(it as List<*>).let {q->(q[0] as Number).toDouble() to (q[1] as Number).toDouble()}}}
    private data class FoodInput(val region:List<List<Pair<Double,Double>>>,val detection:ArVessel.Detection)
    private fun readFrame(folder:File):ArFusion.Observation {
        val m=JSONObject(File(folder,"metadata.json").readText());val camera=ArMultiview.readCamera(folder)
        val w=m.getInt("depthWidth");val h=m.getInt("depthHeight");require(w in 2..2048&&h in 2..2048&&w.toLong()*h<=1_000_000)
        val bytes=File(folder,"depth.u16le").readBytes();val conf=File(folder,"confidence.u8").readBytes();require(bytes.size==w*h*2&&conf.size==w*h)
        val buffer=ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        fun array(key:String)=m.getJSONArray(key).let {a->DoubleArray(a.length()) {a.getDouble(it)}}
        val f=ArVolume.Frame(w,h,IntArray(w*h) {buffer.short.toInt() and 65535},IntArray(w*h) {conf[it].toInt() and 255},
            camera.width,camera.height,camera.fx,camera.fy,camera.cx,camera.cy,array("depthNormalizedCorners"),array("correspondingCpuImageNormalizedCorners"),true,
            m.getString("frameTimestampNs").toLong(),m.getString("depthTimestampNs").toLong(),m.getString("confidenceTimestampNs").toLong(),m.getString("cameraTimestampNs").toLong(),true)
        return ArFusion.Observation(folder.name,f,camera.pose)
    }
    fun inspect(directory:File,purpose:String,segmenter:SamSegmenter):Map<String,Any?> {
        require(purpose in setOf(EMPTY,FOOD))
        val started=System.nanoTime()
        val folders=directory.listFiles().orEmpty().filter {it.isDirectory&&it.name.matches(Regex("frame-[0-9]{2}"))}.sortedBy {it.name}
        val collection=ArCapturePolicy.check(folders.map(::sample));val ids=collection.frames.map {it.id}.toSet()
        val frames=folders.filter {it.name in ids}
        val failures=mutableListOf<String>()
        // A single unlucky reference must not reject a collection that contains usable geometry.
        val references=listOf(frames[frames.size/2],frames.first(),frames.last()).distinct()
        val foodInputs=linkedMapOf<File,FoodInput>()
        fun result(reference:File, detail:Map<String,Any?>):Map<String,Any?> =
            mapOf("version" to ArCapturePolicy.VERSION,"status" to "PASS","purpose" to purpose,
                "referenceFrame" to reference.name,"frames" to frames.map {it.name},"baselineMm" to collection.baselineMm,
                "minArPoints" to collection.frames.minOf {it.pointCount},"elapsedMs" to (System.nanoTime()-started)/1_000_000,
                "targetSelection" to "central_automatic_preflight","referenceFailures" to failures.toList(),
                "volumeValidated" to false)+detail
        val geometry=if(purpose==FOOD)ArFoodGeometry.forFrames(frames) else null
        for(reference in references)try {
            val anchor=runCatching {
                if(geometry!=null)geometry.anchor(reference) else ArContourRim.anchor(reference)
            }.getOrNull()
            val tap=anchor?.let {p->p.map {it.first}.average() to p.map {it.second}.average()} ?: (.5 to .5)
            val detail:Map<String,Any?> = if(purpose==EMPTY) {
                // Same rim AND independently observed-floor checks as the actual registration path.
                val scan=try {VesselScan.scan(segmenter,reference,frames,tap)}catch(e:IllegalArgumentException) {
                    if(anchor==null||!e.message.orEmpty().contains("테두리를 찾지 못"))throw e
                    VesselScan.scan(segmenter,reference,frames,.5 to .5)
                }
                mapOf("path" to "empty_scan_preflight","rimMethod" to scan["rimMethod"],"floorPoints" to scan["floorPoints"])
            } else {
                val input=foodInput(reference,tap,segmenter)
                foodInputs[reference]=input
                inspectFood(reference,frames,input) {checkNotNull(geometry).reconstruct(reference)}
            }
            return result(reference,detail)
        }catch(e:Exception) {failures.add("${reference.name}: ${e.message.orEmpty().take(1000)}")}
        for((reference,input) in foodInputs)try {
            val captured=checkNotNull(geometry)
            val contour=captured.rim(reference,input.detection.rim,input.region)
            val points=captured.reconstruct(reference).points
            val detail=ArVessel.scale(readFrame(reference).frame,input.region,input.detection,
                reconstructed=points,geometryOnly=true,contour=contour.geometry)
            return result(reference,detail)
        }catch(e:Exception) {failures.add("${reference.name} 윤곽 복원: ${e.message.orEmpty().take(850)}")}
        throw IllegalArgumentException("[CAPTURE_GEOMETRY] 대표 사진 후보 ${references.size}장 모두 측정용 복원 검사를 통과하지 못했습니다.\n"+failures.joinToString("\n\n"))
    }
    private fun foodInput(reference:File,tap:Pair<Double,Double>,segmenter:SamSegmenter):FoodInput {
        val photo=ArPhoto.ensure(reference)
        val region=polygons(segmenter.segment(photo,listOf(Triple(tap.first,tap.second,1)))["foodPolygons"])
        require(region.isNotEmpty()) {"[CAPTURE_TARGET] 중앙 대상의 영역을 확인하지 못했습니다."}
        val boundary=VesselScan.rim(segmenter,photo,tap)
        val rim=polygons(listOf(boundary["rimPoints"])).first()
        // This placeholder type only satisfies input validation; geometryOnly never uses its depth to infer food height.
        return FoodInput(region,ArVessel.Detection("flat_plate","high",rim,"mobile_sam_outer_boundary"))
    }
    private fun inspectFood(reference:File,frames:List<File>,input:FoodInput,
                            reconstruct:()->ArMultiview.Result):Map<String,Any?> {
        val (region,detection)=input
        val ref=readFrame(reference);val sources=frames.mapNotNull {runCatching {readFrame(it)}.getOrNull()}
        val features=featurePoints(frames,ref.pose)
        val seen=mutableSetOf<Long>()
        val candidates=sources.filter {ArTiming.reasons(it.frame).isEmpty()&&seen.add(it.frame.depthNs)}.mapNotNull {source->
            runCatching {if(source.id==ref.id)ref.frame else ArFusion.combine(ref,listOf(source)).frame}.getOrNull()
        }.toMutableList()
        if(candidates.isNotEmpty())runCatching {ArFusion.combine(ref,sources).frame}.getOrNull()?.let {candidates.add(it)}
        val failures=mutableListOf<String>()
        for(f in candidates)try {
            return ArVessel.scale(f,region,detection,features,geometryOnly=true)
        }catch(e:IllegalArgumentException) {failures.add(e.message.orEmpty())}
        try {
            val reconstruction=reconstruct()
            return ArVessel.scale(ref.frame,region,detection,reconstructed=reconstruction.points,geometryOnly=true)
        }catch(e:Exception) {
            throw IllegalArgumentException("[CAPTURE_GEOMETRY] 현재 계산 경로에서 기준면·음식 표면 검사를 통과하지 못했습니다.\n"+
                "깊이/특징점: ${failures.lastOrNull()?.take(600)?:"촬영 시각이 맞는 원본 없음"}\n다중 사진: ${e.message}",e)
        }
    }
    /** Same id deduplication and confidence floor as the live calculation. */
    private fun featurePoints(frames:List<File>,reference:ArFusion.Pose):List<ArVolume.V> {
        val byId=linkedMapOf<Int,ArVolume.V>()
        for(folder in frames)runCatching {
            val p=File(folder,"point-cloud.f32le");val q=File(folder,"point-cloud-ids.i32le")
            if(!p.isFile||!q.isFile)return@runCatching
            val pb=ByteBuffer.wrap(p.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            val qb=ByteBuffer.wrap(q.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            repeat(minOf(pb.remaining()/16,qb.remaining()/4)) {
                val x=pb.float.toDouble();val y=pb.float.toDouble();val z=pb.float.toDouble();val confidence=pb.float.toDouble();val id=qb.int
                if(confidence>=.1&&listOf(x,y,z).all {it.isFinite()})byId[id]=reference.camera(ArVolume.V(x*1000,y*1000,z*1000))
            }
        }
        return byId.values.toList()
    }
}
