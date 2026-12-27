package local.insight;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import static org.junit.jupiter.api.Assertions.*;

class InsightStoreTest {
    @TempDir Path temp;
    private final String sid=UUID.randomUUID().toString();
    private final String sid2=UUID.randomUUID().toString();
    private String line(String type,String payload) {
        return "{\"timestamp\":\"2026-12-27T01:00:00.000Z\",\"type\":\""+type+"\",\"payload\":"+payload+"}\n";
    }
    private String usage(String id) {
        return line("token_usage_record","{\"response_id\":\""+id+"\",\"usage\":{\"input_tokens\":12345,\"cached_input_tokens\":700,\"output_tokens\":67,\"reasoning_output_tokens\":12},\"thread_token_usage\":{\"total_tokens\":8000000}}");
    }
    private String sample(int n) {
        return line("event_msg","{\"type\":\"token_count\",\"info\":{\"model_context_window\":200000,\"last_token_usage\":{\"total_tokens\":"+n+"}}}");
    }
    private void append(Path file,String s)throws IOException {
        Files.write(file,s.getBytes(StandardCharsets.UTF_8),StandardOpenOption.CREATE,StandardOpenOption.APPEND);
    }
    private Map<?,?> first(InsightStore db) throws Exception {
        return (Map<?,?>)((List<?>)db.snapshot(Collections.emptyMap()).get("sessions")).get(0);
    }
    private long num(Map<?,?> entry,String key){return ((Number)entry.get(key)).longValue();}

    @Test void partialAppendRestartAndReplacement()throws Exception{
        Path p=temp.resolve(sid+".jsonl");
        append(p,usage("r1")+usage("r1")+sample(100000)+usage("r2").trim());
        try(InsightStore db=new InsightStore(temp,temp)){
            assertTrue(db.ingest(sid,p,Files.size(p),1));
            assertEquals(12412,num(first(db),"total"));
            assertEquals(1,num(first(db),"calls"));
            assertEquals(100000,num(first(db),"used"));
            assertFalse(db.ingest(sid,p,Files.size(p),1));
        }
        try(InsightStore db=new InsightStore(temp,temp)){
            assertFalse(db.ingest(sid,p,Files.size(p),1));
            append(p,"\n"+sample(158000));
            db.ingest(sid,p,Files.size(p),2);
            Map<?,?> row=first(db);
            assertEquals(24824,num(row,"total"));
            assertEquals(1400,num(row,"cached"));
            assertEquals(24,num(row,"reasoning"));
            assertEquals(158000,num(row,"used"));
            assertEquals(2,((List<?>)db.history(sid).get("samples")).size());
            append(p,line("compacted","{}"));
            db.ingest(sid,p,Files.size(p),3);
            assertEquals(-1,num(first(db),"used"));
            append(p,sample(4800)+line("event_msg","{\"type\":\"item_completed\",\"item\":{\"type\":\"contextCompaction\",\"id\":\"c1\"},\"started_at_ms\":21,\"completed_at_ms\":75}"));
            db.ingest(sid,p,Files.size(p),4);
            assertEquals(4800,num(first(db),"used"));
            assertEquals(1,num(first(db),"compactions"));
            Files.write(p,usage("r3").getBytes(StandardCharsets.UTF_8));
            db.ingest(sid,p,Files.size(p),5);
            assertEquals(12412,num(first(db),"total"));
            assertEquals(0,num(first(db),"compactions"));
        }
    }
    @Test void globalDedupeAndDifferentHomes() throws Exception{
        Path p=temp.resolve("source.jsonl");append(p,usage("r1"));
        try(InsightStore db=new InsightStore(temp,temp)){
            db.ingest(sid,p,Files.size(p),1);
            db.ingest(sid2,p,Files.size(p),1);
            assertEquals(0,((List<?>)db.history(sid2).get("responses")).size());
            assertEquals(1,((List<?>)db.history(sid).get("responses")).size());
        }
        try(InsightStore db=new InsightStore(temp,temp.resolve("other"))){
            assertTrue(db.indexed().isEmpty());
        }
    }
    @Test void capacityChangeDoesNotReuseIncompatibleSample() throws Exception{
        Path p=temp.resolve("source.jsonl");
        append(p,sample(190000)+line("event_msg","{\"type\":\"task_started\",\"model_context_window\":100000}"));
        try(InsightStore db=new InsightStore(temp,temp)){
            db.ingest(sid,p,Files.size(p),1);
            assertEquals(100000,num(first(db),"window"));
            assertEquals(-1,num(first(db),"used"));
            append(p,sample(15000));
            db.ingest(sid,p,Files.size(p),2);
            assertEquals(15000,num(first(db),"used"));
        }
    }
}
