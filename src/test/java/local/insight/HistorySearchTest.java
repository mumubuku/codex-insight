package local.insight;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.luben.zstd.ZstdOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static local.insight.HistorySearch.*;

class HistorySearchTest {
    @TempDir Path tmp;
    private final String sid = UUID.randomUUID().toString();
    private final ObjectMapper mapper = new ObjectMapper();
    private String row(String type,String fields) {
        return "{\"timestamp\":\"2026-04-07T00:25:00.000+08:00\",\"type\":\""+type+"\",\"payload\":{"+fields+"}}\n";
    }
    private String event(String type,String fields) {
        return row("event_msg","\"type\":\""+type+"\","+fields);
    }
    private String start(String turn) {
        return event("task_started","\"turn_id\":\""+turn+"\"");
    }
    private String msg(String text) {
        return event("user_message","\"message\":\""+text+"\"");
    }
    private Query query(String term) {
        Query q = new Query(); q.profile = "one"; q.query = term; q.preview = true;
        return q;
    }
    private Session log(String content,boolean compressed) throws Exception {
        Path file=tmp.resolve(sid+(compressed?".jsonl.zst":".jsonl"));
        if (compressed) {
            try (ZstdOutputStream z = new ZstdOutputStream(Files.newOutputStream(file))) {
                z.write(content.getBytes(UTF_8));
            }
        } else Files.write(file, content.getBytes(UTF_8));
        Map<String,Object> meta = new HashMap<>();
        meta.put("id",sid);
        meta.put("title","图书笔记小程序");
        meta.put("updated",Instant.parse("2026-04-06T16:25:00Z").toEpochMilli());
        return new Session("one",meta,file);
    }
    private HistorySearchLog scan(Query q,Session s) throws Exception {
        HistorySearchLog reader = new HistorySearchLog(q,s,MAX_RESULTS,()->false);
        reader.scan();
        return reader;
    }
    @Test void deduplicatesModernMessagesAndIgnoresForeignMetadataAndIncompleteLines() throws Exception {
        String text="BookShelf 检索中文书名";
        String data=row("session_meta","\"id\":\"parent\"")+msg(text)+
                row("session_meta","\"id\":\""+sid+"\"")+start("first")+
                msg(text)+event("item_completed","\"item\":{\"type\":\"UserMessage\",\"content\":[{\"type\":\"text\",\"text\":\""+text+"\"}]}")+
                row("response_item","\"type\":\"message\",\"role\":\"user\",\"content\":[{\"type\":\"input_text\",\"text\":\""+text+"\"}]")+
                event("user_message","\"thread_id\":\"foreign\",\"message\":\"BookShelf 书名 hidden\"")+
                start("second")+msg("BookShelf 书名 unfinished").trim();
        Query q=query("书名 bookshelf");
        Session s=log(data,false);
        List<Hit> hits=scan(q,s).hits();
        assertEquals(1,hits.size());assertEquals(text,hits.get(0).excerpt);
        assertEquals("first",hits.get(0).turn);
        assertEquals("user",hits.get(0).kind);
        q.from=s.updated+1;
        assertTrue(scan(q,s).hits().isEmpty());
        q.from=0;q.to=s.updated;
        assertTrue(scan(q,s).hits().isEmpty());
        q.to++;
        assertEquals(1,scan(q,s).hits().size());
        q.kind="title";q.query="图书";
        assertEquals(1,scan(q,s).hits().size());
    }
    @Test void zstdCommandsCodeFileNamesAndFailedCommandsDoNotLeakTheirArguments() throws Exception {
        String cmd="javac compile_file HIDDEN_ARGUMENT";
        String data = start("build")+
                event("item_completed","\"item\":{\"type\":\"FileChange\",\"changes\":[{\"path\":\"/private/more/Main.java\",\"diff\":\"compile_file HIDDEN_PATCH\"}]}")+
                event("exec_command_end","\"command\":[\""+cmd+"\"],\"exit_code\":1,\"stderr\":\"E466 compile_file HIDDEN_ERROR\"")+
                event("task_complete","\"turn_id\":\"build\",\"error\":{\"message\":\"compile_file HIDDEN_REASON\"}");
        Session s=log(data.trim(),true);
        Query q=query("compile_file");
        List<Hit> hits=scan(q,s).hits();
        assertEquals(4,hits.size());
        assertEquals(new HashSet<>(Arrays.asList("error","command","code")),hits.stream().map(h->h.kind).collect(Collectors.toSet()));
        assertFalse(mapper.writeValueAsString(hits).contains("HIDDEN"));
        q.kind="file";q.query="more/main.java";
        Hit hit=scan(q,s).hits().get(0);
        assertEquals("Main.java",hit.excerpt);
        assertFalse(mapper.writeValueAsString(hit).contains("private"));
        q.kind="error";q.query="E466";
        assertEquals(1,scan(q,s).hits().size());
        q.kind="command";q.query="javac";
        assertEquals("build",scan(q,s).hits().get(0).turn);
    }
    @Test void assistantMessagesSupportCodeFencesAndDoNotReadPrivateRolesOrInlineImages() throws Exception {
        String ticks="\u0060\u0060\u0060";
        String data = start("a")+
                row("response_item","\"type\":\"message\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"text\":\"回答 "+ticks+"java\\nboolean add = true;\\n"+ticks+"\"}]")+
                row("response_item","\"type\":\"message\",\"role\":\"developer\",\"content\":\"boolean add\"")+
                event("item_completed","\"item\":{\"type\":\"UserMessage\",\"content\":[{\"type\":\"image\",\"url\":\"boolean add\"}]}")+
                event("user_message","\"message\":\"<codex_internal_context>boolean add\"");
        Session s=log(data,false);
        Query q=query("boolean add");
        assertEquals(1,scan(q,s).hits().size());
        assertEquals("assistant",scan(q,s).hits().get(0).kind);
        q.kind="code";
        assertEquals("code",scan(q,s).hits().get(0).kind);
        q.preview=false;q.kind="assistant";
        assertEquals("",scan(q,s).hits().get(0).excerpt);
    }
    @Test void malformedAndOversizedRecordsAreSkippedAndSecretLikeTextIsNotPreviewed() throws Exception {
        char[] huge=new char[4*1024*1024+100];
        Arrays.fill(huge,'a');
        String data="{broken}\n"+msg(new String(huge))+start("my-turn")+
                msg("request Authorization: Bearer BLOCKED_MARKER");
        HistorySearchLog result=scan(query("request"),log(data,false));
        assertEquals(2,result.skipped);
        assertEquals(1,result.hits().size());
        assertFalse(mapper.writeValueAsString(result.hits()).contains("BLOCKED_MARKER"));
    }
    @Test void nonSearchableLargeRecordsAreDiscardedByTypeWithoutSwallowingTheNextTurn() throws Exception {
        String padding = repeat('b',4*1024*1024+100);
        Session s = log("",false);
        for (String kind : Arrays.asList("compacted","function_call_output","custom_tool_call_output","Extension")) {
            String record;
            if (kind.equals("compacted")) record=row(kind,"\"replacement_history\":\""+padding+"\"");
            else if (kind.equals("Extension")) record=event("item_completed","\"turn_id\":\"a\",\"item\":{\"type\":\"Extension\",\"data\":\""+padding+"\"}");
            else record=row("response_item","\"type\":\""+kind+"\",\"output\":\""+padding+"\"");
            Files.write(s.path,record.getBytes(UTF_8),StandardOpenOption.APPEND);
        }
        Files.write(s.path,(start("after")+msg("查找 extension")).getBytes(UTF_8), StandardOpenOption.APPEND);
        HistorySearchLog result=scan(query("查找"),s);
        assertEquals(0,result.skipped);
        assertEquals(1,result.hits().size());
        assertEquals("after",result.hits().get(0).turn);
    }
    @Test void oversizedInlineImageKeepsTextOnBothSidesAndIgnoresImageBytes() throws Exception {
        String data=start("image")+row("response_item","\"type\":\"message\",\"role\":\"user\",\"content\":["
            +"{\"type\":\"input_text\",\"text\":\"第一段\"},"
            +"{\"type\":\"input_image\",\"image_url\":\"data:image/png;base64,IMAGEPAYLOAD"+repeat('a',4*1024*1024+600)+"\"},"
            +"{\"type\":\"input_text\",\"text\":\"第二段\"}]");
        for (boolean compressed : new boolean[]{false,true}) {
            Session s=log(data,compressed);
            HistorySearchLog result=scan(query("第一段 第二段"),s);
            assertEquals(0,result.skipped);
            assertEquals(1,result.hits().size());
            assertEquals("第一段 第二段",result.hits().get(0).excerpt);
            assertTrue(scan(query("IMAGEPAYLOAD"),s).hits().isEmpty());
        }
    }
    @Test void unknownHeaderAndQuotedTypeNamesInTextFallBackToNormalParsing() throws Exception {
        String text=repeat('x',90000)+" embedded \\\"type\\\":\\\"compacted\\\" quoted "
            +"\\\"image_url\\\":\\\"data:image/png;base64,RETAINED\\\"";
        String data="{\"payload\":{\"text\":\""+text+"\",\"type\":\"agent_message\"},"
            +"\"type\":\"event_msg\",\"timestamp\":\"2026-04-05T10:00:00Z\"}\n";
        assertEquals(1,scan(query("retained"),log(data,false)).hits().size());
    }
    private static String repeat(char c,int n) {
        char[] chars=new char[n];Arrays.fill(chars,c);return new String(chars);
    }
    @Test void searchIsScopedPagedAndNeverMergesIdenticalSessionIdsAcrossProfiles() throws Exception {
        Map<String,Monitor> sources=new LinkedHashMap<>();
        try {
            for(String id:Arrays.asList("one","two")){
                Path home=Files.createDirectories(tmp.resolve(id));
                Path folder=Files.createDirectories(home.resolve("one".equals(id)?"sessions":"archived_sessions"));
                StringBuilder data=new StringBuilder(row("session_meta","\"id\":\""+sid+"\""));
                for(int i=0;i<=PAGE;i++)data.append(start("t"+i)).append(msg("findme"));
                Files.write(folder.resolve(sid+".jsonl"),data.toString().getBytes(UTF_8));
                Monitor m=new Monitor(home.toString(),tmp.resolve("index").toString(),2000);
                sources.put(id,m);m.scan();
            }
            Query q=query("findme");
            Job job=new Job(q,sources);job.run();
            Page first=job.page(0);
            assertTrue(first.done);
            assertEquals(2,first.total);assertEquals(2*(PAGE+1),first.count);
            assertEquals(PAGE,first.hits.size());
            assertEquals(2,job.page(2*PAGE).hits.size());
            Job completed = job;
            assertThrows(ResponseStatusException.class,()->completed.page(first.count+1));
            q.archive="archived";
            job=new Job(q,sources);job.run();
            assertEquals(1,job.page(0).total);
            assertEquals("two",job.page(0).hits.get(0).profile);
            q.scope="does not exist";
            job=new Job(q,sources);job.run();assertEquals(0,job.page(0).count);
        } finally {for(Monitor m:sources.values())m.close();}
    }
    @Test void validationResultCapAndCancellation() throws Exception {
        Query q=query("  ");
        assertThrows(ResponseStatusException.class,()->validate(q));
        q.query="test";q.from=3;q.to=2;
        assertThrows(ResponseStatusException.class,()->validate(q));
        q.from=0;q.to=0;
        Session s=log(start("a")+msg("test1")+msg("test2")+msg("test3"),false);
        HistorySearchLog reader=new HistorySearchLog(q,s,2,()->false);
        reader.scan();assertTrue(reader.overflow);assertEquals(2,reader.hits().size());
        HistorySearchLog cancelled=new HistorySearchLog(q,s,2,()->true);
        cancelled.scan();assertTrue(cancelled.hits().isEmpty());
    }
}
