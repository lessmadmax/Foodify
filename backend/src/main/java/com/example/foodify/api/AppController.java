package com.example.foodify.api;
import com.example.foodify.ai.OpenAiClient;
import com.example.foodify.goal.GoalCalculator;
import com.example.foodify.auth.AuthService;
import com.example.foodify.meal.MealService;
import com.example.foodify.food.FoodService;
import com.example.foodify.storage.PhotoStore;
import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.http.*;
import java.security.Principal;
import java.time.*;
import java.util.*;

@RestController @RequestMapping("/api/v1")
public class AppController {
    private final JdbcTemplate db;private final MealService meals;private final FoodService foods;private final PhotoStore photos;private final Json json;private final OpenAiClient ai;
    public AppController(JdbcTemplate db,MealService meals,FoodService foods,PhotoStore photos,Json json,OpenAiClient ai) {this.db=db;this.meals=meals;this.foods=foods;this.photos=photos;this.json=json;this.ai=ai;}
    @GetMapping("/me") public Map<String,Object> me(Principal p) {
        var row=db.queryForMap("SELECT id,email,goals FROM members WHERE id=?",p.getName());
        var goals=json.read((String)row.get("goals"));
        if(goals.isObject()) ((com.fasterxml.jackson.databind.node.ObjectNode)goals).remove("purpose");
        row.put("goals",goals);return row;
    }
    @PostMapping("/me/goals/preview") public Object previewGoals(@RequestBody JsonNode body) {return GoalCalculator.calculate(body);}
    @PutMapping("/me/goals") public Object goals(Principal p,@RequestBody JsonNode body) {
        var validated=GoalCalculator.calculate(body);
        db.update("UPDATE members SET goals=? WHERE id=?",json.write(validated),p.getName());return validated;
    }
    @DeleteMapping("/me") public void deleteMe(Principal p) {meals.deleteMember(p.getName());}
    @org.springframework.beans.factory.annotation.Autowired private AiConsent consentService;
    @GetMapping("/me/ai-consent") public Object consent(Principal p) {return consentService.get(p.getName());}
    @PutMapping("/me/ai-consent") public Object acceptConsent(Principal p,@RequestBody JsonNode body) {
        if(!body.path("accepted").asBoolean(false)) throw ApiError.bad("AI_CONSENT_REQUIRED");
        return consentService.accept(p.getName(),body.path("version").asText());
    }
    @DeleteMapping("/me/ai-consent") public Object revokeConsent(Principal p) {return consentService.revoke(p.getName());}
    @GetMapping("/foods") public Object foods(@RequestParam String query,@RequestParam(required=false) String scope) {
        return "processed".equals(scope)?foods.searchProcessed(query):foods.search(query);
    }
    @GetMapping("/foods/kinds") public Object foodKinds(@RequestParam String foodId) {return foods.kinds(foodId);}
    @GetMapping("/meals") public Object list(Principal p) {return meals.list(p.getName());}
    @GetMapping("/meals/{id}") public Object meal(Principal p,@PathVariable String id) {return meals.get(p.getName(),id);}
    @PostMapping(value="/meals",consumes=MediaType.MULTIPART_FORM_DATA_VALUE)
    public Object create(Principal p,@RequestHeader("Idempotency-Key") String key,@RequestParam long eatenAt,@RequestParam(defaultValue="{}") String captureInfo,@RequestPart("images") List<MultipartFile> images) throws Exception {
        AiConsent.require(db,p.getName());
        if(key.isBlank()||key.length()>100||images.isEmpty()||images.size()>3||eatenAt<=0||eatenAt>System.currentTimeMillis()+86400000) throw ApiError.bad("INVALID_UPLOAD");
        if(captureInfo.length()>64000 || !json.read(captureInfo).isObject()) throw ApiError.bad("INVALID_CAPTURE");
        captureInfo = json.write(com.example.foodify.ai.CaptureEvidence.normalizeForStorage(json.read(captureInfo),images.size()));
        if(captureInfo.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>64000) throw ApiError.bad("INVALID_CAPTURE");
        var saved=new ArrayList<String>();
        try {
            for(var file:images) saved.add(photos.save(file));
            var result=meals.create(p.getName(),key,eatenAt,captureInfo,saved);
            // Files from a replay are not referenced by the original meal.
            for(String s:saved) if(db.queryForObject("SELECT COUNT(*) FROM photos WHERE storage_key=?",Integer.class,s)==0) photos.delete(s);
            return result;
        } catch(Exception e) {for(String s:saved) if(db.queryForObject("SELECT COUNT(*) FROM photos WHERE storage_key=?",Integer.class,s)==0) photos.delete(s);throw e;}
    }
    @PatchMapping("/meals/{id}") public Object update(Principal p,@PathVariable String id,@RequestBody JsonNode body) {
        if(!body.path("version").isIntegralNumber()) throw ApiError.bad("VERSION_REQUIRED");
        return meals.update(p.getName(),id,body.get("version").asLong(),body.path("items"));
    }
    @DeleteMapping("/meals/{id}") public void delete(Principal p,@PathVariable String id) {meals.delete(p.getName(),id);}
    @PostMapping("/meals/{id}/analyses") public Object retry(Principal p,@PathVariable String id) {AiConsent.require(db,p.getName());return meals.retry(p.getName(),id);}
    @GetMapping("/nutrition/summary") public Object summary(Principal p,@RequestParam LocalDate from,@RequestParam LocalDate to) {return meals.summary(p.getName(),from,to);}
    /** AR weight: AI vessel type for the AR photo (JSON body: foodName, imageBase64). */
    @PostMapping("/ar/vessel") public Object vessel(Principal p,@RequestBody JsonNode body) {
        AiConsent.require(db,p.getName());
        String name=body.path("foodName").asText("").trim(),encoded=body.path("imageBase64").asText("");
        if(name.isEmpty()||name.length()>100||encoded.isEmpty()||encoded.length()>4_000_000) throw ApiError.bad("INVALID_VESSEL_REQUEST");
        byte[] image;
        try {image=Base64.getDecoder().decode(encoded);} catch(IllegalArgumentException e) {throw ApiError.bad("INVALID_VESSEL_REQUEST");}
        return ai.locateVessel(image,name);
    }
    /** Preview with a height measured on the device (depth or feature points): no AI call. */
    @PostMapping("/ar/preview") public Object arPreview(@RequestBody JsonNode body) {
        String name=body.path("foodName").asText("").trim();
        double area=body.path("areaCm2").asDouble(Double.NaN),height=body.path("heightCm").asDouble(Double.NaN);
        if(name.isEmpty()||name.length()>100||!(area>0&&area<=MealService.MAX_AREA_CM2)||!(height>0&&height<=MealService.MAX_HEIGHT_CM))
            throw ApiError.bad("INVALID_FOOD_HEIGHT_REQUEST");
        var result=new LinkedHashMap<String,Object>(meals.areaHeightPreview(name,body.path("foodId").asText(""),area,height));
        result.put("heightCm",height); result.put("areaCm2",area);
        if(body.path("distanceMm").isNumber()) result.put("distanceMm",body.path("distanceMm").asDouble());
        return result;
    }
}
