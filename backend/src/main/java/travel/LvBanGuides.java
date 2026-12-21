package travel;

import com.google.gson.JsonObject;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.text.PDFTextStripper;

import java.io.*;
import java.net.URLEncoder;
import java.nio.file.*;
import java.util.*;
import java.util.regex.Pattern;

import static java.nio.charset.StandardCharsets.UTF_8;
import static travel.Json.*;
import static travel.Venues.normalize;

/** Historical visitor guides. These never participate in dated opening or booking decisions. */
final class LvBanGuides {
    static final String REVISION = "ead1e3e3f34cba05732a6560776c4bb924ace435";
    private static final String BASE = "https://github.com/yaosenJ/LvBanGPT/blob/"+REVISION+"/dataset/";
    private static final Pattern LIVE = Pattern.compile(
            "门票|票价|收费|价格|多少钱|免费|优惠|开放|开门|关门|营业|闭馆|几点|预约|预订|购票|限流|入场|入馆|开放日|今天|明天|最新|实时|班次|时刻表|电话|网址|地址|交通|公交|地铁|天气");
    static final String NOTICE = "LvBanGPT 历史攻略仅供了解景点特色，不作为票务、开放时间或交通依据。";
    private record Chunk(String file, int page, String text, String normalized) {}
    private record Candidate(Chunk chunk, double bm25) {}
    private record Ranked(Chunk chunk, double score) {}
    private final Map<String,List<Path>> guides = new TreeMap<>();
    private final Path cache;
    private final Map<Path,List<Chunk>> recent = new LinkedHashMap<>(16,0.75f,true);
    private final Map<String,float[]> vectors = new LinkedHashMap<>(256,0.75f,true);

    LvBanGuides(Providers api) {
        cache = Path.of(api.setting("RAG_CACHE_DIR",".rag-cache"),"lvban");
        var dir = Path.of(api.setting("LVBAN_DATASET_DIR",".tools/lvban/dataset"));
        if (!Boolean.parseBoolean(api.setting("LVBAN_ENABLED","true")) || !Files.isDirectory(dir)) return;
        try (var files=Files.list(dir)) {
            files.filter(p->Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS))
                    .filter(p->p.toString().endsWith(".pdf")).sorted().forEach(p->{
                        String name=p.getFileName().toString().replaceFirst("\\.pdf$","")
                                .replaceFirst("([0-9一二三四五六七八九十]+日|购物|离岛)?(旅游)?(攻略)?$","");
                        guides.computeIfAbsent(normalize(name),k->new ArrayList<>()).add(p);
                    });
        } catch (IOException e) {
            System.err.println("LvBan guide directory unavailable");
        }
    }

    int count() { return guides.values().stream().mapToInt(List::size).sum(); }

    Map<String,Integer> audit() {
        Map<String,Integer> totals=new TreeMap<>();
        for (var paths:guides.values()) for (Path p:paths) {
            int count=(int)read(p).stream().filter(c->c.text.codePoints()
                    .filter(x->Character.UnicodeScript.of(x)==Character.UnicodeScript.HAN).limit(12).count()>=12).count();
            totals.put(p.getFileName().toString(),count);
        }
        return totals;
    }

    private static List<Chunk> parse(Path path) throws IOException {
        List<Chunk> chunks = new ArrayList<>();
        try (var doc=Loader.loadPDF(path.toFile())) {
            if (!doc.getCurrentAccessPermission().canExtractContent()) return List.of();
            var pageText = new StringWriter();
            var stripper = new PDFTextStripper() {
                @Override protected void startPage(PDPage page) throws IOException {
                    pageText.getBuffer().setLength(0);
                    super.startPage(page);
                }
                @Override protected void endPage(PDPage page) throws IOException {
                    super.endPage(page);
                    var text=pageText.toString().replaceAll("(?<=\\p{IsHan})\\s+(?=\\p{IsHan})","")
                            .replaceAll("\\s+"," ").strip();
                    for (int start=0;start<text.length();start+=210) {
                        String excerpt=text.substring(start,Math.min(text.length(),start+270));
                        String clean=normalize(excerpt);
                        if (clean.length()>=24) chunks.add(new Chunk(path.getFileName().toString(),
                                getCurrentPageNo(),excerpt,clean));
                        if (start+270>=text.length()) break;
                    }
                }
            };
            stripper.writeText(doc,pageText);
        }
        return chunks;
    }

    // Process a PDF only when its destination is requested. A bad file cannot invalidate the curated corpus.
    private synchronized List<Chunk> read(Path path) {
        if (recent.containsKey(path)) return recent.get(path);
        List<Chunk> chunks;
        try {
            String fingerprint=KnowledgeIndex.hash("pdf-v1:"+path.toAbsolutePath()+":"+Files.size(path)+":"+Files.getLastModifiedTime(path));
            Path file=cache.resolve(fingerprint+".json");
            try {
                chunks=List.of(JSON.fromJson(Files.readString(file),Chunk[].class));
            } catch (IOException | RuntimeException ignored) {
                chunks=parse(path);
                try {
                    Files.createDirectories(cache);
                    Path tmp=Files.createTempFile(cache,"guide-",".tmp");
                    Files.writeString(tmp,JSON.toJson(chunks));
                    Files.move(tmp,file,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
                } catch (IOException ignoredWrite) { /* Memory-only operation is supported. */ }
            }
        } catch (IOException | RuntimeException ex) {
            System.err.println("Cannot read guide "+path.getFileName()+": "+ex.getClass().getSimpleName());
            chunks=List.of();
        }
        if (recent.size()>=10) recent.remove(recent.keySet().iterator().next());
        recent.put(path,chunks);
        return chunks;
    }

    private synchronized float[] vector(Chunk c) {
        String id=KnowledgeIndex.hash(c.text);
        if (vectors.size()>=512) vectors.remove(vectors.keySet().iterator().next());
        return vectors.computeIfAbsent(id,key->KnowledgeIndex.embed(c.text));
    }

    private static double cosine(float[] a,float[] b) {
        double dot=0,x=0,y=0;
        for (int i=0;i<a.length;i++) {
            dot+=a[i]*b[i];
            x+=a[i]*a[i];
            y+=b[i]*b[i];
        }
        return dot/Math.sqrt(Math.max(1e-12,x*y));
    }

    private static List<Candidate> bm25(List<Chunk> corpus,String query,String required) {
        if (corpus.isEmpty()) return List.of();
        double avg=corpus.stream().mapToInt(c->c.normalized.length()).average().orElse(1);
        double[] scores=new double[corpus.size()];
        var terms=KnowledgeIndex.terms(query);
        terms.removeIf(t->t.length()<2);
        if (!required.isEmpty()) terms.add(required);
        for (String term:terms) {
            int[] tf=new int[corpus.size()];
            int df=0;
            for (int i=0;i<tf.length;i++) {
                String s=corpus.get(i).normalized;
                for (int at=s.indexOf(term);at>=0;at=s.indexOf(term,at+term.length())) tf[i]++;
                if (tf[i]>0) df++;
            }
            double idf=Math.log(1+(tf.length-df+0.5)/(df+0.5));
            for (int i=0;i<tf.length;i++) if (tf[i]>0) {
                double norm=0.25+0.75*corpus.get(i).normalized.length()/avg;
                scores[i]+=idf*tf[i]*2.2/(tf[i]+1.2*norm);
            }
        }
        List<Candidate> results=new ArrayList<>();
        for (int i=0;i<scores.length;i++) if (scores[i]>0 && corpus.get(i).normalized.contains(required))
            results.add(new Candidate(corpus.get(i),scores[i]));
        return results.stream().sorted(Comparator.comparingDouble(Candidate::bm25).reversed()).limit(20).toList();
    }

    private List<Chunk> corpus(String city,String venue) {
        String key=normalize(city).replaceFirst("市$","");
        Set<Path> files=new LinkedHashSet<>(guides.getOrDefault(key,List.of()));
        if (key.equals("北京") && venue.startsWith("故宫")) files.addAll(guides.getOrDefault("故宫",List.of()));
        return files.stream().flatMap(p->read(p).stream()).toList();
    }

    private JsonObject hit(Chunk c,String venue,double score) {
        String source="lvban-"+KnowledgeIndex.hash(c.file).substring(0,12);
        return obj("source_id",source,"chunk_id",source+"-"+c.page+"-"+KnowledgeIndex.hash(c.text).substring(0,12),
                "title",c.file,"venue_name",venue,"page",c.page,"revision",REVISION,
                "url",BASE+URLEncoder.encode(c.file,UTF_8).replace("+","%20")+"#page="+c.page,
                "kind","historical_guide","notice",NOTICE,"text",c.text,"score",score);
    }

    List<JsonObject> search(String city,String venue,String question,int k) {
        if (guides.isEmpty() || LIVE.matcher(question).find()) return List.of();
        String key=normalize(venue);
        if (!venue.isBlank() && key.length()<2) return List.of();
        String query=key+" "+question;
        var candidates=bm25(corpus(city,key),query,key);
        if (candidates.isEmpty()) return List.of();
        double best=candidates.getFirst().bm25;
        float[] q=KnowledgeIndex.embed("为这个句子生成表示以用于检索相关文章："+query);
        return candidates.stream().map(c->new Ranked(c.chunk,0.65*cosine(q,vector(c.chunk))+0.35*c.bm25/best))
                .sorted(Comparator.comparingDouble(Ranked::score).reversed()).limit(Math.min(k,3))
                .map(r->hit(r.chunk,venue,r.score)).toList();
    }

    List<JsonObject> forTrip(String city,List<String> dates,Map<String,JsonObject> places,
                             Set<String> curated,JsonObject request,int limit) {
        if (guides.isEmpty() || limit<=0) return List.of();
        List<JsonObject> results=new ArrayList<>();
        String interests=String.join(" ",strings(request,"preferences"))+" 景点特色 游览 历史";
        float[] q=null;
        for (var entry:places.entrySet()) {
            if (curated.contains(entry.getKey())) continue;
            String name=str(entry.getValue(),"name");
            String key=normalize(name.replaceFirst("[（(].*$",""));
            if (key.length()<2) continue;
            var candidates=bm25(corpus(city,key),key+" "+interests,key);
            if (candidates.isEmpty()) continue;
            if (q==null) q=KnowledgeIndex.embed(interests);
            var query=q;
            double best=candidates.getFirst().bm25;
            var top=candidates.stream().limit(3).map(c->new Ranked(c.chunk,
                    0.65*cosine(query,vector(c.chunk))+0.35*c.bm25/best)).max(Comparator.comparingDouble(Ranked::score)).orElseThrow();
            var hit=hit(top.chunk,name,top.score);
            hit.addProperty("poi_id",entry.getKey());
            hit.add("dates",JSON.toJsonTree(dates));
            results.add(hit);
            if (results.size()>=Math.min(limit,6)) break;
        }
        return results;
    }
}
