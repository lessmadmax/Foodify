package com.example.foodify.ar

import kotlin.math.*

/** Collection quality is separate from successful depth/weight inference. No raw-depth coverage gate. */
object ArCapturePolicy {
    const val VERSION="measurement_capture_v2"
    data class Sample(val id:String,val tracking:Boolean,val tilt:Double,val speed:Double?,
                      val frameNs:Long,val imageNs:Long,val translationMm:ArVolume.V,val pointCount:Int=0)
    data class Collection(val frames:List<Sample>,val baselineMm:Double)
    fun maySave(tilt:Double,speed:Double?)=tilt.isFinite()&&tilt in 0.0..ArGuidance.MAX_TILT_DEGREES&&
        (speed==null||speed.isFinite()&&speed in ArGuidance.MIN_SPEED_MPS..ArGuidance.MAX_SPEED_MPS)
    fun check(samples:List<Sample>):Collection {
        val seen=mutableSetOf<Long>()
        val usable=samples.filter {s->s.tracking&&maySave(s.tilt,s.speed)&&s.frameNs>0&&s.imageNs>0&&
            abs(s.frameNs.toDouble()-s.imageNs)/1e6<=50&&seen.add(s.imageNs)&&
            listOf(s.translationMm.x,s.translationMm.y,s.translationMm.z).all {it.isFinite()}}
        require(usable.size>=5) {"[CAPTURE_FRAMES] 수평·속도·사진 시각 검사를 통과한 사진 ${usable.size}장(필요 5장). 천천히 이동하며 다시 촬영해 주세요."}
        val baseline=usable.maxOf {a->usable.maxOf {b->(a.translationMm-b.translationMm).length()}}
        require(baseline>=5) {"[CAPTURE_BASELINE] 카메라 위치 변화 ${"%.1f".format(java.util.Locale.ROOT,baseline)}mm(현재 복원 경로의 최소 기준 5mm). 같은 위치의 사진만으로는 크기를 검증할 수 없습니다."}
        // Zero ARCore points is a warning, not a blanket rejection: contours may still be usable.
        return Collection(usable,baseline)
    }
    fun exportable(quality:Map<String,Any?>,purpose:String)=quality["version"]==VERSION&&quality["status"]=="PASS"&&quality["purpose"]==purpose
}
