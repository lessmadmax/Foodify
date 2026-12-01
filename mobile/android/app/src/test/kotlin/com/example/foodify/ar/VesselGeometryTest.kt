package com.example.foodify.ar

import org.junit.Test
import org.junit.Assert.*

class VesselGeometryTest {
    private val food=listOf(listOf(Pair(.43,.43),Pair(.57,.43),Pair(.57,.57),Pair(.43,.57)))
    @Test fun promptsAreAutomaticBoundedAndOutsideFood() {
        val prompts=VesselGeometry.prompts(food)
        assertTrue(prompts.size in 1..15)
        for(p in prompts) {assertTrue(p.size<=SamGeometry.MAX_POINTS);assertTrue(p.any {it.third==1})
            assertTrue(p.filter {it.third==1}.none {ArVolume.mask(it.first,it.second,food)})}
    }
    private fun circle(hole:Boolean=false)=BooleanArray(200*200) {i->val x=(i%200+.5)/200;val y=(i/200+.5)/200
        (x-.5)*(x-.5)+(y-.5)*(y-.5)<.3*.3 && (!hole||!ArVolume.mask(x,y,food))}
    @Test fun plateMaskProducesOrderedRimAndFillsOccludedFoodHole() {
        for(hole in listOf(false,true)) {
            val c=VesselGeometry.candidate(circle(hole),200,200,food,.95)!!
            assertTrue(c.rim.size in 8..24);assertTrue(c.foodCoverage>=.95)
            assertTrue(c.rim.maxOf {it.first}>.78 && c.rim.minOf {it.first}<.22)
            val turns=c.rim.indices.map {i-> val a=c.rim[i];val b=c.rim[(i+1)%c.rim.size];val d=c.rim[(i+2)%c.rim.size]
                (b.first-a.first)*(d.second-b.second)-(b.second-a.second)*(d.first-b.first)}
            assertTrue(turns.all {it>0}||turns.all {it<0})
        }
    }
    @Test fun tableFoodOnlyWrongObjectAndLowScoreAreRejected() {
        assertNull(VesselGeometry.candidate(BooleanArray(40000){true},200,200,food,.99))
        val foodOnly=BooleanArray(40000) {ArVolume.mask((it%200+.5)/200,(it/200+.5)/200,food)}
        assertNull(VesselGeometry.candidate(foodOnly,200,200,food,.99))
        assertNull(VesselGeometry.candidate(circle(),200,200,food,.1))
        val shifted=BooleanArray(40000) {i->val x=(i%200+.5)/200;val y=(i/200+.5)/200;(x-.2)*(x-.2)+(y-.2)*(y-.2)<.12*.12}
        assertNull(VesselGeometry.candidate(shifted,200,200,food,.99))
    }
    @Test fun rejectionsNameTheFailedCheck() {
        VesselGeometry.evaluate(circle(),200,200,food,.1).second.let {assertTrue(it,it.startsWith("IOU:"))}
        VesselGeometry.evaluate(BooleanArray(40000){true},200,200,food,.99).second.let {assertTrue(it,it.startsWith("SIZE:"))}
        val foodOnly=BooleanArray(40000) {ArVolume.mask((it%200+.5)/200,(it/200+.5)/200,food)}
        // Food-only mask is ~2% of the photo here, so the size check may fire first.
        VesselGeometry.evaluate(foodOnly,200,200,food,.99).second.let {assertTrue(it,it.substringBefore(':') in setOf("FOOD_ONLY","SIZE"))}
        // Elongated object around the food (e.g. a tray): not a round vessel.
        val tray=BooleanArray(40000) {i->val x=(i%200+.5)/200;val y=(i/200+.5)/200;(x-.5)*(x-.5)/(.4*.4)+(y-.5)*(y-.5)/(.12*.12)<1}
        VesselGeometry.evaluate(tray,200,200,food,.99).second.let {assertTrue(it,it.startsWith("ASPECT:"))}
        assertEquals("OK",VesselGeometry.evaluate(circle(),200,200,food,.95).second)
    }}
