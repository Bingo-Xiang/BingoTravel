package travel;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.google.gson.*;
import java.time.LocalDate;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import static travel.Json.*;

@Service
@ConditionalOnProperty(name="travel.history.enabled",havingValue="true")
class TripHistory {
    private final TripMapper mapper;
    private final AgentMemory memory;

    TripHistory(TripMapper mapper,AgentMemory memory) {
        this.mapper=mapper;
        this.memory=memory;
    }

    private QueryWrapper<TripRecord> owned(String owner) {
        return new QueryWrapper<TripRecord>().eq("owner_key",owner);
    }

    private TripRecord find(String owner,String id) {
        TripRecord row=mapper.selectOne(owned(owner).eq("id",id));
        if (row==null) throw missing();
        return row;
    }

    private ResponseStatusException missing() {
        return new ResponseStatusException(HttpStatus.NOT_FOUND,"行程或版本不存在");
    }

    private void check(boolean ok) {
        if (!ok) throw new ResponseStatusException(HttpStatus.CONFLICT,"行程已更新，请重新打开后再编辑");
    }

    @Transactional
    public JsonObject create(String owner,JsonObject plan,JsonObject request,boolean remember) {
        var row=new TripRecord();
        row.id=UUID.randomUUID().toString();
        row.ownerKey=owner;
        row.city=required(plan,"city");
        row.startDate=LocalDate.parse(required(plan,"start_date"));
        row.endDate=LocalDate.parse(required(plan,"end_date"));
        row.version=1;
        mapper.insert(row);
        mapper.insertRevision(row.id,1,JSON.toJson(plan));
        if (remember) memory.remember(owner,request);
        return obj("id",row.id,"version",1);
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public JsonObject list(String owner,int page,int size) {
        if (page<1 || size<1 || size>50) throw new IllegalArgumentException("请检查分页参数");
        long total=mapper.selectCount(owned(owner));
        var records=mapper.selectList(owned(owner).orderByDesc("updated_at","id")
                .last("LIMIT "+size+" OFFSET "+((long)(page-1)*size)));
        var items=records.stream().map(r->obj("id",r.id,"city",r.city,"version",r.version,
                "start_date",r.startDate.toString(),"end_date",r.endDate.toString(),
                "updated_at",r.updatedAt.toInstant().toString())).toList();
        return obj("total",total,"page",page,"size",size,"items",items);
    }

    private JsonObject snapshot(String owner,String id,int version) {
        String raw=mapper.snapshot(owner,id,version);
        if (raw==null) throw missing();
        return JSON.fromJson(raw,JsonObject.class);
    }

    @Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
    public JsonObject detail(String owner,String id,Integer requested) {
        var row=find(owner,id);
        int version=requested==null?row.version:requested;
        return obj("id",id,"version",version,"current_version",row.version,"plan",snapshot(owner,id,version));
    }

    private int amount(JsonObject data,String key) {
        int value=number(data,key,-1);
        if (value<0 || value>10000000) throw new IllegalArgumentException("请填写有效的非负整数预算");
        return value;
    }

    private List<JsonObject> items(JsonObject data,String key) {
        var list=rows(data,key);
        if (!data.has(key) || !data.get(key).isJsonArray() || list.size()!=data.getAsJsonArray(key).size())
            throw new IllegalArgumentException("行程格式错误");
        return list;
    }

    // Preserve server-generated sources and weather. Only the editable fields are copied.
    private void edit(JsonObject stored,JsonObject changes) {
        var days=items(stored,"days");
        var edits=items(changes,"days");
        if (edits.size()!=days.size() || !changes.has("budget") || !changes.get("budget").isJsonObject())
            throw new IllegalArgumentException("日期或预算不完整");
        long tickets=0,meals=0,hotels=0;
        int transport=amount(changes.getAsJsonObject("budget"),"total_transportation");
        Set<String> selected=new HashSet<>();
        for (int i=0;i<days.size();i++) {
            var day=days.get(i);
            var edit=edits.get(i);
            if (!required(day,"date").equals(str(edit,"date"))) throw new IllegalArgumentException("日期不匹配");
            var names=new ArrayList<String>();
            for (var place:items(edit,"attractions")) {
                names.add(required(place,"name"));
                int duration=number(place,"visit_duration",0);
                if (duration<1 || duration>1440) throw new IllegalArgumentException("游览时长无效");
                tickets+=amount(place,"ticket_price");
                if (!str(place,"poi_id").isEmpty()) selected.add(str(place,"poi_id"));
            }
            for (var meal:items(edit,"meals")) {
                required(meal,"name");
                meals+=amount(meal,"estimated_cost");
            }
            hotels+=amount(edit,"lodging_cost");
            for (String key:List.of("attractions","meals","lodging_cost")) day.add(key,edit.get(key));
            day.addProperty("description",names.isEmpty()?
                    ("自由活动".equals(str(day,"description"))?"自由活动":"当天景点待确认"):String.join("、",names));
        }
        for (String key:List.of("venue_notices","venue_evidence")) {
            stored.add(key,JSON.toJsonTree(rows(stored,key).stream().filter(n->
                    "closed".equals(str(n,"kind")) || selected.contains(str(n,"poi_id"))).toList()));
        }
        stored.add("budget",obj("total_attractions",tickets,"total_meals",meals,"total_hotels",hotels,
                "total_transportation",transport,"total",tickets+meals+hotels+transport));
    }

    @Transactional
    public JsonObject revise(String owner,String id,int expected,JsonObject changes,Integer restore) {
        var row=find(owner,id);
        check(row.version==expected);
        var plan=snapshot(owner,id,restore==null?expected:restore);
        if (restore==null) edit(plan,changes);
        check(mapper.advance(owner,id,expected)==1);
        mapper.insertRevision(id,expected+1,JSON.toJson(plan));
        return obj("id",id,"version",expected+1,"plan",plan);
    }

    @Transactional
    public void delete(String owner,String id,int version) {
        find(owner,id);
        check(mapper.remove(owner,id,version)==1);
    }
}
