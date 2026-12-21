package travel;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import java.net.*;
import java.net.http.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static travel.Json.*;

@EnabledIfEnvironmentVariable(named="TRAVEL_TEST_URL",matches="jdbc:postgresql://.+_test")
class TripHistoryTest {
    private final HttpClient client=HttpClient.newHttpClient();
    private String base;
    private String cookie="";

    private JsonObject call(String method,String path,JsonObject body,int expected) throws Exception {
        var builder=HttpRequest.newBuilder(URI.create(base+path)).header("Content-Type","application/json");
        if (!cookie.isEmpty()) builder.header("Cookie",cookie);
        var response=client.send(builder.method(method,body==null?HttpRequest.BodyPublishers.noBody():
                HttpRequest.BodyPublishers.ofString(JSON.toJson(body))).build(),HttpResponse.BodyHandlers.ofString());
        assertEquals(expected,response.statusCode(),path+" "+response.body());
        response.headers().firstValue("Set-Cookie").ifPresent(v->cookie=v.split(";")[0]);
        return JSON.fromJson(response.body(),JsonObject.class);
    }

    @Test void persistenceMemoryAndRevisions() throws Exception {
        String prefix="test:"+UUID.randomUUID();
        var config=Map.of("TRAVEL_DB_URL",System.getenv("TRAVEL_TEST_URL"),
                "TRAVEL_DB_USER",System.getenv("TRAVEL_TEST_USER"),"TRAVEL_DB_PASSWORD",System.getenv("TRAVEL_TEST_PASSWORD"),
                "REDIS_ENABLED","true","REDIS_PREFIX",prefix,"REDIS_PORT",System.getProperty("redis.port","6379"),
                "RAG_ENABLED","false");
        try (var app=Server.start(new Providers(config),"127.0.0.1",0)) {
            base="http://127.0.0.1:"+app.getWebServer().getPort()+"/api/trip/";
            var input=obj("city","上海","start_date","2027-02-01","end_date","2027-02-01","travel_days",1,
                    "transportation","步行","accommodation","民宿","preferences",List.of("艺术"),"free_text_input","本次临时要求");
            var response=call("POST","plan",input,200);
            var plan=response.getAsJsonObject("data");
            String id=str(response.getAsJsonObject("history"),"id");
            assertFalse(cookie.isEmpty());
            String owner=KnowledgeIndex.hash(cookie.split("=")[1]);
            var db=app.getBean(JdbcTemplate.class);
            var redis=app.getBean(StringRedisTemplate.class);
            var mapper=app.getBean(TripMapper.class);
            String key=prefix+":memory:"+owner+":"+mapper.memoryRevision(owner);
            assertTrue(redis.hasKey(key));
            redis.delete(key);
            var prefs=call("GET","memory",null,200).getAsJsonObject("data").getAsJsonObject("memory");
            assertEquals(List.of("艺术"),strings(prefs,"preferences"));
            assertFalse(prefs.has("free_text_input"));
            assertTrue(redis.hasKey(key));
            var follow=obj("city","苏州","start_date","2027-03-01","end_date","2027-03-01","travel_days",1);
            var next=call("POST","plan",follow,200);
            assertEquals("步行",str(rows(next.getAsJsonObject("data"),"days").getFirst(),"transportation"));
            assertFalse(redis.hasKey(key));
            String otherId=str(next.getAsJsonObject("history"),"id");
            var list=call("GET","history?size=1&page=2",null,200).getAsJsonObject("data");
            assertEquals(2,number(list,"total",0));
            assertEquals(id,str(rows(list,"items").getFirst(),"id"));
            String path="history/"+id;
            String first=cookie;
            cookie="";
            call("GET",path,null,404);
            call("DELETE",path+"?version=1",null,404);
            assertEquals(0,number(call("GET","history",null,200).getAsJsonObject("data"),"total",-1));
            cookie=first;
            var edit=plan.deepCopy();
            edit.getAsJsonObject("budget").addProperty("total_transportation",123);
            var updated=call("PUT",path+"?version=1",edit,200).getAsJsonObject("data");
            assertEquals(2,number(updated,"version",0));
            assertEquals(283,number(updated.getAsJsonObject("plan").getAsJsonObject("budget"),"total",0));
            call("PUT",path+"?version=1",edit,409);
            call("DELETE",path+"?version=1",null,409);
            var restored=call("POST",path+"/restore?version=2&target=1",null,200).getAsJsonObject("data");
            assertEquals(3,number(restored,"version",0));
            assertEquals(plan,restored.getAsJsonObject("plan"));
            assertEquals(updated.get("plan"),call("GET",path+"?version=2",null,200).getAsJsonObject("data").get("plan"));
            var history=app.getBean(TripHistory.class);
            assertThrows(IllegalArgumentException.class,()->history.create(owner,plan,obj(),true));
            assertEquals(2,number(history.list(owner,1,10),"total",0));
            call("DELETE",path+"?version=3",null,200);
            assertEquals(0,db.queryForObject("select count(*) from bingo_history.trip_revision where trip_id=?",Integer.class,id));
            call("DELETE","history/"+otherId+"?version=1",null,200);
            String current=prefix+":memory:"+owner+":"+mapper.memoryRevision(owner);
            call("DELETE","memory",null,200);
            assertFalse(redis.hasKey(current));
            call("POST","plan",follow,422);
            input.addProperty("use_memory",false);
            var once=call("POST","plan",input,200).getAsJsonObject("history");
            assertNull(mapper.memoryRevision(owner));
            call("DELETE","history/"+str(once,"id")+"?version=1",null,200);
        }
    }
}
