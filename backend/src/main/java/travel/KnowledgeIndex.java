package travel;

import com.google.gson.JsonObject;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.model.embedding.onnx.bgesmallzhv15q.BgeSmallZhV15QuantizedEmbeddingModel;
import java.io.IOException;
import java.net.URI;
import java.nio.file.*;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.LocalDate;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static travel.Json.*;
import static travel.Venues.normalize;

/** One immutable corpus snapshot. Rules and passages always come from the same source revision. */
final class KnowledgeIndex {
    record Passage(String id, JsonObject source, String text, float[] vector, Set<String> terms) {}
    private record Document(JsonObject metadata, String body) {}
    private record Cache(String fingerprint, List<float[]> vectors) {}
    private static final String MODEL = "bge-small-zh-v1.5-q:1.25.0-beta35";
    private static class LocalModel {
        static final EmbeddingModel INSTANCE = new BgeSmallZhV15QuantizedEmbeddingModel();
    }

    final List<JsonObject> sources;
    final List<Passage> passages;
    final boolean cacheHit;

    static String hash(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(UTF_8)));
        } catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
    }

    KnowledgeIndex(Path root, Path cacheDir, String dsn) throws Exception {
        List<Document> documents = dsn.isBlank() ? files(root) : postgres(dsn);
        var ids = new HashSet<String>();
        var chunks = new ArrayList<Document>();
        for (var doc : documents) {
            var meta = doc.metadata();
            if (!ids.add(required(meta,"id")) || !str(meta,"id").matches("[a-z0-9_-]{1,80}"))
                throw new IllegalArgumentException("资料 ID 无效或重复");
            for (String field : List.of("city","venue_id","venue_name","title","revision")) required(meta,field);
            var url = URI.create(required(meta,"url"));
            if (url.getHost()==null || url.getUserInfo()!=null || !Set.of("http","https").contains(url.getScheme()))
                throw new IllegalArgumentException("来源链接无效");
            LocalDate.parse(required(meta,"reviewed_on"));
            if (LocalDate.parse(required(meta,"valid_from")).isAfter(LocalDate.parse(required(meta,"valid_until"))))
                throw new IllegalArgumentException("资料有效期错误");
            for (String text : split(doc.body())) chunks.add(new Document(meta,text));
        }
        if (chunks.isEmpty()) throw new IllegalStateException("没有景点资料");
        sources = documents.stream().map(Document::metadata).toList();
        var inputs = chunks.stream().map(c->str(c.metadata(),"venue_name")+" "+str(c.metadata(),"title")+"\n"+c.body()).toList();
        var fingerprint = hash(MODEL+JSON.toJson(inputs));
        Path file = cacheDir.resolve("bge-zh.json");
        var vectors = readCache(file,fingerprint,inputs.size());
        cacheHit = vectors!=null;
        if (!cacheHit) {
            vectors = inputs.stream().map(KnowledgeIndex::embed).toList();
            try {
                Files.createDirectories(cacheDir);
                Path tmp = Files.createTempFile(cacheDir,"index-",".tmp");
                Files.writeString(tmp,JSON.toJson(new Cache(fingerprint,vectors)));
                Files.move(tmp,file,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException e) {
                System.err.println("RAG cache unavailable, using memory index");
            }
        }
        var result = new ArrayList<Passage>();
        for (int i=0;i<chunks.size();i++) {
            var c = chunks.get(i);
            String id = str(c.metadata(),"id")+"-"+hash(c.body()).substring(0,16);
            result.add(new Passage(id,c.metadata(),c.body(),vectors.get(i),terms(c.body())));
        }
        passages = List.copyOf(result);
    }

    private static List<float[]> readCache(Path path,String fingerprint,int size) {
        try {
            var cached = JSON.fromJson(Files.readString(path),Cache.class);
            if (cached.fingerprint().equals(fingerprint) && cached.vectors().size()==size &&
                    cached.vectors().stream().allMatch(v->v.length==512)) return cached.vectors();
        } catch (IOException | RuntimeException ignored) { /* Rebuild missing or corrupt cache. */ }
        return null;
    }

    static float[] embed(String text) {
        return LocalModel.INSTANCE.embed(text).content().vector();
    }

    static Set<String> terms(String text) {
        var result = new HashSet<String>();
        var clean = normalize(text);
        for (int i=0;i<clean.length();i++) {
            result.add(clean.substring(i,i+1));
            if (i>0) result.add(clean.substring(i-1,i+1));
        }
        return result;
    }

    static List<String> split(String body) {
        var chunks = new LinkedHashSet<String>();
        for (String section : body.replace("\r","").split("(?m)(?=^##\\s)")) {
            String text = section.strip();
            if (text.isBlank() || text.matches("# [^\\n]+")) continue;
            for (int start=0;start<text.length();start+=320) {
                chunks.add(text.substring(start,Math.min(start+380,text.length())));
                if (start+380>=text.length()) break;
            }
        }
        if (chunks.isEmpty()) throw new IllegalArgumentException("资料正文为空");
        return List.copyOf(chunks);
    }

    private static List<Document> files(Path root) throws IOException {
        var result = new ArrayList<Document>();
        try (var paths = Files.find(root,2,(p,a)->a.isRegularFile() && p.endsWith("manifest.json"))) {
            for (Path manifest : paths.sorted().toList()) {
                var directory = manifest.getParent().toRealPath();
                for (var meta : JSON.fromJson(Files.readString(manifest),JsonObject[].class)) {
                    Path path = directory.resolve(required(meta,"file")).toRealPath();
                    if (!path.startsWith(directory) || !path.toString().endsWith(".md"))
                        throw new IOException("资料路径无效");
                    String body = Files.readString(path);
                    meta.addProperty("revision",hash(JSON.toJson(meta)+"\n"+body));
                    result.add(new Document(meta,body));
                }
            }
        }
        return result;
    }

    private static List<Document> postgres(String dsn) throws Exception {
        var uri = URI.create(dsn.replaceFirst("^jdbc:",""));
        var props = new Properties();
        if (uri.getRawUserInfo()!=null) {
            String[] auth = uri.getRawUserInfo().split(":",2);
            for (int i=0;i<auth.length;i++) props.setProperty(i==0?"user":"password",
                    java.net.URLDecoder.decode(auth[i].replace("+","%2B"),UTF_8));
        }
        props.setProperty("connectTimeout","4");
        props.setProperty("socketTimeout","8");
        String url = "jdbc:postgresql://"+uri.getHost()+(uri.getPort()<0?"":":"+uri.getPort())+uri.getRawPath()
                +(uri.getRawQuery()==null?"":"?"+uri.getRawQuery());
        String sql = """
                SELECT r.revision, r.metadata, string_agg(c.body, E'\\n\\n' ORDER BY c.ordinal) AS body
                FROM travel_knowledge_source s
                JOIN travel_knowledge_revision r ON r.source_id=s.source_id AND r.revision=s.active_revision
                JOIN travel_knowledge_chunk c ON c.source_id=r.source_id AND c.revision=r.revision
                WHERE NOT s.archived GROUP BY r.source_id,r.revision,r.metadata ORDER BY r.source_id
                """;
        var result = new ArrayList<Document>();
        try (var conn = DriverManager.getConnection(url,props); var stmt = conn.prepareStatement(sql)) {
            stmt.setQueryTimeout(8);
            try (var rs = stmt.executeQuery()) {
                while (rs.next()) {
                    var meta = JSON.fromJson(rs.getString("metadata"),JsonObject.class);
                    meta.addProperty("revision",rs.getString("revision"));
                    result.add(new Document(meta,rs.getString("body")));
                }
            }
        }
        return result;
    }
}
