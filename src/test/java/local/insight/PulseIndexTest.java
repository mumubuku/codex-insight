package local.insight;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.stream.Stream;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class PulseIndexTest {
    @TempDir Path dir;
    private final String sid=UUID.randomUUID().toString();
    private final long now=Instant.parse("2026-05-03T11:04:37.500Z").toEpochMilli();
    private static final long MIN=60_000;
    private Path file(){return dir.resolve(sid+".jsonl");}
    private String record(long dt,String type,String fields){
        return "{\"type\":\""+type+"\",\"timestamp\":\""+Instant.ofEpochMilli(now+dt)+
                "\",\"payload\":{"+fields+"}}\n";
    }
    private String event(long dt,String type,String turn,String fields){
        return record(dt,"event_msg","\"type\":\""+type+"\",\"turn_id\":\""+turn+"\""+
                (fields.isEmpty()?"":","+fields));
    }
    private String usage(long dt,String id,int n,int cache){
        return record(dt,"token_usage_record","\"turn_id\":\"a\",\"response_id\":\""+id+
                "\",\"usage\":{\"input_tokens\":"+n+",\"output_tokens\":7"+
                (cache<0?"":",\"cached_input_tokens\":"+cache)+"}");
    }
    private String item(long dt,String id,String type,String fields){
        return event(dt,"item_completed","a","\"item\":{\"type\":\""+type+"\",\"id\":\""+id+"\""+
                (fields.isEmpty()?"":","+fields)+"}");
    }
    private String cmd(long dt,String id,String cmd,int exit){
        return item(dt,id,"CommandExecution","\"command\":"+cmd+",\"exit_code\":"+exit);
    }
    private void append(InsightStore store,String data)throws Exception{
        Files.write(file(),data.getBytes(UTF_8),StandardOpenOption.CREATE,StandardOpenOption.APPEND);
        assertTrue(store.ingest(sid,file(),Files.size(file()),Files.size(file())));
    }
    private Map<String,Object> one(InsightStore store)throws Exception{
        List<Map<String,Object>> rows=store.pulse(15,now);
        assertEquals(1,rows.size());
        assertEquals(sid,rows.get(0).get("sid"));
        return rows.get(0);
    }
    private long number(Map<String,Object> row,String field){return ((Number)row.get(field)).longValue();}
    private TurnIndex.View latest(InsightStore store)throws Exception{
        return (TurnIndex.View)one(store).get("latest");
    }

    @Test void halfOpenWindowDriftsAndUsesOnlyCompleteBaselineBuckets()throws Exception{
        try(InsightStore db=new InsightStore(dir,dir)){
            append(db,usage(-7*24*60*MIN-15*MIN,"too-old",88,2)+usage(-61*MIN,"m",34,55)+
                    usage(-47*MIN,"a",101,11)+usage(-44*MIN,"b",70,20)+usage(-42*MIN,"c",17,4)+
                    usage(-15*MIN,"d",109,9)+usage(-15*MIN+1,"e",20,1)+usage(-10*MIN,"e",20,1)+
                    item(-2,"pack","ContextCompaction","")+item(-1,"pack","ContextCompaction","")+
                    usage(0,"f",17,9)+usage(1,"new",1000,-1));
            Map<String,Object> row=one(db);
            assertEquals(2,number(row,"calls"));assertEquals(37,number(row,"input"));
            assertEquals(10,number(row,"cached"));assertEquals(14,number(row,"output"));
            assertEquals(51,number(row,"total"));assertEquals(27,number(row,"fresh"));
            assertEquals(1,number(row,"compactions"));assertEquals(3,number(row,"baselineCount"));
            assertEquals(90.0,row.get("baselineFresh"));
            row=db.pulse(5,now).get(0);
            assertEquals(1,number(row,"calls"));assertEquals(8,number(row,"fresh"));
            row=db.pulse(15,now+1).get(0);
            assertEquals(2,number(row,"calls"));assertEquals(1,number(row,"cacheUnknown"));
            assertNull(row.get("fresh"));
            row=db.pulse(15,now+16*MIN).get(0);
            assertEquals(0,number(row,"calls"));assertEquals(0,number(row,"compactions"));
            assertNull(row.get("fresh"));
        }
    }

    @Test void commandSignalsSurviveRestartAndMixedFormatsWithoutPersistingSecrets()throws Exception{
        String command="[\"pwsh\",\"-Command\",\"Get-Content PRIVATE_FILE\"]";
        try(InsightStore db=new InsightStore(dir,dir)){
            append(db,event(-10,"task_started","a","")+
                    event(-9,"exec_command_end","a","\"call_id\":\"z\",\"command\":"+command+",\"exit_code\":1")+
                    event(-8,"exec_command_end","a","\"call_id\":\"y\",\"command\":"+command+",\"exit_code\":1"));
            assertEquals(2,number(one(db),"repeatRead"));
        }
        try(InsightStore db=new InsightStore(dir,dir)){
            String c=cmd(-7,"c",command,1);
            append(db,c+c+cmd(-6,"d",command,1)+cmd(-5,"e",command,1));
            Map<String,Object> row=one(db);
            for(String key:Arrays.asList("repeatRead","commands","actions","repeatCommand","repeatFailure","failures","failureStreak"))
                assertEquals(3,number(row,key),key);
            append(db,cmd(-4,"f",command,0)+item(-3,"g","file_change","\"status\":\"failed\"")+
                    item(-2,"h","file_change","\"status\":\"completed\"")+
                    item(-1,"i","McpToolCall","\"status\":\"completed\""));
            row=one(db);
            assertEquals(4,number(row,"repeatRead"));assertEquals(4,number(row,"failures"));
            assertEquals(0,number(row,"failureStreak"));assertEquals(1,number(row,"tools"));
            assertEquals(7,number(row,"actions"));assertEquals(1,number(row,"changes"));
            String raw=new ObjectMapper().writeValueAsString(row);
            assertFalse(raw.contains("PRIVATE_FILE"));assertFalse(raw.contains("signature"));
            assertEquals(4,latest(db).commands);
        }
        try(Stream<Path> files=Files.walk(dir)){
            for(Path path:(Iterable<Path>)files.filter(Files::isRegularFile)::iterator){
                if(!path.equals(file()))assertFalse(new String(Files.readAllBytes(path),UTF_8).contains("PRIVATE_FILE"));
            }
        }
    }

    @Test void readOnlyAndUnknownCommandsDoNotBecomeRepeatedFailures()throws Exception{
        try(InsightStore db=new InsightStore(dir,dir)){
            String direct="\"command\":\"sed -n 1,30p file\",\"parsed_cmd\":[{\"type\":\"read\"}],\"exit_code\":0";
            append(db,item(-8,"p","command_execution",direct)+item(-7,"q","command_execution",direct)+
                    item(-6,"r","command_execution",direct+",\"cwd\":\"/other\"")+
                    item(-5,"s","command_execution","\"exit_code\":1")+
                    item(-4,"t","command_execution","\"exit_code\":1")+
                    cmd(-3,"u","[\"cat\",\"a b\"]",1)+cmd(-2,"v","[\"cat\",\"a\",\"b\"]",1));
            Map<String,Object> row=one(db);
            assertEquals(2,number(row,"repeatRead"));assertEquals(2,number(row,"repeatCommand"));
            assertEquals(4,number(row,"failures"));assertEquals(1,number(row,"repeatFailure"));
            assertEquals(1,number(row,"failureStreak"));assertEquals(0,number(row,"failedTurns"));
            assertNull(row.get("baselineFresh"));
        }
    }

    @Test void errorsAreCountedByTurnEndAndLaterWorkSupersedesOldFailures()throws Exception{
        String error="\"error\":{\"message\":\"quota PRIVATE_ERROR reached\"}";
        try(InsightStore db=new InsightStore(dir,dir)){
            append(db,event(-16*MIN,"task_started","a","")+event(-500,"task_complete","a",error)+
                    event(-300,"task_started","b","")+event(-200,"task_complete","b",error)+
                    event(-200,"task_complete","b",error));
            Map<String,Object> row=one(db);
            assertEquals(2,number(row,"failedTurns"));assertEquals(2,number(row,"sameError"));
            assertEquals("b",latest(db).key);
            append(db,event(-100,"turn_started","c","")+event(-90,"turn_complete","c","")+
                    event(-80,"task_complete","a",error));
            row=one(db);
            assertEquals("completed",latest(db).status);assertEquals("c",latest(db).key);
            assertEquals("b",((Map<?,?>)row.get("previous")).get("key"));
            assertEquals(2,number(row,"sameError"));
            assertFalse(new ObjectMapper().writeValueAsString(row).contains("PRIVATE_ERROR"));
            Files.write(file(),event(0,"task_started","fresh","").getBytes(UTF_8));
            db.ingest(sid,file(),Files.size(file()),10000);
            assertEquals("fresh",latest(db).key);assertNull(one(db).get("previous"));
            assertEquals(0,number(one(db),"failedTurns"));
            db.remove(sid);assertTrue(db.pulse(15,now).isEmpty());
        }
    }

    @Test void onlyExplicitRequestsIndicatePossibleWait()throws Exception{
        try(InsightStore db=new InsightStore(dir,dir)){
            append(db,event(-100*MIN,"task_started","a",""));
            assertNull(latest(db).waiting);
            append(db,event(-21,"exec_approval_request","a",""));
            assertEquals("approval",latest(db).waiting);assertEquals(now-21,latest(db).waitingAt);
            append(db,cmd(-19,"q","\"echo ok\"",0));
            assertNull(latest(db).waiting);
            append(db,event(-5,"request_user_input","a",""));
            assertEquals("input",latest(db).waiting);
            append(db,event(-2,"turn_aborted","a",""));
            assertNull(latest(db).waiting);assertEquals("interrupted",latest(db).status);
        }
    }
}
