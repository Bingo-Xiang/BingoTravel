package travel;

import com.google.gson.*;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.util.*;
import java.util.concurrent.ExecutorService;
import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import static travel.Json.*;

@RestController
class TravelController {
    private final Providers api;
    private final ExecutorService lookups;
    private final AttractionRag rag;
    private final TripHistory history;
    private final AgentMemory memory;

    TravelController(Providers api, ExecutorService lookups, AttractionRag rag,
                     Optional<TripHistory> history, Optional<AgentMemory> memory) {
        this.api = api;
        this.lookups = lookups;
        this.rag = rag;
        this.history=history.orElse(null);
        this.memory=memory.orElse(null);
    }

    private String owner(HttpServletRequest req,HttpServletResponse res) {
        if (history==null)
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"未配置行程数据库");
        res.setHeader("Cache-Control","private, no-store");
        if (req.getCookies()!=null) for (var cookie:req.getCookies()) {
            if (cookie.getName().equals("bingo_traveler") && cookie.getValue().matches("[a-f0-9]{64}"))
                return KnowledgeIndex.hash(cookie.getValue());
        }
        String token=(UUID.randomUUID().toString()+UUID.randomUUID()).replace("-","");
        var cookie=ResponseCookie.from("bingo_traveler",token).path("/api").httpOnly(true)
                .secure(req.isSecure()).sameSite("Lax").maxAge(java.time.Duration.ofDays(365)).build();
        res.addHeader(HttpHeaders.SET_COOKIE,cookie.toString());
        return KnowledgeIndex.hash(token);
    }

    @ExceptionHandler({org.springframework.dao.DataAccessException.class,org.springframework.transaction.TransactionException.class})
    ResponseEntity<JsonObject> dbError() {
        return ResponseEntity.status(503).body(obj("detail","行程数据库暂不可用，请稍后重试"));
    }

    private JsonObject ok(String message,Object data) {
        return obj("success",true,"message",message,"data",data);
    }

    private JsonObject readBody(HttpServletRequest request) throws IOException {
        int limit=request.getMethod().equals("PUT")?2097152:65536;
        byte[] bytes = request.getInputStream().readNBytes(limit+1);
        if (bytes.length>limit) throw new IllegalArgumentException("请求体过大");
        var data = JSON.fromJson(new String(bytes,StandardCharsets.UTF_8),JsonObject.class);
        if (data==null) throw new IllegalArgumentException("缺少请求体");
        return data;
    }

    @ExceptionHandler({IllegalArgumentException.class, DateTimeException.class, JsonParseException.class})
    ResponseEntity<JsonObject> invalid(Exception e) {
        return ResponseEntity.unprocessableEntity().body(obj("detail",
                e.getClass()==IllegalArgumentException.class ? e.getMessage() : "请检查 JSON 和日期格式"));
    }

    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<JsonObject> unavailable(ResponseStatusException e) {
        return ResponseEntity.status(e.getStatusCode()).body(obj("detail",e.getReason()));
    }

    @ExceptionHandler({IllegalStateException.class,NoSuchElementException.class})
    ResponseEntity<JsonObject> failed() {
        return ResponseEntity.internalServerError().body(obj("detail","服务暂不可用，请稍后重试"));
    }

    @GetMapping("/")
    JsonObject home() {
        return obj("name","bingo-travel","version","1.0.0","status","running","docs","/docs","redoc","/redoc");
    }

    @GetMapping("/health")
    JsonObject health() { return obj("service","bingo-travel","version","1.0.0","status","healthy"); }

    @GetMapping("/api/cache/health")
    JsonObject cacheHealth() { return api.cacheHealth(); }

    @GetMapping(value={"/docs","/redoc"},produces=MediaType.TEXT_HTML_VALUE)
    String docs() {
        return """
                <meta charset="utf-8"><title>bingo-travel API</title><h1>bingo-travel API</h1><pre>
                GET /health | /api/trip/health | /api/map/health | /api/rag/health | /api/cache/health
                POST /api/trip/plan
                {"city":"北京","start_date":"2026-12-20","end_date":"2026-12-20","travel_days":1,"transportation":"公共交通","accommodation":"民宿","preferences":[],"free_text_input":""}
                GET /api/trip/history?page=1&amp;size=10
                GET /api/trip/history/{id}?version=1
                PUT /api/trip/history/{id}?version=1 (完整行程 JSON)
                POST /api/trip/history/{id}/restore?version=2&amp;target=1
                DELETE /api/trip/history/{id}?version=3
                GET | DELETE /api/trip/memory
                GET /api/map/poi?city=北京&amp;keywords=故宫&amp;citylimit=true
                GET /api/map/weather?city=北京
                POST /api/map/route
                {"origin_address":"故宫","destination_address":"景山公园","route_type":"walking"}
                GET /api/poi/search?keywords=故宫&amp;city=北京
                GET /api/poi/detail/{poi_id}
                GET /api/poi/photo?name=故宫
                POST /api/rag/search | /api/rag/ask
                {"city":"上海","venue_name":"上海博物馆东馆","date":"2026-12-21","question":"参观需要预约吗？","top_k":3}
                </pre>
                """;
    }

    private void checkMap() {
        if (api.setting("AMAP_API_KEY","").isEmpty())
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"地图服务未配置");
    }

    @GetMapping("/api/trip/health")
    JsonObject tripHealth() {
        checkMap();
        return obj("status","healthy","service","trip-planner","planner_agent","LangGraph4j",
                "sub_agents",List.of("search_attractions","lookup_weather","search_hotels","retrieve","plan","repair"),"tools_count",3);
    }

    @GetMapping("/api/map/health")
    JsonObject mapHealth() {
        checkMap();
        return obj("status","healthy","service","map-service","mcp_tools_count",0,
                "tool_preview",List.of("place/text","place/detail","weather/weatherInfo","direction"));
    }

    @GetMapping("/api/trip/memory")
    JsonObject preferences(HttpServletRequest req,HttpServletResponse res) {
        if (history==null) return ok("未启用持久化",obj("enabled",false));
        String key=owner(req,res);
        return ok("旅行偏好",obj("enabled",true,"memory",memory.load(key)));
    }

    @DeleteMapping("/api/trip/memory")
    JsonObject forget(HttpServletRequest req,HttpServletResponse res) {
        String key=owner(req,res);
        memory.clear(key);
        return ok("已清除偏好",null);
    }

    @GetMapping("/api/trip/history")
    JsonObject trips(HttpServletRequest req,HttpServletResponse res,@RequestParam(defaultValue="1") int page,
                     @RequestParam(defaultValue="10") int size) {
        String key=owner(req,res);
        return ok("历史行程",history.list(key,page,size));
    }

    @GetMapping("/api/trip/history/{id}")
    JsonObject trip(HttpServletRequest req,HttpServletResponse res,@PathVariable String id,
                    @RequestParam(required=false) Integer version) {
        String key=owner(req,res);
        return ok("行程详情",history.detail(key,id,version));
    }

    @PutMapping("/api/trip/history/{id}")
    JsonObject update(HttpServletRequest req,HttpServletResponse res,@PathVariable String id,
                      @RequestParam int version) throws IOException {
        String key=owner(req,res);
        return ok("已保存",history.revise(key,id,version,readBody(req),null));
    }

    @PostMapping("/api/trip/history/{id}/restore")
    JsonObject restore(HttpServletRequest req,HttpServletResponse res,@PathVariable String id,
                       @RequestParam int version,@RequestParam int target) {
        String key=owner(req,res);
        return ok("已恢复为新版本",history.revise(key,id,version,null,target));
    }

    @DeleteMapping("/api/trip/history/{id}")
    JsonObject remove(HttpServletRequest req,HttpServletResponse res,@PathVariable String id,@RequestParam int version) {
        String key=owner(req,res);
        history.delete(key,id,version);
        return ok("已删除",null);
    }

    @PostMapping("/api/trip/plan")
    JsonObject plan(HttpServletRequest request,HttpServletResponse response) throws IOException {
        var input=readBody(request);
        String key=history==null?null:owner(request,response);
        if (key!=null) memory.apply(key,input);
        if (str(input,"city").length()>120) throw new IllegalArgumentException("城市名过长");
        var planner = new Planner(api,input,lookups);
        var result = planner.plan(rag);
        if (Boolean.parseBoolean(api.setting("TRIP_TIMING_ENABLED","false")))
            response.setHeader("Server-Timing",String.join(", ",planner.timings));
        var reply=ok("旅行计划已生成",result);
        if (key!=null) reply.add("history",history.create(key,result,planner.request,AgentMemory.enabled(input)));
        return reply;
    }

    @GetMapping({"/api/map/poi","/api/poi/search"})
    JsonObject search(@RequestParam Map<String,String> query,HttpServletRequest request) {
        var data = JSON.toJsonTree(query).getAsJsonObject();
        String city = request.getRequestURI().endsWith("/search") && !data.has("city") ? "北京" : required(data,"city");
        return ok("POI搜索成功",api.search(city,required(data,"keywords"),
                !Set.of("false","0","no").contains(str(data,"citylimit").toLowerCase(Locale.ROOT)),false));
    }

    @GetMapping("/api/map/weather")
    JsonObject weather(@RequestParam(defaultValue="") String city) {
        if (city.isBlank()) throw new IllegalArgumentException("请填写 city");
        try {
            var rows = api.weather(city);
            return ok(rows.isEmpty()?"暂无天气预报":"天气查询成功",rows);
        } catch (RuntimeException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,"天气服务暂不可用");
        }
    }

    @PostMapping("/api/map/route")
    JsonObject route(HttpServletRequest request) throws IOException {
        return ok("路线规划成功",api.route(readBody(request)));
    }

    @GetMapping("/api/poi/detail/{id}")
    JsonObject detail(@PathVariable String id) { return ok("获取POI详情成功",api.detail(id)); }

    @GetMapping("/api/poi/photo")
    JsonObject photo(@RequestParam String name) {
        return ok("获取图片成功",obj("name",name,"photo_url",api.photo(name)));
    }

    @GetMapping("/api/rag/health")
    JsonObject ragHealth() { return rag.health(); }

    @PostMapping("/api/rag/search")
    JsonObject retrieve(HttpServletRequest request) throws IOException {
        return ok("景点资料检索完成",rag.query(readBody(request),false));
    }

    @PostMapping("/api/rag/ask")
    JsonObject ask(HttpServletRequest request) throws IOException {
        return ok("景点问答完成",rag.query(readBody(request),true));
    }
}
