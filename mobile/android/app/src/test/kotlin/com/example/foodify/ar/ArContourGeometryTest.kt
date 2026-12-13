package com.example.foodify.ar

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class ArContourGeometryTest {
    private fun camera(i:Int,stationary:Boolean=false)=ArMultiviewGeometry.Camera("frame-0$i",
        ArFusion.Pose(doubleArrayOf(if(stationary)0.0 else (i-2)*.02,if(stationary)0.0 else (i%2)*.012,0.0),doubleArrayOf(0.0,0.0,0.0,1.0)),640,480,530.0,530.0,320.0,240.0)
    private val reference=camera(2)
    private fun views(stationary:Boolean=false):List<ArContourGeometry.View> {
        val c=ArVolume.V(5.0,-8.0,500.0);val n=ArVolume.V(.03,-.02,-1.0).let {it*(1/it.length())}
        val u=ArVolume.V(1.0,0.0,.03).let {it*(1/it.length())};val v=n.cross(u)
        return (0..5).map {i->val camera=camera(i,stationary)
            fun project(p:ArVolume.V)=camera.project(reference.pose.world(p))!!
            val points=List(72) {j->val a=2*PI*j/72;project(c+u*(80*cos(a))+v*(80*sin(a)))}
            ArContourGeometry.View(camera,points,project(c),80.0/500*530)
        }
    }
    @Test fun circularOutlinesRecoverMetricPlaneWithoutSurfaceFeatures() {
        val r=ArContourGeometry.reconstruct(views(),reference)
        assertEquals(500.0,r.center.z,.05);assertEquals(80.0,r.radiusMm,.05)
        assertTrue(r.maxCenterChangeMm<.05);assertTrue(r.maxHeldoutP95Px<.01)
        assertEquals(24,r.boundary().size);assertFalse(r.evidence()["floorDepthInferred"] as Boolean)
    }
    @Test fun stationaryCamerasCannotDetermineMetricScale() {
        val e=assertThrows(IllegalArgumentException::class.java) {ArContourGeometry.reconstruct(views(true),reference)}
        assertTrue(e.message!!.contains("[CONTOUR_BASELINE]"))
    }
    @Test fun fiveIndependentViewsAreRequired() {
        assertThrows(IllegalArgumentException::class.java) {ArContourGeometry.reconstruct(views().take(4),reference)}
    }
    @Test fun inconsistentOutlineIsRejectedRatherThanForcingPlane() {
        val views=views().toMutableList();val old=views.last();views[views.lastIndex]=old.copy(points=old.points.map {it.first+12 to it.second})
        assertThrows(IllegalArgumentException::class.java) {ArContourGeometry.reconstruct(views,reference)}
    }
    @Test fun circularRimDoesNotInventUnobservedFloor() {
        val r=ArContourGeometry.reconstruct(views(),reference)
        val e=assertThrows(IllegalArgumentException::class.java) {ArVessel.scanEmpty(640,480,530.0,530.0,320.0,240.0,r.boundary(),emptyList(),contour=r)}
        assertTrue(e.message!!.contains("[FLOOR_POINT_COUNT]"));assertTrue(e.message!!.contains("기준면은 확보"))
    }
    @Test fun contourPlaneMeasuresOnlyIndependentlyObservedFloor() {
        val r=ArContourGeometry.reconstruct(views(),reference)
        val u=ArVolume.V(1.0,0.0,-r.normal.x/r.normal.z).let {it*(1/it.length())};val v=r.normal.cross(u)
        val floor=List(16) {i->r.center+u*((i%4-1.5)*9)+v*((i/4-1.5)*9)-r.normal*37.0}
        val scan=ArVessel.scanEmpty(640,480,530.0,530.0,320.0,240.0,r.boundary(),floor,contour=r)
        assertEquals(37.0,scan["depthMm"] as Double,.01)
        assertEquals("circle_contour_pose_v1",scan["rimMethod"])
        assertFalse(scan.containsKey("rimRmseMm"));assertFalse(scan.containsKey("rimSamples"))
    }
    @Test fun edgeLayerAssociationDoesNotAlwaysSelectLargestOutlineInEachPhoto() {
        val good=views()
        val candidates=good.mapIndexed {i,v->
            val bad=v.copy(points=v.points.map {(x,y)->x+(if(i%2==0)10 else -10) to y},radiusPixels=v.radiusPixels+3)
            if(i%2==0)listOf(bad,v)else listOf(v,bad)}
        val (result,selected)=ArContourGeometry.reconstructCandidates(candidates,reference)
        assertEquals(80.0,result.radiusMm,.05)
        assertEquals(good,selected)
    }
    @Test fun candidateAssociationCannotMakeInconsistentPhotosValid() {
        val bad=views().mapIndexed {i,v->v.copy(points=v.points.map {it.first+i*i*4 to it.second})}
        assertThrows(IllegalArgumentException::class.java) {ArContourGeometry.reconstructCandidates(bad.map {listOf(it)},reference)}
    }
    @Test fun oneEdgePerPhotoUsesTheSameValidatedPlane() {
        val observations=views()
        val direct=ArContourGeometry.reconstruct(observations,reference)
        val (associated,selected)=ArContourGeometry.reconstructCandidates(observations.map {listOf(it)},reference)
        assertEquals(direct,associated)
        assertEquals(observations,selected)
    }
    @Test fun twoDifferentConsistentObjectsAreRejectedAsAmbiguous() {
        val candidates=views().map {v->listOf(v,v.copy(points=v.points.map {it.first+20 to it.second},center=v.center.first+20 to v.center.second))}
        val error=assertThrows(IllegalArgumentException::class.java) {ArContourGeometry.reconstructCandidates(candidates,reference)}
        assertTrue(error.message!!.contains("[CONTOUR_AMBIGUOUS]"))
    }
}
