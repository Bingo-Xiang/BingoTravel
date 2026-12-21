package travel;

import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static travel.Json.*;

class AttractionRagTest {
    @TempDir Path temp;

    private JsonObject question(String venue,String date) {
        return obj("city","上海市","venue_name",venue,"question","需要预约吗？","date",date,"top_k",2);
    }

    @Test void cacheAndReindex() throws Exception {
        Path dir = Files.createDirectories(temp.resolve("city"));
        var record = rows(obj("docs",JSON.fromJson(Files.readString(Path.of("knowledge/shanghai/manifest.json")),JsonObject[].class)),"docs").getFirst();
        record.addProperty("file","guide.md");
        Files.writeString(dir.resolve("manifest.json"),JSON.toJson(List.of(record)));
        var text = dir.resolve("guide.md");
        Files.writeString(text,"第一版开放信息");
        Path cache = temp.resolve("vectors");
        var first = new KnowledgeIndex(temp,cache,"");
        assertFalse(first.cacheHit);
        assertEquals(512,first.passages.getFirst().vector().length);
        assertTrue(new KnowledgeIndex(temp,cache,"").cacheHit);
        Files.writeString(text,"更新开放信息");
        var next = new KnowledgeIndex(temp,cache,"");
        assertFalse(next.cacheHit);
        assertNotEquals(first.passages.getFirst().id(),next.passages.getFirst().id());
        Files.writeString(cache.resolve("bge-zh.json"),"broken");
        assertFalse(new KnowledgeIndex(temp,cache,"").cacheHit);
        assertTrue(KnowledgeIndex.split("文字".repeat(200)+"后文").size()>1);
        record.addProperty("file","../outside.md");
        Files.writeString(temp.resolve("outside.md"),"越界");
        Files.writeString(dir.resolve("manifest.json"),JSON.toJson(List.of(record)));
        assertThrows(java.io.IOException.class,()->new KnowledgeIndex(temp,cache,""));
    }

    @Test void dateCityVenueAndFallback() {
        var rag = new AttractionRag(new Providers(Map.of("RAG_CACHE_DIR",temp.toString())));
        assertEquals("ready",str(rag.health(),"status"));
        var q = question("上博东馆","2026-12-22");
        var answer = rag.query(q,true);
        assertEquals("extractive",str(answer,"mode"));
        assertTrue(rows(answer,"venue_notices").stream().anyMatch(n->str(n,"kind").equals("closed")));
        assertTrue(str(rows(answer,"citations").getFirst(),"text").contains("预约"));
        assertTrue(rows(answer,"citations").stream().allMatch(h->str(h,"source_id").equals("shm-east")));
        q.addProperty("city","北京");
        assertEquals("no_evidence",str(rag.query(q,true),"mode"));
        assertEquals("no_evidence",str(rag.query(question("不存在的场馆","2026-12-22"),true),"mode"));
        assertEquals("no_evidence",str(rag.query(question("上海天文馆","2027-01-01"),true),"mode"));
        var now = rag.query(question("上海天文馆","2026-12-21"),false);
        assertTrue(rows(now,"hits").stream().noneMatch(h->str(h,"text").contains("国庆")));
        var past = rag.query(question("上海天文馆","2026-10-01"),false);
        assertEquals("astronomy-holiday-2026",str(rows(past,"hits").getFirst(),"source_id"));
        q.addProperty("top_k",100);
        assertThrows(IllegalArgumentException.class,()->rag.query(q,false));
    }

    @Test void langChainHttpAndCitationValidation() throws Exception {
        var mock = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        var seen = new AtomicReference<String>();
        var reference = new AtomicReference<>("forged-id");
        mock.createContext("/v1/chat/completions",exchange->{
            seen.set(new String(exchange.getRequestBody().readAllBytes(),UTF_8));
            var message = obj("role","assistant","content",JSON.toJson(obj("answer","常设展免预约。","chunk_ids",List.of(reference.get()))));
            var response = obj("id","test","model","fixture","object","chat.completion","created",123,
                    "choices",List.of(obj("message",message,"finish_reason","stop","index",0)));
            var body = JSON.toJson(response).getBytes(UTF_8);
            exchange.getResponseHeaders().add("Content-Type","application/json");
            exchange.sendResponseHeaders(200,body.length);
            try (var out=exchange.getResponseBody()) { out.write(body); }
        });
        mock.start();
        try {
            var rag = new AttractionRag(new Providers(Map.of("LLM_API_KEY","test","LLM_MODEL_ID","fixture",
                    "LLM_BASE_URL","http://127.0.0.1:"+mock.getAddress().getPort()+"/v1","RAG_CACHE_DIR",temp.toString())));
            var q = question("上海博物馆东馆","2026-12-21");
            var invalid = rag.query(q,true);
            assertEquals("extractive",str(invalid,"mode"));
            assertTrue(seen.get().contains("常设展免预约"));
            reference.set(str(rows(invalid,"citations").getFirst(),"chunk_id"));
            var valid = rag.query(q,true);
            assertEquals("generated",str(valid,"mode"));
            assertEquals("常设展免预约。",str(valid,"answer"));
            assertEquals(1,rows(valid,"citations").size());
        } finally { mock.stop(0); }
    }
}
