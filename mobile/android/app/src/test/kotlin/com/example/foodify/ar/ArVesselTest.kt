package com.example.foodify.ar

import org.junit.Test
import org.junit.Assert.*
import kotlin.math.*

class ArVesselTest {
    private val corners=doubleArrayOf(0.0,0.0,1.0,0.0,0.0,1.0,1.0,1.0)
    private val rim=List(12) {i-> val a=2*PI*i/12;Pair(.5+.3*cos(a),.5+.3*sin(a))}
    private val food=listOf(listOf(Pair(.4,.4),Pair(.6,.4),Pair(.6,.6),Pair(.4,.6)))
    private val vessel=ArVessel.Detection("soup_bowl","high",rim)
    private fun frame(foodDepth:Int=310):ArVolume.Frame {
        val depths=IntArray(160*120) {i-> val u=(i%160+.5)/160;val v=(i/160+.5)/120
            if(ArVolume.mask(u,v,food))foodDepth else 300}
        return ArVolume.Frame(160,120,depths,IntArray(depths.size){255},640,480,600.0,600.0,320.0,240.0,
            corners,corners,true,1000000000,1000000000,1000000000,1000000000,true)
    }
    @Test fun rimAndDefaultDepthProduceBottomNotRimHeight() {
        val r=ArVessel.scale(frame(),food,vessel)
        assertEquals(330.0,r["distanceMm"] as Double,.01)
        assertEquals(2.0,r["measuredHeightCm"] as Double,.01)
        assertEquals(3.0,(r["vesselReference"] as Map<*,*>)["internalDepthCm"])
        val plate=ArVessel.scale(frame(),food,vessel.copy(type="flat_plate"))
        assertEquals(308.0,plate["distanceMm"] as Double,.01)
    }
    @Test fun missingRimDepthDoesNotUseTableAsBottom() {
        val f=frame();val error=assertThrows(IllegalArgumentException::class.java) {
            ArVessel.scale(f.copy(confidence=IntArray(f.depth.size)),food,vessel)
        }
        assertTrue(error.message!!.contains("[RIM_POINT_COUNT]"))
        assertTrue(error.message!!.contains("깊이 점 0개"))
        assertTrue(error.message!!.contains("최종 필요: 12개 이상·8구간 이상"))
    }
    @Test fun concentratedFeaturesExplainSpreadFailure() {
        val f=frame();val (u,v)=rim.first()
        val point=ArVolume.V((u*640-320)/600*300,(v*480-240)/600*300,300.0)
        val error=assertThrows(IllegalArgumentException::class.java) {
            ArVessel.scale(f.copy(confidence=IntArray(f.depth.size)),food,vessel,List(15){point})
        }
        assertTrue(error.message!!.contains("[RIM_POINT_SPREAD]"))
        assertTrue(error.message!!.contains("특징점 15개·1/12구간"))
    }
    private fun edgeFeatures(outside:Boolean=false):List<ArVolume.V> = rim.indices.flatMap {i->
        val a=rim[i];val b=rim[(i+1)%rim.size]
        listOf(.4,.6).map {t->
            val sign=if(outside)1.01 else .99
            val u=.5+((a.first*(1-t)+b.first*t)-.5)*sign
            val v=.5+((a.second*(1-t)+b.second*t)-.5)*sign
            ArVolume.V((u*640-320)/600*300,(v*480-240)/600*300,300.0)
        }
    }
    @Test fun pointsBetweenVerticesNowMeasureTheRim() {
        val f=frame();val points=edgeFeatures()
        // All points lie between vertices and outside the former 5.12px vertex circles.
        assertTrue(points.all {p->rim.minOf {r->hypot((p.x/p.z*600+320)-r.first*640,(p.y/p.z*600+240)-r.second*480)}>5.12})
        val r=ArVessel.scale(f.copy(confidence=IntArray(f.depth.size)),food,vessel,points)
        assertEquals(330.0,r["distanceMm"] as Double,.01)
        val ref=r["vesselReference"] as Map<*,*>
        assertEquals("inner_perimeter_band_v1",ref["rimSampling"])
        assertEquals(12,ref["rimSupportedSectors"])
        assertEquals(12,ref["rimInlierSectors"])
    }
    @Test fun pointsOutsideVesselAreNotUsedAsRim() {
        val f=frame()
        val error=assertThrows(IllegalArgumentException::class.java) {
            ArVessel.scale(f.copy(confidence=IntArray(f.depth.size)),food,vessel,edgeFeatures(outside=true))
        }
        assertTrue(error.message!!.contains("[RIM_POINT_COUNT]"))
        assertTrue(error.message!!.contains("현재 특징점 0개"))
    }
    @Test fun outliersCannotSupplyMissingPlaneSectors() {
        val f=frame();val points=edgeFeatures()
        val supported=points.take(14)+points.take(6)
        val outliers=listOf(14,16,18,20).map {i->points[i]*1.1}
        val error=assertThrows(IllegalArgumentException::class.java) {
            ArVessel.scale(f.copy(confidence=IntArray(f.depth.size)),food,vessel,supported+outliers)
        }
        assertTrue(error.message!!.contains("[RIM_PLANE_SPREAD]"))
    }
    @Test fun trackingFailureIsDistinctFromMissingPoints() {
        val error=assertThrows(IllegalArgumentException::class.java) {ArVessel.scale(frame().copy(tracking=false),food,vessel)}
        assertTrue(error.message!!.contains("[AR_TRACKING]"))
    }
    @Test fun tiltedPlaneExplainsMeasuredQualityFailure() {
        val f=frame()
        val depths=IntArray(f.depth.size) {i->
            val u=(i%f.width+.5)/f.width
            (300/(1-tan(Math.toRadians(15.0))*(u*640-320)/600)).roundToInt()
        }
        val error=assertThrows(IllegalArgumentException::class.java) {ArVessel.scale(f.copy(depth=depths),food,vessel)}
        assertTrue(error.message!!.contains("[RIM_PLANE_QUALITY]"))
        assertTrue(error.message!!.contains("기준면 기울기"))
        assertTrue(error.message!!.contains("허용 10° 이하"))
    }
    @Test fun missingFoodDepthDoesNotInventMeasuredHeight() {
        val r=ArVessel.scale(frame(0),food,vessel)
        assertNull(r["measuredHeightCm"])
        assertEquals(330.0,r["distanceMm"] as Double,.01)
    }
    @Test fun foodOutsideDetectedVesselIsRejected() {
        val wrong=listOf(listOf(Pair(.01,.01),Pair(.1,.01),Pair(.1,.1),Pair(.01,.1)))
        val error=assertThrows(IllegalArgumentException::class.java) {ArVessel.scale(frame(),wrong,vessel)}
        assertTrue(error.message!!.contains("[FOOD_OUTSIDE_RIM]"))
    }
    @Test fun lowConfidenceAndCrossedRimAreRejected() {
        assertFalse(ArVessel.eligible(vessel.copy(confidence="low")))
        assertThrows(IllegalArgumentException::class.java) {ArVessel.scale(frame(),food,vessel.copy(rim=rim.reversed().chunked(2).flatten().sortedBy {it.first}))}
    }
}
