package com.example.foodify.ai;

import com.example.foodify.api.Json;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class VesselReferenceTest {
    private final Json json=new Json(new com.fasterxml.jackson.databind.ObjectMapper());
    private String detection(String type,String confidence) {
        return "{\"vesselType\":\""+type+"\",\"confidence\":\""+confidence+"\",\"internalDepthCm\":99,\"rimPoints\":["
            +"{\"x\":0.2,\"y\":0.2},{\"x\":0.5,\"y\":0.1},{\"x\":0.8,\"y\":0.2},{\"x\":0.9,\"y\":0.5},"
            +"{\"x\":0.8,\"y\":0.8},{\"x\":0.5,\"y\":0.9},{\"x\":0.2,\"y\":0.8},{\"x\":0.1,\"y\":0.5}]}";
    }
    @Test void depthComesFromServerDefaultsNotAiNumber() {
        var r=VesselReference.normalize(json.read(detection("flat_plate","high")));
        assertEquals(0.8,r.get("internalDepthCm"));assertEquals(true,r.get("usable"));assertEquals(false,r.get("volumeValidated"));
    }
    @Test void classificationDoesNotRequireAiCoordinates() {
        var r=VesselReference.normalize(json.read("{\"vesselType\":\"flat_plate\",\"confidence\":\"high\"}"));
        assertEquals(true,r.get("usable"));assertEquals(java.util.List.of(),r.get("rimPoints"));
    }
    @Test void uncertaintyNeverEnablesCorrection() {
        for(String type:new String[]{"unknown","soup_bowl"}) {
            var r=VesselReference.normalize(json.read(detection(type,"low")));
            assertEquals(false,r.get("usable"));assertFalse(r.containsKey("internalDepthCm"));
        }
    }
    @Test void nonNormalizedCoordinatesFail() {
        assertThrows(RuntimeException.class,()->VesselReference.normalize(json.read(detection("flat_plate","high").replace("0.2","1.2"))));
    }
    @Test void storedReferenceCannotClaimValidatedOrOverrideDepth() {
        var input=(com.fasterxml.jackson.databind.node.ObjectNode)json.read("{\"vesselType\":\"flat_plate\",\"applied\":true,\"internalDepthCm\":99,\"volumeValidated\":true,\"rimDistanceMm\":300,\"bottomDistanceMm\":308,\"rimRmseMm\":1,\"rimInliers\":0.95,\"rimOffsetMm\":300,\"rimSamples\":20}");
        input.set("rimPoints",new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(
            VesselReference.normalize(json.read(detection("flat_plate","high"))).get("rimPoints")));
        var stored=VesselReference.measurement(input);
        assertEquals(.8,stored.get("internalDepthCm"));assertEquals(false,stored.get("volumeValidated"));
        assertEquals("flat_bottom_approximation",stored.get("bottomModel"));
        input.put("bottomModel","paraboloid_bottom_v1");
        assertEquals("paraboloid_bottom_v1",VesselReference.measurement(input).get("bottomModel"));
        input.put("bottomModel","anything_else");
        assertEquals("flat_bottom_approximation",VesselReference.measurement(input).get("bottomModel"));
        input.put("measurementSelection","validated_candidates_v1");input.put("selectedCandidate","single:frame-02");
        input.put("candidateCount",4);input.put("validCandidateCount",2);
        var selected=VesselReference.measurement(input);
        assertEquals("single:frame-02",selected.get("selectedCandidate"));
        assertEquals(2,selected.get("validCandidateCount"));
        input.put("validCandidateCount",5);
        assertThrows(RuntimeException.class,()->VesselReference.measurement(input));
        input.put("validCandidateCount",2);
        input.put("rimSource","MULTIVIEW");
        input.set("multiview",json.read("{\"version\":\"sift_pose_v1\",\"frameIds\":[\"frame-00\",\"frame-01\",\"frame-02\"],\"stableTracks\":100,\"uniquePoints\":80,\"baselineMm\":40,\"elapsedMs\":500}"));
        assertEquals("MULTIVIEW",VesselReference.measurement(input).get("rimSource"));
        ((com.fasterxml.jackson.databind.node.ObjectNode)input.get("multiview")).put("baselineMm",0);
        assertThrows(RuntimeException.class,()->VesselReference.measurement(input));
        ((com.fasterxml.jackson.databind.node.ObjectNode)input.get("multiview")).put("baselineMm",40);
        input.put("rimDistanceMm",Double.NaN);
        assertThrows(RuntimeException.class,()->VesselReference.measurement(input));
    }
    @Test void contourReferenceRequiresStabilityEvidenceInsteadOfPointStatistics() {
        var input=(com.fasterxml.jackson.databind.node.ObjectNode)json.read("""
            {"vesselType":"flat_plate","applied":true,"rimSource":"CONTOUR",
             "rimDiameterMm":180,"rimDistanceMm":300,"bottomDistanceMm":308,"rimOffsetMm":300,
             "contourEvidence":{"version":"circle_contour_pose_v1","frames":6,"meanErrorPx":0.5,
              "maxHeldoutP95Px":1.2,"maxCenterChangeMm":0.8,"maxDiameterChangeMm":0.2,"maxNormalChangeDegrees":0.4},
             "multiview":{"version":"sift_pose_v1","frameIds":["frame-00","frame-01","frame-02"],
              "stableTracks":100,"uniquePoints":80,"baselineMm":40,"elapsedMs":500}}
            """);
        input.set("rimPoints",new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(
            VesselReference.normalize(json.read(detection("flat_plate","high"))).get("rimPoints")));
        var stored=VesselReference.measurement(input);
        assertEquals("CONTOUR",stored.get("rimSource"));
        assertFalse(stored.containsKey("rimSamples"));
        ((com.fasterxml.jackson.databind.node.ObjectNode)input.get("contourEvidence")).put("maxHeldoutP95Px",3.1);
        assertThrows(RuntimeException.class,()->VesselReference.measurement(input));
    }
}
