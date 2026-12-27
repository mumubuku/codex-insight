package local.insight;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

import javax.servlet.http.HttpServletRequest;
import java.lang.reflect.Proxy;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static local.insight.TraySettings.JSON;

class TrayTest {
    private static final long NOW=1780000000000L;
    @TempDir Path root;
    private final TurnIndex.View row=new TurnIndex.View();
    private final Map<String,Object> pulse=new HashMap<>(),session=new HashMap<>(),env=new HashMap<>(),
            status=new HashMap<>(),snapshot=new HashMap<>();

    TrayTest() {
        row.sid="id";row.key="work";row.status="running";row.ts=NOW;row.last=NOW;
        pulse.put("sid","id");
        session.put("id","id");
        session.put("title","Never show this title");
        status.put("ready",true);
        status.put("healthy",true);
        status.put("instance","worker");
        env.put("id","env");
        env.put("status",status);
        env.put("sessions",Collections.singletonList(session));
        env.put("pulse",Collections.singletonList(pulse));
        env.put("turns",Collections.singletonList(row));
        snapshot.put("now",NOW);
        snapshot.put("profiles",Collections.singletonList(env));
    }

    @Test void matchesDeskTaskKeysForUnicodeMissingAndRegularTurns() {
        // Values generated independently with frontend/src/desk.js.
        assertEquals("10dpeno-fuvytc",TraySignals.taskKey("env","id",row));
        assertEquals("d4ueq3-mm34kf",TraySignals.taskKey("env","id",null));
        row.key="中文😀";
        assertEquals("13e83po-u8dgqe",TraySignals.taskKey("env","id",row));
    }

    @Test void onlyConfirmedSignalsAlertAndMissingCacheDisablesFreshRules() {
        TraySettings.Options cfg=new TraySettings.Options();
        pulse.put("calls",2);
        pulse.put("fresh",500000);
        pulse.put("baselineCount",3);
        pulse.put("baselineFresh",125000.5);
        assertEquals(Collections.singleton("fresh"),TraySignals.signals(row,false,pulse,cfg,NOW));
        pulse.put("baselineFresh",125000);
        assertTrue(TraySignals.signals(row,false,pulse,cfg,NOW).contains("baseline"));
        pulse.put("cacheUnknown",1);
        assertTrue(TraySignals.signals(row,false,pulse,cfg,NOW).isEmpty());
        pulse.put("total",10000000);
        pulse.put("output",50000);
        assertEquals(new HashSet<>(Arrays.asList("output","total")),TraySignals.signals(row,false,pulse,cfg,NOW));
        pulse.clear();
        pulse.put("changes",0);
        pulse.put("repeatCommand",7);
        assertTrue(TraySignals.signals(row,false,pulse,cfg,NOW).isEmpty());
        pulse.put("failures",3);
        pulse.put("failureStreak",3);
        row.actionFailures=3;
        assertEquals(new HashSet<>(Arrays.asList("streak","loop")),TraySignals.signals(row,false,pulse,cfg,NOW));
        row.waiting="input";
        assertEquals(Collections.singleton("input"),TraySignals.signals(row,false,pulse,cfg,NOW+3600000));
        row.waiting=null;
        pulse.put("changes",1);
        assertEquals(new HashSet<>(Arrays.asList("streak","quiet")),TraySignals.signals(row,false,pulse,cfg,NOW+3600000));
        row.status="failed";row.lastChangeAt=NOW;
        pulse.clear();pulse.put("sameError",3);
        assertEquals(new HashSet<>(Arrays.asList("failed","check","same")),TraySignals.signals(row,true,pulse,cfg,NOW));
    }

    @Test void suppressesOldMarksButNotEscalationAndHandlesExpiry() throws Exception {
        TraySettings cfg=new TraySettings();
        TraySignals alerts=new TraySignals();
        alerts.evaluate(snapshot,cfg);
        row.waiting="input";
        assertEquals(1,alerts.evaluate(snapshot,cfg).added);
        cfg.update(JSON.readTree("{\"marks\":{\"10dpeno-fuvytc\":{\"reason\":\"input\",\"until\":"+(NOW+4000)+"}}}"));
        assertEquals(0,alerts.evaluate(snapshot,cfg).pending);
        snapshot.put("now",NOW+4000);
        assertEquals(1,alerts.evaluate(snapshot,cfg).added);
        cfg.update(JSON.readTree("{\"marks\":{\"10dpeno-fuvytc\":{\"reason\":\"input\",\"done\":true}}}"));
        assertEquals(0,alerts.evaluate(snapshot,cfg).pending);
        row.waiting=null;row.status="failed";
        assertEquals(1,alerts.evaluate(snapshot,cfg).added);
        assertEquals(0,alerts.evaluate(snapshot,cfg).added);
        status.put("healthy",false);
        assertEquals(0,alerts.evaluate(snapshot,cfg).pending);
        status.put("healthy",true);
        assertEquals(0,alerts.evaluate(snapshot,cfg).added);
        row.status="interrupted";
        status.put("instance","reconnected");
        assertEquals(0,alerts.evaluate(snapshot,cfg).added);
    }

    @Test void archivedAgentsAndOldTasksStayOutOfTheDefaultScope() {
        TraySettings cfg=new TraySettings();
        TraySignals alerts=new TraySignals();
        row.status="interrupted";
        session.put("kind","review");
        assertEquals(0,alerts.evaluate(snapshot,cfg).pending);
        session.put("kind","agent");
        assertEquals(0,alerts.evaluate(snapshot,cfg).pending);
        cfg.options.includeAgents=true;
        assertEquals(1,alerts.evaluate(snapshot,cfg).pending);
        session.put("archived",true);
        assertEquals(0,alerts.evaluate(snapshot,cfg).pending);
        cfg.options.archived=true;
        snapshot.put("now",NOW+8*86400000L);
        assertEquals(0,alerts.evaluate(snapshot,cfg).pending);
        cfg.options.days=0;
        assertEquals(1,alerts.evaluate(snapshot,cfg).pending);
    }

    private static class TestNotifier implements TrayService.Notifier {
        final List<Integer> messages=new ArrayList<>();
        boolean closed;
        int port;
        @Override public void install(int port,Runnable toggle,Runnable test,Runnable exit) { this.port=port; }
        @Override public void update(boolean enabled,boolean paused,int pending) {}
        @Override public void show(int added) { messages.add(added); }
        @Override public void close() { closed=true; }
    }
    private TrayService service(TestNotifier sink) {
        return new TrayService(true,root.resolve("tray.json"),minutes->snapshot,()->"worker",()->{},sink);
    }

    @Test void enablePauseRestartAndTestDoNotReplayExistingNotices() throws Exception {
        TestNotifier sink=new TestNotifier();
        TrayService service=service(sink);
        try {
            row.status="failed";
            service.install(12345);
            assertEquals(12345,sink.port);
            assertEquals(false,service.status().get("enabled"));
            service.update(JSON.readTree("{\"enabled\":true,\"options\":{\"minutes\":30,\"notify\":true}}"));
            assertEquals(1,service.status().get("pending"));
            assertTrue(sink.messages.isEmpty());
            row.key="next";
            service.sample();service.sample();
            assertEquals(Collections.singletonList(1),sink.messages);
            service.update(JSON.readTree("{\"paused\":true}"));
            row.key="pending";
            service.sample();
            service.update(JSON.readTree("{\"paused\":false}"));
            service.sample();
            assertEquals(1,sink.messages.size());
            service.update(JSON.readTree("{\"test\":true}"));
            assertEquals(Arrays.asList(1,0),sink.messages);
            assertEquals(1L,service.status().get("notified"));
        } finally { service.close(); }
        assertTrue(sink.closed);
        TrayService second=service(sink);
        try {
            second.install(22222);
            second.sample();
            assertEquals(2,sink.messages.size());
            assertEquals(true,second.status().get("enabled"));
            assertEquals(30,((TraySettings.Options)second.status().get("options")).minutes);
        } finally { second.close(); }
    }

    @Test void realDeskWithoutBrowserDeliversOnlyNewSignals() throws Exception {
        Path home=Files.createDirectory(root.resolve("cli"));
        Path data=root.resolve("index");
        String id=UUID.randomUUID().toString();
        Path log=Files.createDirectories(home.resolve("sessions")).resolve("rollout-"+id+".jsonl");
        String event="{\"timestamp\":\""+java.time.Instant.now()+"\",\"type\":\"event_msg\",\"payload\":"
                +"{\"turn_id\":\"work\",\"thread_id\":\""+id+"\",\"type\":\"%s\"}}\n";
        Files.write(log,String.format(event,"task_started").getBytes(UTF_8));
        Monitor monitor=new Monitor(home.toString(),data.toString(),2000);
        ProfileRegistry profiles=new ProfileRegistry(monitor,home.toString(),data.toString(),root.resolve("homes").toString(),2000);
        Api api=new Api(profiles,new CodexCli(root.resolve("absent").toString()));
        TestNotifier sink=new TestNotifier();
        TrayService service=new TrayService(true,data.resolve("tray.json"),api::desk,()->"worker",()->{},sink);
        try {
            monitor.scan();
            service.install(12345);
            service.update(JSON.readTree("{\"enabled\":true}"));
            assertEquals(0,service.status().get("pending"));
            Files.write(log,String.format(event,"request_user_input").getBytes(UTF_8),StandardOpenOption.APPEND);
            monitor.scan();
            service.sample();
            service.sample();
            assertEquals(1L,service.status().get("notified"));
            assertEquals(Collections.singletonList(1),sink.messages);
            assertEquals(1,service.status().get("pending"));
            Files.write(log,String.format(event,"task_complete").getBytes(UTF_8),StandardOpenOption.APPEND);
            monitor.scan();
            service.sample();
            assertEquals(0,service.status().get("pending"));
        } finally {
            service.close();
            profiles.close();
            monitor.close();
        }
    }

    @Test void validatesPreferencesAndOnlyPersistsWhitelistedFields() throws Exception {
        TrayService service=service(new TestNotifier());
        try {
            service.update(JSON.readTree("{\"enabled\":true,\"secret\":\"PRIVATE\",\"options\":{\"filename\":\"PRIVATE\",\"fresh\":0},"
                    +"\"marks\":{\"k-y\":{\"done\":true,\"reason\":\"failed\",\"text\":\"PRIVATE\"}}}"));
            Path file=root.resolve("tray.json");
            byte[] before=Files.readAllBytes(file);
            assertFalse(new String(before,UTF_8).contains("PRIVATE"));
            assertEquals(0,TraySettings.load(file).options.fresh);
            for (String value:new String[]{"{\"options\":{\"minutes\":11}}","{\"options\":{\"total\":-1}}",
                    "{\"marks\":{\"invalid\":{}}}","{\"marks\":{\"a-b\":{\"reason\":\"PRIVATE\"}}}",
                    "{\"enabled\":123}","{\"options\":{\"multiple\":1.5}}"}) {
                assertThrows(ResponseStatusException.class,()->service.update(JSON.readTree(value)));
            }
            assertArrayEquals(before,Files.readAllBytes(file));
        } finally { service.close(); }
    }

    @Test void noSystemTrayAndCorruptSettingsRemainRecoverable() throws Exception {
        Files.write(root.resolve("tray.json"),"broken".getBytes(UTF_8));
        TrayService service=service(new TestNotifier(){
            @Override public void install(int port,Runnable toggle,Runnable test,Runnable exit) {
                throw new UnsupportedOperationException();
            }
        });
        try {
            service.install(12345);
            assertEquals(false,service.status().get("available"));
            assertEquals(false,service.status().get("enabled"));
            assertNotEquals("",service.status().get("error"));
            assertThrows(ResponseStatusException.class,()->service.update(JSON.readTree("{\"test\":true}")));
            service.update(JSON.readTree("{\"enabled\":true}"));
            assertTrue(TraySettings.load(root.resolve("tray.json")).enabled);
        } finally { service.close(); }
    }

    private HttpServletRequest caller(Map<String,String> headers) {
        return (HttpServletRequest)Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},(proxy,method,args)->{
                    switch (method.getName()) {
                        case "getHeader":return headers.get(args[0]);
                        case "getRemoteAddr":case "getServerName":return "127.0.0.1";
                        case "getRequestURI":return "/api/tray/exit";
                        default:throw new UnsupportedOperationException();
                    }
                });
    }

    @Test void onlyLocalNativeClientWithCurrentInstanceAndTokenCanStop() throws Exception {
        CountDownLatch exited=new CountDownLatch(1);
        AtomicInteger times=new AtomicInteger();
        TrayService service=new TrayService(false,root.resolve("settings"),minutes->snapshot,
                ()->"worker",()->{times.incrementAndGet();exited.countDown();},new TestNotifier());
        try {
            Map<String,String> headers=new HashMap<>();
            JsonNode body=JSON.readTree("{\"instance\":\"worker\"}");
            assertThrows(ResponseStatusException.class,()->service.stop(body,caller(headers)));
            headers.put("X-Insight-Token",InsightApplication.CLIENT_TOKEN);
            for (String name:new String[]{"Origin","Sec-Fetch-Site"}) {
                headers.put(name,"");
                assertEquals(HttpStatus.FORBIDDEN,
                        assertThrows(ResponseStatusException.class,()->service.stop(body,caller(headers))).getStatus());
                headers.remove(name);
            }
            assertEquals(HttpStatus.CONFLICT,assertThrows(ResponseStatusException.class,
                    ()->service.stop(JSON.readTree("{\"instance\":\"previous\"}"),caller(headers))).getStatus());
            assertEquals(0,times.get());
            assertTrue(service.stop(body,caller(headers)).get("stopping"));
            service.stop(body,caller(headers));
            assertTrue(exited.await(3,TimeUnit.SECONDS));
            assertEquals(1,times.get());
        } finally { service.close(); }
    }
}
