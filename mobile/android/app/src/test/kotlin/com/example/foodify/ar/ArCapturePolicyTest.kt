package com.example.foodify.ar

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class ArCapturePolicyTest {
    private fun samples()=List(6) {i->ArCapturePolicy.Sample("frame-$i",true,3.0,.03,
        1_000_000_000L+i*500_000_000L,1_000_000_000L+i*500_000_000L,ArVolume.V(i*6.0,0.0,0.0),0)}
    @Test fun zeroArPointsDoNotBlockContourPath() {
        val result=ArCapturePolicy.check(samples())
        assertEquals(6,result.frames.size);assertEquals(30.0,result.baselineMm,1e-9)
    }
    @Test fun repeatedPhotoCannotCountAsMultipleViews() {
        val error=assertThrows(IllegalArgumentException::class.java) {ArCapturePolicy.check(samples().map {it.copy(imageNs=1_000_000_000L)})}
        assertTrue(error.message!!.contains("CAPTURE_FRAMES"))
    }
    @Test fun noMovementFailsEvenWithManyPoints() {
        val error=assertThrows(IllegalArgumentException::class.java) {ArCapturePolicy.check(samples().map {it.copy(translationMm=ArVolume.V(0.0,0.0,0.0),pointCount=1000)})}
        assertTrue(error.message!!.contains("CAPTURE_BASELINE"))
    }
    @Test fun badTrackingTiltSpeedOrTimeCannotPass() {
        val transforms:List<(ArCapturePolicy.Sample)->ArCapturePolicy.Sample> = listOf(
            {it.copy(tracking=false)},{it.copy(tilt=11.0)},{it.copy(speed=.2)},
            {it.copy(speed=0.0)},{it.copy(imageNs=it.frameNs-51_000_000L)},
            {it.copy(translationMm=ArVolume.V(Double.NaN,0.0,0.0))})
        transforms.forEach {change->assertThrows(IllegalArgumentException::class.java) {ArCapturePolicy.check(samples().map(change))}}
    }
    @Test fun exportRequiresCurrentPassForSamePurpose() {
        val quality=mapOf("version" to ArCapturePolicy.VERSION,"status" to "PASS","purpose" to "empty_vessel")
        assertTrue(ArCapturePolicy.exportable(quality,"empty_vessel"))
        assertFalse(ArCapturePolicy.exportable(quality,"food_measurement"))
        assertFalse(ArCapturePolicy.exportable(quality+mapOf("status" to "FAIL"),"empty_vessel"))
        assertFalse(ArCapturePolicy.exportable(quality+mapOf("version" to "old"),"empty_vessel"))
        assertFalse(ArCapturePolicy.exportable(emptyMap(),"empty_vessel"))
    }
    private val rim=List(12) {i->val a=2*PI*i/12;.5+.3*cos(a) to .5+.3*sin(a)}
    private fun points()=rim.indices.flatMap {i->val a=rim[i];val b=rim[(i+1)%rim.size]
        listOf(.3,.7).map {t->val u=.5+(a.first*(1-t)+b.first*t-.5)*.99;val v=.5+(a.second*(1-t)+b.second*t-.5)*.99
            ArVolume.V((u*640-320)/600*300,(v*480-240)/600*300,300.0)}}
    private val food=listOf(listOf(.4 to .4,.6 to .4,.6 to .6,.4 to .6))
    private val corners=doubleArrayOf(0.0,0.0,1.0,0.0,0.0,1.0,1.0,1.0)
    private val frame=ArVolume.Frame(2,2,IntArray(4),IntArray(4),640,480,600.0,600.0,320.0,240.0,corners,corners,true,1,0,0,1)
    private val detection=ArVessel.Detection("flat_plate","high",rim)
    private fun surface()=List(16) {i->val u=.43+(i%4)*.04;val v=.43+(i/4)*.04
        ArVolume.V((u*640-320)/600*305,(v*480-240)/600*305,305.0)}
    @Test fun distributedRimAndSurfacePassRealGeometryChecks() {
        val result=ArVessel.scale(frame,food,detection,reconstructed=points()+surface(),geometryOnly=true)
        assertEquals("multiview_geometry",result["path"])
        assertFalse(result.containsKey("measuredHeightCm"))
        assertEquals(false,result["volumeValidated"])
    }
    @Test fun backgroundOrConcentratedPointsDoNotCertifyRim() {
        for(p in listOf(List(100){ArVolume.V(0.0,0.0,300.0)},List(100){points().first()})) {
            assertThrows(IllegalArgumentException::class.java) {ArVessel.scale(frame,food,detection,reconstructed=p,geometryOnly=true)}
        }
    }
    @Test fun goodRimWithoutSurfaceFails() {
        val error=assertThrows(IllegalArgumentException::class.java) {ArVessel.scale(frame,food,detection,reconstructed=points(),geometryOnly=true)}
        assertTrue(error.message!!.contains("CAPTURE_SURFACE"))
    }
}
