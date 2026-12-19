package travel;

import com.google.gson.*;
import com.sun.net.httpserver.*;
import java.io.*;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static travel.Json.*;

public final class Server implements AutoCloseable {
    private final Providers api;
    private final HttpServer http;
    private final ExecutorService workers = Executors.newFixedThreadPool(12);
    private final ExecutorService lookups = Executors.newFixedThreadPool(18);

    Server(Providers api, String host, int port) throws IOException {
        this.api = api;
        http = HttpServer.create(new InetSocketAddress(host,port),64);
        http.setExecutor(workers);
        http.createContext("/",this::handle);
        http.start();
    }

    int port() { return http.getAddress().getPort(); }

    public void close() {
        http.stop(0);
        workers.shutdownNow();
        lookups.shutdownNow();
    }

    static Map<String,String> settings() throws IOException {
        Map<String,String> env = new HashMap<>();
        Path file = Path.of(".env");
        if (Files.exists(file)) for (String line : Files.readAllLines(file)) {
            String[] parts = line.strip().split("=",2);
            if (parts.length!=2 || parts[0].startsWith("#")) continue;
            String value = parts[1].replaceFirst("\\s+#.*$","").strip();
            if (value.matches("(['\"]).*\\1")) value = value.substring(1,value.length()-1);
            env.put(parts[0].strip(),value);
        }
        env.putAll(System.getenv());
        return env;
    }

    public static void main(String[] args) throws IOException {
        Providers api = new Providers(settings());
        Server server = new Server(api,api.setting("HOST","0.0.0.0"),Integer.parseInt(api.setting("PORT","8000")));
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        System.out.println("bingo-travel http://localhost:"+server.port());
    }

    private void cors(HttpExchange ex) {
        String origin = ex.getRequestHeaders().getFirst("Origin");
        if (origin==null) return;
        var allowed = Arrays.asList(api.setting("CORS_ORIGINS","http://localhost:5173,http://localhost:3000,http://127.0.0.1:5173,http://127.0.0.1:3000").split("\\s*,\\s*"));
        if (!allowed.contains("*") && !allowed.contains(origin)) return;
        Headers h = ex.getResponseHeaders();
        h.set("Vary","Origin");
        h.set("Access-Control-Allow-Origin",origin);
        h.set("Access-Control-Allow-Credentials","true");
        h.set("Access-Control-Allow-Methods","GET, POST, OPTIONS");
        h.set("Access-Control-Allow-Headers","Content-Type, Authorization");
    }

    private static JsonObject ok(String message, Object data) {
        return obj("success",true,"message",message,"data",data);
    }

    private void handle(HttpExchange ex) throws IOException {
        cors(ex);
        String path = ex.getRequestURI().getPath().replaceFirst("/+$","");
        String method = ex.getRequestMethod();
        Object result;
        int status = 200;
        try {
            if (method.equals("OPTIONS")) {
                ex.sendResponseHeaders(204,-1);
                ex.close();
                return;
            }
            boolean post = path.equals("/api/trip/plan") || path.equals("/api/map/route");
            if (!method.equals(post?"POST":"GET")) {
                status = 405;
                result = obj("detail","请求方法不支持");
            } else {
                JsonObject data = new JsonObject();
                if (post) {
                    byte[] bytes = ex.getRequestBody().readNBytes(65537);
                    if (bytes.length>65536) throw new IllegalArgumentException("请求体过大");
                    data = JSON.fromJson(new String(bytes,UTF_8),JsonObject.class);
                    if (data==null) throw new IllegalArgumentException("缺少请求体");
                } else {
                    String query = ex.getRequestURI().getRawQuery();
                    if (query!=null) for (String pair : query.split("&")) {
                        String[] v = pair.split("=",2);
                        if (v.length==2) data.addProperty(URLDecoder.decode(v[0],UTF_8),URLDecoder.decode(v[1],UTF_8));
                    }
                }
                result = dispatch(path,data,ex.getResponseHeaders());
                if (result==null) {
                    status = 404;
                    result = obj("detail","接口不存在");
                }
            }
        } catch (JsonParseException | java.time.DateTimeException e) {
            status = 422;
            result = obj("detail","请检查 JSON 和日期格式");
        } catch (IllegalArgumentException e) {
            status = 422;
            result = obj("detail",e.getMessage());
        } catch (RuntimeException e) {
            status = path.endsWith("/health") || path.endsWith("/weather") ? 503 : 500;
            result = obj("detail",path.endsWith("/health")?"地图服务未配置":"服务暂不可用，请稍后重试");
            System.err.println("Request failed: "+e.getClass().getSimpleName());
        }
        boolean html = result instanceof String;
        byte[] bytes = (html?(String)result:JSON.toJson(result)).getBytes(UTF_8);
        ex.getResponseHeaders().set("Content-Type",(html?"text/html":"application/json")+"; charset=utf-8");
        ex.sendResponseHeaders(status,bytes.length);
        try (OutputStream out = ex.getResponseBody()) { out.write(bytes); }
    }

    private Object dispatch(String path, JsonObject data, Headers headers) {
        if (path.startsWith("/api/poi/detail/"))
            return ok("获取POI详情成功",api.detail(path.substring("/api/poi/detail/".length())));
        switch (path) {
            case "": return obj("name","bingo-travel","version","1.0.0","status","running","docs","/docs","redoc","/redoc");
            case "/health": return obj("service","bingo-travel","version","1.0.0","status","healthy");
            case "/docs": case "/redoc":
                return "<meta charset=utf-8><title>bingo-travel API</title><h1>bingo-travel API</h1><pre>"
                    +"GET /health | /api/trip/health | /api/map/health\n"
                    +"POST /api/trip/plan (application/json)\n"
                    +"{\"city\":\"北京\",\"start_date\":\"2026-12-20\",\"end_date\":\"2026-12-20\",\"travel_days\":1,"
                    +"\"transportation\":\"公共交通\",\"accommodation\":\"民宿\",\"preferences\":[],\"free_text_input\":\"\"}\n"
                    +"GET /api/map/poi?city=北京&amp;keywords=故宫&amp;citylimit=true\nGET /api/map/weather?city=北京\n"
                    +"POST /api/map/route (application/json) origin_address, destination_address, origin_city?, destination_city?, route_type? (walking/driving/transit)\n"
                    +"GET /api/poi/search?keywords=故宫&amp;city=北京\nGET /api/poi/detail/{poi_id}\nGET /api/poi/photo?name=故宫</pre>";
            case "/api/trip/health": case "/api/map/health":
                if (api.setting("AMAP_API_KEY","").isEmpty()) throw new IllegalStateException();
                return path.contains("/trip/") ? obj("status","healthy","service","trip-planner","planner_agent","Java",
                        "sub_agents",List.of("search_attractions","lookup_weather","search_hotels","plan"),"tools_count",3)
                        : obj("status","healthy","service","map-service","mcp_tools_count",0,
                        "tool_preview",List.of("place/text","place/detail","weather/weatherInfo","direction"));
            case "/api/trip/plan":
                var planner = new Planner(api,data,lookups);
                var plan = planner.plan();
                if (Boolean.parseBoolean(api.setting("TRIP_TIMING_ENABLED","false")))
                    headers.set("Server-Timing",String.join(", ",planner.timings));
                return ok("旅行计划已生成",plan);
            case "/api/map/poi": case "/api/poi/search":
                String city = path.endsWith("/search") && !data.has("city") ? "北京" : required(data,"city");
                return ok("POI搜索成功",api.search(city,required(data,"keywords"),
                        !Set.of("false","0","no").contains(str(data,"citylimit").toLowerCase(Locale.ROOT)),false));
            case "/api/map/weather":
                var forecasts = api.weather(required(data,"city"));
                return ok(forecasts.isEmpty()?"暂无天气预报":"天气查询成功",forecasts);
            case "/api/map/route": return ok("路线规划成功",api.route(data));
            case "/api/poi/photo":
                String name = required(data,"name");
                return ok("获取图片成功",obj("name",name,"photo_url",api.photo(name)));
            default: return null;
        }
    }
}
