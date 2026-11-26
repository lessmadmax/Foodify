package com.example.foodify.ar

import kotlin.math.*

/** Top-down assumption: a round/oval vessel's outer mask boundary is its rim. No AI coordinates. */
object VesselGeometry {
    data class Candidate(val rim:List<Pair<Double,Double>>,val rank:Double,val maskFraction:Double,
                         val foodCoverage:Double,val solidity:Double,val predictedIou:Double)
    fun prompts(food:List<List<Pair<Double,Double>>>):List<List<Triple<Double,Double,Int>>> {
        val pts=food.flatten();require(pts.size>=3)
        val x0=pts.minOf {it.first};val x1=pts.maxOf {it.first};val y0=pts.minOf {it.second};val y1=pts.maxOf {it.second}
        val cx=(x0+x1)/2;val cy=(y0+y1)/2
        val background=listOf(Pair(.01,.01),Pair(.99,.01),Pair(.99,.99),Pair(.01,.99))
            .filterNot {ArVolume.mask(it.first,it.second,food)}.map {Triple(it.first,it.second,0)}
        val result=mutableListOf<List<Triple<Double,Double,Int>>>()
        for((fraction,minimum) in listOf(Pair(.08,.015),Pair(.25,.03),Pair(.6,.06))) {
            val dx=max((x1-x0)*fraction,minimum);val dy=max((y1-y0)*fraction,minimum)
            val seeds=listOf(Pair(x0-dx,cy),Pair(x1+dx,cy),Pair(cx,y0-dy),Pair(cx,y1+dy))
                .filter {it.first in .02.. .98 && it.second in .02.. .98 && !ArVolume.mask(it.first,it.second,food)}
                .map {Triple(it.first,it.second,1)}
            for(seed in seeds)result.add(listOf(seed)+background)
            if(seeds.size>=2)result.add(seeds+background)
        }
        return result.take(15)
    }
    private fun area(p:List<Pair<Double,Double>>)=abs(p.indices.sumOf {i->val a=p[i];val b=p[(i+1)%p.size];a.first*b.second-b.first*a.second})/2
    /** Downsample only for geometry, fill interior holes, then keep the largest connected component. */
    fun candidate(mask:BooleanArray,width:Int,height:Int,food:List<List<Pair<Double,Double>>>,iou:Double):Candidate? {
        require(width>0&&height>0&&mask.size==width*height)
        if(!iou.isFinite() || iou<.8)return null
        val factor=min(1.0,256.0/max(width,height));val w=max(1,(width*factor).toInt());val h=max(1,(height*factor).toInt())
        val small=BooleanArray(w*h) {i->mask[min(height-1,((i/w+.5)*height/h).toInt())*width+min(width-1,((i%w+.5)*width/w).toInt())]}
        val seen=BooleanArray(small.size);val queue=IntArray(small.size)
        fun fill(start:Int,value:Boolean):List<Int> {
            val members=mutableListOf<Int>();var read=0;var end=0;queue[end++]=start;seen[start]=true
            while(read<end) {val i=queue[read++];members.add(i);val x=i%w;val y=i/w
                for(j in intArrayOf(if(x>0)i-1 else -1,if(x<w-1)i+1 else -1,if(y>0)i-w else -1,if(y<h-1)i+w else -1))
                    if(j>=0&&!seen[j]&&small[j]==value) {seen[j]=true;queue[end++]=j}
            };return members
        }
        for(i in small.indices)if(!small[i]&&!seen[i]&&(i%w==0||i%w==w-1||i/w==0||i/w==h-1))fill(i,false)
        for(i in small.indices)if(!small[i]&&!seen[i])small[i]=true
        seen.fill(false);var largest=emptyList<Int>()
        for(i in small.indices)if(small[i]&&!seen[i]) {val component=fill(i,true);if(component.size>largest.size)largest=component}
        val fraction=largest.size.toDouble()/small.size
        if(fraction !in .02.. .65)return null
        val component=BooleanArray(small.size);largest.forEach {component[it]=true}
        var foodPixels=0;var covered=0
        for(i in component.indices)if(ArVolume.mask((i%w+.5)/w,(i/w+.5)/h,food)) {foodPixels++;if(component[i])covered++}
        if(foodPixels<1||covered.toDouble()/foodPixels<.95||largest.size<foodPixels*1.25)return null
        val hull=SamGeometry.polygons(component,w,h).firstOrNull() ?: return null
        if(hull.size<8||hull.any {it.first<.01||it.first>.99||it.second<.01||it.second>.99})return null
        val solidity=fraction/area(hull)
        if(solidity<.85)return null
        val x0=hull.minOf {it.first};val x1=hull.maxOf {it.first};val y0=hull.minOf {it.second};val y1=hull.maxOf {it.second}
        val ratio=(x1-x0)*width/((y1-y0)*height)
        if(ratio !in .55..1.8)return null
        val radial=hull.map {hypot((it.first-(x0+x1)/2)/((x1-x0)/2),(it.second-(y0+y1)/2)/((y1-y0)/2))}
        if(radial.map {abs(it-1)}.average()>.10||radial.maxOf {abs(it-1)}>.22)return null
        val n=min(24,hull.size);val rim=List(n) {hull[it*hull.size/n]}
        if(food.flatten().any {!ArVolume.mask(it.first,it.second,listOf(rim))})return null
        val rank=iou+.2*solidity-.03*ln(largest.size.toDouble()/foodPixels)
        return Candidate(rim,rank,fraction,covered.toDouble()/foodPixels,solidity,iou)
    }
}
