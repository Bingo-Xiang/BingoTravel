package travel;

import com.google.gson.*;
import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import static travel.Json.*;

public final class ServerTest {
    static final String MON = "2026-12-21", TUE = "2026-12-22", WED = "2026-12-23";
    static final HttpClient client = HttpClient.newHttpClient();
    static int assertions;

    static void check(boolean ok,String msg) {
        assertions++;
        if (!ok) throw new AssertionError(msg);
    }

    static class Fixture extends Providers {
        AtomicInteger forecasts = new AtomicInteger(), repairs = new AtomicInteger();
        Fixture() {
            super(Map.of("AMAP_API_KEY","fixture","LLM_API_KEY","fixture","RAG_ENABLED","true","TRIP_TIMING_ENABLED","true",
                    "LVBAN_ENABLED","false"));
        }

        @Override JsonObject send(HttpRequest req) {
            String path = req.uri().getPath();
            if (path.endsWith("geo"))
                return obj("status","1","geocodes",List.of(obj("location","121,31","adcode","310000")));
            if (path.endsWith("weatherInfo")) {
                if (forecasts.incrementAndGet()==1) throw new IllegalStateException();
                return obj("status","1","forecasts",List.of(obj("casts",List.of(obj("date",MON,"dayweather","晴","daytemp","8")))));
            }
            if (path.contains("/direction/")) {
                String type = path.contains("transit")?"transits":"paths";
                return obj("status","1","route",obj(type,List.of(obj("distance","350","duration","240"))));
            }
            if (path.endsWith("detail")) return obj("status","1","pois",List.of(obj("id","B","location","121,31")));
            if (path.endsWith("text")) {
                if (req.uri().getQuery().contains("民宿"))
                    return obj("status","1","pois",List.of(obj("id","H","name","民宿","location","121,30")));
                return obj("status","1","pois",List.of(obj("id","A","name","上海博物馆东馆","location","121,31"),
                        obj("id","B","name","外滩"),obj("id","C","name","外滩停车场","location","121,31")));
            }
            throw new AssertionError(path);
        }

        @Override JsonObject model(String prompt,JsonObject ctx) {
            if (!ctx.has("feedback")) return obj("visits",List.of(obj("name","上海博物馆东馆","date",MON)),
                    "daily_limit",1,"rest_dates",List.of(WED),"meal_requirement","素食");
            check(!rows(ctx,"venue_evidence").isEmpty() || repairs.get()>0 || !ctx.getAsJsonObject("feedback").isEmpty(),"graph retrieved evidence");
            if (ctx.getAsJsonObject("feedback").size()==0)
                return obj("days",List.of(obj("date",MON,"poi_ids",List.of("A")),obj("date",TUE,"poi_ids",List.of("A")),
                        obj("date",WED,"poi_ids",List.of())));
            repairs.incrementAndGet();
            if (!strings(ctx,"dates").equals(List.of(TUE)) || rows(ctx,"attractions").size()!=1)
                throw new IllegalStateException("repair context");
            return obj("days",List.of(obj("date",TUE,"poi_ids",List.of("B"))));
        }
    }

    static JsonObject call(org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext server,String path,JsonObject body,int status) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+server.getWebServer().getPort()+path))
                .header("Origin","http://localhost:5173");
        if (body!=null) builder.header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(JSON.toJson(body)));
        var response = client.send(builder.build(),HttpResponse.BodyHandlers.ofString());
        check(response.statusCode()==status,path+" "+response.body());
        check(response.headers().firstValue("Access-Control-Allow-Origin").isPresent(),"cors");
        if (status==200 && path.endsWith("/plan") && response.headers().firstValue("Server-Timing").isPresent())
            check(response.headers().firstValue("Server-Timing").get().contains("repair;dur="),"repair timing");
        return JSON.fromJson(response.body(),JsonObject.class);
    }

    @org.junit.jupiter.api.Test
    void httpContract() throws Exception {
        check(java.sql.DriverManager.getDriver("jdbc:postgresql://localhost/travel")!=null,"PostgreSQL driver");
        Fixture api = new Fixture();
        String path = "/api/trip/plan";
        var input = obj("city","上海","start_date",MON,"end_date",WED,"travel_days",1,
                "transportation","公共交通","accommodation","民宿","free_text_input","周一去上海博物馆东馆，每天一个点，周三休息，素食");
        try (var s = Server.start(api,"127.0.0.1",0)) {
            check("ready".equals(str(call(s,"/api/rag/health",null,200),"status")),"index ready");
            var query = obj("city","上海","date",MON,"question","上博东馆是否需要预约？","top_k",1);
            var hits = rows(call(s,"/api/rag/search",query,200).getAsJsonObject("data"),"hits");
            check(hits.size()==1 && "shm-east".equals(str(hits.getFirst(),"source_id")),"RAG search");
            query.addProperty("date","2027-01-01");
            check("no_evidence".equals(str(call(s,"/api/rag/ask",query,200).getAsJsonObject("data"),"mode")),"expired");
            for (String url : List.of("/","/health","/api/trip/health","/api/map/health","/api/map/poi?keywords=a&city=b",
                    "/api/poi/search?keywords=a","/api/poi/detail/B","/api/poi/photo?name=a")) call(s,url,null,200);
            for (String mode : List.of("walking","driving","transit")) {
                var route = call(s,"/api/map/route",obj("origin_address","a","destination_address","b","route_type",mode),200);
                check(number(route.getAsJsonObject("data"),"distance",0)==350,"route");
            }
            var plan = call(s,path,input,200).getAsJsonObject("data");
            var days = rows(plan,"days");
            check(days.size()==3 && rows(days.get(2),"attractions").isEmpty(),"dates and rest");
            check(rows(plan,"venue_evidence").size()==2,"planned evidence");
            check(str(days.get(0),"description").equals("上海博物馆东馆") && str(days.get(1),"description").equals("外滩"),"places");
            check(api.repairs.get()==1 && strings(plan,"warnings").size()==1,"one repair "+plan.get("warnings"));
            check(api.forecasts.get()==2 && number(rows(plan,"weather_info").get(0),"day_temp",0)==8,"weather retry");
            check(rows(plan,"sources").size()==1 && rows(plan,"venue_notices").stream().anyMatch(n->"closed".equals(str(n,"kind"))),"rules");
            check(str(rows(days.get(0),"meals").get(0),"description").contains("素食"),"diet");
            check(days.get(2).get("hotel").isJsonNull() && number(plan.getAsJsonObject("budget"),"total",0)==1300,"budget");
            call(s,"/api/map/weather?city=310000",null,200);
            call(s,"/api/map/weather",null,422);
            call(s,path,obj(),422);
            call(s,path,obj("free_text_input","a".repeat(65536)),422);
            for (String date : List.of("2026-12-01","2027-01-21","invalid")) {
                var invalid = input.deepCopy();
                invalid.addProperty("end_date",date);
                call(s,path,invalid,422);
            }
            call(s,path,null,405);
            call(s,"/unknown",null,404);
        }
        var fallback = new Fixture() {
            @Override JsonObject model(String prompt,JsonObject ctx) {
                if (!ctx.has("feedback")) return obj("daily_limit",1,"visits",List.of(obj("name","上海博物馆东馆","date",TUE)));
                return obj("days",List.of(obj("date",MON,"poi_ids",List.of("fabricated"))));
            }
        };
        try (var s = Server.start(fallback,"127.0.0.1",0)) {
            var plan = call(s,path,input,200).getAsJsonObject("data");
            check(!plan.toString().contains("fabricated"),"discard unknown IDs");
            check(strings(plan,"warnings").stream().anyMatch(x->x.contains("指定景点未能安排")),"closed requested visit");
            check(number(plan.getAsJsonObject("budget"),"total_attractions",0)==50,"do not reschedule a fixed visit");
        }
        try (var s = Server.start(new Providers(Map.of("RAG_ENABLED","false")),"127.0.0.1",0)) {
            call(s,"/api/rag/ask",obj("city","上海","date",MON,"question","开放吗？"),503);
            call(s,"/api/trip/health",null,503);
            call(s,"/api/map/weather?city=a",null,503);
            var plan = call(s,path,input,200).getAsJsonObject("data");
            check(rows(plan,"days").size()==3 && strings(plan,"warnings").size()>=4,"offline fallback");
            check(number(plan.getAsJsonObject("budget"),"total",0)==1200,"fallback cost");
        }
        System.out.println("Passed "+assertions+" assertions");
    }
}
