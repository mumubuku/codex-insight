package local.insight;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.sql.SQLException;
import java.util.*;

@RestController
@RequestMapping("/api")
public class Api {
    private final ProfileRegistry profiles;
    private final CodexCli cli;
    Api(ProfileRegistry profiles,CodexCli cli){this.profiles=profiles;this.cli=cli;}

    @GetMapping("/overview") public Map<String,Object> overview(@RequestParam(defaultValue="") String profile){
        return profiles.monitor(profile).overview();
    }
    @GetMapping("/status") public Map<String,Object> status(@RequestParam(defaultValue="") String profile){
        return profiles.monitor(profile).status();
    }
    @GetMapping("/session/{id}/changes") public Set<String> changes(@RequestParam(defaultValue="") String profile,
            @PathVariable String id,@RequestParam String turn){
        return profiles.monitor(profile).changedFiles(id,turn);
    }
    @GetMapping("/turns") public Map<String,Object> turns(@RequestParam(defaultValue="") String profile,
            @RequestParam(defaultValue="0") long after,
            @RequestParam(defaultValue="9223372036854775807") long until) throws SQLException {
        return profiles.monitor(profile).turns(after,until);
    }
    @GetMapping(value="/events",produces="text/event-stream") public SseEmitter events(@RequestParam(defaultValue="") String profile){
        return profiles.monitor(profile).subscribe();
    }
    @GetMapping("/session/{id}") public Map<String,Object> session(@RequestParam(defaultValue="") String profile,
            @PathVariable String id) throws SQLException {return profiles.monitor(profile).store.history(id);}

    @GetMapping("/profiles") public Map<String,Object> profiles(){
        Map<String,Object> out=new LinkedHashMap<>();
        out.put("profiles",profiles.list());out.put("locked",profiles.isLocked());
        out.put("token",InsightApplication.CLIENT_TOKEN);
        out.put("windows",CodexCli.WINDOWS);out.put("cli",cli.installed());out.put("interactive",cli.interactive());
        return out;
    }
    @ExceptionHandler(ProfileRegistry.Problem.class) @ResponseStatus(HttpStatus.BAD_REQUEST)
    Map<String,String> bad(ProfileRegistry.Problem problem){
        return Collections.singletonMap("message",problem.getMessage());
    }
    @PostMapping("/profiles") public Map<String,String> edit(@RequestBody Map<String,String> fields) {
        String id=fields.get("id"),name=fields.get("name");
        switch(fields.getOrDefault("action","")){
            case "create":id=profiles.add(name,null,true);break;
            case "attach":id=profiles.add(name,fields.get("home"),false);break;
            case "rename":profiles.rename(id,name);break;
            case "remove":profiles.remove(id);break;
            default:throw new ProfileRegistry.Problem("未知操作。");
        }
        return Collections.singletonMap("id",id);
    }
    @PostMapping("/profiles/cli") public Map<String,String> command(@RequestBody Map<String,String> fields){
        String id=fields.get("id"),action=fields.get("action"),sid=fields.get("session");
        if("resume".equals(action)&&!profiles.monitor(id).searchFiles().containsKey(sid))
            throw new ProfileRegistry.Problem("在该环境中找不到这条会话。");
        return Collections.singletonMap("result",cli.run(action,profiles.home(id),fields.get("cwd"),sid));
    }

    @GetMapping("/desk") public Map<String,Object> desk(@RequestParam(defaultValue="15") int minutes) {
        if(!Arrays.asList(5,15,30,60).contains(minutes))throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        long now=System.currentTimeMillis();
        Map<String,Object> out=new LinkedHashMap<>();
        List<Map<String,Object>> rows=new ArrayList<>();
        out.put("now",now);out.put("profiles",rows);
        Map<String,Monitor> monitors=profiles.monitors();
        for(Map<String,Object> env:profiles.list()){
            Map<String,Object> row=new LinkedHashMap<>();
            rows.add(row);
            row.put("id",env.get("id"));row.put("name",env.get("name"));
            Monitor m=monitors.get(env.get("id"));
            Map<String,Object> snap=m==null?Collections.emptyMap():m.overview();
            row.put("status",snap.getOrDefault("status",Collections.emptyMap()));
            row.put("revision",snap.getOrDefault("revision",0));
            row.put("sessions",snap.getOrDefault("sessions",Collections.emptyList()));
            List<Object> turns=new ArrayList<>();
            row.put("turns",turns);row.put("pulse",Collections.emptyList());
            if(m==null){row.put("error",true);continue;}
            if(!Boolean.TRUE.equals(env.get("ready")))continue;
            try{
                List<Map<String,Object>> pulse=m.store.pulse(minutes,now);
                for(Map<String,Object> item:pulse){
                    Object latest=item.remove("latest"),prior=item.remove("previous");
                    if(latest!=null)turns.add(latest);
                    if(prior!=null)turns.add(prior);
                }
                row.put("pulse",pulse);
            }catch(SQLException ex){row.put("error",true);}
        }
        return out;
    }
}
