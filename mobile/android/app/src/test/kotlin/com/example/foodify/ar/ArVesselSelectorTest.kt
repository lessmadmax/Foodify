package com.example.foodify.ar

import org.junit.Test
import org.junit.Assert.*
import kotlin.math.*

class ArVesselSelectorTest {
    private val corners=doubleArrayOf(0.0,0.0,1.0,0.0,0.0,1.0,1.0,1.0)
    private val food=listOf(listOf(.4 to .4,.6 to .4,.6 to .6,.4 to .6))
    private val rim=List(12) {i->val a=2*PI*i/12;(.5+.3*cos(a)) to (.5+.3*sin(a))}
    private val soupBottom=300+ArVessel.depthsCm.getValue("soup_bowl")*10
    private val detection=ArVessel.Detection("soup_bowl","high",rim,"mobile_sam_outer_boundary")
    private fun frame():ArVolume.Frame {
        val depth=IntArray(160*120) {i->if(ArVolume.mask((i%160+.5)/160,(i/160+.5)/120,food))310 else 300}
        return ArVolume.Frame(160,120,depth,IntArray(depth.size){255},640,480,600.0,600.0,320.0,240.0,
            corners,corners,true,1000000000,1000000000,1000000000,1000000000,true)
    }
    @Test fun failedFusionDoesNotDiscardValidOriginal() {
        val good=frame();val bad=good.copy(confidence=IntArray(good.depth.size))
        val result=ArVesselSelector.select(listOf(ArVesselSelector.Candidate("fused",bad),ArVesselSelector.Candidate("single:frame-02",good)),food,detection)
        val r=result["vesselReference"] as Map<*,*>
        assertEquals("single:frame-02",r["selectedCandidate"])
        assertEquals(2,r["candidateCount"]);assertEquals(1,r["validCandidateCount"])
        assertEquals(soupBottom,(result["vesselReference"] as Map<*,*>)["bottomDistanceMm"] as Double,.01)
    }
    @Test fun morePointsDoNotBeatCleanerPlane() {
        val f=frame()
        val sparse=f.copy(confidence=IntArray(f.depth.size){if(it%3==0)255 else 0})
        val noisy=f.copy(depth=IntArray(f.depth.size){i->f.depth[i]+(i%5-2)})
        val a=ArVessel.scale(sparse,food,detection)["vesselReference"] as Map<*,*>
        val b=ArVessel.scale(noisy,food,detection)["vesselReference"] as Map<*,*>
        assertTrue((a["rimSamples"] as Int)<(b["rimSamples"] as Int))
        val result=ArVesselSelector.select(listOf(ArVesselSelector.Candidate("fused",noisy),ArVesselSelector.Candidate("single:frame-02",sparse)),food,detection)
        assertEquals("single:frame-02",(result["vesselReference"] as Map<*,*>)["selectedCandidate"])
    }
    @Test fun allFailedCandidatesKeepReasonsAndCounts() {
        val f=frame();val bad=f.copy(confidence=IntArray(f.depth.size))
        val error=assertThrows(IllegalArgumentException::class.java) {
            ArVesselSelector.select(listOf(ArVesselSelector.Candidate("single:frame-02",bad),ArVesselSelector.Candidate("fused",bad)),food,detection)
        }
        assertTrue(error.message!!.contains("[NO_VALID_CANDIDATE]"))
        assertTrue(error.message!!.contains("single:frame-02 [RIM_POINT_COUNT]: 깊이 점 0개"))
        assertTrue(error.message!!.contains("fused [RIM_POINT_COUNT]"))
    }
    @Test fun oldDepthCannotBecomeSingleCandidate() {
        val f=frame();val pose=ArFusion.Pose(doubleArrayOf(0.0,0.0,0.0),doubleArrayOf(0.0,0.0,0.0,1.0))
        val ref=ArFusion.Observation("frame-02",f,pose)
        val stale=ref.copy(id="frame-00",frame=f.copy(frameNs=3000000000,confidenceNs=3000000000,imageNs=3000000000))
        val result=ArVesselSelector.scale(ref,listOf(stale,ref),food,detection)
        assertEquals(2,(result["vesselReference"] as Map<*,*>)["candidateCount"])
        assertThrows(IllegalArgumentException::class.java) {ArVesselSelector.scale(ref,listOf(stale),food,detection)}
    }
    @Test fun otherOriginalIsEvaluatedInReferencePhotoCoordinates() {
        val f=frame();val pose=ArFusion.Pose(doubleArrayOf(0.0,0.0,0.0),doubleArrayOf(0.0,0.0,0.0,1.0))
        val ref=ArFusion.Observation("frame-02",f,pose)
        val other=ref.copy(id="frame-01",pose=ArFusion.Pose(doubleArrayOf(.005,0.0,0.0),pose.quaternion))
        val result=ArVesselSelector.scale(ref,listOf(other),food,detection)
        assertEquals(soupBottom,(result["vesselReference"] as Map<*,*>)["bottomDistanceMm"] as Double,.01)
        assertEquals("single:frame-01",(result["vesselReference"] as Map<*,*>)["selectedCandidate"])
    }
    @Test fun badMappingInAnotherFrameDoesNotDiscardHealthyOriginal() {
        val f=frame();val pose=ArFusion.Pose(doubleArrayOf(0.0,0.0,0.0),doubleArrayOf(0.0,0.0,0.0,1.0))
        val ref=ArFusion.Observation("frame-02",f,pose)
        val bad=ref.copy(id="frame-01",frame=f.copy(frameNs=1100000000,depthNs=1100000000,
            confidenceNs=1100000000,imageNs=1100000000,source=DoubleArray(8)))
        val result=ArVesselSelector.scale(ref,listOf(bad,ref),food,detection)
        val r=result["vesselReference"] as Map<*,*>
        assertEquals("single:frame-02",r["selectedCandidate"])
        assertEquals(3,r["candidateCount"]);assertEquals(1,r["validCandidateCount"])
    }
}
