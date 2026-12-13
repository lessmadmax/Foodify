package com.example.foodify.ar

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class ArRimEdgesTest {
    private val seed=ArRimEdges.Ellipse(320.0,240.0,100.0,96.0,.17)
    private fun ring(q:ArRimEdges.Ellipse=seed,from:Int=0,to:Int=360)= (from until to).map {i->
        val t=Math.toRadians(i.toDouble());val x=q.a*cos(t);val y=q.b*sin(t)
        val nx=cos(t)/q.a;val ny=sin(t)/q.b
        ArRimEdges.Edge(q.x+cos(q.angle)*x-sin(q.angle)*y,q.y+sin(q.angle)*x+cos(q.angle)*y,
            cos(q.angle)*nx-sin(q.angle)*ny,sin(q.angle)*nx+cos(q.angle)*ny)}
    @Test fun recoversEllipseFromActualObservedEdges() {
        val edges=ring();val result=ArRimEdges.refine(edges,seed)!!
        assertEquals(seed.radius,result.ellipse.radius,.01)
        assertEquals(seed.x,result.ellipse.x,.01);assertEquals(seed.y,result.ellipse.y,.01)
        assertTrue(result.observed.all {it in edges});assertTrue(result.supportedBins>=32)
        assertEquals(false,result.evidence()["interpolatedObservations"])
    }
    @Test fun rejectsMissingHalfOfRim() {assertNull(ArRimEdges.refine(ring(from=0,to=180),seed))}
    @Test fun smallBreakDoesNotRequireInventingEdgePoints() {
        val edges=ring().filterIndexed {i,_->i !in 60..72}
        val result=ArRimEdges.refine(edges,seed)!!
        assertTrue(result.observed.all {it in edges});assertTrue(result.maxHeldoutPx<.1)
    }
    @Test fun internalPaintDoesNotReplaceVisibleOuterEdge() {
        val paint=ring(seed.copy(a=94.0,b=90.0))+ring(seed.copy(a=84.0,b=80.0))
        val result=ArRimEdges.refine(ring()+paint,seed)!!
        assertEquals(seed.radius,result.ellipse.radius,.1)
    }
    @Test fun onlyInternalPaintIsNotAnOuterRim() {
        assertNull(ArRimEdges.refine(ring(seed.copy(a=93.0,b=89.0)),seed))
    }
    @Test fun tangentTextureDoesNotCountAsNormalBoundaryEvidence() {
        val edges=ring().map {it.copy(gx=-it.gy,gy=it.gx)}
        assertNull(ArRimEdges.refine(edges,seed))
    }
    @Test fun degenerateSeedsDoNotProduceGeometry() {
        assertNull(ArRimEdges.refine(ring(),seed.copy(a=0.0)))
        assertNull(ArRimEdges.refine(emptyList(),seed))
    }
}
