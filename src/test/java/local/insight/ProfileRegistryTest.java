package local.insight;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.web.server.ResponseStatusException;
import java.nio.file.*;
import java.util.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

class ProfileRegistryTest {
    @TempDir Path root;
    private Path primary(){return root.resolve("primary");}
    private Path data(){return root.resolve("index");}
    private ProfileRegistry open(Monitor main){
        return new ProfileRegistry(main,primary().toString(),data().toString(),root.resolve("managed").toString(),5000);
    }
    private Monitor create()throws Exception{
        Files.createDirectories(primary().resolve("sessions"));
        return new Monitor(primary().toString(),data().toString(),5000);
    }
    private void seed(Path path,String id,int n)throws Exception{
        Files.createDirectories(path.resolve("sessions"));
        String line="{\"timestamp\":\"2026-01-01T00:10:01Z\",\"type\":\"token_usage_record\",\"payload\":{\"response_id\":\"same\",\"usage\":{\"input_tokens\":"+n+",\"output_tokens\":10}}}\n";
        Files.write(path.resolve("sessions").resolve(id+".jsonl"),line.getBytes(UTF_8));
    }
    @Test void resumeIndependentProfilesEvenWithSameThreadAndResponseId()throws Exception{
        Path other=root.resolve("工作 空间");String id=UUID.randomUUID().toString();
        seed(primary(),id,80);seed(other,id,130);
        Monitor main=create();ProfileRegistry r=open(main);
        try {
            main.scan();
            String a=r.add("B",other.toString(),false);r.monitor(a).scan();
            assertEquals(90L,r.list().get(0).get("total"));
            assertEquals(140L,r.list().get(1).get("total"));
            assertSame(main,r.monitor(""));
            assertNotSame(main,r.monitor(a));
            r.rename(a,"新别名");
            r.close();
            ProfileRegistry next=open(main);
            try{
                assertEquals("新别名",next.list().get(1).get("name"));
                assertEquals(a,next.list().get(1).get("id"));
                next.monitor(a).scan();
                assertEquals(140L,next.list().get(1).get("total"));
                next.remove(a);
                assertThrows(ResponseStatusException.class,()->next.monitor(a));
                assertTrue(Files.exists(other.resolve("sessions").resolve(id+".jsonl")));
            }finally{next.close();}
        }finally{r.close();main.close();}
    }
    @Test void createsOnlyUnderManagedHomeAndDisconnectKeepsFiles()throws Exception{
        Monitor m=create();ProfileRegistry r=open(m);
        try{
            String id=r.add("solo",primary().toString(),true);
            Path home=r.home(id);
            assertTrue(home.startsWith(root.resolve("managed").toRealPath()));
            assertTrue(Files.isDirectory(home.resolve("sessions")));
            assertFalse(Files.exists(home.resolve("auth.json")));
            assertThrows(ProfileRegistry.Problem.class,()->r.add("duplicate",home.toString(),false));
            assertThrows(ProfileRegistry.Problem.class,()->r.add("solo",null,true));
            assertThrows(ProfileRegistry.Problem.class,()->r.add("unsafe","..",false));
            assertThrows(ProfileRegistry.Problem.class,()->r.add("empty",root.toString(),false));
            assertThrows(ProfileRegistry.Problem.class,()->r.remove((String)r.list().get(0).get("id")));
            r.remove(id);assertTrue(Files.isDirectory(home));
        }finally{r.close();m.close();}
    }
    @Test void cliChildInheritsNoAccountOverrides(){
        Map<String,String> env=new HashMap<>();
        for(String key:Arrays.asList("OPENAI_API_KEY","CODEX_HOME","CodeX_SQLITE_HOME","CODEX_API_KEY","INSIGHT_CODEX","CHATGPT_ACCESS_TOKEN","OPENAI_BASE_URL"))env.put(key,"not-a-real-credential");
        env.put("PATH","bin");
        CodexCli.isolate(env,root);
        assertEquals(root.toString(),env.get("CODEX_HOME"));assertEquals("bin",env.get("PATH"));
        assertEquals(2,env.size());
    }
    @Test void commandDoesNotAcceptShellInput(){
        CodexCli cli=new CodexCli(root.resolve("missing").toString());
        assertFalse(cli.installed());
        assertThrows(ProfileRegistry.Problem.class,()->cli.run("open; other",root,null,null));
        assertThrows(ProfileRegistry.Problem.class,()->cli.run("login",root,null,null));
    }
}
