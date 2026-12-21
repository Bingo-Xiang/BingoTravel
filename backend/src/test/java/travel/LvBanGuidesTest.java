package travel;

import org.apache.pdfbox.pdmodel.*;
import org.apache.pdfbox.pdmodel.font.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;
import static travel.Json.*;

class LvBanGuidesTest {
    @TempDir Path temp;

    @Test void pdfSearchAndPlanning() throws Exception {
        try (var doc=new PDDocument()) {
            for (String text:List.of("A traditional garden with a bamboo forest and stone bridges.",
                    "Palace Museum has a courtyard with ancient architecture and ceramic art.")) {
                var page=new PDPage();
                doc.addPage(page);
                try (var stream=new PDPageContentStream(doc,page)) {
                    stream.beginText();
                    stream.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA),11);
                    stream.newLineAtOffset(50,700);
                    stream.showText(text);
                    stream.endText();
                }
            }
            doc.save(temp.resolve("北京旅游攻略.pdf").toFile());
        }
        Files.writeString(temp.resolve("上海.pdf"),"invalid");
        var api=new Providers(Map.of("LVBAN_DATASET_DIR",temp.toString(),"RAG_CACHE_DIR",temp.toString()));
        var rag=new AttractionRag(api);
        assertEquals(2,number(rag.health(),"lvban_pdfs",0));
        var input=obj("city","北京市","date","2027-01-02","venue_name","Palace Museum","question","ancient architecture");
        var answer=rag.query(input,true);
        assertEquals("extractive",str(answer,"mode"));
        var ref=rows(answer,"citations").getFirst();
        assertEquals(2,number(ref,"page",0));
        assertEquals("historical_guide",str(ref,"kind"));
        assertTrue(str(ref,"url").contains(LvBanGuides.REVISION));
        assertTrue(str(ref,"text").contains("courtyard"));
        assertFalse(str(ref,"text").contains("bamboo"));
        var places=Map.of("poi",obj("name","Palace Museum"));
        var hits=rag.forTrip("北京",List.of("2027-01-02"),places,obj(),new Venues());
        assertEquals("poi",str(hits.getFirst(),"poi_id"));
        assertEquals(List.of("2027-01-02"),strings(hits.getFirst(),"dates"));
        input.addProperty("question","门票多少钱？");
        assertEquals("no_evidence",str(rag.query(input,true),"mode"));
        input.addProperty("question","ancient architecture");
        input.addProperty("city","上海");
        assertEquals("no_evidence",str(rag.query(input,true),"mode"));
        input.addProperty("city","南京");
        assertEquals("no_evidence",str(rag.query(input,true),"mode"));
    }

    @Test @EnabledIfSystemProperty(named="lvban.real",matches="true")
    void realGuides() {
        var api=new Providers(Map.of());
        var rag=new AttractionRag(api);
        var input=obj("city","北京","date","2027-01-02","venue_name","故宫","question","故宫有哪些建筑特色？");
        var answers=rows(rag.query(input,true),"citations");
        assertFalse(answers.isEmpty());
        assertTrue(answers.stream().allMatch(a->str(a,"text").contains("故宫")));
        var hits=rag.forTrip("上海",List.of("2027-01-02"),Map.of("B",obj("name","外滩")),obj(),new Venues());
        assertEquals("上海旅游攻略.pdf",str(hits.getFirst(),"title"));
    }

    @Test @EnabledIfSystemProperty(named="lvban.audit",matches="true")
    void auditLocalCorpus() throws Exception {
        var counts=new LvBanGuides(new Providers(Map.of())).audit();
        Files.writeString(Path.of("target/lvban-audit.json"),JSON.toJson(counts));
        assertFalse(counts.isEmpty());
        assertFalse(counts.containsValue(0),"See target/lvban-audit.json for unreadable guides");
    }
}
