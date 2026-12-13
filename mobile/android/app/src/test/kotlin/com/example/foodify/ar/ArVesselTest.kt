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
    private val soupMm=ArVessel.depthsCm.getValue("soup_bowl")*10
    private val soupBottom=300+soupMm
    // Food surface is 10 mm below the rim, so the flat-bottom height is D-10 mm.
    private fun flatHeight(h:Double) {assertEquals((soupMm-10)/10,h,.01)}
    @Test fun rimAndDefaultDepthProduceBottomNotRimHeight() {
        val r=ArVessel.scale(frame(),food,vessel)
        assertEquals(soupBottom,(r["vesselReference"] as Map<*,*>)["bottomDistanceMm"] as Double,.01)
        flatHeight(r["measuredHeightCm"] as Double)
        assertEquals(soupMm/10,(r["vesselReference"] as Map<*,*>)["internalDepthCm"] as Double,1e-9)
        assertEquals("category_default_v2",(r["vesselReference"] as Map<*,*>)["depthBasis"])
        val plate=ArVessel.scale(frame(),food,vessel.copy(type="flat_plate"))
        assertEquals(308.0,(plate["vesselReference"] as Map<*,*>)["bottomDistanceMm"] as Double,.01)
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
        assertEquals(soupBottom,(r["vesselReference"] as Map<*,*>)["bottomDistanceMm"] as Double,.01)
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
        assertEquals(soupBottom,(r["vesselReference"] as Map<*,*>)["bottomDistanceMm"] as Double,.01)
    }
    private fun reconstructedFood(z:Double)=List(16) {i->
        val u=.42+(i%4)*.04;val v=.42+(i/4)*.04
        ArVolume.V((u*640-320)/600*z,(v*480-240)/600*z,z)
    }
    @Test fun multiviewRimAndSurfaceWorkWithoutDepthOrArcoreFeatures() {
        val f=frame().copy(confidence=IntArray(160*120),depth=IntArray(160*120))
        val r=ArVessel.scale(f,food,vessel,reconstructed=edgeFeatures()+reconstructedFood(310.0))
        assertEquals(soupBottom,(r["vesselReference"] as Map<*,*>)["bottomDistanceMm"] as Double,.01)
        flatHeight(r["measuredHeightCm"] as Double)
        assertEquals("MULTIVIEW",r["measuredHeightSource"])
        val reference=r["vesselReference"] as Map<*,*>
        assertEquals("MULTIVIEW",reference["rimSource"])
        assertEquals(10.24,reference["rimBandWidthPx"] as Double,.001)
        assertEquals(12,reference["rimInlierSectors"])
    }
    @Test fun multiviewMissingFoodSurfaceDoesNotBorrowDepth() {
        val r=ArVessel.scale(frame(),food,vessel,reconstructed=edgeFeatures())
        assertNull(r["measuredHeightCm"])
    }
    @Test fun contourRimUsesRegisteredDepthAndIndependentlyObservedFoodSurface() {
        val pose=ArFusion.Pose(doubleArrayOf(0.0,0.0,0.0),doubleArrayOf(0.0,0.0,0.0,1.0))
        val camera=ArMultiviewGeometry.Camera("frame-00",pose,640,480,600.0,600.0,320.0,240.0)
        val contour=ArContourGeometry.Result(camera,ArVolume.V(0.0,0.0,300.0),
            ArVolume.V(0.0,0.0,-1.0),90.0,6,.5,1.0,1.0,1.0,.5)
        val bowl=ArVessel.Registered("registered","회색 그릇",40.0,180.0,hist(5))
        val detection=vessel.copy(registered=listOf(bowl),appearance=hist(5))
        val result=ArVessel.scale(frame(0),food,detection,reconstructed=reconstructedFood(310.0),contour=contour)
        val reference=result["vesselReference"] as Map<*,*>
        assertEquals("CONTOUR",reference["rimSource"])
        assertEquals("registered",reference["registeredVesselId"])
        assertEquals(340.0,reference["bottomDistanceMm"] as Double,.01)
        assertEquals(3.0,result["measuredHeightCm"] as Double,.01)
        assertFalse(reference.containsKey("rimRmseMm"))
        val failure=assertThrows(IllegalArgumentException::class.java) {
            ArVessel.scale(frame(),food,detection,reconstructed=emptyList(),contour=contour)
        }
        assertTrue(failure.message!!.contains("[CAPTURE_SURFACE]"))
    }
    @Test fun multiviewRetainsBelowBottomGate() {
        val e=assertThrows(IllegalArgumentException::class.java) {
            ArVessel.scale(frame(),food,vessel,reconstructed=edgeFeatures()+reconstructedFood(soupBottom+10))
        }
        assertTrue(e.message!!.contains("[FOOD_BELOW_BOTTOM]"))
    }
    @Test fun foodOutsideDetectedVesselIsRejected() {
        val wrong=listOf(listOf(Pair(.01,.01),Pair(.1,.01),Pair(.1,.1),Pair(.01,.1)))
        val error=assertThrows(IllegalArgumentException::class.java) {ArVessel.scale(frame(),wrong,vessel)}
        assertTrue(error.message!!.contains("[FOOD_OUTSIDE_RIM]"))
    }
    @Test fun pixelGridCollinearRimPassesShapeCheck() {
        // 11/26 S23 capture: points 9-11 and 17-19 lie exactly on pixel-grid lines.
        val captured=listOf(.40625 to .5833333333333334,.4140625 to .5520833333333334,.41796875 to .5416666666666666,
            .4453125 to .4895833333333333,.46484375 to .4739583333333333,.4921875 to .4583333333333333,.5078125 to .453125,
            .54296875 to .453125,.5859375 to .46875,.59765625 to .4791666666666667,.62109375 to .5104166666666666,
            .6328125 to .5260416666666666,.6484375 to .5729166666666666,.6484375 to .6614583333333334,.64453125 to .6822916666666666,
            .6328125 to .7135416666666666,.62109375 to .734375,.6015625 to .7552083333333334,.578125 to .7708333333333334,
            .5703125 to .7760416666666666,.4921875 to .78125,.46484375 to .765625,.43359375 to .734375,.4140625 to .6927083333333334)
        val cleaned=ArVessel.dropCollinear(captured)
        assertEquals(22,cleaned.size)
        val plate=listOf(listOf(.5 to .55,.58 to .55,.58 to .7,.5 to .7))
        val error=runCatching {ArVessel.scale(frame(),plate,vessel.copy(rim=captured))}.exceptionOrNull()
        assertFalse(error?.message.orEmpty().contains("[RIM_SHAPE]"))
    }
    @Test fun concaveRimStillFailsAfterCollinearCleanup() {
        val dented=rim.mapIndexed {i,p-> if(i==3) Pair(.5+.15*cos(2*PI*3/12),.5+.15*sin(2*PI*3/12)) else p}
        val error=assertThrows(IllegalArgumentException::class.java) {ArVessel.scale(frame(),food,vessel.copy(rim=dented))}
        assertTrue(error.message!!.contains("[RIM_SHAPE]"))
    }
    @Test fun lowConfidenceAndCrossedRimAreRejected() {
        assertFalse(ArVessel.eligible(vessel.copy(confidence="low")))
        assertThrows(IllegalArgumentException::class.java) {ArVessel.scale(frame(),food,vessel.copy(rim=rim.reversed().chunked(2).flatten().sortedBy {it.first}))}
    }
    // 12-gon rim, radius 0.3 of a 640x480 photo at 300 mm (fx=fy=600): semi-axes 96 x 72 mm, area 3*96*72.
    private val rimDiameter=2*sqrt(3*96.0*72/PI)
    private fun hist(bin:Int)=DoubleArray(VesselAppearance.SIZE).also {it[bin]=1.0}
    @Test fun registeredVesselDepthReplacesCategoryDefault() {
        val bowl=ArVessel.Registered("v1","내 국그릇",45.0,rimDiameter,hist(5))
        val r=ArVessel.scale(frame(),food,vessel.copy(registered=listOf(bowl),appearance=hist(5)))
        val ref=r["vesselReference"] as Map<*,*>
        assertEquals(rimDiameter,ref["rimDiameterMm"] as Double,.5)
        assertEquals("v1",ref["registeredVesselId"]);assertEquals("registered_empty_scan_v1",ref["depthBasis"])
        assertEquals(345.0,ref["bottomDistanceMm"] as Double,.01)
        assertEquals(3.5,r["measuredHeightCm"] as Double,.01)
        assertEquals("vessel_rim_registered_depth",r["distanceSource"])
    }
    @Test fun sizeOrColourMismatchKeepsDefaultDepth() {
        val far=ArVessel.Registered("v1","큰 그릇",45.0,rimDiameter+30,hist(5))
        val other=ArVessel.Registered("v2","다른 색",45.0,rimDiameter,hist(9))
        for((list,reason) in listOf(listOf(far) to "no_size_match",listOf(other) to "appearance_mismatch")) {
            val ref=ArVessel.scale(frame(),food,vessel.copy(registered=list,appearance=hist(5)))["vesselReference"] as Map<*,*>
            assertNull(ref["registeredVesselId"]);assertEquals(soupBottom,ref["bottomDistanceMm"] as Double,.01)
            assertEquals(reason,(ref["registeredMatch"] as Map<*,*>)["reason"])
        }
    }
    @Test fun twoEquallyGoodRegisteredVesselsAreAmbiguous() {
        val a=ArVessel.Registered("a","A",45.0,rimDiameter,hist(5));val b=ArVessel.Registered("b","B",40.0,rimDiameter+2,hist(5))
        val m=ArVessel.match(rimDiameter,hist(5),listOf(a,b))
        assertNull(m["registered"]);assertEquals("ambiguous",m["reason"])
    }
    @Test fun appearanceHistogramUsesRimRingOnly() {
        val w=64;val h=48;val px=IntArray(w*h) {i->val u=(i%w+.5)/w;val v=(i/w+.5)/h
            val r=hypot((u-.5)*w,(v-.5)*h)/(.3*w);if(r<.7)0xFF0000FF.toInt() else 0xFFFFFFFF.toInt()}
        val circle=List(24) {i->val a=2*PI*i/24;Pair(.5+.3*cos(a),.5+.3*sin(a)*w/h)}
        val hist=VesselAppearance.histogram(px,w,h,circle)!!
        assertEquals(1.0,hist.sum(),1e-9)
        assertTrue(hist[VesselAppearance.SIZE-1]>.9) // white ring dominates; blue centre excluded
        assertEquals(1.0,VesselAppearance.similarity(hist,hist),1e-9)
    }
    private fun at(u:Double,v:Double,z:Double)=ArVolume.V((u*640-320)/600*z,(v*480-240)/600*z,z)
    @Test fun emptyScanMeasuresFloorBelowRimPlane() {
        val floor=List(16) {i->at(.45+(i%4)*.03,.45+(i/4)*.03,337.0)}
        val r=ArVessel.scanEmpty(640,480,600.0,600.0,320.0,240.0,rim,edgeFeatures()+floor)
        assertEquals(37.0,r["depthMm"] as Double,.01)
        assertEquals(rimDiameter,r["diameterMm"] as Double,.5)
        assertEquals(12,r["rimSupportedSectors"])
    }
    @Test fun emptyScanWithoutFloorPointsFails() {
        val e=assertThrows(IllegalArgumentException::class.java) {
            ArVessel.scanEmpty(640,480,600.0,600.0,320.0,240.0,rim,edgeFeatures())
        }
        assertTrue(e.message!!.contains("[FLOOR_POINT_COUNT]"))
    }    @Test fun registeredVesselWorksWithoutConfidentAiType() {
        val bowl=ArVessel.Registered("v1","내 국그릇",45.0,rimDiameter,hist(5))
        val unknown=vessel.copy(type="unknown",confidence="low",registered=listOf(bowl),appearance=hist(5))
        val ref=ArVessel.scale(frame(),food,unknown)["vesselReference"] as Map<*,*>
        assertEquals("v1",ref["registeredVesselId"]);assertEquals(345.0,ref["bottomDistanceMm"] as Double,.01)
        val e=assertThrows(IllegalArgumentException::class.java) {
            ArVessel.scale(frame(),food,unknown.copy(appearance=hist(9)))
        }
        assertTrue(e.message!!.contains("[REGISTERED_NO_MATCH]"))
        assertFalse(ArVessel.eligible(unknown.copy(registered=emptyList())))
    }}
