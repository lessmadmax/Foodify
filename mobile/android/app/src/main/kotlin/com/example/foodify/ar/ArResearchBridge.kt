package com.example.foodify.ar

import android.app.Activity
import io.flutter.plugin.common.BinaryMessenger
import io.flutter.plugin.common.MethodChannel
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.Executors

/** Meal AR weight and empty-vessel registration: frames, MobileSAM outlines, rim/bottom measurement. */
class ArResearchBridge(private val activity:Activity,messenger:BinaryMessenger) {
    private val channel=MethodChannel(messenger,"foodify/ar_research")
    private val worker=Executors.newSingleThreadExecutor()
    private val root=File(activity.filesDir,"ar-diagnostics").canonicalFile
    /** ARCore point confidence (0–1) below this is ignored for the feature-point distance. */
    private val FEATURE_MIN_CONFIDENCE=0.1
    /** MobileSAM, loaded on first automatic outline. */
    private val segmenterInit=lazy { SamSegmenter(activity) }
    private val segmenter by segmenterInit
    @Volatile private var closed=false
    init {
        channel.setMethodCallHandler { call,result ->
            val input=JSONObject(com.google.gson.Gson().toJson(call.arguments ?: emptyMap<String,Any>()))
            worker.execute {
                try {
                    val answer:Any?=when(call.method) {
                        "sessions" -> root.listFiles().orEmpty().filter { it.isDirectory && it.name.matches(Regex("[a-fA-F0-9-]{36}")) }.sortedByDescending { it.lastModified() }.take(200).map { mapOf("id" to it.name,"savedAt" to it.lastModified()) }
                        "frames" -> {
                            val session=input.getString("session");require(session.matches(Regex("[a-fA-F0-9-]{36}")))
                            File(root,session).listFiles().orEmpty().filter { it.isDirectory && it.name.matches(Regex("frame-[0-9]{2}")) && File(it,"metadata.json").exists() }.sortedBy { it.name }.map { frame ->
                                val meta=JSONObject(File(frame,"metadata.json").readText());mapOf("path" to frame.path,"id" to frame.name,"confidentFraction" to meta.optInt("confidentPixels").toDouble()/maxOf(1,meta.optInt("depthWidth")*meta.optInt("depthHeight")),"depthAgeMs" to kotlin.math.abs(meta.optString("frameTimestampNs","0").toDouble()-meta.optString("depthTimestampNs","0").toDouble())/1e6)
                            }
                        }
                        "prepare" -> prepare(frame(input.getString("framePath")))
                        "prepareSegment" -> segmenter.prepare(photo(frame(input.getString("framePath"))))
                        "segmentPoints" -> {
                            val taps=input.getJSONArray("points");require(taps.length() in 1..SamGeometry.MAX_POINTS) { "음식을 한 곳 이상 눌러 주세요." }
                            val points=(0 until taps.length()).map { val p=taps.getJSONArray(it);require(p.length()==3);Triple(p.getDouble(0),p.getDouble(1),p.getInt(2)) }
                            segmenter.segment(photo(frame(input.getString("framePath"))),points)
                        }
                        "scale" -> scale(input)
                        "segmentVessel" -> {
                            val f=frame(input.getString("framePath"))
                            segmenter.segmentVessel(photo(f),polygons(input.getJSONObject("foodRegion"),f))
                        }
                        "scanVessel" -> {
                            val f=frame(input.getString("framePath"));val tap=input.getJSONArray("tap")
                            VesselScan.scan(segmenter,f,siblingsOf(f),Pair(tap.getDouble(0),tap.getDouble(1)))
                        }
                        else -> error("지원하지 않는 측정 요청입니다.")
                    }
                    activity.runOnUiThread { if(!closed)result.success(answer) }
                } catch(e:Exception) {
                    val failureMessage=e.message
                    if(failureMessage?.startsWith("그릇 기준면 측정 실패 [")==true)
                        android.util.Log.w("FoodifyArVessel",failureMessage)
                    activity.runOnUiThread {if(!closed)result.error("AR_RESEARCH_FAILED",e.message ?: "측정 자료를 확인해 주세요.",null)}
                }
            }
        }
    }
    private fun clean(value:Any?):Any?=when(value) {
        null,JSONObject.NULL -> null
        is JSONObject -> value.keys().asSequence().associateWith { clean(value.get(it)) }
        is JSONArray -> (0 until value.length()).map { clean(value.get(it)) }
        else -> value
    }
    private fun frame(path:String):File {
        var file=File(path).canonicalFile;if(file.isFile)file=file.parentFile!!
        require(file.toPath().startsWith(root.toPath()) && file.name.matches(Regex("frame-[0-9]{2}")) && file.parentFile!!.name.matches(Regex("[a-fA-F0-9-]{36}"))) { "앱에서 저장한 AR 프레임을 선택해 주세요." }
        return file
    }
    private fun hash(file:File)=MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it.toInt() and 255) }
    private fun fingerprint(frame:File):String {
        val digest=MessageDigest.getInstance("SHA-256")
        for(name in listOf("metadata.json","depth.u16le","confidence.u8"))digest.update(File(frame,name).readBytes())
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
    }
    private fun photo(frame:File):File=ArPhoto.ensure(frame)
    private fun siblingsOf(f:File)=f.parentFile!!.listFiles().orEmpty().filter {it.isDirectory && it.name.matches(Regex("frame-[0-9]{2}"))}.sortedBy {it.name}.take(10)
    /** Registered vessels sent by the app (server list) and the rim-ring colour of this photo. */
    private fun registered(input:JSONObject):List<ArVessel.Registered> {
        val list=input.optJSONArray("registeredVessels") ?: return emptyList()
        require(list.length()<=50)
        return (0 until list.length()).mapNotNull {i->runCatching {
            val o=list.getJSONObject(i);val a=o.optJSONArray("appearance")
            val depth=o.getDouble("depthMm");val diameter=o.getDouble("diameterMm")
            require(depth in 5.0..150.0 && diameter in 30.0..500.0)
            ArVessel.Registered(o.getString("id"),o.optString("name"),depth,diameter,
                a?.takeIf {it.length()==VesselAppearance.SIZE}?.let {doubles(it)})
        }.getOrNull()}
    }
    private fun rimAppearance(f:File,rim:List<Pair<Double,Double>>,food:List<List<Pair<Double,Double>>>):DoubleArray?=runCatching {
        val (pixels,w,h)=ArPhoto.pixels(photo(f));VesselAppearance.histogram(pixels,w,h,rim,food)
    }.getOrNull()
    private fun prepare(frame:File):Map<String,Any?> {
        val image=photo(frame);val meta=JSONObject(File(frame,"metadata.json").readText());val dims=meta.getJSONObject("cpuIntrinsics").getJSONArray("imageDimensions")
        return mapOf("framePath" to frame.path,"imagePath" to image.path,"frameFingerprint" to fingerprint(frame),"imageFingerprint" to hash(image),"imageWidth" to dims.getInt(0),"imageHeight" to dims.getInt(1),"metadata" to clean(meta))
    }
    private fun doubles(a:JSONArray)=DoubleArray(a.length()) {a.getDouble(it)}
    private fun readFrame(frame:File):ArVolume.Frame {
        val m=JSONObject(File(frame,"metadata.json").readText());require(m.getInt("schemaVersion")==1 && m.getString("depthUnit")=="millimetres_camera_z")
        val w=m.getInt("depthWidth");val h=m.getInt("depthHeight");require(w>=2 && h>=2 && w.toLong()*h<=1000000)
        val depth=File(frame,"depth.u16le").readBytes();val confidence=File(frame,"confidence.u8").readBytes();require(depth.size==w*h*2 && confidence.size==w*h)
        val buffer=ByteBuffer.wrap(depth).order(ByteOrder.LITTLE_ENDIAN);val z=IntArray(w*h) {buffer.short.toInt() and 65535};val conf=IntArray(w*h) {confidence[it].toInt() and 255}
        val intr=m.getJSONObject("cpuIntrinsics");val dim=intr.getJSONArray("imageDimensions");val focal=intr.getJSONArray("focalLength");val principal=intr.getJSONArray("principalPoint")
        return ArVolume.Frame(w,h,z,conf,dim.getInt(0),dim.getInt(1),focal.getDouble(0),focal.getDouble(1),principal.getDouble(0),principal.getDouble(1),doubles(m.getJSONArray("depthNormalizedCorners")),doubles(m.getJSONArray("correspondingCpuImageNormalizedCorners")),m.getString("trackingState")=="TRACKING",m.getString("frameTimestampNs").toLong(),m.getString("depthTimestampNs").toLong(),m.getString("confidenceTimestampNs").toLong(),m.getString("cameraTimestampNs").toLong(),m.optString("pairAcquisition")=="same_arcore_frame" || (m.has("cameraPlanes") && m.has("gpuIntrinsics")))
    }
    private fun observation(folder:File):ArFusion.Observation {
        val meta=JSONObject(File(folder,"metadata.json").readText())
        return ArFusion.Observation(folder.name,readFrame(folder),ArFusion.Pose(doubles(meta.getJSONArray("translationMetres")),doubles(meta.getJSONArray("rotationQuaternionXyzw"))))
    }
    private fun polygons(region:JSONObject,frame:File):List<List<Pair<Double,Double>>> {
        require(region.getString("coordinateSpace")=="cpu_image_normalized" && region.getString("frameFingerprint")==fingerprint(frame) && region.getString("imageFingerprint")==hash(photo(frame))) { "사진과 지정한 영역이 다릅니다. 다시 지정해 주세요." }
        val all=region.getJSONArray("foodPolygons");require(all.length() in 1..30)
        return (0 until all.length()).map { i-> val polygon=all.getJSONArray(i);require(polygon.length() in 3..200);(0 until polygon.length()).map {j->val point=polygon.getJSONArray(j);require(point.length()==2);Pair(point.getDouble(0),point.getDouble(1))} }
    }
    /** Area × height method: plate distance and top-view food area on the multi-frame depth. */
    private fun scale(input:JSONObject):Map<String,Any?> {
        val f=frame(input.getString("framePath"))
        val food=polygons(input.getJSONObject("foodRegion"),f);val base=input.optJSONObject("baseRegion")?.let {polygons(it,f)} ?: emptyList()
        val siblings=f.parentFile!!.listFiles().orEmpty().filter {it.isDirectory && it.name.matches(Regex("frame-[0-9]{2}"))}.sortedBy {it.name}.take(10)
        val vessel=input.optJSONObject("vesselReference")
        if(vessel!=null && vessel.optBoolean("usable",false) && vessel.optString("boundarySource")=="mobile_sam_outer_boundary") {
            val rim=vessel.optJSONArray("rimPoints")
            val coordinates=if(rim==null) emptyList() else (0 until rim.length()).map {i->
                val p=rim.getJSONArray(i);Pair(p.getDouble(0),p.getDouble(1))}
            val detection=ArVessel.Detection(vessel.optString("vesselType"),vessel.optString("confidence"),coordinates,"mobile_sam_outer_boundary",
                registered(input),if(coordinates.size>=3)rimAppearance(f,coordinates,food) else null)
            if(ArVessel.eligible(detection)) {
                val nativeFailure=try {
                    val reference=observation(f)
                    val observations=siblings.mapNotNull {runCatching {observation(it)}.getOrNull()}
                    val points=featurePoints(siblings,reference.pose)
                    val result=ArVesselSelector.scale(reference,observations,food,detection,points)
                    if((result["measuredHeightCm"] as? Number)?.toDouble()?.let {it.isFinite()&&it>0}==true)
                        return result+mapOf("featurePointCount" to points.size)
                    "[FOOD_SURFACE_MISSING] 기준면은 확보했으나 음식 높이를 확보하지 못했습니다."
                }catch(e:Exception) {e.message ?: "기존 AR 기준면 계산 실패"}
                try {
                    val geometry=ArFoodGeometry.forFrames(siblings)
                    val reconstruction=geometry.reconstruct(f)
                    val c=reconstruction.camera
                    val m=JSONObject(File(f,"metadata.json").readText())
                    val corners=doubleArrayOf(0.0,0.0,1.0,0.0,0.0,1.0,1.0,1.0)
                    val photoFrame=ArVolume.Frame(2,2,IntArray(4),IntArray(4),c.width,c.height,c.fx,c.fy,c.cx,c.cy,
                        corners,corners,true,m.getString("frameTimestampNs").toLong(),0,0,m.getString("cameraTimestampNs").toLong())
                    val result=try {
                        val measured=ArVessel.scale(photoFrame,food,detection,reconstructed=reconstruction.points)
                        require(measured["measuredHeightCm"] is Number) {"[FOOD_SURFACE_MISSING] 음식 높이를 확보하지 못했습니다."}
                        measured
                    }catch(pointFailure:IllegalArgumentException) {
                        try {
                            val contour=geometry.rim(f,detection.rim,food)
                            val measured=ArVessel.scale(photoFrame,food,detection,reconstructed=reconstruction.points,contour=contour.geometry)
                            require(measured["measuredHeightCm"] is Number) {"[FOOD_SURFACE_MISSING] 윤곽 기준면은 확보했으나 음식 높이를 확보하지 못했습니다."}
                            measured
                        }catch(e:Exception) {
                            throw IllegalArgumentException("${pointFailure.message}\n윤곽 복원: ${e.message}",e)
                        }
                    }
                    val provenance=(result["vesselReference"] as Map<*,*>).entries.associate {it.key.toString() to it.value}+
                        mapOf("multiview" to mapOf("version" to "sift_pose_v1","frameIds" to reconstruction.frameIds,
                            "stableTracks" to reconstruction.tracks,"uniquePoints" to reconstruction.points.size,
                            "baselineMm" to reconstruction.baselineMm,"elapsedMs" to reconstruction.elapsedMs,
                            "depthUsed" to false,"volumeValidated" to false))
                    return result+mapOf("vesselReference" to provenance)
                }catch(e:Exception) {
                    throw IllegalArgumentException("그릇 기준면·음식 높이 측정 실패 [AR_AND_MULTIVIEW_FAILED]\n"+
                        "기존 AR: ${nativeFailure.take(1800)}\n다중 사진 복원: ${e.message ?: "복원 실패"}",e)
                }
            }
        }
        val reference=observation(f)
        val observations=siblings.mapNotNull {runCatching {observation(it)}.getOrNull()}
        val points=featurePoints(siblings,reference.pose)
        val fused=runCatching {ArFusion.combine(reference,observations).frame}.getOrDefault(reference.frame)
        return ArVolume.scale(fused,food,base,points)+mapOf("featurePointCount" to points.size,
            "vesselReference" to mapOf("applied" to false,"vesselType" to (vessel?.optString("vesselType") ?: "unknown"),
                "reason" to (vessel?.optString("reason","vessel_not_available_or_uncertain") ?: "vessel_not_available_or_uncertain"),
                "boundarySource" to (vessel?.optString("boundarySource","unavailable") ?: "unavailable"),"volumeValidated" to false))
    }
    /**
     * ARCore feature points of the session frames, one per id (latest frame wins), in the reference camera's
     * coordinates (mm). Older sessions without point-cloud files give none.
     */
    private fun featurePoints(frames:List<File>,reference:ArFusion.Pose):List<ArVolume.V> {
        val byId=linkedMapOf<Int,ArVolume.V>()
        for(folder in frames) runCatching {
            val p=File(folder,"point-cloud.f32le");val q=File(folder,"point-cloud-ids.i32le")
            if(!p.exists() || !q.exists()) return@runCatching
            val pb=ByteBuffer.wrap(p.readBytes()).order(ByteOrder.LITTLE_ENDIAN);val qb=ByteBuffer.wrap(q.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            val n=minOf(pb.remaining()/16,qb.remaining()/4)
            repeat(n) {
                val x=pb.float.toDouble();val y=pb.float.toDouble();val z=pb.float.toDouble();val confidence=pb.float.toDouble();val id=qb.int
                if(confidence>=FEATURE_MIN_CONFIDENCE && x.isFinite() && y.isFinite() && z.isFinite()) byId[id]=reference.camera(ArVolume.V(x*1000,y*1000,z*1000))
            }
        }
        return byId.values.toList()
    }
    fun dispose() {
        closed=true;channel.setMethodCallHandler(null)
        if(segmenterInit.isInitialized()) worker.execute { segmenter.close() }
        worker.shutdown()
    }
}
