package com.example.foodify.api;
import com.example.foodify.auth.AuthService;
import com.example.foodify.ai.*;
import com.example.foodify.food.FoodService;
import com.example.foodify.storage.PhotoStore;
import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import javax.imageio.ImageIO;
import java.time.*;
import java.util.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest @AutoConfigureMockMvc
class WorkflowTest {
    @Autowired MockMvc mvc; @Autowired ObjectMapper mapper; @Autowired JdbcTemplate db;
    @Autowired AuthService auth; @Autowired Json json; @Autowired PhotoStore photos;
    @Autowired FoodService foods; @Autowired TransactionTemplate tx; @Autowired OpenAiClient ai;
    @Autowired com.example.foodify.meal.MealService meals;
    @Autowired AiConsent consentService;
    String token,other;
    @BeforeEach void setup() {
        token=(String)auth.signup(UUID.randomUUID()+"@example.com","safe-password-123").get("accessToken");
        other=(String)auth.signup(UUID.randomUUID()+"@example.com","safe-password-123").get("accessToken");
        consentService.accept(auth.member(token),AiConsent.VERSION);
        if(db.queryForObject("SELECT COUNT(*) FROM foods WHERE id='test-food'",Integer.class)==0)
            db.update("INSERT INTO foods(id,name,aliases,basis_grams,kcal,carbs,protein,fat,source,source_version) VALUES('test-food','시험 음식','',100,200,30,10,5,'TEST FIXTURE ONLY','test-v1')");
    }
    JsonNode body(String s) throws Exception {return mapper.readTree(s);}
    JsonNode upload(String key) throws Exception {
        var out=new ByteArrayOutputStream();ImageIO.write(new BufferedImage(10,10,BufferedImage.TYPE_INT_RGB),"jpg",out);
        return body(mvc.perform(multipart("/api/v1/meals").file(new MockMultipartFile("images","meal.jpg","image/jpeg",out.toByteArray()))
            .param("eatenAt",Long.toString(System.currentTimeMillis())).param("consent","true")
            .header("Idempotency-Key",key).header("Authorization","Bearer "+token)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
    }
    @Test void uploadsAreIdempotentAndOwnerOnly() throws Exception {
        String key=UUID.randomUUID().toString();JsonNode first=upload(key),second=upload(key);
        assertEquals(first.path("id"),second.path("id"));
        mvc.perform(get("/api/v1/meals/"+first.path("id").asText()).header("Authorization","Bearer "+other)).andExpect(status().isNotFound());
    }
    @Test void arPreviewUsesMeasuredHeightWithoutAi() throws Exception {
        // "other" has no AI consent: the preview makes no AI call, so it is still allowed.
        var preview=body(mvc.perform(post("/api/v1/ar/preview").header("Authorization","Bearer "+other).contentType("application/json")
            .content("{\"foodName\":\"시험 음식\",\"foodId\":\"test-food\",\"areaCm2\":20,\"heightCm\":1.5,\"distanceMm\":300}"))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertEquals(30.0,preview.path("volumeMl").asDouble(),1e-9);
        assertEquals(1.5,preview.path("heightCm").asDouble(),1e-9);
        assertTrue(preview.path("grams").asDouble()>0);
        for(String bad:new String[]{"\"areaCm2\":3000,\"heightCm\":1","\"areaCm2\":20,\"heightCm\":0","\"areaCm2\":20,\"heightCm\":31"})
            mvc.perform(post("/api/v1/ar/preview").header("Authorization","Bearer "+token).contentType("application/json")
                .content("{\"foodName\":\"시험 음식\","+bad+"}")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/v1/ar/preview").contentType("application/json")
            .content("{\"foodName\":\"시험 음식\",\"areaCm2\":20,\"heightCm\":1}")).andExpect(status().isUnauthorized());
    }
    @Test void vesselDetectionRequiresAuthenticationConsentAndValidInput() throws Exception {
        mvc.perform(post("/api/v1/ar/vessel").contentType("application/json").content("{}"))
            .andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/ar/vessel").header("Authorization","Bearer "+other).contentType("application/json").content("{}"))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("AI_CONSENT_REQUIRED"));
        mvc.perform(post("/api/v1/ar/vessel").header("Authorization","Bearer "+token).contentType("application/json").content("{\"foodName\":\"밥\",\"imageBase64\":\"%%%\"}"))
            .andExpect(status().isBadRequest());
    }
    @Test void correctedVesselReferenceSurvivesMealSaveAsUnvalidated() throws Exception {
        JsonNode meal=upload(UUID.randomUUID().toString());String id=meal.path("id").asText();
        var vessel=new LinkedHashMap<String,Object>();
        vessel.put("vesselType","flat_plate");vessel.put("applied",true);vessel.put("internalDepthCm",99);
        vessel.put("rimDistanceMm",300);vessel.put("bottomDistanceMm",308);vessel.put("rimRmseMm",1);
        vessel.put("rimInliers",.95);vessel.put("rimOffsetMm",300);vessel.put("rimSamples",24);
        vessel.put("rimPoints",List.of(List.of(.2,.2),List.of(.5,.1),List.of(.8,.2),List.of(.9,.5),List.of(.8,.8),List.of(.5,.9),List.of(.2,.8),List.of(.1,.5)));
        vessel.put("rimSource","MULTIVIEW");
        vessel.put("multiview",Map.of("version","sift_pose_v1","frameIds",List.of("frame-00","frame-01","frame-02"),
            "stableTracks",100,"uniquePoints",80,"baselineMm",40.0,"elapsedMs",500,"depthUsed",true,"volumeValidated",true));
        var measurement=Map.of("method","AREA_HEIGHT","areaCm2",20,"heightCm",1.5,
            "heightMethod","MULTIVIEW","heightSampleCount",30,"qualityHold",false,"vesselReference",vessel);
        var patchBody=Map.of("version",0,"items",List.of(Map.of("name","시험 음식","foodId","test-food",
            "grams",1,"confirmed",true,"arMeasurement",measurement)));
        mvc.perform(patch("/api/v1/meals/"+id).header("Authorization","Bearer "+token).contentType("application/json").content(json.write(patchBody)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items[0].weightMeasurement.vesselReference.applied").value(true))
            .andExpect(jsonPath("$.items[0].weightMeasurement.vesselReference.internalDepthCm").value(.8))
            .andExpect(jsonPath("$.items[0].weightMeasurement.vesselReference.rimSource").value("MULTIVIEW"))
            .andExpect(jsonPath("$.items[0].weightMeasurement.vesselReference.multiview.depthUsed").value(false))
            .andExpect(jsonPath("$.items[0].weightMeasurement.vesselReference.multiview.volumeValidated").value(false))
            .andExpect(jsonPath("$.items[0].weightMeasurement.heightMethod").value("MULTIVIEW"))
            .andExpect(jsonPath("$.items[0].weightMeasurement.qualityHold").value(true))
            .andExpect(jsonPath("$.items[0].weightMeasurement.volumeValidated").value(false));
    }
    String registerVessel(String bearer,double depth) throws Exception {
        var hist=new ArrayList<Double>(Collections.nCopies(64,0.0));hist.set(5,1.0);
        var created=body(mvc.perform(post("/api/v1/vessels").header("Authorization","Bearer "+bearer).contentType("application/json")
            .content(json.write(Map.of("name","내 국그릇","depthMm",depth,"diameterMm",157.2,"appearance",hist,
                "evidence",Map.of("floorPoints",90,"rimRmseMm",2.5,"injected","x")))))
            .andExpect(status().isOk()).andReturn().getResponse().getContentAsString());
        assertFalse(created.path("evidence").has("injected"));
        return created.path("id").asText();
    }
    @Test void registeredVesselsAreOwnerScopedAndValidated() throws Exception {
        String id=registerVessel(token,36.9);
        mvc.perform(get("/api/v1/vessels").header("Authorization","Bearer "+token))
            .andExpect(status().isOk()).andExpect(jsonPath("$[0].depthMm").value(36.9)).andExpect(jsonPath("$[0].appearance.length()").value(64));
        mvc.perform(get("/api/v1/vessels").header("Authorization","Bearer "+other)).andExpect(jsonPath("$.length()").value(0));
        for(String bad:new String[]{"{\"name\":\"\",\"depthMm\":30,\"diameterMm\":150}","{\"name\":\"a\",\"depthMm\":200,\"diameterMm\":150}",
            "{\"name\":\"a\",\"depthMm\":30,\"diameterMm\":150,\"appearance\":[1,2]}"})
            mvc.perform(post("/api/v1/vessels").header("Authorization","Bearer "+token).contentType("application/json").content(bad))
                .andExpect(status().isBadRequest());
        mvc.perform(delete("/api/v1/vessels/"+id).header("Authorization","Bearer "+other)).andExpect(status().isNotFound());
        mvc.perform(delete("/api/v1/vessels/"+id).header("Authorization","Bearer "+token)).andExpect(status().isOk());
    }
    @Test void contourRegistrationKeepsUnvalidatedProvenanceAndRejectsUnstablePlane() throws Exception {
        var contour=new LinkedHashMap<String,Object>(Map.of("version","circle_contour_pose_v1","frames",6,
            "meanErrorPx",.5,"maxHeldoutP95Px",1.2,"maxCenterChangeMm",.8,"maxDiameterChangeMm",.2,"maxNormalChangeDegrees",.4));
        contour.put("volumeValidated",true);contour.put("floorDepthInferred",true);
        var body=Map.of("name","윤곽 등록 시험","depthMm",30,"diameterMm",150,
            "evidence",Map.of("rimMethod","circle_contour_pose_v1","contourEvidence",contour));
        mvc.perform(post("/api/v1/vessels").header("Authorization","Bearer "+token).contentType("application/json").content(json.write(body)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.evidence.rimMethod").value("circle_contour_pose_v1"))
            .andExpect(jsonPath("$.evidence.contourEvidence.volumeValidated").value(false))
            .andExpect(jsonPath("$.evidence.contourEvidence.floorDepthInferred").value(false));
        contour.put("maxCenterChangeMm",14.8);
        mvc.perform(post("/api/v1/vessels").header("Authorization","Bearer "+token).contentType("application/json").content(json.write(body)))
            .andExpect(status().isBadRequest());
    }
    @Test void mealSaveUsesOnlyOwnRegisteredVesselDepth() throws Exception {
        String mine=registerVessel(token,36.9),theirs=registerVessel(other,50.0);
        JsonNode meal=upload(UUID.randomUUID().toString());String id=meal.path("id").asText();
        var vessel=new LinkedHashMap<String,Object>();
        vessel.put("vesselType","soup_bowl");vessel.put("applied",true);vessel.put("internalDepthCm",99);
        vessel.put("rimDistanceMm",400);vessel.put("bottomDistanceMm",437);vessel.put("rimRmseMm",1);
        vessel.put("rimInliers",.95);vessel.put("rimOffsetMm",400);vessel.put("rimSamples",24);vessel.put("rimDiameterMm",158.0);
        vessel.put("rimPoints",List.of(List.of(.2,.2),List.of(.5,.1),List.of(.8,.2),List.of(.9,.5),List.of(.8,.8),List.of(.5,.9),List.of(.2,.8),List.of(.1,.5)));
        vessel.put("registeredVesselId",theirs);
        var measurement=new LinkedHashMap<String,Object>(Map.of("method","AREA_HEIGHT","areaCm2",20,"heightCm",1.5,"heightMethod","MULTIVIEW","vesselReference",vessel));
        var patchBody=Map.of("version",0,"items",List.of(Map.of("name","시험 음식","foodId","test-food","grams",1,"confirmed",true,"arMeasurement",measurement)));
        mvc.perform(patch("/api/v1/meals/"+id).header("Authorization","Bearer "+token).contentType("application/json").content(json.write(patchBody)))
            .andExpect(status().isBadRequest());
        vessel.put("registeredVesselId",mine);
        mvc.perform(patch("/api/v1/meals/"+id).header("Authorization","Bearer "+token).contentType("application/json").content(json.write(patchBody)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items[0].weightMeasurement.vesselReference.internalDepthCm").value(3.69))
            .andExpect(jsonPath("$.items[0].weightMeasurement.vesselReference.depthBasis").value("registered_empty_scan_v1"))
            .andExpect(jsonPath("$.items[0].weightMeasurement.vesselReference.registeredVesselName").value("내 국그릇"))
            .andExpect(jsonPath("$.items[0].weightMeasurement.vesselReference.rimDiameterMm").value(158.0))
            .andExpect(jsonPath("$.items[0].weightMeasurement.volumeValidated").value(false));
        // AI type missing: allowed only with the member's registered vessel.
        vessel.put("vesselType","unknown");
        var version=body(mvc.perform(get("/api/v1/meals/"+id).header("Authorization","Bearer "+token)).andReturn().getResponse().getContentAsString()).path("version").asLong();
        var unknownBody=Map.of("version",version,"items",List.of(Map.of("name","시험 음식","foodId","test-food","grams",1,"confirmed",true,"arMeasurement",measurement)));
        mvc.perform(patch("/api/v1/meals/"+id).header("Authorization","Bearer "+token).contentType("application/json").content(json.write(unknownBody)))
            .andExpect(status().isOk())
            .andExpect(jsonPath("$.items[0].weightMeasurement.vesselReference.internalDepthCm").value(3.69));
        vessel.remove("registeredVesselId");
        var noIdBody=Map.of("version",version+1,"items",List.of(Map.of("name","시험 음식","foodId","test-food","grams",1,"confirmed",true,"arMeasurement",measurement)));
        mvc.perform(patch("/api/v1/meals/"+id).header("Authorization","Bearer "+token).contentType("application/json").content(json.write(noIdBody)))
            .andExpect(status().isBadRequest());
    }
    @Test void consentIsMemberScopedVersionedAndRevocable() throws Exception {
        mvc.perform(get("/api/v1/me/ai-consent").header("Authorization","Bearer "+other))
            .andExpect(status().isOk()).andExpect(jsonPath("$.accepted").value(false));
        mvc.perform(put("/api/v1/me/ai-consent").header("Authorization","Bearer "+other).contentType("application/json").content("{\"version\":\"old\",\"accepted\":true}"))
            .andExpect(status().isConflict());
        mvc.perform(put("/api/v1/me/ai-consent").header("Authorization","Bearer "+other).contentType("application/json").content("{\"version\":\""+AiConsent.VERSION+"\",\"accepted\":true}"))
            .andExpect(status().isOk()).andExpect(jsonPath("$.accepted").value(true)).andExpect(jsonPath("$.acceptedAt").isNumber());
        var first=consentService.get(auth.member(other));
        assertEquals(first.get("acceptedAt"),consentService.accept(auth.member(other),AiConsent.VERSION).get("acceptedAt"));
        mvc.perform(delete("/api/v1/me/ai-consent").header("Authorization","Bearer "+other))
            .andExpect(status().isOk()).andExpect(jsonPath("$.accepted").value(false)).andExpect(jsonPath("$.revokedAt").isNumber());
        assertEquals(true,consentService.get(auth.member(token)).get("accepted"));
        assertThrows(ApiError.class,()->AiConsent.require(db,auth.member(other)));
        assertEquals(true,consentService.accept(auth.member(other),AiConsent.VERSION).get("accepted"));
        db.update("UPDATE members SET ai_consent_version='old' WHERE id=?",auth.member(other));
        assertThrows(ApiError.class,()->AiConsent.require(db,auth.member(other)));
    }
    @Test void revokedConsentBlocksUploadRetryAndQueuedWorker() throws Exception {
        db.update("UPDATE analyses SET status='SUPERSEDED' WHERE status='QUEUED'");
        var meal=upload(UUID.randomUUID().toString());
        consentService.revoke(auth.member(token));
        mvc.perform(multipart("/api/v1/meals").file(new MockMultipartFile("images","x.jpg","image/jpeg",new byte[]{1}))
            .param("eatenAt",Long.toString(System.currentTimeMillis())).param("consent","true")
            .header("Idempotency-Key","blocked").header("Authorization","Bearer "+token))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("AI_CONSENT_REQUIRED"));
        mvc.perform(post("/api/v1/meals/"+meal.path("id").asText()+"/analyses").header("Authorization","Bearer "+token))
            .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("AI_CONSENT_REQUIRED"));
        var fake=org.mockito.Mockito.mock(OpenAiClient.class);
        new AnalysisWorker(db,tx,fake,photos,json,foods).tick();
        org.mockito.Mockito.verifyNoInteractions(fake);
        assertEquals("INCOMPLETE",meals.get(auth.member(token),meal.path("id").asText()).get("status"));
        assertEquals("AI_CONSENT_REQUIRED",db.queryForObject("SELECT error_code FROM analyses WHERE meal_id=?",String.class,meal.path("id").asText()));
    }
    @Test void autoGoalsArePreviewedAndSavedForOwnerOnly() throws Exception {
        String profile="{\"age\":30,\"sex\":\"MALE\",\"heightCm\":180,\"weightKg\":80,\"activityLevel\":\"SEDENTARY\",\"generalAdultConfirmed\":true,\"kcal\":1,\"purpose\":\"ignored\"}";
        mvc.perform(post("/api/v1/me/goals/preview").header("Authorization","Bearer "+token).contentType("application/json").content(profile))
            .andExpect(status().isOk()).andExpect(jsonPath("$.kcal").value(2136));
        mvc.perform(get("/api/v1/me").header("Authorization","Bearer "+token)).andExpect(jsonPath("$.goals.kcal").doesNotExist());
        mvc.perform(put("/api/v1/me/goals").header("Authorization","Bearer "+token).contentType("application/json").content(profile))
            .andExpect(status().isOk()).andExpect(jsonPath("$.kcal").value(2136)).andExpect(jsonPath("$.purpose").doesNotExist());
        mvc.perform(get("/api/v1/me").header("Authorization","Bearer "+token)).andExpect(jsonPath("$.goals.profile.age").value(30));
        mvc.perform(get("/api/v1/me").header("Authorization","Bearer "+other)).andExpect(jsonPath("$.goals.kcal").doesNotExist());
        mvc.perform(post("/api/v1/me/goals/preview").contentType("application/json").content(profile)).andExpect(status().isUnauthorized());
    }
    @Test void analysisCompletesAutomaticallyWithNutritionEvidence() throws Exception {
        db.update("UPDATE analyses SET status='SUPERSEDED' WHERE status='QUEUED'");
        JsonNode meal=upload(UUID.randomUUID().toString());
        var fake=org.mockito.Mockito.mock(OpenAiClient.class);
        org.mockito.Mockito.when(fake.analyze(org.mockito.ArgumentMatchers.anyList(),org.mockito.ArgumentMatchers.anyMap())).thenReturn(json.read("{\"items\":[{\"name\":\"시험 음식\",\"grams\":150,\"weightEstimate\":{\"lowerGrams\":100,\"upperGrams\":200,\"assumptions\":[\"보통 크기\"]},\"ingredients\":[],\"uncertainty\":\"사진 추정\"}]}"));
        org.mockito.Mockito.when(fake.chooseCandidates(org.mockito.ArgumentMatchers.any())).thenReturn(json.read("{\"selections\":[{\"index\":0,\"foodId\":\"test-food\"}]}"));
        new AnalysisWorker(db,tx,fake,photos,json,foods).tick();
        var result=meals.get(auth.member(token),meal.path("id").asText());
        var item=((JsonNode)result.get("items")).get(0);
        assertEquals(300,item.path("nutrition").path("kcal").asInt());
        assertFalse(item.path("confirmed").asBoolean());
        assertEquals("COMPLETE",result.get("status"));
        assertEquals(false,result.get("analysisEnabled"));
        assertEquals(100,item.path("weightEstimate").path("lowerGrams").asInt());
        var saved=meals.update(auth.member(token),meal.path("id").asText(),((Number)result.get("version")).longValue(),json.read("[{\"name\":\"시험 음식\",\"foodId\":\"test-food\",\"grams\":150}]"));
        assertTrue(((JsonNode)saved.get("items")).get(0).has("weightEstimate"));
        var edited=meals.update(auth.member(token),meal.path("id").asText(),((Number)saved.get("version")).longValue(),json.read("[{\"name\":\"시험 음식\",\"foodId\":\"test-food\",\"grams\":170}]"));
        assertFalse(((JsonNode)edited.get("items")).get(0).has("weightEstimate"));
    }
    @Test void correctionRecalculatesAndProtectsVersion() throws Exception {
        JsonNode meal=upload(UUID.randomUUID().toString());String id=meal.path("id").asText();
        String patch="{\"version\":0,\"items\":[{\"name\":\"시험 음식\",\"foodId\":\"test-food\",\"grams\":150,\"confirmed\":true}]}";
        mvc.perform(patch("/api/v1/meals/"+id).header("Authorization","Bearer "+token).contentType("application/json").content(patch)).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("COMPLETE")).andExpect(jsonPath("$.items[0].nutrition.kcal").value(300));
        mvc.perform(patch("/api/v1/meals/"+id).header("Authorization","Bearer "+token).contentType("application/json").content(patch)).andExpect(status().isConflict());
        String today=LocalDate.now(ZoneId.of("Asia/Seoul")).toString();
        mvc.perform(get("/api/v1/nutrition/summary").param("from",today).param("to",today).header("Authorization","Bearer "+token)).andExpect(status().isOk()).andExpect(jsonPath("$.totals.kcal").value(300));
    }
    @Test void incompleteDoesNotEnterTotalsAndMissingKeyIsExplicit() throws Exception {
        JsonNode meal=upload(UUID.randomUUID().toString());
        new AnalysisWorker(db,tx,ai,photos,json,foods).tick();
        // Worker may process an older queued record first; each invocation is bounded.
        for(int i=0;i<10 && "QUEUED".equals(db.queryForObject("SELECT status FROM analyses WHERE meal_id=?",String.class,meal.path("id").asText()));i++) new AnalysisWorker(db,tx,ai,photos,json,foods).tick();
        assertEquals("OPENAI_NOT_CONFIGURED",db.queryForObject("SELECT error_code FROM analyses WHERE meal_id=?",String.class,meal.path("id").asText()));
    }
    @Test void refreshRotatesAndLogoutRevokes() throws Exception {
        var session=auth.signup(UUID.randomUUID()+"@example.com","safe-password-123");
        String refresh=(String)session.get("refreshToken");var rotated=auth.refresh(refresh);
        assertThrows(ApiError.class,()->auth.refresh(refresh));
        assertNull(auth.member((String)session.get("accessToken")));
        auth.logout((String)rotated.get("accessToken"));assertNull(auth.member((String)rotated.get("accessToken")));
    }
    @Test void deletionRevokesMemberAndPhotos() throws Exception {
        JsonNode meal=upload(UUID.randomUUID().toString());
        mvc.perform(delete("/api/v1/me").header("Authorization","Bearer "+token)).andExpect(status().isOk());
        mvc.perform(get("/api/v1/me").header("Authorization","Bearer "+token)).andExpect(status().isUnauthorized());
        assertEquals(0,db.queryForObject("SELECT COUNT(*) FROM photos WHERE meal_id=?",Integer.class,meal.path("id").asText()));
    }
    @Test void nutritionNullIsNotZero() {
        assertEquals("NEEDS_REVIEW",foods.calculate(json.read("{\"name\":\"미상\",\"grams\":100,\"foodId\":\"absent\",\"confirmed\":true}")).get("status"));
        assertEquals(new java.math.BigDecimal("300.00"),FoodService.scale(new java.math.BigDecimal("200"),new java.math.BigDecimal("150"),new java.math.BigDecimal("100")));
    }
    @Test void delayedAnalysisCannotOverwriteUserCorrection() throws Exception {
        db.update("UPDATE analyses SET status='SUPERSEDED' WHERE status='QUEUED'");
        JsonNode meal=upload(UUID.randomUUID().toString());String id=meal.path("id").asText();
        var fake=org.mockito.Mockito.mock(OpenAiClient.class);
        org.mockito.Mockito.when(fake.analyze(org.mockito.ArgumentMatchers.anyList(),org.mockito.ArgumentMatchers.anyMap())).thenAnswer(invocation->{
            meals.update(auth.member(token),id,0,json.read("[{\"name\":\"사용자 수정\",\"foodId\":\"test-food\",\"grams\":100,\"confirmed\":true}]"));
            return json.read("{\"items\":[{\"name\":\"다른 음식\",\"grams\":100,\"ingredients\":[],\"uncertainty\":\"\"}]}");
        });
        new AnalysisWorker(db,tx,fake,photos,json,foods).tick();
        var result=meals.get(auth.member(token),id);
        assertEquals("COMPLETE",result.get("status"));assertEquals("사용자 수정",((JsonNode)result.get("items")).get(0).path("name").asText());
        assertEquals("SUPERSEDED",db.queryForObject("SELECT status FROM analyses WHERE meal_id=?",String.class,id));
    }
}
