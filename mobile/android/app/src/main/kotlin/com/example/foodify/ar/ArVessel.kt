package com.example.foodify.ar

import kotlin.math.*

/** MobileSAM locates the rim; AR measures it. Category depth is a provisional flat-bottom model. */
object ArVessel {
    // Approximate defaults for unregistered vessels only. 11/27: product-listing medians (rice bowl 6cm,
    // deep plate 2.5cm); soup bowl kept at its earlier 3.0cm by user decision. Registered scans take priority.
    val depthsCm=mapOf("rice_bowl" to 6.0,"flat_plate" to .8,"soup_bowl" to 3.0,"deep_plate" to 2.5)
    /** A vessel the user scanned empty: measured inner depth, rim diameter and rim-ring colour histogram. */
    data class Registered(val id:String,val name:String,val depthMm:Double,val diameterMm:Double,val appearance:DoubleArray?)
    data class Detection(val type:String,val confidence:String,val rim:List<Pair<Double,Double>>,val boundarySource:String="legacy_ai_rim",
                         val registered:List<Registered> = emptyList(),val appearance:DoubleArray?=null)
    /** Diameter within max(6mm, 5%), then best rim-colour match; ambiguous or weak matches use the default. */
    internal fun match(diameterMm:Double,appearance:DoubleArray?,registered:List<Registered>):Map<String,Any?> {
        val near=registered.filter {abs(it.diameterMm-diameterMm)<=max(6.0,.05*it.diameterMm)}
        val scored=near.map {it to (if(appearance!=null&&it.appearance!=null)VesselAppearance.similarity(appearance,it.appearance) else 0.0)}
            .sortedByDescending {it.second}
        val best=scored.firstOrNull();val second=scored.getOrNull(1)
        val chosen=best?.takeIf {it.second>=.55 && (second==null || it.second-second.second>=.05)}
        return mapOf("registered" to chosen?.first,"candidates" to registered.size,"sizeMatches" to near.size,
            "bestScore" to best?.second,"secondScore" to second?.second,
            "reason" to when {registered.isEmpty()->"no_registered_vessels";near.isEmpty()->"no_size_match"
                chosen==null&&best!!.second<.55->"appearance_mismatch";chosen==null->"ambiguous";else->"matched"})
    }
    /** A confident AI type gives the default depth; registered vessels can stand in when the AI type is missing. */
    fun typeUsable(d:Detection)=d.type in depthsCm && d.confidence=="high"
    fun eligible(d:Detection)=(typeUsable(d) || d.registered.isNotEmpty()) && d.rim.size in 8..24
    private fun polygonArea(p:List<Pair<Double,Double>>)=abs(p.indices.sumOf {i->val a=p[i];val b=p[(i+1)%p.size];a.first*b.second-b.first*a.second})/2
    private fun check(value:Boolean,code:String,detail:()->String) {
        require(value) {"그릇 기준면 측정 실패 [$code]\n${detail()}"}
    }
    private fun number(value:Double)=String.format(java.util.Locale.ROOT,"%.2f",value)
    private const val RIM_SECTORS=12
    private const val REQUIRED_SECTORS=8
    /** Distances in photo pixels; sectors follow equal lengths of the closed perimeter. */
    private class RimBand(val rim:List<Pair<Double,Double>>,val width:Int,val height:Int,val fraction:Double=.008) {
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
            if(best>width*fraction || (best>1e-6&&!ArVolume.mask(u,v,listOf(rim))))return null
            return (along/perimeter*RIM_SECTORS).toInt().coerceIn(0,RIM_SECTORS-1)
        }
    }
    /** Pixel-grid hull samples can leave exactly collinear vertices (float residue ~1e-18).
     *  Drop only those; real pixel-grid turns are >= ~1e-6, so concave/crossed rims still fail. */
    internal fun dropCollinear(rim:List<Pair<Double,Double>>):List<Pair<Double,Double>> {
        val p=rim.toMutableList();var i=0
        while(p.size>3 && i<p.size) {
            val a=p[(i-1+p.size)%p.size];val b=p[i];val c=p[(i+1)%p.size]
            if(abs((b.first-a.first)*(c.second-b.second)-(b.second-a.second)*(c.first-b.first))<=1e-12) {p.removeAt(i);i=0} else i++
        }
        return p
    }
    fun scale(f:ArVolume.Frame,food:List<List<Pair<Double,Double>>>,input:Detection,
              features:List<ArVolume.V> = emptyList(),reconstructed:List<ArVolume.V>?=null,geometryOnly:Boolean=false,
              contour:ArContourGeometry.Result?=null):Map<String,Any?> {
        require(contour==null||reconstructed!=null) { "윤곽 기준면에는 별도로 관측한 음식 표면이 필요합니다." }
        val d=input.copy(rim=dropCollinear(contour?.boundary() ?: input.rim))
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
        // Image-track points are sparse: a separate, explicit 1.6% inner band.
        // Existing depth/ARCore-feature sampling remains at 0.8%.
        val bandFraction=if(reconstructed==null).008 else .016
        val band=RimBand(d.rim,f.imageWidth,f.imageHeight,bandFraction)
        val rimPoints=mutableListOf<ArVolume.V>();val rimSupport=mutableSetOf<Int>()
        val rimSectors=mutableListOf<Int>()
        val foodPoints=mutableListOf<ArVolume.V>();var foodPixels=0
        if(reconstructed==null)for(y in 0 until f.height)for(x in 0 until f.width) {
            val i=y*f.width+x;val (u,v)=mapping.image((x+.5)/f.width,(y+.5)/f.height)
            val isFood=ArVolume.mask(u,v,food)
            if(isFood)foodPixels++
            if(u !in 0.0..1.0||v !in 0.0..1.0||f.depth[i]<=0||f.confidence[i]<128)continue
            val p=xyz(u,v,f.depth[i].toDouble())
            if(isFood)foodPoints.add(p)
            val k=if(isFood)null else band.sector(u,v)
            if(k!=null) {rimPoints.add(p);rimSupport.add(k);rimSectors.add(k)}
        }
        if(reconstructed!=null)for(p in reconstructed) {
            if(!listOf(p.x,p.y,p.z).all {it.isFinite()}||p.z !in 100.0..3000.0)continue
            val (u,v)=uv(p)
            if(ArVolume.mask(u,v,food))foodPoints.add(p)
            else if(contour==null)band.sector(u,v)?.let {k->rimPoints.add(p);rimSupport.add(k);rimSectors.add(k)}
        }
        var rimSource=if(reconstructed==null)"DEPTH" else "MULTIVIEW"
        val depthCount=rimPoints.size;val depthSupport=rimSupport.size
        val requiredSupport=REQUIRED_SECTORS
        if(reconstructed==null&&(rimPoints.size<20 || rimSupport.size<requiredSupport)) {
            rimPoints.clear();rimSupport.clear();rimSectors.clear();rimSource="FEATURE_POINTS"
            for(p in features)if(p.z>0) {
                val (u,v)=uv(p);val k=if(ArVolume.mask(u,v,food))null else band.sector(u,v)
                if(k!=null) {rimPoints.add(p);rimSupport.add(k);rimSectors.add(k)}
            }
        }
        val supportDetails=if(reconstructed==null)"깊이 점 ${depthCount}개·테두리 ${depthSupport}/${RIM_SECTORS}구간(깊이 우선 사용 조건: 20개 이상·${requiredSupport}구간 이상). 현재 ${if(rimSource=="DEPTH")"깊이" else "특징점"} ${rimPoints.size}개·${rimSupport.size}/${RIM_SECTORS}구간(최종 필요: 12개 이상·${requiredSupport}구간 이상). 경계선 전체의 그릇 안쪽 띠 너비=${number(f.imageWidth*bandFraction)}픽셀, 깊이 신뢰도 기준=128/255 이상."
            else "다중 사진 복원 점 ${rimPoints.size}개·테두리 ${rimSupport.size}/${RIM_SECTORS}구간(필요 12개 이상·${requiredSupport}구간 이상), 그릇 안쪽 띠 너비=${number(f.imageWidth*bandFraction)}픽셀. 원본 깊이·ARCore 특징점은 사용하지 않았습니다."
        if(contour==null) {
            check(rimPoints.size>=12,"RIM_POINT_COUNT") {"테두리 주변의 믿을 수 있는 AR 점이 부족합니다.\n$supportDetails\n사진의 경계선 검출과 실제 높이 관측은 별개입니다. 그릇 전체가 보이게 하고 주변을 천천히 비춘 뒤 촬영해 주세요."}
            check(rimSupport.size>=requiredSupport,"RIM_POINT_SPREAD") {"AR 점이 테두리 일부에만 몰려 기준면을 정할 수 없습니다.\n$supportDetails"}
        }
        val plane=contour?.plane ?: try {ArVolume.fitPlane(rimPoints)} catch(e:IllegalArgumentException) {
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
        if(contour==null)check(inlierIndices.size>=12&&inlierSectors>=requiredSupport,"RIM_PLANE_SPREAD") {"평면에 맞는 점만 남기면 테두리 분포가 부족합니다. 평면 지지 점=${inlierIndices.size}개(필요 12개 이상), 구간=${inlierSectors}/${RIM_SECTORS}(필요 ${requiredSupport}구간 이상), 허용 평면 거리=5mm."}
        val diameterMm=contour?.radiusMm?.times(2) ?: rimDiameterMm(d.rim,plane,::xyz)
        val matching=match(diameterMm,d.appearance,d.registered)
        val registered=matching["registered"] as Registered?
        check(registered!=null||typeUsable(d),"REGISTERED_NO_MATCH") {"그릇 종류를 AI로 확인하지 못했고 등록한 그릇과도 맞지 않습니다. 테두리 지름=${number(diameterMm)}mm, 등록 그릇 ${d.registered.size}개, 사유=${matching["reason"]}."}
        // Registered match first, regardless of the AI type; the AI type only supplies the fallback.
        val depthMm=registered?.depthMm ?: (depthsCm.getValue(d.type)*10)
        // Flat bottom: an empty-bowl scan (11/27) measured a flat floor; a paraboloid under-estimated it.
        val bottomOffset=plane.offset+depthMm
        val center=food.flatten().let {ps->Pair(ps.map {it.first}.average(),ps.map {it.second}.average())}
        val ray=xyz(center.first,center.second,1.0)
        var leaveSectorOutMaxMm=0.0
        if(reconstructed!=null&&contour==null) {
            val distance= -plane.offset/plane.normal.dot(ray)
            for(sector in rimSupport) {
                val remaining=rimPoints.filterIndexed {i,_->rimSectors[i]!=sector}
                val other=try {ArVolume.fitPlane(remaining)}catch(e:IllegalArgumentException) {null}
                check(other!=null,"MULTIVIEW_PLANE_STABILITY") {"테두리 한 구간 제외 시 기준면을 복원하지 못했습니다. 제외 구간=${sector+1}."}
                val denominator=other!!.normal.dot(ray)
                val shift=abs(-other.offset/denominator-distance)
                val angle=Math.toDegrees(acos(other.normal.dot(plane.normal).coerceIn(-1.0,1.0)))
                check(shift.isFinite()&&shift<=5&&angle.isFinite()&&angle<=2,"MULTIVIEW_PLANE_STABILITY") {"테두리 한 구간 제외 시 기준면이 흔들립니다. 거리 변화=${number(shift)}mm(허용 5mm), 각도 변화=${number(angle)}°(허용 2°)."}
                leaveSectorOutMaxMm=max(leaveSectorOutMaxMm,shift)
            }
        }
        val rimDistance= -plane.offset/plane.normal.dot(ray)
        val bottomDistance= -bottomOffset/plane.normal.dot(ray)
        check(rimDistance in 100.0..1000.0 && (geometryOnly || bottomDistance in 100.0..1000.0),"VESSEL_DISTANCE") {"계산한 거리가 측정 범위를 벗어났습니다. 테두리=${number(rimDistance)}mm, 바닥=${number(bottomDistance)}mm(각 100~1000mm). 그릇 깊이=${number(depthMm/10)}cm."}
        val area=food.sumOf(::polygonArea)*f.imageWidth*f.imageHeight*(bottomDistance/f.fx)*(bottomDistance/f.fy)/100
        val useDepth=reconstructed==null&&foodPoints.size>=20 && foodPixels>0 && foodPoints.size.toDouble()/foodPixels>=.3
        val samples=if(useDepth||reconstructed!=null)foodPoints else features.filter {p-> p.z>0 && uv(p).let {ArVolume.mask(it.first,it.second,food)}}
        // Sparse points on a single textured corner do not represent the whole dish.
        val cells=samples.map {p->uv(p).let {Pair((it.first*8).toInt(),(it.second*8).toInt())}}.toSet()
        val enough=if(useDepth)true else samples.size>=12 && cells.size>=4
        if(geometryOnly||contour!=null)
            check(enough,"CAPTURE_SURFACE") {"${if(contour!=null)"윤곽 기준면은 확보했으나 " else ""}음식 표면 관측점 ${samples.size}개·${cells.size}칸. 깊이 20점·30% 또는 복원/특징점 12개·4칸 이상이 필요합니다."}
        if(geometryOnly) {
            val result=mapOf("path" to if(contour!=null)"contour_geometry" else if(reconstructed!=null)"multiview_geometry" else if(useDepth)"depth_geometry" else "feature_geometry",
                "targetSamples" to samples.size,"targetCells" to cells.size,"rimSamples" to rimPoints.size,
                "rimSupportedSectors" to rimSupport.size,"rimRmseMm" to plane.rmse,"volumeValidated" to false)
            return if(contour==null)result else result - setOf("rimSamples","rimSupportedSectors","rimRmseMm") +
                mapOf("contourEvidence" to contour.evidence())
        }
        val signed=samples.map {plane.normal.dot(it)+bottomOffset}
        check(!enough || signed.count {it< -5}.toDouble()/signed.size<=.2,"FOOD_BELOW_BOTTOM") {"음식 관측점 중 ${signed.count {it< -5}}/${signed.size}개(${number(signed.count {it< -5}.toDouble()/signed.size*100)}%)가 추정 바닥보다 5mm 넘게 아래에 있습니다(허용 20% 이하). 그릇 종류·기본 깊이 또는 기준면 위치가 실제와 맞지 않을 수 있습니다."}
        val height=if(enough)signed.map {it.coerceIn(0.0,300.0)}.average().takeIf {it>=1}?.div(10) else null
        val mm=bottomDistance/((f.fx+f.fy)/2)
        val reference=mapOf("vesselType" to d.type,"internalDepthCm" to depthMm/10,
            "depthBasis" to if(registered!=null)"registered_empty_scan_v1" else "category_default_v2","applied" to true,"rimSource" to if(contour!=null)"CONTOUR" else rimSource,
            "rimDiameterMm" to diameterMm,"registeredVesselId" to registered?.id,"registeredVesselName" to registered?.name,
            "registeredMatch" to matching.filterKeys {it!="registered"},
            "rimDistanceMm" to rimDistance,"bottomDistanceMm" to bottomDistance,"rimSamples" to rimPoints.size,
            "rimRmseMm" to plane.rmse,"rimInliers" to plane.inliers,"rimOffsetMm" to plane.offset,
            "rimTiltDegrees" to tilt,
            "rimSampling" to if(reconstructed==null)"inner_perimeter_band_v1" else "multiview_inner_band_v1","rimBandWidthPx" to f.imageWidth*bandFraction,
            "leaveSectorOutMaxCenterChangeMm" to leaveSectorOutMaxMm,
            "rimSectorCount" to RIM_SECTORS,"rimSupportedSectors" to rimSupport.size,
            "rimInlierSectors" to inlierSectors,"rimInlierSamples" to inlierIndices.size,
            "rimPoints" to d.rim.map {listOf(it.first,it.second)},
            "boundarySource" to d.boundarySource,"rimAssumption" to "top_down_outer_boundary_is_rim",
            "bottomModel" to "flat_bottom_approximation",
            "volumeValidated" to false)
        val depthKind=if(registered!=null)"registered_depth" else "default_depth"
        val provenance=if(contour==null)reference else reference -
            setOf("rimSamples","rimRmseMm","rimInliers","rimBandWidthPx","leaveSectorOutMaxCenterChangeMm",
                "rimSectorCount","rimSupportedSectors","rimInlierSectors","rimInlierSamples") +
            mapOf("rimSampling" to "circle_contour_pose_v1","contourEvidence" to contour.evidence())
        return mapOf("distanceMm" to bottomDistance,"distanceSource" to (if(contour!=null)"contour_rim_" else if(reconstructed==null)"vessel_rim_" else "multiview_rim_")+depthKind,
            "areaCm2" to area,"mmPerPixel" to mm,"photoWidthCm" to f.imageWidth*mm/10,"photoHeightCm" to f.imageHeight*mm/10,
            "measuredHeightCm" to height,"measuredHeightSource" to if(reconstructed!=null)"MULTIVIEW" else if(useDepth)"DEPTH" else "FEATURE_POINTS",
            "measuredHeightSamples" to samples.size,"vesselReference" to provenance)
    }
    /** Equal-area diameter of the rim polygon projected onto the rim plane (mm). */
    internal fun rimDiameterMm(rim:List<Pair<Double,Double>>,plane:ArVolume.Plane,xyz:(Double,Double,Double)->ArVolume.V):Double {
        val corners=rim.map {(u,v)->val r=xyz(u,v,1.0);r*(-plane.offset/plane.normal.dot(r))}
        var sum=ArVolume.V(0.0,0.0,0.0)
        for(i in corners.indices)sum=sum+corners[i].cross(corners[(i+1)%corners.size])
        return 2*sqrt(abs(sum.dot(plane.normal))/2/PI)
    }
    /**
     * Empty-vessel registration: rim plane from multiview points in the inner rim band (same quality gates as
     * food measurement), floor = points inside the rim shrunk to 50%, depth = median floor distance below the
     * rim plane. Floor must be observed directly (no extrapolation). Camera = reference photo intrinsics.
     */
    fun scanEmpty(width:Int,height:Int,fx:Double,fy:Double,cx:Double,cy:Double,rimInput:List<Pair<Double,Double>>,
                  points:List<ArVolume.V>,bandFraction:Double=.016,contour:ArContourGeometry.Result?=null):Map<String,Any?> {
        val rim=dropCollinear(rimInput)
        check(rim.size in 8..24 && polygonArea(rim) in .005..0.9,"RIM_AREA") {"그릇 테두리 좌표가 부족하거나 영역 크기가 부적절합니다."}
        fun xyz(u:Double,v:Double,z:Double)=ArVolume.V((u*width-cx)/fx*z,(v*height-cy)/fy*z,z)
        fun uv(p:ArVolume.V)=Pair((p.x/p.z*fx+cx)/width,(p.y/p.z*fy+cy)/height)
        val band=RimBand(rim,width,height,bandFraction)
        val floorRegion=listOf(VesselAppearance.shrink(rim,.5))
        val rimPoints=mutableListOf<ArVolume.V>();val sectors=mutableListOf<Int>();val floor=mutableListOf<ArVolume.V>()
        for(p in points) {
            if(!listOf(p.x,p.y,p.z).all {it.isFinite()}||p.z !in 100.0..3000.0)continue
            val (u,v)=uv(p)
            if(ArVolume.mask(u,v,floorRegion))floor.add(p)
            else band.sector(u,v)?.let {rimPoints.add(p);sectors.add(it)}
        }
        if(contour==null)check(rimPoints.size>=12&&sectors.toSet().size>=REQUIRED_SECTORS,"RIM_POINT_COUNT") {"테두리 복원 점 ${rimPoints.size}개·${sectors.toSet().size}/${RIM_SECTORS}구간(필요 12개·${REQUIRED_SECTORS}구간 이상). 그릇 위에서 휴대폰을 좌우로 천천히 움직이며 다시 촬영해 주세요."}
        val plane=contour?.plane ?: ArVolume.fitPlane(rimPoints)
        val tilt=Math.toDegrees(acos((-plane.normal.z).coerceIn(-1.0,1.0)))
        if(contour==null)check(plane.rmse<=3.0&&plane.inliers>=.8&&-plane.normal.z>=cos(Math.toRadians(10.0)),"RIM_PLANE_QUALITY") {"테두리 평면이 불안정합니다. 오차 ${number(plane.rmse)}mm(허용 3), 적합 ${number(plane.inliers*100)}%(필요 80), 기울기 ${number(tilt)}°(허용 10)."}
        val below=floor.map {-(plane.normal.dot(it)+plane.offset)}.sorted()
        val cells=floor.map {p->uv(p).let {Pair((it.first*16).toInt(),(it.second*16).toInt())}}.toSet()
        check(below.size>=12&&cells.size>=3,"FLOOR_POINT_COUNT") {"${if(contour!=null)"윤곽으로 테두리 기준면은 확보했지만, " else ""}그릇 바닥 복원 점 ${below.size}개·${cells.size}칸(필요 12개·3칸 이상). 바닥이 관측되지 않아 내부 깊이를 저장하지 않았습니다."}
        fun q(f:Double)=below[((below.size-1)*f).roundToInt()]
        val depth=q(.5);val spread=q(.9)-q(.1)
        check(depth in 5.0..150.0&&spread<=15.0,"FLOOR_DEPTH") {"바닥 깊이 ${number(depth)}mm(허용 5~150), 바닥 점 편차 ${number(spread)}mm(허용 15 이하)."}
        val result=mapOf("depthMm" to depth,"diameterMm" to rimDiameterMm(rim,plane,::xyz),"floorPoints" to below.size,
            "floorSpreadMm" to spread,"rimSamples" to rimPoints.size,"rimSupportedSectors" to sectors.toSet().size,
            "rimRmseMm" to plane.rmse,"rimInliers" to plane.inliers,"rimTiltDegrees" to tilt,
            "rimBandWidthPx" to width*bandFraction,"rimPoints" to rim.map {listOf(it.first,it.second)},
            "method" to "empty_multiview_floor_v1","volumeValidated" to false)
        return if(contour==null)result+mapOf("rimMethod" to "point_cloud_plane_v1") else
            result.filterKeys {it !in setOf("rimSamples","rimSupportedSectors","rimRmseMm","rimInliers","rimBandWidthPx")}+
                mapOf("rimMethod" to "circle_contour_pose_v1","contourEvidence" to contour.evidence())
    }
}
