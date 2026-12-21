package travel;

import com.google.gson.JsonObject;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import static org.junit.jupiter.api.Assertions.*;
import static travel.Json.*;
import static travel.TravelCache.Kind.*;

class TravelCacheTest {
    private static final String HOST="127.0.0.1";

    private static class FakeMap extends Providers {
        final AtomicInteger requests=new AtomicInteger();

        FakeMap(String prefix,String port) {
            super(Map.of("REDIS_ENABLED","true","REDIS_HOST",HOST,"REDIS_PORT",port,
                    "REDIS_PREFIX",prefix,"AMAP_API_KEY","fixture","RAG_ENABLED","false"));
        }

        @Override JsonObject amap(String path,String... args) {
            requests.incrementAndGet();
            if (path.equals("weather/weatherInfo"))
                return obj("status","1","forecasts",List.of(obj("casts",List.of(obj("date","2026-12-21","dayweather","晴")))));
            if (path.equals("geocode/geo")) return obj("status","1","geocodes",List.of(obj("adcode","310000")));
            if (Arrays.asList(args).contains("empty")) return obj("status","1","pois",List.of());
            if (Arrays.asList(args).contains("fail")) throw new IllegalStateException("upstream");
            return obj("status","1","pois",List.of(obj("id","123","name","外滩","location","121,31")));
        }
    }

    @Test void disabledByDefault() {
        var cache=new TravelCache(null,"");
        assertEquals("disabled",str(cache.health(),"status"));
        assertThrows(IllegalStateException.class,()->cache.get(POI,()->{ throw new IllegalStateException(); },"x"));
    }

    @Test void unreachableRedisFailsOpen() throws Exception {
        int unused;
        try (var probe=new java.net.ServerSocket(0,1,java.net.InetAddress.getByName(HOST))) {
            unused=probe.getLocalPort();
        }
        var map=new FakeMap("test:"+UUID.randomUUID(),String.valueOf(unused));
        try (var app=Server.start(map,HOST,0)) {
            assertEquals(1,map.search("上海","外滩",true,false).size());
            assertEquals(1,map.search("上海","外滩",true,false).size());
            assertEquals(2,map.requests.get());
            var health=map.cacheHealth();
            assertEquals("degraded",str(health,"status"));
            assertEquals(2,number(health,"bypasses",0));
        }
    }

    private static void ttl(StringRedisTemplate redis,String key,long base) {
        long remaining=Objects.requireNonNull(redis.getExpire(key));
        assertTrue(remaining>=base-3 && remaining<=base+base/10,"TTL "+remaining);
    }

    @Test @EnabledIfSystemProperty(named="redis.real",matches="true")
    void realCache() throws Exception {
        String prefix="bingo-test:"+UUID.randomUUID();
        var api=new FakeMap(prefix,System.getProperty("redis.port","6379"));
        try (var app=Server.start(api,HOST,0)) {
            var redis=app.getBean(StringRedisTemplate.class);
            var cache=new TravelCache(redis,prefix);
            assertEquals("ready",str(api.cacheHealth(),"status"));
            try {
                var poi=cache.key(POI,"上海","外滩","true");
                api.search("上海","外滩",true,false).getFirst().addProperty("name","modified");
                assertEquals("外滩",str(api.search("上海","外滩",true,false).getFirst(),"name"));
                assertEquals(1,api.requests.get());
                ttl(redis,poi,21600);
                api.search("上海","外滩",true,true);
                api.search("上海","外滩",true,true);
                ttl(redis,cache.key(HOTEL,"上海","外滩","true"),1800);
                api.search("上海","外滩",false,false);
                api.search("杭州","外滩",true,false);
                assertEquals(4,api.requests.get());
                api.detail("123");
                api.detail("123");
                ttl(redis,cache.key(DETAIL,"123"),43200);
                api.weather("上海");
                api.weather("上海");
                ttl(redis,cache.key(WEATHER,"上海"),600);
                assertEquals(7,api.requests.get());

                api.search("上海","empty",true,false);
                api.search("上海","empty",true,false);
                ttl(redis,cache.key(POI,"上海","empty","true"),60);
                assertEquals(8,api.requests.get());
                assertEquals(1,number(api.cacheHealth(),"empty_hits",0));
                redis.expire(poi,Duration.ofMillis(30));
                Thread.sleep(80);
                api.search("上海","外滩",true,false);
                assertEquals(9,api.requests.get());
                redis.opsForValue().set(poi,"broken",Duration.ofSeconds(10));
                api.search("上海","外滩",true,false);
                assertEquals(10,api.requests.get());
                for (int i=0;i<2;i++)
                    assertThrows(IllegalStateException.class,()->api.search("上海","fail",true,false));
                assertEquals(12,api.requests.get());
                assertFalse(redis.hasKey(cache.key(POI,"上海","fail","true")+":lock"));

                var calls=new AtomicInteger();
                var gate=new CyclicBarrier(12);
                try (var threads=Executors.newFixedThreadPool(12)) {
                    var futures=new ArrayList<Future<JsonObject>>();
                    for (int i=0;i<12;i++) futures.add(threads.submit(()->{
                        gate.await(5,TimeUnit.SECONDS);
                        return new TravelCache(redis,prefix).get(POI,()->{
                            calls.incrementAndGet();
                            try { Thread.sleep(250); }
                            catch (InterruptedException e) { throw new IllegalStateException(e); }
                            return obj("status","1","pois",List.of(obj("name","景点")));
                        },"concurrent");
                    }));
                    for (var future:futures) assertEquals(1,rows(future.get(5,TimeUnit.SECONDS),"pois").size());
                }
                assertEquals(1,calls.get(),"one load for twelve simultaneous misses");

                String lock=cache.key(POI,"lease")+":lock";
                cache.get(POI,()->{
                    redis.opsForValue().set(lock,"new-owner",Duration.ofSeconds(5));
                    return obj("status","1","pois",List.of());
                },"lease");
                assertEquals("new-owner",redis.opsForValue().get(lock));
                assertFalse(redis.hasKey(cache.key(POI,"lease")));
            } finally {
                var keys=List.of(poiKey(cache,"上海","外滩",true),poiKey(cache,"上海","外滩",false),
                        poiKey(cache,"杭州","外滩",true),poiKey(cache,"上海","empty",true),
                        cache.key(HOTEL,"上海","外滩","true"),cache.key(DETAIL,"123"),cache.key(WEATHER,"上海"),
                        cache.key(POI,"concurrent"),cache.key(POI,"lease")+":lock");
                redis.delete(keys);
            }
        }
    }

    private static String poiKey(TravelCache cache,String city,String term,boolean limited) {
        return cache.key(POI,city,term,String.valueOf(limited));
    }
}
