package com.example.foodify.ar

import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/** JPEG of a saved AR frame (camera YUV planes), written once next to the frame. */
object ArPhoto {
    fun ensure(frame:File):File {
        val meta=JSONObject(File(frame,"metadata.json").readText());val dims=meta.getJSONObject("cpuIntrinsics").getJSONArray("imageDimensions")
        val w=dims.getInt(0);val h=dims.getInt(1);require(w>0 && h>0 && w%2==0 && h%2==0 && w.toLong()*h<=20000000)
        val target=File(frame,"analysis.jpg");if(target.isFile)return target
        val y=File(frame,"camera-y.u8").readBytes();val u=File(frame,"camera-u.u8").readBytes();val v=File(frame,"camera-v.u8").readBytes()
        require(y.size==w*h && u.size==w*h/4 && v.size==u.size)
        val nv=ByteArray(y.size+u.size+v.size);y.copyInto(nv)
        for(i in u.indices) {nv[y.size+2*i]=v[i];nv[y.size+2*i+1]=u[i]}
        target.outputStream().use {check(YuvImage(nv,ImageFormat.NV21,w,h,null).compressToJpeg(Rect(0,0,w,h),90,it))}
        return target
    }
    /** ARGB pixels of the photo (for the rim-ring histogram). */
    fun pixels(photo:File):Triple<IntArray,Int,Int> {
        val bitmap=requireNotNull(BitmapFactory.decodeFile(photo.path)) {"사진을 읽지 못했습니다."}
        try {
            val w=bitmap.width;val h=bitmap.height;val out=IntArray(w*h)
            bitmap.getPixels(out,0,w,0,0,w,h);return Triple(out,w,h)
        } finally {bitmap.recycle()}
    }
}

/**
 * Empty-vessel registration scan: one user tap inside the empty vessel → MobileSAM inner cut → automatic
 * outer boundary (same candidate checks as meal measurement) → multiview reconstruction → measured floor depth.
 * No ARCore depth, no AI call, no user dimensions.
 */
object VesselScan {
    private fun area(p:List<Pair<Double,Double>>)=abs(p.indices.sumOf {i->val a=p[i];val b=p[(i+1)%p.size];a.first*b.second-b.first*a.second})/2
    @Suppress("UNCHECKED_CAST")
    private fun polygons(value:Any?):List<List<Pair<Double,Double>>> =
        (value as? List<*>).orEmpty().map {poly->(poly as List<*>).map {p->(p as List<*>).let {Pair((it[0] as Number).toDouble(),(it[1] as Number).toDouble())}}}

    fun rim(segmenter:SamSegmenter,photo:File,tap:Pair<Double,Double>):Map<String,Any?> {
        require(tap.first in .02.. .98 && tap.second in .02.. .98) {"그릇 안쪽을 눌러 주세요."}
        val seeds=mutableListOf<Pair<String,List<Pair<Double,Double>>>>()
        runCatching {polygons(segmenter.segment(photo,listOf(Triple(tap.first,tap.second,1)))["foodPolygons"]).maxByOrNull(::area)}
            .getOrNull()?.let {seeds.add("tap_cut" to it)}
        val d=.015;seeds.add("tap_square" to listOf(tap.first-d to tap.second-d,tap.first+d to tap.second-d,tap.first+d to tap.second+d,tap.first-d to tap.second+d))
        for((source,seed) in seeds) {
            val result=segmenter.segmentVessel(photo,listOf(seed))
            if(result["found"]==true)return result+mapOf("seed" to source)
        }
        throw IllegalArgumentException("그릇 테두리를 찾지 못했습니다. 그릇 전체가 사진에 보이게 다시 촬영하거나 그릇 안쪽 다른 곳을 눌러 주세요.")
    }

    fun scan(segmenter:SamSegmenter,frame:File,siblings:List<File>,tap:Pair<Double,Double>):Map<String,Any?> {
        val photo=ArPhoto.ensure(frame)
        val boundary=rim(segmenter,photo,tap)
        var rim=polygons(listOf(boundary["rimPoints"])).first()
        val reconstructionResult=runCatching {ArMultiview.reconstruct(frame,siblings)}
        val reconstruction=reconstructionResult.getOrNull()
        val c=reconstruction?.camera ?: ArMultiview.readCamera(frame)
        val points=reconstruction?.points ?: emptyList()
        var contour:ArContourRim.Result?=null
        val measured=try {
            reconstructionResult.getOrThrow()
            ArVessel.scanEmpty(c.width,c.height,c.fx,c.fy,c.cx,c.cy,rim,points)
        }catch(original:Exception) {
            val reason=original.message.orEmpty()
            // A good rim with an unobserved floor must not be refitted to manufacture a depth.
            if(reason.contains("[FLOOR_"))throw original
            contour=try {ArContourRim.reconstruct(frame,siblings,rim)}catch(failure:Exception) {
                throw IllegalArgumentException("그릇 기준면 복원 실패\n특징점 경로: ${reason.take(350)}\n윤곽 경로: ${failure.message}",failure)
            }
            rim=contour.geometry.boundary()
            ArVessel.scanEmpty(c.width,c.height,c.fx,c.fy,c.cx,c.cy,rim,points,contour=contour.geometry)
        }
        val (pixels,w,h)=ArPhoto.pixels(photo)
        val appearance=VesselAppearance.histogram(pixels,w,h,rim)
        return measured+mapOf("appearance" to appearance?.toList(),"boundarySeed" to boundary["seed"],
            "multiview" to mapOf("version" to "sift_pose_v1","frameIds" to (reconstruction?.frameIds ?: emptyList<String>()),
                "stableTracks" to (reconstruction?.tracks ?: 0),"uniquePoints" to points.size,
                "baselineMm" to reconstruction?.baselineMm,"elapsedMs" to reconstruction?.elapsedMs))+
            (contour?.let {mapOf("contourEvidence" to it.evidence())} ?: emptyMap())
    }
}
