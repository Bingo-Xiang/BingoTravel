package travel;

import com.google.gson.*;
import java.time.Duration;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.*;
import static travel.Json.*;

@Service
@ConditionalOnProperty(name="travel.history.enabled",havingValue="true")
class AgentMemory {
    private final TripMapper mapper;
    private final StringRedisTemplate redis;
    private final String prefix;

    AgentMemory(TripMapper mapper,StringRedisTemplate redis,Providers api) {
        this.mapper=mapper;
        this.redis=Boolean.parseBoolean(api.setting("REDIS_ENABLED","false"))?redis:null;
        this.prefix=api.setting("REDIS_PREFIX","bingo-travel:v1")+":memory:";
    }

    // PostgreSQL is authoritative. A late cache fill cannot resurrect an older revision.
    JsonObject load(String owner) {
        for (int attempt=0;attempt<2;attempt++) {
            String rev=mapper.memoryRevision(owner);
            if (rev==null) return new JsonObject();
            String key=prefix+owner+":"+rev;
            if (redis!=null) try {
                String cached=redis.opsForValue().get(key);
                if (cached!=null) {
                    JsonObject value=JSON.fromJson(cached,JsonObject.class);
                    if (value!=null) return value;
                }
            } catch (DataAccessException | JsonParseException ignored) { /* Fall through to PostgreSQL. */ }
            String data=mapper.preferences(owner,rev);
            if (data==null) continue;
            cache(key,data);
            return JSON.fromJson(data,JsonObject.class);
        }
        return new JsonObject();
    }

    private void cache(String key,String data) {
        if (redis!=null) try {
            redis.opsForValue().set(key,data,Duration.ofMinutes(30));
        } catch (DataAccessException ignored) { /* Cache is optional. */ }
    }

    private void afterCommit(String owner,String old,String rev,String data) {
        if (redis==null) return;
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() {
                if (old!=null) try { redis.delete(prefix+owner+":"+old); }
                catch (DataAccessException ignored) { /* Orphaned keys expire automatically. */ }
                if (rev!=null) cache(prefix+owner+":"+rev,data);
            }
        });
    }

    static boolean enabled(JsonObject request) {
        return !request.has("use_memory") || "true".equals(str(request,"use_memory"));
    }

    void apply(String owner,JsonObject request) {
        if (!enabled(request)) return;
        var keys=List.of("transportation","accommodation","preferences");
        if (keys.stream().allMatch(request::has)) return;
        var defaults=load(owner);
        for (String key:keys) if (!request.has(key) && defaults.has(key)) request.add(key,defaults.get(key));
    }

    @Transactional
    public void remember(String owner,JsonObject request) {
        String old=mapper.memoryRevision(owner);
        String rev=UUID.randomUUID().toString();
        String value=JSON.toJson(obj("transportation",required(request,"transportation"),
                "accommodation",required(request,"accommodation"),"preferences",strings(request,"preferences")));
        mapper.remember(owner,rev,value);
        afterCommit(owner,old,rev,value);
    }

    @Transactional
    public void clear(String owner) {
        String old=mapper.memoryRevision(owner);
        mapper.forget(owner);
        afterCommit(owner,old,null,null);
    }
}
