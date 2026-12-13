package com.example.foodify.ar

import android.app.Instrumentation
import android.os.Bundle
import org.json.JSONObject
import java.io.File

/** Explicit, local saved-capture replay. No camera, network, truth weights or original-file writes. */
class ArMultiviewReplayInstrumentation:Instrumentation() {
    override fun onCreate(arguments:Bundle?) {super.onCreate(arguments);start()}
    override fun onStart() {
        val output=Bundle()
        try {
            val config=JSONObject(File(targetContext.cacheDir,"multiview-replay-input.json").readText())
            val session=config.getString("session")
            require(session.matches(Regex("[a-fA-F0-9-]{36}")))
            val reference=config.getString("reference");require(reference.matches(Regex("frame-[0-9]{2}")))
            val sourceFolder=File(targetContext.filesDir,"ar-diagnostics/$session")
            val folder=if(config.optBoolean("contourReview")) {
                File(targetContext.cacheDir,"contour-review/${System.nanoTime()}/$session").also {require(sourceFolder.copyRecursively(it,overwrite=false))}
            }else sourceFolder
            val frames=folder.listFiles().orEmpty().filter {it.isDirectory&&it.name.matches(Regex("frame-[0-9]{2}"))}.sortedBy {it.name}.take(10)
            if(config.has("captureQualityPurpose")) {
                // Preflight may create analysis.jpg; replay only a cache copy, never original captures.
                val copyRoot=File(targetContext.cacheDir,"capture-quality-replay/${System.nanoTime()}")
                val copy=File(copyRoot,session)
                require(folder.copyRecursively(copy,overwrite=false))
                val segmenter=SamSegmenter(targetContext)
                val report=linkedMapOf<String,Any?>("session" to session,"apiCalls" to 0)
                report["unreviewedExportRejected"]=runCatching {ArCaptureExport.export(copyRoot,session,ArCaptureQuality.EMPTY)}.isFailure
                val preflightStarted=System.nanoTime()
                try {
                    val purpose=ArCaptureQuality.purpose(config.getString("captureQualityPurpose"))
                    val quality=ArCaptureQuality.inspect(copy,purpose,segmenter)
                    report["preflightElapsedMs"]=(System.nanoTime()-preflightStarted)/1_000_000
                    report["quality"]=quality
                    val metadata=JSONObject(File(copy,"session.json").readText()).put("error",JSONObject.NULL).put("captureQuality",JSONObject(quality))
                    File(copy,"session.json").writeText(metadata.toString())
                    val exported=ArCaptureExport.export(copyRoot,session,purpose)
                    report["reviewedExportSucceeded"]=File(exported["path"] as String).parentFile!!.name==quality["referenceFrame"]
                    report["status"]="PASS"
                }catch(e:Exception) {
                    report.putIfAbsent("preflightElapsedMs",(System.nanoTime()-preflightStarted)/1_000_000)
                    report["status"]="FAIL";report["reason"]=e.message
                }
                finally {segmenter.close()}
                File(targetContext.cacheDir,"capture-quality-replay-result.json").writeText(com.google.gson.GsonBuilder().serializeNulls().create().toJson(report))
                output.putString("stream","Capture-quality preflight outcome saved.\n");finish(-1,output);return
            }
            if(config.optBoolean("contourReview")) {
                val segmenter=SamSegmenter(targetContext);val report=linkedMapOf<String,Any?>("session" to session,"reference" to reference,"apiCalls" to 0,"volumeValidated" to false)
                try {
                    val tap=config.getJSONArray("tap");val point=Pair(tap.getDouble(0),tap.getDouble(1))
                    val boundary=VesselScan.rim(segmenter,ArPhoto.ensure(File(folder,reference)),point)
                    @Suppress("UNCHECKED_CAST")
                    val rim=(boundary["rimPoints"] as List<List<Number>>).map {it[0].toDouble() to it[1].toDouble()}
                    report["boundary"]=boundary
                    if(config.optBoolean("edgeReview"))report["edgeReview"]=ArContourRim.reviewOuterEdges(File(folder,reference),rim)
                    try {
                        val contour=ArContourRim.reconstruct(File(folder,reference),frames,rim)
                        report["contour"]=contour.evidence();report["diameterMm"]=contour.geometry.radiusMm*2
                        report["centerZmm"]=contour.geometry.center.z
                    }catch(e:Exception) {report["contourFailure"]=e.message}
                    try {report["scan"]=VesselScan.scan(segmenter,File(folder,reference),frames,point)}
                    catch(e:Exception) {report["scanFailure"]=e.message}
                }finally {segmenter.close()}
                File(targetContext.cacheDir,"contour-replay-result.json").writeText(com.google.gson.GsonBuilder().serializeNulls().create().toJson(report))
                output.putString("stream","Contour and complete empty-scan outcomes saved separately.\n");finish(-1,output);return
            }
            // Empty-vessel registration scan with a recorded tap (same code path as the app).
            if(config.has("tap")) {
                val tap=config.getJSONArray("tap");val segmenter=SamSegmenter(targetContext)
                try {
                    val scan=VesselScan.scan(segmenter,File(folder,reference),frames,Pair(tap.getDouble(0),tap.getDouble(1)))
                    File(targetContext.cacheDir,"multiview-replay-result.json").writeText(com.google.gson.GsonBuilder().serializeNulls().create().toJson(scan))
                } finally {segmenter.close()}
                output.putString("stream","Empty-vessel scan saved.\n");finish(-1,output);return
            }
            val result=ArMultiview.reconstruct(File(folder,reference),frames)
            // Empty-vessel scans have no food outline: save reconstructed points only.
            if(!config.has("rimPoints")) {
                val c0=result.camera
                File(targetContext.cacheDir,"multiview-replay-points.json").writeText(com.google.gson.Gson().toJson(mapOf(
                    "camera" to mapOf("width" to c0.width,"height" to c0.height,"fx" to c0.fx,"fy" to c0.fy,"cx" to c0.cx,"cy" to c0.cy),
                    "frameIds" to result.frameIds,"baselineMm" to result.baselineMm,"tracks" to result.tracks,
                    "points" to result.points.map {listOf(it.x,it.y,it.z)})))
                output.putString("stream","Points-only reconstruction saved.\n");finish(-1,output);return
            }
            fun polygon(a:org.json.JSONArray)=(0 until a.length()).map {i->a.getJSONArray(i).let {Pair(it.getDouble(0),it.getDouble(1))}}
            val regions=config.getJSONArray("foodPolygons")
            val food=(0 until regions.length()).map {polygon(regions.getJSONArray(it))}
            val detection=ArVessel.Detection(config.getString("vesselType"),"high",polygon(config.getJSONArray("rimPoints")),"mobile_sam_outer_boundary")
            val c=result.camera;val corners=doubleArrayOf(0.0,0.0,1.0,0.0,0.0,1.0,1.0,1.0)
            val f=ArVolume.Frame(2,2,IntArray(4),IntArray(4),c.width,c.height,c.fx,c.fy,c.cx,c.cy,corners,corners,true,1,0,0,1)
            val nonfood=result.points.filter {p->!ArVolume.mask((p.x/p.z*c.fx+c.cx)/c.width,(p.y/p.z*c.fy+c.cy)/c.height,food)}
            val rim=ArVessel.scale(f,food,detection,reconstructed=nonfood)
            val report=linkedMapOf<String,Any?>("frameIds" to result.frameIds,"uniquePoints" to result.points.size,
                "stableTracks" to result.tracks,"baselineMm" to result.baselineMm,"elapsedMs" to result.elapsedMs,
                "rimReference" to rim["vesselReference"],"volumeValidated" to false,"depthUsed" to false,"apiCalls" to 0)
            try {report["measurement"]=ArVessel.scale(f,food,detection,reconstructed=result.points)}
            catch(e:Exception) {report["measurementFailure"]=e.message}
            // Reference-camera points (mm) for offline wall/depth analysis; no truth weight involved.
            File(targetContext.cacheDir,"multiview-replay-points.json").writeText(com.google.gson.Gson().toJson(mapOf(
                "camera" to mapOf("width" to c.width,"height" to c.height,"fx" to c.fx,"fy" to c.fy,"cx" to c.cx,"cy" to c.cy),
                "points" to result.points.map {listOf(it.x,it.y,it.z)})))
            File(targetContext.cacheDir,"multiview-replay-result.json").writeText(com.google.gson.GsonBuilder().serializeNulls().create().toJson(report))
            output.putString("stream","Saved-capture reconstruction and rim-plane gates passed. Full weight accuracy is not validated.\n")
            finish(-1,output)
        }catch(e:Throwable) {
            output.putString("stream",e.stackTraceToString());finish(0,output)
        }
    }
}
