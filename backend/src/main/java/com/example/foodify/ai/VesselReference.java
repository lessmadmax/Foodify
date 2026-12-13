package com.example.foodify.ai;

import com.example.foodify.api.ApiError;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;

/** Depths are provisional product examples, not measurements of the photographed vessel. */
public final class VesselReference {
    private VesselReference() {}
    public static final Map<String,Double> DEPTHS=Map.of("rice_bowl",6.0,"flat_plate",0.8,"soup_bowl",3.0,"deep_plate",2.5);
    public static Map<String,Object> normalize(JsonNode output) {
        String type=output.path("vesselType").asText("unknown");
        String confidence=output.path("confidence").asText("low");
        if(!Set.of("high","medium","low").contains(confidence)) throw ApiError.conflict("AI_INVALID_OUTPUT");
        if(!DEPTHS.containsKey(type) && !"unknown".equals(type)) throw ApiError.conflict("AI_INVALID_OUTPUT");
        var rim=new ArrayList<List<Double>>();
        var points=output.has("rimPoints")?output.path("rimPoints"):com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
        if(!points.isArray() || points.size()>24) throw ApiError.conflict("AI_INVALID_OUTPUT");
        for(var p:points) {
            if(!p.path("x").isNumber()||!p.path("y").isNumber()) throw ApiError.conflict("AI_INVALID_OUTPUT");
            double x=p.path("x").asDouble(),y=p.path("y").asDouble();
            if(!Double.isFinite(x)||!Double.isFinite(y)||x<0||x>1||y<0||y>1) throw ApiError.conflict("AI_INVALID_OUTPUT");
            rim.add(List.of(x,y));
        }
        boolean usable=DEPTHS.containsKey(type)&&"high".equals(confidence);
        var result=new LinkedHashMap<String,Object>();
        result.put("vesselType",type);result.put("confidence",confidence);result.put("usable",usable);
        result.put("rimPoints",rim);result.put("depthBasis","category_default_v2");
        if(usable) result.put("internalDepthCm",DEPTHS.get(type));
        result.put("volumeValidated",false);
        return result;
    }
    /** Bounded, explicitly unvalidated client measurement provenance; never changes grams. */
    public static Map<String,Object> measurement(JsonNode input) {return measurement(input,id->null);}
    /**
     * [registered] resolves a vessel id of THIS member to its stored row (name, depth_mm) or null.
     * A registered depth replaces the category default only when the id belongs to the member.
     */
    public static Map<String,Object> measurement(JsonNode input,java.util.function.Function<String,Map<String,Object>> registered) {
        var result=new LinkedHashMap<String,Object>();
        String type=input.path("vesselType").asText("unknown");
        boolean applied=input.path("applied").asBoolean(false);
        result.put("vesselType",DEPTHS.containsKey(type)?type:"unknown");
        result.put("applied",applied);result.put("volumeValidated",false);
        if(applied) {
            String vesselId=input.path("registeredVesselId").asText("");
            // A registered vessel stands in for a missing/uncertain AI type; otherwise the type gives the default.
            if(!DEPTHS.containsKey(type)&&vesselId.isEmpty()) throw ApiError.bad("INVALID_VESSEL_REFERENCE");
            if(!vesselId.isEmpty()) {
                var row=vesselId.length()<=36?registered.apply(vesselId):null;
                if(row==null) throw ApiError.bad("INVALID_VESSEL_REFERENCE");
                result.put("internalDepthCm",((Number)row.get("depth_mm")).doubleValue()/10);
                result.put("depthBasis","registered_empty_scan_v1");
                result.put("registeredVesselId",vesselId);result.put("registeredVesselName",row.get("name"));
            } else {
                result.put("internalDepthCm",DEPTHS.get(type));
                result.put("depthBasis","category_default_v2");
            }
            double diameter=input.path("rimDiameterMm").asDouble(Double.NaN);
            if(input.path("rimDiameterMm").isNumber()&&diameter>=30&&diameter<=500) result.put("rimDiameterMm",diameter);
            // Older clients sent no model and used a flat bottom.
            result.put("bottomModel","paraboloid_bottom_v1".equals(input.path("bottomModel").asText())?"paraboloid_bottom_v1":"flat_bottom_approximation");
            String rimSource=input.path("rimSource").asText("DEPTH");
            boolean isContour="CONTOUR".equals(rimSource);
            var measurements=isContour
                ?List.of("rimDistanceMm","bottomDistanceMm","rimOffsetMm")
                :List.of("rimDistanceMm","bottomDistanceMm","rimRmseMm","rimInliers","rimOffsetMm");
            for(String key:measurements) {
                double v=input.path(key).asDouble(Double.NaN);
                if(!input.path(key).isNumber()||!Double.isFinite(v)||v<0||v>1200) throw ApiError.bad("INVALID_VESSEL_REFERENCE");
                result.put(key,v);
            }
            if(!isContour) {
                int count=input.path("rimSamples").asInt(0);
                if(count<12||count>1_000_000) throw ApiError.bad("INVALID_VESSEL_REFERENCE");
                result.put("rimSamples",count);
            }
            result.put("rimSource",Set.of("FEATURE_POINTS","MULTIVIEW","CONTOUR").contains(rimSource)?rimSource:"DEPTH");
            if(isContour) {
                if(!input.path("rimDiameterMm").isNumber()||!Double.isFinite(diameter)||diameter<30||diameter>500)
                    throw ApiError.bad("INVALID_VESSEL_REFERENCE");
                var c=input.path("contourEvidence");
                int frames=c.path("frames").asInt(0);
                if(!"circle_contour_pose_v1".equals(c.path("version").asText())
                    ||!c.path("frames").isIntegralNumber()||frames<5||frames>10)
                    throw ApiError.bad("INVALID_VESSEL_REFERENCE");
                var evidence=new LinkedHashMap<String,Object>();
                evidence.put("version","circle_contour_pose_v1");evidence.put("frames",frames);
                var limits=Map.of("meanErrorPx",1.5,"maxHeldoutP95Px",3.0,"maxCenterChangeMm",5.0,
                    "maxDiameterChangeMm",Math.max(2,diameter*.02),"maxNormalChangeDegrees",2.0);
                for(var limit:limits.entrySet()) {
                    var node=c.path(limit.getKey());
                    double value=node.asDouble(Double.NaN);
                    if(!node.isNumber()||!Double.isFinite(value)||value<0||value>limit.getValue())
                        throw ApiError.bad("INVALID_VESSEL_REFERENCE");
                    evidence.put(limit.getKey(),value);
                }
                evidence.put("circularRimAssumed",true);evidence.put("volumeValidated",false);
                result.put("contourEvidence",evidence);
            }
            if(isContour||"MULTIVIEW".equals(rimSource)) {
                var mv=input.path("multiview");
                if(!"sift_pose_v1".equals(mv.path("version").asText())||!mv.path("frameIds").isArray()
                    ||mv.path("frameIds").size()<3||mv.path("frameIds").size()>10)
                    throw ApiError.bad("INVALID_VESSEL_REFERENCE");
                var ids=new ArrayList<String>();
                for(var id:mv.path("frameIds")) {
                    String value=id.asText();
                    if(!value.matches("frame-[0-9]{2}")||ids.contains(value))throw ApiError.bad("INVALID_VESSEL_REFERENCE");
                    ids.add(value);
                }
                var evidence=new LinkedHashMap<String,Object>();
                evidence.put("version","sift_pose_v1");evidence.put("frameIds",ids);
                for(String key:List.of("stableTracks","uniquePoints","elapsedMs")) {
                    long value=mv.path(key).asLong(-1);
                    if(!mv.path(key).isIntegralNumber()||value<0||value>1_000_000)throw ApiError.bad("INVALID_VESSEL_REFERENCE");
                    evidence.put(key,value);
                }
                double baseline=mv.path("baselineMm").asDouble(Double.NaN);
                if(!Double.isFinite(baseline)||baseline<5||baseline>3000)throw ApiError.bad("INVALID_VESSEL_REFERENCE");
                evidence.put("baselineMm",baseline);evidence.put("depthUsed",false);evidence.put("volumeValidated",false);
                result.put("multiview",evidence);
                result.put("rimSampling",isContour?"circle_contour_pose_v1":"multiview_inner_band_v1");
            }
            var points=new ArrayList<List<Double>>();
            for(var p:input.path("rimPoints")) {
                if(points.size()>=24||!p.isArray()||p.size()!=2||!p.get(0).isNumber()||!p.get(1).isNumber()) throw ApiError.bad("INVALID_VESSEL_REFERENCE");
                double x=p.get(0).asDouble(),y=p.get(1).asDouble();
                if(!Double.isFinite(x)||!Double.isFinite(y)||x<0||x>1||y<0||y>1)throw ApiError.bad("INVALID_VESSEL_REFERENCE");
                points.add(List.of(x,y));
            }
            if(points.size()<8)throw ApiError.bad("INVALID_VESSEL_REFERENCE");
            result.put("rimPoints",points);
            boolean sam="mobile_sam_outer_boundary".equals(input.path("boundarySource").asText());
            result.put("boundarySource",sam?"mobile_sam_outer_boundary":"legacy_ai_rim");
            if(sam)result.put("rimAssumption","top_down_outer_boundary_is_rim");
            if(input.has("measurementSelection")) {
                String selected=input.path("selectedCandidate").asText();
                int attempted=input.path("candidateCount").asInt(0),valid=input.path("validCandidateCount").asInt(0);
                if(!"validated_candidates_v1".equals(input.path("measurementSelection").asText())
                    ||!selected.matches("fused|single:frame-[0-9]{2}")||attempted<1||attempted>11||valid<1||valid>attempted)
                    throw ApiError.bad("INVALID_VESSEL_REFERENCE");
                result.put("measurementSelection","validated_candidates_v1");result.put("selectedCandidate",selected);
                result.put("candidateCount",attempted);result.put("validCandidateCount",valid);
            }
        } else {
            String reason=input.path("reason").asText("vessel_not_available_or_uncertain");
            result.put("reason",reason.substring(0,Math.min(100,reason.length())));
            result.put("boundarySource","mobile_sam_outer_boundary".equals(input.path("boundarySource").asText())?"mobile_sam_outer_boundary":"unavailable");
        }
        return result;
    }
}
