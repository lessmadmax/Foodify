package com.example.foodify.ar

import org.json.JSONObject
import org.opencv.android.OpenCVLoader
import org.opencv.core.*
import org.opencv.features2d.DescriptorMatcher
import org.opencv.features2d.SIFT
import java.io.File
import kotlin.math.*

/** Bounded on-device SIFT tracks; reads luminance, intrinsics and metric camera poses only. */
object ArMultiview {
    data class Result(val camera:ArMultiviewGeometry.Camera,val points:List<ArVolume.V>,
                      val frameIds:List<String>,val tracks:Int,val baselineMm:Double,val elapsedMs:Long)
    internal class WorldTracks(private val cameras:List<ArMultiviewGeometry.Camera>,
                               private val stable:List<ArMultiviewGeometry.Point>,
                               private val baselineMm:Double,private val elapsedMs:Long) {
        fun project(referenceId:String):Result {
            val ref=cameras.firstOrNull {it.id==referenceId}
                ?: throw IllegalArgumentException("[MULTIVIEW_REFERENCE] 기준 사진의 카메라 위치를 확인하지 못했습니다.")
            val cells=mutableSetOf<Pair<Int,Int>>()
            val points=mutableListOf<ArVolume.V>()
            for(p in stable) {
                val xy=ref.project(p.world) ?: continue
                if(xy.first !in 0.0..<ref.width.toDouble()||xy.second !in 0.0..<ref.height.toDouble())continue
                if(cells.add(Pair(floor(xy.first/2).toInt(),floor(xy.second/2).toInt())))points.add(ref.pose.camera(p.world))
            }
            require(points.size>=12) {"[MULTIVIEW_TRACKS] 3시점·재투영·제외 시점 검사를 통과한 고유 점=${points.size}개(필요 12개 이상)."}
            return Result(ref,points,cameras.map {it.id},stable.size,baselineMm,elapsedMs)
        }
    }
    private data class Image(val camera:ArMultiviewGeometry.Camera,val keypoints:Array<KeyPoint>,val descriptors:Mat)
    private data class Edge(val error:Double,val a:Int,val ka:Int,val b:Int,val kb:Int)
    internal fun readCamera(folder:File):ArMultiviewGeometry.Camera {
        val m=JSONObject(File(folder,"metadata.json").readText())
        require(m.optString("trackingState")=="TRACKING") {"카메라 추적이 유지되지 않은 사진입니다."}
        val frame=m.getString("frameTimestampNs").toLong();val image=m.getString("cameraTimestampNs").toLong()
        require(frame>0&&image>0&&abs(frame.toDouble()-image)/1e6<=50) {"사진과 카메라 위치의 시간차가 큽니다."}
        fun values(key:String)=m.getJSONArray(key).let {v->DoubleArray(v.length()) {v.getDouble(it)}}
        val intr=m.getJSONObject("cpuIntrinsics");val dims=intr.getJSONArray("imageDimensions")
        val focal=intr.getJSONArray("focalLength");val principal=intr.getJSONArray("principalPoint")
        val w=dims.getInt(0);val h=dims.getInt(1)
        require(w in 2..2048&&h in 2..2048&&w.toLong()*h<=2_000_000) {"다중 영상 복원용 사진 크기를 지원하지 않습니다."}
        return ArMultiviewGeometry.Camera(folder.name,ArFusion.Pose(values("translationMetres"),values("rotationQuaternionXyzw")),
            w,h,focal.getDouble(0),focal.getDouble(1),principal.getDouble(0),principal.getDouble(1))
    }
    fun reconstruct(reference:File,folders:List<File>):Result = buildTracks(folders).project(reference.name)

    internal fun buildTracks(folders:List<File>):WorldTracks {
        val started=System.nanoTime()
        require(folders.size in 3..10) {"[MULTIVIEW_FRAMES] 서로 다른 위치에서 촬영한 사진이 3장 이상 필요합니다."}
        val loaded=try {OpenCVLoader.initLocal()}catch(e:LinkageError) {false}
        require(loaded) {"[MULTIVIEW_LIBRARY] 영상 복원 모듈을 불러오지 못했습니다."}
        Core.setNumThreads(4)
        val sift=SIFT.create(4000,3,.015,15.0,1.6)
        val matcher=DescriptorMatcher.create(DescriptorMatcher.BRUTEFORCE)
        val images=mutableListOf<Image>()
        try {
            val seen=mutableSetOf<Long>()
            for(folder in folders) {
                val image=runCatching {
                    val c=readCamera(folder)
                    val timestamp=JSONObject(File(folder,"metadata.json").readText()).getString("cameraTimestampNs").toLong()
                    if(!seen.add(timestamp))return@runCatching null
                    val bytes=File(folder,"camera-y.u8").readBytes()
                    require(bytes.size==c.width*c.height)
                    val mat=Mat(c.height,c.width,CvType.CV_8UC1);val mask=Mat();val kp=MatOfKeyPoint();val descriptors=Mat()
                    try {
                        mat.put(0,0,bytes);sift.detectAndCompute(mat,mask,kp,descriptors)
                        Image(c,kp.toArray(),descriptors)
                    }catch(e:Exception) {descriptors.release();throw e}
                    finally {mat.release();mask.release();kp.release()}
                }.getOrNull()
                if(image!=null)images.add(image)
            }
            require(images.size>=3) {"[MULTIVIEW_FRAMES] 시각·추적 검사를 통과한 사진=${images.size}장(필요 3장 이상)."}
            val maxBaseline=images.maxOf {a->images.maxOf {b->(a.camera.center-b.camera.center).length()}}
            require(maxBaseline>=5.0) {"[MULTIVIEW_BASELINE] 카메라 이동 폭=${"%.2f".format(java.util.Locale.ROOT,maxBaseline)}mm(필요 5mm 이상)."}
            fun observation(i:Int,k:Int)=ArMultiviewGeometry.Observation(images[i].camera,images[i].keypoints[k].pt.let {Pair(it.x,it.y)})
            fun ratio(a:Mat,b:Mat):Map<Int,Int> {
                if(a.rows()<2||b.rows()<2)return emptyMap()
                val matches=mutableListOf<MatOfDMatch>()
                try {
                    matcher.knnMatch(a,b,matches,2)
                    return matches.mapNotNull {m->val v=m.toArray();if(v.size==2&&v[0].distance<.7*v[1].distance)Pair(v[0].queryIdx,v[0].trainIdx) else null}.toMap()
                }finally {matches.forEach {it.release()}}
            }
            val edges=mutableListOf<Edge>()
            for(i in images.indices)for(j in i+1 until images.size) {
                if((images[i].camera.center-images[j].camera.center).length()<5.0)continue
                val forward=ratio(images[i].descriptors,images[j].descriptors)
                val reverse=ratio(images[j].descriptors,images[i].descriptors)
                for((ka,kb) in forward)if(reverse[kb]==ka) {
                    val a=observation(i,ka);val b=observation(j,kb)
                    if(ArMultiviewGeometry.epipolar(a,b)>1.5)continue
                    val world=ArMultiviewGeometry.triangulate(listOf(a,b)) ?: continue
                    val pa=a.camera.project(world) ?: continue;val pb=b.camera.project(world) ?: continue
                    val error=max(hypot(pa.first-a.xy.first,pa.second-a.xy.second),hypot(pb.first-b.xy.first,pb.second-b.xy.second))
                    if(error<=2)edges.add(Edge(error,i,ka,j,kb))
                }
            }
            // A track may contain only one keypoint from each camera (repeated-texture ambiguity).
            val parent=mutableMapOf<Pair<Int,Int>,Pair<Int,Int>>()
            val members=mutableMapOf<Pair<Int,Int>,MutableMap<Int,Int>>()
            fun root(node:Pair<Int,Int>):Pair<Int,Int> {
                if(node !in parent) {parent[node]=node;members[node]=mutableMapOf(node.first to node.second)}
                var r=node
                while(parent.getValue(r)!=r)r=parent.getValue(r)
                var p=node
                while(parent.getValue(p)!=p) {val next=parent.getValue(p);parent[p]=r;p=next}
                return r
            }
            for(e in edges.sortedBy {it.error}) {
                val a=root(Pair(e.a,e.ka));val b=root(Pair(e.b,e.kb));if(a==b)continue
                val ma=members.getValue(a);val mb=members.getValue(b)
                if(ma.any {(frame,k)->mb[frame]!=null&&mb[frame]!=k})continue
                parent[b]=a;ma.putAll(mb);members.remove(b)
            }
            val stable=members.values.mapNotNull {m->ArMultiviewGeometry.stable(m.entries.sortedBy {it.key}.map {observation(it.key,it.value)})}
                .sortedWith(compareByDescending<ArMultiviewGeometry.Point> {it.views}.thenBy {it.heldoutPx}.thenBy {it.shiftMm}.thenBy {it.reprojectionPx})
            return WorldTracks(images.map {it.camera},stable,maxBaseline,(System.nanoTime()-started)/1_000_000)
        }finally {images.forEach {it.descriptors.release()};sift.clear();matcher.clear()}
    }
}
