package travel;

import com.google.gson.JsonObject;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;
import static travel.Json.*;

final class TravelCache {
    enum Kind {
        POI(21600,"pois"), HOTEL(1800,"pois"), DETAIL(43200,"pois"), WEATHER(600,"forecasts");
        final int seconds;
        final String field;
        Kind(int seconds,String field) { this.seconds=seconds; this.field=field; }

        boolean valid(JsonObject data) {
            return data!=null && "1".equals(str(data,"status")) && data.has(field) && data.get(field).isJsonArray();
        }

        boolean empty(JsonObject data) {
            return data.getAsJsonArray(field).isEmpty() ||
                    (this==WEATHER && rows(data,field).stream().allMatch(r->rows(r,"casts").isEmpty()));
        }

        int ttl(JsonObject data) {
            int base=empty(data)?60:seconds;
            return base+ThreadLocalRandom.current().nextInt(base/10+1);
        }
    }

    // A loader whose lease expired may neither publish stale data nor unlock a successor.
    private static final DefaultRedisScript<Long> FINISH = new DefaultRedisScript<>("""
            if redis.call('get',KEYS[1]) ~= ARGV[1] then return 0 end
            if #ARGV == 3 then redis.call('set',KEYS[2],ARGV[2],'EX',ARGV[3]) end
            return redis.call('del',KEYS[1])
            """,Long.class);
    private final StringRedisTemplate redis;
    private final String prefix;
    private final LongAdder hits=new LongAdder(), loads=new LongAdder(), errors=new LongAdder(),
            bypasses=new LongAdder(), waits=new LongAdder(), emptyHits=new LongAdder();
    private volatile long retryAt=System.nanoTime();

    TravelCache(StringRedisTemplate redis,String prefix) {
        this.redis=redis;
        this.prefix=prefix;
    }

    String key(Kind kind,String... args) {
        return prefix+":"+kind.name().toLowerCase(Locale.ROOT)+":{"+KnowledgeIndex.hash(JSON.toJson(args))+"}";
    }

    private void unavailable() {
        errors.increment();
        retryAt=System.nanoTime()+Duration.ofSeconds(5).toNanos();
    }

    JsonObject health() {
        String status="disabled";
        if (redis!=null) {
            try {
                String pong=redis.execute((org.springframework.data.redis.core.RedisCallback<String>)c->c.ping());
                status="PONG".equals(pong)?"ready":"degraded";
                if (status.equals("ready")) retryAt=System.nanoTime();
            } catch (DataAccessException ex) {
                status="degraded";
                unavailable();
            }
        }
        return obj("status",status,"hits",hits.sum(),"empty_hits",emptyHits.sum(),"loads",loads.sum(),
                "waits",waits.sum(),"bypasses",bypasses.sum(),"errors",errors.sum());
    }

    private JsonObject read(Kind kind,String key) {
        String raw=redis.opsForValue().get(key);
        if (raw==null) return null;
        try {
            var data=JSON.fromJson(raw,JsonObject.class);
            if (!kind.valid(data)) return null;
            hits.increment();
            if (kind.empty(data)) emptyHits.increment();
            return data;
        } catch (com.google.gson.JsonParseException e) {
            return null;
        }
    }

    JsonObject get(Kind kind,Supplier<JsonObject> loader,String... args) {
        if (redis==null) return loader.get();
        if (retryAt-System.nanoTime()>0) return bypass(loader);
        String key=key(kind,args), lock=key+":lock", token=UUID.randomUUID().toString();
        boolean owner=false;
        try {
            try {
                long end=System.nanoTime()+Duration.ofSeconds(2).toNanos();
                int delay=25;
                while (true) {
                    var cached=read(kind,key);
                    if (cached!=null) return cached;
                    owner=Boolean.TRUE.equals(redis.opsForValue().setIfAbsent(lock,token,Duration.ofSeconds(25)));
                    if (owner) {
                        cached=read(kind,key);
                        if (cached!=null) return cached;
                        break;
                    }
                    if (delay==25) waits.increment();
                    if (System.nanoTime()-end>=0) return bypass(loader);
                    Thread.sleep(delay);
                    delay=Math.min(200,delay*2);
                }
            } catch (DataAccessException e) {
                unavailable();
                return bypass(loader);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("查询中断",e);
            }
            loads.increment();
            var result=loader.get();
            if (kind.valid(result)) {
                owner=false; // FINISH also releases the lease. On connection loss the TTL bounds its lifetime.
                finish(key,token,JSON.toJson(result),String.valueOf(kind.ttl(result)));
            }
            return result;
        } finally {
            if (owner) finish(key,token);
        }
    }

    private void finish(String key,Object... args) {
        try { redis.execute(FINISH,List.of(key+":lock",key),args); }
        catch (DataAccessException e) { unavailable(); }
    }

    private JsonObject bypass(Supplier<JsonObject> loader) {
        bypasses.increment();
        return loader.get();
    }
}
