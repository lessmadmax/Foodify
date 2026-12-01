package com.example.foodify.ar

import org.junit.Assert.*
import org.junit.Test

class ArMultiviewGeometryTest {
    private fun camera(i:Int,translation:DoubleArray=doubleArrayOf(i*.03,0.0,0.0),quaternion:DoubleArray=doubleArrayOf(0.0,0.0,0.0,1.0))=
        ArMultiviewGeometry.Camera("frame-0$i",ArFusion.Pose(translation,quaternion),640,480,430.0,430.0,320.0,240.0)
    private val point=ArVolume.V(20.0,30.0,-450.0)
    private fun observations()=(0..3).map {i->val c=camera(i);ArMultiviewGeometry.Observation(c,c.project(point)!!)}
    @Test fun metricScaleAndArAxesRecoverKnownPoint() {
        val result=ArMultiviewGeometry.stable(observations())!!
        assertEquals(point.x,result.world.x,1e-6);assertEquals(point.y,result.world.y,1e-6);assertEquals(point.z,result.world.z,1e-6)
        assertTrue(result.heldoutPx<1e-6);assertTrue(result.shiftMm<1e-6)
        assertEquals(0.0,ArMultiviewGeometry.epipolar(observations()[0],observations()[1]),1e-6)
    }
    @Test fun cameraRotationDoesNotChangeWorldCoordinates() {
        val views=(0..3).map {i->val q=if(i%2==0)doubleArrayOf(0.0,0.0,0.0,1.0) else doubleArrayOf(0.0,kotlin.math.sin(.04),0.0,kotlin.math.cos(.04))
            val c=camera(i,quaternion=q);ArMultiviewGeometry.Observation(c,c.project(point)!!)}
        assertEquals(point.z,ArMultiviewGeometry.stable(views)!!.world.z,1e-6)
    }
    @Test fun rotationOrInsufficientTranslationCannotInventScale() {
        val views=(0..3).map {i->val c=camera(i,doubleArrayOf(i*.0001,0.0,0.0));ArMultiviewGeometry.Observation(c,c.project(point)!!)}
        assertNull(ArMultiviewGeometry.stable(views))
    }
    @Test fun wrongCorrespondenceFailsEpipolarAndStability() {
        val views=observations().toMutableList();val o=views.last()
        views[3]=o.copy(xy=Pair(o.xy.first,o.xy.second+12))
        assertTrue(ArMultiviewGeometry.epipolar(views[0],views[3])>1.5)
        assertNull(ArMultiviewGeometry.stable(views))
    }
    @Test fun twoViewsAndDuplicateCamerasAreNotStableTracks() {
        assertNull(ArMultiviewGeometry.stable(observations().take(2)))
        assertNull(ArMultiviewGeometry.stable(listOf(observations()[0],observations()[1],observations()[1])))
    }
    @Test fun pointsBehindCameraAreRejected() {assertNull(camera(0).project(ArVolume.V(0.0,0.0,450.0)))}
}
