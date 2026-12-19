package travel;

import com.google.gson.*;
import java.util.*;
import java.util.stream.Collectors;
import static travel.Json.*;

final class Itinerary {
    private final Planner p;
    private final Map<String,List<String>> picks = new LinkedHashMap<>(), choices = new HashMap<>();
    private final Map<String,String> owners = new LinkedHashMap<>();

    Itinerary(Planner planner) {
        p = planner;
        for (String d : p.dates) {
            picks.put(d,new ArrayList<>());
            var options = new LinkedHashSet<>(p.preferred.getOrDefault(d,List.of()));
            options.addAll(p.places.keySet());
            options.removeIf(id->p.requested.containsValue(id) || !p.open(d,id));
            choices.put(d,new ArrayList<>(options));
        }
    }

    private void reserve() {
        Set<String> unmet = new LinkedHashSet<>();
        var visits = rows(p.rules,"visits");
        visits.sort(Comparator.comparing(v->str(v,"date").isEmpty()));
        for (var v : visits) {
            String name = str(v,"name"), when = str(v,"date"), id = p.requested.get(name);
            if (id!=null && owners.containsKey(id) && (when.isEmpty() || when.equals(owners.get(id)))) continue;
            if (id!=null && !p.open(when,id)) p.venues.include(when,id);
            var date = p.dates.stream().filter(d->id!=null && !owners.containsKey(id) && p.open(d,id)
                    && (when.isEmpty() || when.equals(d)) && picks.get(d).size()<p.limits.get(d))
                    .min(Comparator.comparing((String d)->!p.preferred.getOrDefault(d,List.of()).contains(id))
                            .thenComparingInt(d->picks.get(d).size()));
            if (date.isPresent()) {
                picks.get(date.get()).add(id);
                owners.put(id,date.get());
            } else unmet.add((when+" "+name).strip());
        }
        if (!unmet.isEmpty()) p.warnings.add("指定景点未能安排："+String.join("、",unmet));
    }

    // Augment the matching when a date can only use a place held by a more flexible date.
    private boolean assign(String day, Set<String> seen) {
        for (String id : choices.get(day)) if (!owners.containsKey(id)) {
            owners.put(id,day);
            return true;
        }
        for (String id : choices.get(day)) if (seen.add(id) && assign(owners.get(id),seen)) {
            owners.put(id,day);
            return true;
        }
        return false;
    }

    private void allocate() {
        reserve();
        p.dates.stream().filter(d->p.limits.get(d)>0 && picks.get(d).isEmpty())
                .sorted(Comparator.comparing((String d)->!p.preferred.containsKey(d)).thenComparingInt(d->choices.get(d).size()))
                .forEach(d->assign(d,new HashSet<>()));
        owners.forEach((id,d)->{ if (!p.requested.containsValue(id)) picks.get(d).add(id); });
        for (String day : p.dates) {
            var ids = picks.get(day);
            int limit = Math.min(p.limits.get(day),p.preferred.containsKey(day)?3:2);
            for (String id : p.preferred.getOrDefault(day,choices.get(day))) {
                if (ids.size()>=limit) break;
                if (choices.get(day).contains(id) && owners.putIfAbsent(id,day)==null) ids.add(id);
            }
        }
    }

    private List<JsonObject> meals(int index,List<String> names) {
        String[] types = {"breakfast","lunch","dinner"}, times = {"08:00","12:00","18:00"}, labels = {"早餐","午餐","晚餐"};
        int[] costs = {20,50,90};
        String[][] menu = p.city.matches("北京市?")
                ? new String[][]{{"豆浆、烧饼","炸酱面配小菜","北京烤鸭"},{"豆腐脑、油饼","铜锅涮肉","京味家常菜"},{"小米粥、包子","北京打卤面","老北京炙子烤肉"}}
                : new String[][]{{"豆浆、包子","当地特色面食","地方特色菜"},{"粥和蒸点","家常套餐","当地小吃拼盘"}};
        String diet = str(p.rules,"meal_requirement");
        List<JsonObject> result = new ArrayList<>();
        for (int i=0;i<3;i++) {
            String area = names.isEmpty()?p.city:names.get(i==2?names.size()-1:0);
            String dish = diet.isEmpty() && index<menu.length?menu[index][i]:area+"附近"+labels[i]+"自选";
            String note = times[i]+" · 建议在"+area+"附近用餐"+(diet.isEmpty()?"":" · 需向餐厅确认："+diet);
            result.add(obj("type",types[i],"name",dish,"description",note,"estimated_cost",costs[i],"address",null,"location",null));
        }
        return result;
    }

    JsonObject build() {
        allocate();
        int nightly = Map.of("经济型酒店",250,"舒适型酒店",450,"豪华酒店",900,"民宿",300).getOrDefault(p.lodging,350);
        int travel = Map.of("步行",20,"公共交通",40,"自驾",180,"混合",80).getOrDefault(p.transport,60)*p.dates.size();
        int tickets = 0, hotels = 0, food = 0;
        List<JsonObject> days = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String day : p.dates) {
            int index = days.size();
            boolean last = index==p.dates.size()-1;
            var places = picks.get(day).stream().map(p.places::get).collect(Collectors.toList());
            var names = places.stream().map(a->str(a,"name")).collect(Collectors.toList());
            for (var a : places) {
                tickets += number(a,"ticket_price",0);
                p.venues.include(day,str(a,"poi_id"));
            }
            boolean rest = p.limits.get(day)==0;
            if (!rest && places.isEmpty()) missing.add(day);
            String desc = names.isEmpty()?(rest?"自由活动":"当天景点待确认"):String.join("、",names);
            JsonObject hotel = last?null:p.hotels.getOrDefault(p.hotelIds.get(day),p.hotels.values().stream().findFirst().orElse(null));
            if (hotel!=null) hotel.addProperty("estimated_cost",nightly);
            hotels += last?0:nightly;
            var meals = meals(index,names);
            for (var m : meals) food += number(m,"estimated_cost",0);
            days.add(obj("date",day,"day_index",index,"transportation",p.transport,"accommodation",p.lodging,
                    "description",desc,"hotel",hotel,"lodging_cost",last?0:nightly,"attractions",places,"meals",meals));
        }
        if (!missing.isEmpty()) p.warnings.add("可核验且开放的景点不足，以下日期需补充："+String.join("、",missing));
        var budget = obj("total_attractions",tickets,"total_hotels",hotels,"total_meals",food,
                "total_transportation",travel,"total",tickets+hotels+food+travel);
        return obj("city",p.city,"start_date",p.dates.get(0),"end_date",p.dates.get(days.size()-1),"days",days,
                "weather_info",p.weather,"warnings",p.warnings,"venue_notices",p.venues.notices,"sources",p.venues.citations(),
                "overall_suggestions","按单人、单间估算，住宿按实际过夜天数计算。未报价门票暂按每处50元预留，餐饮和住宿为参考预算。",
                "budget",budget);
    }
}
