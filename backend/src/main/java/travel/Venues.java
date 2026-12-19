package travel;

import com.google.gson.*;
import java.nio.file.*;
import java.time.LocalDate;
import java.util.*;
import static travel.Json.*;

final class Venues {
    final Map<String,JsonObject> sources = new LinkedHashMap<>();
    final Map<String,List<JsonObject>> notes = new HashMap<>();
    final Set<String> closed = new HashSet<>();
    final Set<String> used = new LinkedHashSet<>();
    final List<JsonObject> notices = new ArrayList<>();

    static String normalize(String value) {
        return java.text.Normalizer.normalize(value,java.text.Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]","");
    }

    private void database(String dsn, String city, List<String> dates) throws java.sql.SQLException {
        var uri = java.net.URI.create(dsn.replaceFirst("^jdbc:",""));
        var props = new Properties();
        if (uri.getRawUserInfo()!=null) {
            String[] auth = uri.getRawUserInfo().split(":",2);
            for (int i=0;i<auth.length;i++)
                props.setProperty(i==0?"user":"password",java.net.URLDecoder.decode(auth[i].replace("+","%2B"),java.nio.charset.StandardCharsets.UTF_8));
        }
        props.setProperty("connectTimeout","4");
        props.setProperty("socketTimeout","8");
        String url = "jdbc:postgresql://"+uri.getHost()+(uri.getPort()<0?"":":"+uri.getPort())+uri.getRawPath()
                +(uri.getRawQuery()==null?"":"?"+uri.getRawQuery());
        String sql = "SELECT r.revision,r.metadata FROM travel_knowledge_source s JOIN travel_knowledge_revision r "
                +"ON r.source_id=s.source_id AND r.revision=s.active_revision WHERE NOT s.archived "
                +"AND r.city=? AND r.valid_until>=? AND r.valid_from<=? ORDER BY r.source_id";
        try (var conn = java.sql.DriverManager.getConnection(url,props); var stmt = conn.prepareStatement(sql)) {
            stmt.setQueryTimeout(8);
            stmt.setString(1,normalize(city).replaceFirst("市$",""));
            stmt.setDate(2,java.sql.Date.valueOf(dates.get(0)));
            stmt.setDate(3,java.sql.Date.valueOf(dates.get(dates.size()-1)));
            try (var rs = stmt.executeQuery()) {
                while (rs.next()) {
                    var source = JSON.fromJson(rs.getString("metadata"),JsonObject.class);
                    source.addProperty("revision",rs.getString("revision"));
                    sources.put(required(source,"id"),source);
                }
            }
        }
    }

    private void manifests(String city) throws java.io.IOException {
        try (var files = Files.find(Path.of("knowledge"),2,(p,a)->p.endsWith("manifest.json"))) {
            for (Path file : (Iterable<Path>)files::iterator) {
                for (var source : JSON.fromJson(Files.readString(file),JsonObject[].class)) {
                    if (!str(source,"city").replaceFirst("市$","").equals(city.replaceFirst("市$",""))) continue;
                    source.addProperty("revision",str(source,"reviewed_on"));
                    sources.put(required(source,"id"),source);
                }
            }
        }
    }

    void load(String city, List<String> dates, Map<String,JsonObject> places, String dsn)
            throws java.io.IOException, java.sql.SQLException {
        if (places.isEmpty()) return;
        if (dsn.isEmpty()) manifests(city);
        else database(dsn,city,dates);
        places.forEach((id,p)-> {
            var matches = new ArrayList<JsonObject>();
            String name = normalize(str(p,"name"));
            for (var s : sources.values()) {
                var names = strings(s,"aliases");
                names.add(str(s,"venue_name"));
                if (strings(s,"poi_ids").contains(id) || names.stream().map(Venues::normalize).anyMatch(name::equals))
                    matches.add(s);
            }
            Set<String> ids = new HashSet<>();
            for (var source : matches) ids.add(str(source,"venue_id"));
            matches.clear();
            if (ids.size()==1) for (var source : sources.values())
                if (ids.contains(str(source,"venue_id"))) matches.add(source);
            for (String day : dates) evaluate(day,id,str(p,"name"),matches);
        });
    }

    private void evaluate(String day, String id, String name, List<JsonObject> matches) {
        String weekday = String.valueOf(LocalDate.parse(day).getDayOfWeek().getValue()-1);
        int priority = -1;
        List<JsonObject> opening = new ArrayList<>(), other = new ArrayList<>();
        for (var s : matches) {
            if (day.compareTo(str(s,"valid_from"))<0 || day.compareTo(str(s,"valid_until"))>0) continue;
            for (var r : rows(s,"rules")) {
                var weekdays = strings(r,"weekdays");
                if ((!weekdays.isEmpty() && !weekdays.contains(weekday)) || strings(r,"exceptions").contains(day)) continue;
                String kind = str(r,"effect");
                var note = obj("date",day,"poi_id",id,"venue_name",name,"kind",kind,
                        "message",str(r,"note"),"source_ids",List.of(str(s,"id")));
                if (kind.equals("open") || kind.equals("closed")) {
                    int rank = number(s,"priority",0);
                    if (rank<priority) continue;
                    if (rank>priority) opening.clear();
                    priority = rank;
                    opening.add(note);
                } else other.add(note);
            }
        }
        if (opening.stream().map(n->str(n,"kind")).distinct().count()!=1) {
            other.add(obj("date",day,"poi_id",id,"venue_name",name,"kind","uncertain",
                    "message","当前资料无法确认该日开放情况，请查看场馆最新公告。","source_ids",List.of()));
        } else {
            if (str(opening.get(0),"kind").equals("closed")) closed.add(day+"/"+id);
            other.addAll(opening);
        }
        notes.put(day+"/"+id,other);
    }

    void include(String day, String id) {
        for (var n : notes.getOrDefault(day+"/"+id,List.of())) {
            if (closed.contains(day+"/"+id) && !str(n,"kind").equals("closed")) continue;
            if (!notices.contains(n)) notices.add(n);
            used.addAll(strings(n,"source_ids"));
        }
    }

    List<JsonObject> citations() {
        List<JsonObject> result = new ArrayList<>();
        for (String id : used) {
            var source = sources.get(id).deepCopy();
            for (String key : List.of("rules","aliases","file","poi_ids")) source.remove(key);
            result.add(source);
        }
        return result;
    }
}
