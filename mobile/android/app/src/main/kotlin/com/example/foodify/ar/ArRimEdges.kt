package com.example.foodify.ar

import java.util.Random
import kotlin.math.*

/** Consensus on observed outer-band edges. Ellipse predictions never become observations. */
object ArRimEdges {
    data class Edge(val x:Double,val y:Double,val gx:Double,val gy:Double)
    data class Ellipse(val x:Double,val y:Double,val a:Double,val b:Double,val angle:Double) {
        val radius get()=sqrt(a*b)
        fun error(p:Edge):Double {
            val co=cos(angle);val si=sin(angle);val u=(p.x-x)*co+(p.y-y)*si;val v=-(p.x-x)*si+(p.y-y)*co
            return abs(hypot(u/a,v/b)-1)*min(a,b)
        }
        fun aligned(p:Edge):Boolean {
            val co=cos(angle);val si=sin(angle);val u=((p.x-x)*co+(p.y-y)*si)/(a*a);val v=(-(p.x-x)*si+(p.y-y)*co)/(b*b)
            val nx=co*u-si*v;val ny=si*u+co*v
            val norm=hypot(nx,ny)*hypot(p.gx,p.gy)
            return norm>1e-9&&abs(nx*p.gx+ny*p.gy)/norm>=.85
        }
        fun boundary(count:Int=24)=List(count) {i->val t=2*PI*i/count;val u=a*cos(t);val v=b*sin(t)
            x+cos(angle)*u-sin(angle)*v to y+sin(angle)*u+cos(angle)*v}
    }
    data class Result(val ellipse:Ellipse,val observed:List<Edge>,val supportedBins:Int,val p95Px:Double,val maxHeldoutPx:Double) {
        fun evidence():Map<String,Any> = mapOf("method" to "outer_edge_consensus_v1","observedPoints" to observed.size,
            "supportedBins" to supportedBins,"totalBins" to 36,"p95Px" to p95Px,"maxHeldoutPx" to maxHeldoutPx,
            "interpolatedObservations" to false)
    }
    private fun solve(rows:List<DoubleArray>,values:List<Double>):DoubleArray? {
        if(rows.size<5)return null
        val m=Array(5) {i->DoubleArray(6) {j->if(j==5)rows.indices.sumOf {rows[it][i]*values[it]} else rows.sumOf {it[i]*it[j]}}}
        for(i in 0..4) {
            val pivot=(i..4).maxBy {abs(m[it][i])};if(abs(m[pivot][i])<1e-10)return null
            val temp=m[i];m[i]=m[pivot];m[pivot]=temp;val d=m[i][i]
            for(j in i..5)m[i][j]/=d
            for(k in 0..4)if(k!=i) {val f=m[k][i];for(j in i..5)m[k][j]-=f*m[i][j]}
        }
        return DoubleArray(5) {m[it][5]}
    }
    internal fun fit(points:List<Edge>,origin:Ellipse):Ellipse? {
        val scale=origin.radius
        val rows=points.map {p->val x=(p.x-origin.x)/scale;val y=(p.y-origin.y)/scale;doubleArrayOf(x*x,x*y,y*y,x,y)}
        val q=solve(rows,List(points.size){1.0})?:return null
        val aa=q[0];val bb=q[1]/2;val cc=q[2];val det=aa*cc-bb*bb
        if(aa<=0||cc<=0||det<=1e-9)return null
        val x=-(cc*q[3]-bb*q[4])/(2*det);val y=-(-bb*q[3]+aa*q[4])/(2*det)
        val k=1+aa*x*x+2*bb*x*y+cc*y*y;val delta=hypot(aa-cc,2*bb)
        val hi=(aa+cc+delta)/2;val lo=(aa+cc-delta)/2
        if(k<=0||lo<=0)return null
        return Ellipse(origin.x+x*scale,origin.y+y*scale,sqrt(k/hi)*scale,sqrt(k/lo)*scale,.5*atan2(2*bb,aa-cc))
            .takeIf {listOf(it.x,it.y,it.a,it.b,it.angle).all {v->v.isFinite()}}
    }
    private fun percentile(values:List<Double>,p:Double)=values.sorted()[((values.size-1)*p).roundToInt()]
    fun refine(edges:List<Edge>,seed:Ellipse,minRadius:Double=seed.radius*.98):Result? {
        if(seed.a<=8||seed.b<=8||!seed.radius.isFinite())return null
        val pool=edges.filter {seed.error(it)<=max(5.0,min(seed.a,seed.b)*.14)}
        if(pool.size<32)return null
        fun bin(e:Edge)=floor(((atan2(e.y-seed.y,e.x-seed.x)+2*PI)%(2*PI))/(2*PI)*36).toInt().coerceIn(0,35)
        val groups=pool.groupBy(::bin)
        fun valid(q:Ellipse)=min(q.a,q.b)/max(q.a,q.b)>=.7&&hypot(q.x-seed.x,q.y-seed.y)<=max(6.0,seed.radius*.1)&&
            q.radius>=minRadius&&q.radius/seed.radius in .85..1.15
        fun observed(q:Ellipse):List<Edge> = groups.toSortedMap().values.mapNotNull {group->
            group.asSequence().filter {q.aligned(it)}.minByOrNull {q.error(it)}?.takeIf {q.error(it)<=1.5}}
        val random=Random(20261207)
        val models=mutableListOf<Ellipse>()
        for(factor in listOf(.9,.95,1.0,1.05,1.1,1.15))models.add(seed.copy(a=seed.a*factor,b=seed.b*factor))
        repeat(300) {
            val start=random.nextInt(36);val sample=(0..4).mapNotNull {i->groups[(start+i*7)%36]?.let {it[random.nextInt(it.size)]}}
            if(sample.size==5)fit(sample,seed)?.let {models.add(it)}
        }
        val candidates=mutableListOf<Pair<Ellipse,List<Edge>>>()
        for(model in models) {
            if(!valid(model))continue
            var q=model;var failed=false
            repeat(3) {
                if(!failed) {
                    val points=observed(q)
                    val next=if(points.size>=28)fit(points,seed)else null
                    if(next==null||!valid(next))failed=true else q=next
                }
            }
            if(failed)continue
            val selected=observed(q);val bins=selected.map(::bin).sorted()
            if(bins.size<32)continue
            val gap=bins.indices.maxOf {(bins[(it+1)%bins.size]-bins[it]+36)%36}
            if(gap>3)continue
            if(candidates.none {abs(it.first.radius-q.radius)<.2&&hypot(it.first.x-q.x,it.first.y-q.y)<.2})candidates.add(q to selected)
        }
        for((q,selected) in candidates.sortedByDescending {it.first.radius}) {
            var maxHeldout=0.0;var stable=true
            for(sector in 0..3) {
                val held=selected.filter {bin(it)/9==sector};val kept=selected.filter {bin(it)/9!=sector}
                val other=fit(kept,seed)
                if(other==null||held.size<5) {stable=false;break}
                val error=percentile(held.map {other.error(it)},.95);maxHeldout=max(maxHeldout,error)
                if(hypot(other.x-q.x,other.y-q.y)>1.5||abs(other.radius-q.radius)>1.5||error>2) {stable=false;break}
            }
            if(stable)return Result(q,selected,selected.size,percentile(selected.map {q.error(it)},.95),maxHeldout)
        }
        return null
    }
}
