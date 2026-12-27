package local.insight;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class TurnIndexTest {
    @TempDir Path tmp;
    private final String sid=UUID.randomUUID().toString();
    private Path file(){return tmp.resolve(sid+".jsonl");}
    private String record(String type,String payload){
        return "{\"timestamp\":\"2026-03-12T10:00:00.103Z\",\"type\":\""+type+"\",\"payload\":"+payload+"}\n";
    }
    private String evt(String type,String fields){
        return record("event_msg","{\"type\":\""+type+"\""+(fields.isEmpty()?"":","+fields)+"}");
    }
    private String item(String kind,String id,String fields){
        return evt("item_completed","\"turn_id\":\"a\",\"item\":{\"type\":\""+kind+"\",\"id\":\""+id+"\","+fields+"}");
    }
    private String response(String id,long n){
        return record("token_usage_record","{\"response_id\":\""+id+"\",\"turn_id\":\"a\",\"usage\":{\"input_tokens\":"+n+",\"output_tokens\":4,\"cached_input_tokens\":25}}");
    }
    private void append(InsightStore store,String data,long stamp)throws Exception{
        Files.write(file(),data.getBytes(UTF_8),StandardOpenOption.CREATE,StandardOpenOption.APPEND);
        assertTrue(store.ingest(sid,file(),Files.size(file()),stamp));
    }
    @SuppressWarnings("unchecked")
    private List<TurnIndex.View> all(InsightStore db)throws Exception{
        return (List<TurnIndex.View>)db.turns(0,Long.MAX_VALUE).get("turns");
    }
    private long field(InsightStore db,String name)throws Exception{
        return ((Number)db.snapshot(Collections.emptyMap()).get(name)).longValue();
    }
    @Test void resumeAfterRestartAndStructuredItemsReplaceLegacyCounters()throws Exception{
        long seq;
        try(InsightStore db=new InsightStore(tmp,tmp)){
            append(db,evt("task_started","\"turn_id\":\"a\"")+
                    evt("user_message","\"message\":\"legacy discarded\"")+
                    evt("exec_command_end","\"command\":\"npm test\",\"exit_code\":1")+
                    response("r",71),1);
            seq=field(db,"turnSeq");
            TurnIndex.View r=all(db).get(0);
            assertEquals(1,r.messages);assertEquals(1,r.commands);assertEquals(1,r.actionFailures);
        }
        try(InsightStore db=new InsightStore(tmp,tmp)){
            String msg=item("UserMessage","m","\"content\":[{\"type\":\"text\",\"text\":\"continue\"}]");
            String change=item("FileChange","c","\"status\":\"completed\",\"changes\":[{\"path\":\"/private/abc.java\",\"diff\":\"PRIVATE_DIFF\"}]");
            append(db,msg+msg+change+change+item("CommandExecution","cmd","\"command\":\"npm test\",\"exit_code\":0")+
                response("r",71)+response("s",33)+evt("task_complete","\"turn_id\":\"a\",\"error\":{\"codex_error_info\":\"usage_limit_exceeded\"}"),2);
            assertEquals(1,all(db).size());
            TurnIndex.View t=all(db).get(0);
            assertEquals(2,t.calls);assertEquals(71,t.firstInput);assertEquals(33,t.secondInput);
            assertEquals(104,t.input);assertEquals(50,t.cached);assertEquals(8,t.output);
            assertEquals("failed",t.status);assertEquals("limit",t.category);
            assertTrue(t.resume);assertEquals(1,t.messages);assertEquals(1,t.changes);assertEquals(1,t.files);
            assertEquals(1,t.commands);assertEquals(0,t.actionFailures);assertEquals(2,t.activity.size());
            long hi=field(db,"turnSeq");
            assertTrue(hi>seq);
            assertEquals(1,((List<?>)db.turns(seq,hi).get("turns")).size());
            assertTrue(((List<?>)db.turns(hi,hi).get("turns")).isEmpty());
            assertEquals(Collections.singleton("abc.java"),new RolloutReader().changedFiles(file(),sid,"a"));
            assertTrue(new RolloutReader().changedFiles(file(),sid,"other").isEmpty());
            String data=new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(t);
            for(String word:new String[]{"PRIVATE_DIFF","abc.java","legacy discarded","continue","npm test"})
                assertFalse(data.contains(word));
        }
    }
    @Test void replaceWithLongerLogEvictsHistoryAndClearsCounters()throws Exception{
        try(InsightStore db=new InsightStore(tmp,tmp)){
            append(db,response("old",44),1);
            Files.write(file(),(evt("task_started","\"turn_id\":\"b\"")+evt("turn_aborted","\"turn_id\":\"b\"")).getBytes(UTF_8));
            assertTrue(db.ingest(sid,file(),Files.size(file()),2));
            assertEquals(1,all(db).size());assertEquals("b",all(db).get(0).key);
            assertEquals("interrupted",all(db).get(0).status);assertEquals(1,field(db,"turnEpoch"));
            assertTrue(((List<?>)db.history(sid).get("responses")).isEmpty());
            db.remove(sid);assertTrue(all(db).isEmpty());assertEquals(2,field(db,"turnEpoch"));
        }
    }
    @Test void legacyAndPartialTurnsRemainSeparate()throws Exception{
        try(InsightStore db=new InsightStore(tmp,tmp)){
            append(db,evt("user_message","\"message\":\"why\"")+evt("user_message","\"message\":\"explain\"")+
                evt("task_complete","")+evt("token_count","\"info\":{\"last_token_usage\":{\"total_tokens\":8}}")+
                evt("task_started","")+response("r",120)+evt("task_complete","\"turn_id\":\"a\""),1);
            List<TurnIndex.View> turns=all(db);
            assertEquals(3,turns.size());assertTrue(turns.stream().allMatch(t->t.inferred));
            assertEquals(2,turns.stream().mapToInt(t->t.messages).sum());
            assertEquals("completed",turns.get(2).status);assertEquals(1,turns.get(2).calls);
        }
    }
    @Test void scopeByTurnContextAndMarkUnknownCache()throws Exception{
        try(InsightStore db=new InsightStore(tmp,tmp)){
            append(db,record("turn_context","{\"turn_id\":\"known\"}")+evt("user_message","\"message\":\"hello\"")+
                  record("token_usage_record","{\"response_id\":\"f\",\"usage\":{\"input_tokens\":23,\"output_tokens\":5}}"),1);
            TurnIndex.View v=all(db).get(0);
            assertEquals("known",v.key);assertEquals(1,v.cacheUnknown);assertEquals(-1,v.firstCached);
            assertEquals(1,v.messages);assertEquals(23,v.input);
        }
    }
    @Test void paginationBoundsAndIncrementalCatchup()throws Exception{
        StringBuilder body=new StringBuilder();
        for(int i=0;i<605;i++)body.append(evt("task_started","\"turn_id\":\"t"+i+"\""));
        try(InsightStore db=new InsightStore(tmp,tmp)){
            append(db,body.toString(),1);long hi=field(db,"turnSeq");
            Map<String,Object> page=db.turns(0,hi);
            assertEquals(500,((List<?>)page.get("turns")).size());
            append(db,evt("turn_aborted","\"turn_id\":\"t0\""),2);
            assertEquals(105,((List<?>)db.turns(((Number)page.get("next")).longValue(),hi).get("turns")).size());
            assertEquals(1,((List<?>)db.turns(hi,field(db,"turnSeq")).get("turns")).size());
        }
    }
}
