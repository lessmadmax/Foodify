package com.example.foodify.ar

import kotlin.math.abs

/**
 * Rim-ring colour histogram used to tell registered vessels apart (with the rim diameter).
 * Ring = inside the rim, outside the rim shrunk to 75% about its area centroid, food excluded.
 * 4×4×4 RGB bins, normalised to sum 1. Thresholds that use it are provisional and unvalidated.
 */
object VesselAppearance {
    const val BINS=4
    const val SIZE=BINS*BINS*BINS
    private const val MIN_PIXELS=50

    /** Rim polygon scaled by [factor] about its area centroid (normalised photo coordinates). */
    fun shrink(rim:List<Pair<Double,Double>>,factor:Double):List<Pair<Double,Double>> {
        var a=0.0;var x=0.0;var y=0.0
        for(i in rim.indices) {
            val s=rim[i];val t=rim[(i+1)%rim.size];val c=s.first*t.second-t.first*s.second
            a+=c;x+=(s.first+t.first)*c;y+=(s.second+t.second)*c
        }
        require(abs(a)>1e-12) {"테두리 면적이 없습니다."}
        val cx=x/(3*a);val cy=y/(3*a)
        return rim.map {Pair(cx+(it.first-cx)*factor,cy+(it.second-cy)*factor)}
    }

    /** [argb] is a width×height bitmap; returns null when the ring has too few visible pixels. */
    fun histogram(argb:IntArray,width:Int,height:Int,rim:List<Pair<Double,Double>>,
                  exclude:List<List<Pair<Double,Double>>> = emptyList()):DoubleArray? {
        require(width>0&&height>0&&argb.size==width*height&&rim.size>=3)
        val inner=listOf(shrink(rim,.75));val outer=listOf(rim)
        val x0=(rim.minOf {it.first}*width).toInt().coerceIn(0,width-1);val x1=(rim.maxOf {it.first}*width).toInt().coerceIn(0,width-1)
        val y0=(rim.minOf {it.second}*height).toInt().coerceIn(0,height-1);val y1=(rim.maxOf {it.second}*height).toInt().coerceIn(0,height-1)
        val counts=DoubleArray(SIZE);var total=0
        for(y in y0..y1 step 2)for(x in x0..x1 step 2) {
            val u=(x+.5)/width;val v=(y+.5)/height
            if(!ArVolume.mask(u,v,outer)||ArVolume.mask(u,v,inner)||(exclude.isNotEmpty()&&ArVolume.mask(u,v,exclude)))continue
            val c=argb[y*width+x];val r=(c shr 16) and 255;val g=(c shr 8) and 255;val b=c and 255
            counts[(r*BINS/256)*BINS*BINS+(g*BINS/256)*BINS+b*BINS/256]+=1.0;total++
        }
        if(total<MIN_PIXELS)return null
        return DoubleArray(SIZE) {counts[it]/total}
    }

    /** Histogram intersection in [0,1]. */
    fun similarity(a:DoubleArray,b:DoubleArray):Double {
        require(a.size==SIZE&&b.size==SIZE)
        return a.indices.sumOf {minOf(a[it],b[it])}
    }
}
