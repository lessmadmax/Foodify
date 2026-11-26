package com.example.foodify.ar

import kotlin.math.*

/** MobileSAM locates the rim; AR measures it. Category depth is a provisional flat-bottom model. */
object ArVessel {
    val depthsCm=mapOf("rice_bowl" to 5.8,"flat_plate" to .8,"soup_bowl" to 3.0,"deep_plate" to 3.5)
    data class Detection(val type:String,val confidence:String,val rim:List<Pair<Double,Double>>,val boundarySource:String="legacy_ai_rim")
    fun eligible(d:Detection)=d.type in depthsCm && d.confidence=="high" && d.rim.size in 8..24
    private fun polygonArea(p:List<Pair<Double,Double>>)=abs(p.indices.sumOf {i->val a=p[i];val b=p[(i+1)%p.size];a.first*b.second-b.first*a.second})/2
    private fun check(value:Boolean,code:String,detail:()->String) {
        require(value) {"그릇 기준면 측정 실패 [$code]\n${detail()}"}
    }
    private fun number(value:Double)=String.format(java.util.Locale.ROOT,"%.2f",value)
    private const val RIM_SECTORS=12
    private const val REQUIRED_SECTORS=8
    /** Distances in photo pixels; sectors follow equal lengths of the closed perimeter. */
    private class RimBand(val rim:List<Pair<Double,Double>>,val width:Int,val height:Int) {
        val lengths=rim.indices.map {i->val a=rim[i];val b=rim[(i+1)%rim.size];hypot((b.first-a.first)*width,(b.second-a.second)*height)}
        val perimeter=lengths.sum()
        fun sector(u:Double,v:Double):Int? {
            if(!u.isFinite()||!v.isFinite()||u !in 0.0..1.0||v !in 0.0..1.0)return null
            var best=Double.POSITIVE_INFINITY;var along=0.0;var prefix=0.0
            for(i in rim.indices) {
                val a=rim[i];val b=rim[(i+1)%rim.size]
                val dx=(b.first-a.first)*width;val dy=(b.second-a.second)*height
                val px=(u-a.first)*width;val py=(v-a.second)*height
                val t=((px*dx+py*dy)/(lengths[i]*lengths[i])).coerceIn(0.0,1.0)
                val distance=hypot(px-t*dx,py-t*dy)
                if(distance<best) {best=distance;along=prefix+t*lengths[i]}
                prefix+=lengths[i]
            }
            // Keep the vessel side of the line, avoiding table points outside the vessel.
            if(best>width*.008 || (best>1e-6&&!ArVolume.mask(u,v,listOf(rim))))return null
            return (along/perimeter*RIM_SECTORS).toInt().coerceIn(0,RIM_SECTORS-1)
        }
    }
    fun scale(f:ArVolume.Frame,food:List<List<Pair<Double,Double>>>,d:Detection,
              features:List<ArVolume.V> = emptyList()):Map<String,Any?> {
        check(eligible(d),"VESSEL_INPUT") {"그릇 판별 또는 테두리 입력이 조건에 맞지 않습니다. 종류=${d.type}, 확신=${d.confidence}, 테두리 좌표=${d.rim.size}개(필요 8~24개)."}
        check(f.tracking,"AR_TRACKING") {"촬영 프레임에서 AR 위치 추적이 유지되지 않았습니다. 주변을 천천히 비춘 뒤 다시 촬영해 주세요."}
        check(f.width*f.height==f.depth.size && f.depth.size==f.confidence.size && f.fx>0 && f.fy>0,"FRAME_DATA") {"깊이 영상 크기 또는 카메라 보정 정보가 올바르지 않습니다. 깊이=${f.depth.size}개, 신뢰도=${f.confidence.size}개, 영상=${f.width}×${f.height}."}
        check(d.rim.all {it.first.isFinite()&&it.second.isFinite()&&it.first in 0.0..1.0&&it.second in 0.0..1.0},"RIM_COORDINATES") {"자동 추출한 테두리에 사진 범위를 벗어나거나 유효하지 않은 좌표가 있습니다."}
        check(d.rim.distinct().size==d.rim.size && polygonArea(d.rim) in .005..0.9,"RIM_AREA") {"테두리 좌표가 중복되었거나 영역 크기가 부적절합니다. 고유 좌표=${d.rim.distinct().size}/${d.rim.size}개, 사진 면적 비율=${number(polygonArea(d.rim)*100)}%(허용 0.5~90%)."}
        // Require ordered convex rim points. Reject crossing/degenerate AI polygons.
        val turns=d.rim.indices.map {i-> val a=d.rim[i];val b=d.rim[(i+1)%d.rim.size];val c=d.rim[(i+2)%d.rim.size]
            (b.first-a.first)*(c.second-b.second)-(b.second-a.second)*(c.first-b.first)}
        check(turns.all {it>1e-8}||turns.all {it< -1e-8},"RIM_SHAPE") {"테두리 좌표의 순서가 꼬이거나 일부가 일직선·오목한 형태입니다. 자동 경계 형상을 확인해야 합니다."}
        check(abs(polygonArea(d.rim)-polygonArea(ArVolume.convexHull(d.rim)))<1e-6,"RIM_CONVEXITY") {"테두리가 하나의 볼록한 그릇 경계로 연결되지 않았습니다."}
        val region=listOf(d.rim)
        check(food.isNotEmpty()&&food.all {p->p.size>=3&&p.all {ArVolume.mask(it.first,it.second,region)}},"FOOD_OUTSIDE_RIM") {"음식 윤곽의 일부가 자동 검출한 그릇 경계 밖에 있습니다. 음식 윤곽 또는 그릇 경계가 잘못 잡혔을 수 있습니다."}
        val mapping=ArFusion.Mapping(f.source,f.target)
        fun xyz(u:Double,v:Double,z:Double)=ArVolume.V((u*f.imageWidth-f.cx)/f.fx*z,(v*f.imageHeight-f.cy)/f.fy*z,z)
        fun uv(p:ArVolume.V)=Pair((p.x/p.z*f.fx+f.cx)/f.imageWidth,(p.y/p.z*f.fy+f.cy)/f.imageHeight)
        val band=RimBand(d.rim,f.imageWidth,f.imageHeight)
        val rimPoints=mutableListOf<ArVolume.V>();val rimSupport=mutableSetOf<Int>()
        val rimSectors=mutableListOf<Int>()
        val foodPoints=mutableListOf<ArVolume.V>();var foodPixels=0
        for(y in 0 until f.height)for(x in 0 until f.width) {
            val i=y*f.width+x;val (u,v)=mapping.image((x+.5)/f.width,(y+.5)/f.height)
            val isFood=ArVolume.mask(u,v,food)
            if(isFood)foodPixels++
            if(u !in 0.0..1.0||v !in 0.0..1.0||f.depth[i]<=0||f.confidence[i]<128)continue
            val p=xyz(u,v,f.depth[i].toDouble())
            if(isFood)foodPoints.add(p)
            val k=if(isFood)null else band.sector(u,v)
            if(k!=null) {rimPoints.add(p);rimSupport.add(k);rimSectors.add(k)}
        }
        var rimSource="DEPTH"
        val depthCount=rimPoints.size;val depthSupport=rimSupport.size
        val requiredSupport=REQUIRED_SECTORS
        if(rimPoints.size<20 || rimSupport.size<requiredSupport) {
            rimPoints.clear();rimSupport.clear();rimSectors.clear();rimSource="FEATURE_POINTS"
            for(p in features)if(p.z>0) {
                val (u,v)=uv(p);val k=if(ArVolume.mask(u,v,food))null else band.sector(u,v)
                if(k!=null) {rimPoints.add(p);rimSupport.add(k);rimSectors.add(k)}
            }
        }
        val supportDetails="깊이 점 ${depthCount}개·테두리 ${depthSupport}/${RIM_SECTORS}구간(깊이 우선 사용 조건: 20개 이상·${requiredSupport}구간 이상). 현재 ${if(rimSource=="DEPTH")"깊이" else "특징점"} ${rimPoints.size}개·${rimSupport.size}/${RIM_SECTORS}구간(최종 필요: 12개 이상·${requiredSupport}구간 이상). 경계선 전체의 그릇 안쪽 띠 너비=${number(f.imageWidth*.008)}픽셀, 깊이 신뢰도 기준=128/255 이상."
        check(rimPoints.size>=12,"RIM_POINT_COUNT") {"테두리 주변의 믿을 수 있는 AR 점이 부족합니다.\n$supportDetails\n사진의 경계선 검출과 실제 높이 관측은 별개입니다. 그릇 전체가 보이게 하고 주변을 천천히 비춘 뒤 촬영해 주세요."}
        check(rimSupport.size>=requiredSupport,"RIM_POINT_SPREAD") {"AR 점이 테두리 일부에만 몰려 기준면을 정할 수 없습니다.\n$supportDetails"}
        val plane=try {ArVolume.fitPlane(rimPoints)} catch(e:IllegalArgumentException) {
            throw IllegalArgumentException("그릇 기준면 측정 실패 [RIM_PLANE_FIT]\n테두리 점 ${rimPoints.size}개로 평면을 계산하지 못했습니다.\n${e.message}",e)
        }
        val tilt= Math.toDegrees(acos((-plane.normal.z).coerceIn(-1.0,1.0)))
        val planeFailures=buildList {
            if(plane.rmse>3.0 || !plane.rmse.isFinite())add("평면 오차 ${number(plane.rmse)}mm(허용 3.00mm 이하)")
            if(plane.inliers<.8 || !plane.inliers.isFinite())add("평면에 맞는 점 ${number(plane.inliers*100)}%(필요 80% 이상)")
            if(-plane.normal.z<cos(Math.toRadians(10.0)) || !tilt.isFinite())add("기준면 기울기 ${number(tilt)}°(허용 10° 이하)")
        }
        check(planeFailures.isEmpty(),"RIM_PLANE_QUALITY") {"테두리 점들이 안정적인 수평면을 이루지 못합니다.\n${planeFailures.joinToString("\n")}\n사용한 점=${rimPoints.size}개, 출처=$rimSource. 경계에 배경·곡면이 포함되거나 AR 깊이가 흔들렸을 수 있습니다."}
        val inlierIndices=rimPoints.indices.filter {abs(plane.normal.dot(rimPoints[it])+plane.offset)<=5.0}
        val inlierSectors=inlierIndices.map {rimSectors[it]}.toSet().size
        check(inlierIndices.size>=12&&inlierSectors>=requiredSupport,"RIM_PLANE_SPREAD") {"평면에 맞는 점만 남기면 테두리 분포가 부족합니다. 평면 지지 점=${inlierIndices.size}개(필요 12개 이상), 구간=${inlierSectors}/${RIM_SECTORS}(필요 ${requiredSupport}구간 이상), 허용 평면 거리=5mm."}
        val bottomOffset=plane.offset+depthsCm.getValue(d.type)*10
        val center=food.flatten().let {ps->Pair(ps.map {it.first}.average(),ps.map {it.second}.average())}
        val ray=xyz(center.first,center.second,1.0)
        val rimDistance= -plane.offset/plane.normal.dot(ray)
        val bottomDistance= -bottomOffset/plane.normal.dot(ray)
        check(rimDistance in 100.0..1000.0 && bottomDistance in 100.0..1000.0,"VESSEL_DISTANCE") {"계산한 거리가 측정 범위를 벗어났습니다. 테두리=${number(rimDistance)}mm, 바닥=${number(bottomDistance)}mm(각 100~1000mm). 그릇 기본 깊이=${depthsCm.getValue(d.type)}cm."}
        val area=food.sumOf(::polygonArea)*f.imageWidth*f.imageHeight*(bottomDistance/f.fx)*(bottomDistance/f.fy)/100
        val useDepth=foodPoints.size>=20 && foodPixels>0 && foodPoints.size.toDouble()/foodPixels>=.3
        val samples=if(useDepth)foodPoints else features.filter {p-> p.z>0 && uv(p).let {ArVolume.mask(it.first,it.second,food)}}
        // Sparse points on a single textured corner do not represent the whole dish.
        val cells=samples.map {p->uv(p).let {Pair((it.first*8).toInt(),(it.second*8).toInt())}}.toSet()
        val enough=if(useDepth)true else samples.size>=12 && cells.size>=4
        val signed=samples.map {plane.normal.dot(it)+bottomOffset}
        check(!enough || signed.count {it< -5}.toDouble()/signed.size<=.2,"FOOD_BELOW_BOTTOM") {"음식 관측점 중 ${signed.count {it< -5}}/${signed.size}개(${number(signed.count {it< -5}.toDouble()/signed.size*100)}%)가 추정 바닥보다 5mm 넘게 아래에 있습니다(허용 20% 이하). 그릇 종류·기본 깊이 또는 기준면 위치가 실제와 맞지 않을 수 있습니다."}
        val height=if(enough)signed.map {it.coerceIn(0.0,300.0)}.average().takeIf {it>=1}?.div(10) else null
        val mm=bottomDistance/((f.fx+f.fy)/2)
        val reference=mapOf("vesselType" to d.type,"internalDepthCm" to depthsCm.getValue(d.type),
            "depthBasis" to "internet_category_default_v1","applied" to true,"rimSource" to rimSource,
            "rimDistanceMm" to rimDistance,"bottomDistanceMm" to bottomDistance,"rimSamples" to rimPoints.size,
            "rimRmseMm" to plane.rmse,"rimInliers" to plane.inliers,"rimOffsetMm" to plane.offset,
            "rimTiltDegrees" to tilt,
            "rimSampling" to "inner_perimeter_band_v1","rimBandWidthPx" to f.imageWidth*.008,
            "rimSectorCount" to RIM_SECTORS,"rimSupportedSectors" to rimSupport.size,
            "rimInlierSectors" to inlierSectors,"rimInlierSamples" to inlierIndices.size,
            "rimPoints" to d.rim.map {listOf(it.first,it.second)},
            "boundarySource" to d.boundarySource,"rimAssumption" to "top_down_outer_boundary_is_rim",
            "bottomModel" to "flat_bottom_approximation","volumeValidated" to false)
        return mapOf("distanceMm" to bottomDistance,"distanceSource" to "vessel_rim_default_depth",
            "areaCm2" to area,"mmPerPixel" to mm,"photoWidthCm" to f.imageWidth*mm/10,"photoHeightCm" to f.imageHeight*mm/10,
            "measuredHeightCm" to height,"measuredHeightSource" to if(useDepth)"DEPTH" else "FEATURE_POINTS",
            "measuredHeightSamples" to samples.size,"vesselReference" to reference)
    }
}
