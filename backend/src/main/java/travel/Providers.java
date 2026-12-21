package travel;

import com.google.gson.*;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.http.client.jdk.JdkHttpClientBuilder;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import static travel.Json.*;

class Providers {
    private final HttpClient client;
    final Map<String,String> config;
    private TravelCache cache = new TravelCache(null,"");

    @org.springframework.beans.factory.annotation.Autowired
    void configureCache(org.springframework.data.redis.core.StringRedisTemplate redis) {
        if (Boolean.parseBoolean(setting("REDIS_ENABLED","false")))
            cache=new TravelCache(redis,setting("REDIS_PREFIX","bingo-travel:v1"));
    }

    JsonObject cacheHealth() { return cache.health(); }

    private JsonObject cached(TravelCache.Kind kind,java.util.function.Supplier<JsonObject> loader,String... args) {
        if (setting("AMAP_API_KEY","").isEmpty()) throw new IllegalStateException("地图服务未配置");
        return cache.get(kind,loader,args);
    }
    private final ThreadLocal<Long> deadline = new ThreadLocal<>();

    <T> T within(long end, java.util.function.Supplier<T> task) {
        deadline.set(end);
        try { return task.get(); }
        finally { deadline.remove(); }
    }

    private Duration timeout(long millis) {
        Long end = deadline.get();
        if (end==null) return Duration.ofMillis(millis);
        long remaining = (end-System.nanoTime())/1_000_000;
        if (remaining<100) throw new IllegalStateException("请求超时");
        return Duration.ofMillis(Math.min(millis,remaining));
    }

    Providers(Map<String,String> config) {
        this.config = config;
        var builder = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5));
        String proxy = setting("HTTPS_PROXY","");
        if (!proxy.isEmpty()) {
            URI uri = URI.create(proxy);
            builder.proxy(ProxySelector.of(new InetSocketAddress(uri.getHost(),uri.getPort()<0?80:uri.getPort())));
        }
        client = builder.build();
    }

    String setting(String key, String fallback) {
        String v = config.getOrDefault(key,"").strip();
        return v.isEmpty() || v.startsWith("your-") || v.startsWith("your_") ? fallback : v;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    JsonObject send(HttpRequest request) {
        try {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() == 200) return JSON.fromJson(response.body(), JsonObject.class);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (java.io.IOException | JsonParseException ignored) {
            // Never expose provider URLs containing credentials in error responses.
        }
        throw new IllegalStateException("服务暂不可用");
    }

    JsonObject amap(String path, String... params) {
        String key = setting("AMAP_API_KEY","");
        if (key.isEmpty()) throw new IllegalStateException("地图服务未配置");
        StringBuilder url = new StringBuilder("https://restapi.amap.com/v3/").append(path).append("?key=").append(encode(key));
        for (int i=0;i<params.length;i+=2)
            if (!params[i+1].isEmpty()) url.append('&').append(params[i]).append('=').append(encode(params[i+1]));
        JsonObject result = send(HttpRequest.newBuilder(URI.create(url.toString())).timeout(timeout(8000)).build());
        if (!"1".equals(str(result,"status"))) throw new IllegalStateException("地图服务异常");
        return result;
    }

    JsonObject detail(String id) {
        var data=cached(TravelCache.Kind.DETAIL,()->amap("place/detail","id",id,"extensions","all"),id);
        return rows(data,"pois").stream()
                .filter(p -> id.equals(str(p,"id"))).findFirst().orElseThrow();
    }

    static JsonObject location(String value) {
        String[] parts = value.split(",");
        if (parts.length == 2) try {
            double x = Double.parseDouble(parts[0]), y = Double.parseDouble(parts[1]);
            if (Math.abs(x)<=180 && Math.abs(y)<=90) return obj("longitude",x,"latitude",y);
        } catch (NumberFormatException ignored) {}
        return null;
    }

    List<JsonObject> search(String city, String keyword, boolean limit, boolean hotel) {
        var data = cached(hotel?TravelCache.Kind.HOTEL:TravelCache.Kind.POI,
                ()->amap("place/text","city",city,"citylimit",String.valueOf(limit),"keywords",keyword,"offset","12"),
                city,keyword,String.valueOf(limit));
        List<JsonObject> result = new ArrayList<>();
        for (var p : rows(data,"pois")) {
            String id = str(p,"id"), name = str(p,"name");
            if (id.isEmpty() || name.isEmpty()) continue;
            var loc = location(str(p,"location"));
            if (loc == null && !hotel) {
                try { loc = location(str(detail(id),"location")); }
                catch (RuntimeException ignored) { continue; }
                if (loc == null) continue;
            }
            result.add(obj("id",id,"name",name,"address",str(p,"address"),"type",str(p,"type"),
                    "location",loc,"tel",str(p,"tel")));
        }
        return result;
    }

    private JsonObject geocode(String address, String city) {
        return rows(amap("geocode/geo","address",address,"city",city),"geocodes").stream().findFirst().orElseThrow();
    }

    List<JsonObject> weather(String city) {
        var data = cached(TravelCache.Kind.WEATHER,()->{
            String code = city.matches("[0-9]{6}") ? city : required(geocode(city,city),"adcode");
            return amap("weather/weatherInfo","city",code,"extensions","all");
        },city);
        List<JsonObject> result = new ArrayList<>();
        for (var forecast : rows(data,"forecasts")) for (var cast : rows(forecast,"casts")) {
            if (str(cast,"date").isEmpty() || str(cast,"dayweather").isEmpty()) continue;
            var row = obj("date",str(cast,"date"),"day_weather",str(cast,"dayweather"),
                    "night_weather",str(cast,"nightweather"),"wind_direction",str(cast,"daywind"),
                    "wind_power",str(cast,"daypower"));
            for (String part : List.of("day","night")) {
                int temp = number(cast,part+"temp",999);
                row.addProperty(part+"_temp",temp==999 ? null : Integer.valueOf(temp));
            }
            result.add(row);
        }
        return result;
    }

    JsonObject route(JsonObject request) {
        String type = request.has("route_type") ? str(request,"route_type") : "walking";
        if (!Set.of("walking","driving","transit").contains(type)) throw new IllegalArgumentException("路线类型无效");
        String from = required(request,"origin_address"), to = required(request,"destination_address");
        var a = geocode(from,str(request,"origin_city"));
        var b = geocode(to,str(request,"destination_city"));
        boolean transit = type.equals("transit");
        var data = amap("direction/"+(transit?"transit/integrated":type),
                "origin",required(a,"location"),"destination",required(b,"location"),
                "city",transit?str(a,"adcode"):"","cityd",transit?str(b,"adcode"):"");
        var path = rows(data.getAsJsonObject("route"),transit?"transits":"paths").stream().findFirst().orElseThrow();
        return obj("route_type",type,"distance",number(path,"distance",0),"duration",number(path,"duration",0),
                "description",from+" → "+to);
    }

    String photo(String name) {
        String key = setting("UNSPLASH_ACCESS_KEY","");
        if (key.isEmpty()) return null;
        for (String term : List.of(name+" China landmark",name)) {
            var url = URI.create("https://api.unsplash.com/search/photos?per_page=1&query="+encode(term));
            var data = send(HttpRequest.newBuilder(url).header("Authorization","Client-ID "+key)
                    .timeout(Duration.ofSeconds(8)).build());
            for (var row : rows(data,"results")) return str(row.getAsJsonObject("urls"),"regular");
        }
        return null;
    }

    boolean hasModel() { return !setting("LLM_API_KEY",setting("OPENAI_API_KEY","")).isEmpty(); }

    JsonObject model(String prompt, JsonObject context) {
        if (!hasModel()) throw new IllegalStateException();
        String url = setting("LLM_BASE_URL",setting("OPENAI_BASE_URL","https://api.openai.com/v1"));
        String model = setting("LLM_MODEL_ID",setting("OPENAI_MODEL","gpt-4"));
        var transport = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5));
        client.proxy().ifPresent(transport::proxy);
        var chat = OpenAiChatModel.builder()
                .httpClientBuilder(new JdkHttpClientBuilder().httpClientBuilder(transport))
                .baseUrl(url).modelName(model).maxRetries(0)
                .apiKey(setting("LLM_API_KEY",setting("OPENAI_API_KEY","")))
                .timeout(timeout((long)(1000*Double.parseDouble(setting("LLM_TIMEOUT","60")))))
                .build();
        String content = chat.chat(SystemMessage.from(prompt),UserMessage.from(JSON.toJson(context)))
                .aiMessage().text().strip();
        return Objects.requireNonNull(JSON.fromJson(content.replaceFirst("^```(?:json)?\\s*","")
                .replaceFirst("```$",""),JsonObject.class));
    }
}
