package com.example.foodify.api;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import java.security.Principal;
import java.util.*;

/** Member's registered vessels (empty-vessel scans measured on the device). No AI call. */
@RestController @RequestMapping("/api/v1/vessels")
public class VesselController {
    static final int MAX_VESSELS=20, HISTOGRAM_SIZE=64;
    private final JdbcTemplate db; private final Json json;
    public VesselController(JdbcTemplate db,Json json) {this.db=db;this.json=json;}

    @GetMapping public List<Map<String,Object>> list(Principal p) {
        return db.queryForList("SELECT id,name,depth_mm,diameter_mm,appearance,evidence,created_at FROM user_vessels WHERE member_id=? ORDER BY created_at",p.getName())
            .stream().map(this::view).toList();
    }
    private Map<String,Object> view(Map<String,Object> row) {
        var out=new LinkedHashMap<String,Object>();
        out.put("id",row.get("id"));out.put("name",row.get("name"));
        out.put("depthMm",row.get("depth_mm"));out.put("diameterMm",row.get("diameter_mm"));
        out.put("appearance",row.get("appearance")==null?null:json.read((String)row.get("appearance")));
        out.put("evidence",json.read((String)row.get("evidence")));out.put("createdAt",row.get("created_at"));
        return out;
    }
    @PostMapping public Map<String,Object> create(Principal p,@RequestBody JsonNode body) {
        String name=body.path("name").asText("").trim();
        double depth=body.path("depthMm").asDouble(Double.NaN),diameter=body.path("diameterMm").asDouble(Double.NaN);
        if(name.isEmpty()||name.length()>40||!body.path("depthMm").isNumber()||!(depth>=5&&depth<=150)
            ||!body.path("diameterMm").isNumber()||!(diameter>=30&&diameter<=500)) throw ApiError.bad("INVALID_VESSEL");
        String appearance=null;
        if(body.hasNonNull("appearance")) {
            var a=body.path("appearance");double sum=0;
            if(!a.isArray()||a.size()!=HISTOGRAM_SIZE) throw ApiError.bad("INVALID_VESSEL");
            for(var v:a) {double x=v.asDouble(Double.NaN);if(!v.isNumber()||!(x>=0&&x<=1)) throw ApiError.bad("INVALID_VESSEL");sum+=x;}
            if(Math.abs(sum-1)>1e-3) throw ApiError.bad("INVALID_VESSEL");
            appearance=json.write(a);
        }
        // Keep only bounded scan provenance; never a weight or user-entered dimension.
        var evidence=new LinkedHashMap<String,Object>();
        var e=body.path("evidence");
        for(String key:List.of("floorPoints","floorSpreadMm","rimSamples","rimSupportedSectors","rimRmseMm","rimInliers","rimTiltDegrees")) {
            double v=e.path(key).asDouble(Double.NaN);
            if(e.path(key).isNumber()&&Double.isFinite(v)&&v>=0&&v<=1_000_000) evidence.put(key,v);
        }
        evidence.put("method","empty_multiview_floor_v1");evidence.put("volumeValidated",false);
        if("circle_contour_pose_v1".equals(e.path("rimMethod").asText())) {
            var c=e.path("contourEvidence");var contour=new LinkedHashMap<String,Object>();
            if(!"circle_contour_pose_v1".equals(c.path("version").asText()))throw ApiError.bad("INVALID_VESSEL");
            for(String key:List.of("frames","meanErrorPx","maxHeldoutP95Px","maxCenterChangeMm","maxDiameterChangeMm","maxNormalChangeDegrees")) {
                double value=c.path(key).asDouble(Double.NaN);
                if(!c.path(key).isNumber()||!Double.isFinite(value)||value<0||value>1_000_000)throw ApiError.bad("INVALID_VESSEL");
                contour.put(key,value);
            }
            if(c.path("frames").asDouble()<5||c.path("frames").asDouble()>10||c.path("maxCenterChangeMm").asDouble()>5
                ||c.path("maxHeldoutP95Px").asDouble()>3||c.path("maxNormalChangeDegrees").asDouble()>2)
                throw ApiError.bad("INVALID_VESSEL");
            contour.put("version","circle_contour_pose_v1");contour.put("circularRimAssumed",true);
            contour.put("floorDepthInferred",false);contour.put("volumeValidated",false);
            evidence.put("rimMethod","circle_contour_pose_v1");evidence.put("contourEvidence",contour);
        } else evidence.put("rimMethod","point_cloud_plane_v1");
        String id=UUID.randomUUID().toString();
        synchronized(this) {
            Integer count=db.queryForObject("SELECT COUNT(*) FROM user_vessels WHERE member_id=?",Integer.class,p.getName());
            if(count!=null&&count>=MAX_VESSELS) throw ApiError.conflict("VESSEL_LIMIT");
            db.update("INSERT INTO user_vessels VALUES(?,?,?,?,?,?,?,?)",id,p.getName(),name,depth,diameter,appearance,json.write(evidence),System.currentTimeMillis());
        }
        return view(db.queryForMap("SELECT id,name,depth_mm,diameter_mm,appearance,evidence,created_at FROM user_vessels WHERE id=?",id));
    }
    @DeleteMapping("/{id}") public void delete(Principal p,@PathVariable String id) {
        if(db.update("DELETE FROM user_vessels WHERE id=? AND member_id=?",id,p.getName())==0) throw ApiError.missing();
    }
}
