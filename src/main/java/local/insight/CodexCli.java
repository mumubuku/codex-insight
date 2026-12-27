package local.insight;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.File;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/** Never reads auth.json. Only a fixed invocation of the installed client can access login state. */
@Component
final class CodexCli {
    static final boolean WINDOWS=File.separatorChar=='\\';
    private final Path executable;
    private final Path shell;
    private static final Set<String> ACTIONS=new HashSet<>(Arrays.asList("login","open","status","resume"));
    CodexCli(@Value("${insight.cli:}") String configured){
        executable=locate(configured);
        shell=Paths.get(Optional.ofNullable(System.getenv("SystemRoot")).orElse("C:\\Windows"),"System32","WindowsPowerShell","v1.0","powershell.exe");
    }
    private static Path locate(String configured) {
        String name=WINDOWS?"codex.exe":"codex";
        if(configured!=null&&!configured.trim().isEmpty()){
            try{
                Path p=Paths.get(configured.trim());
                return p.isAbsolute()&&Files.isRegularFile(p)&&Files.isExecutable(p)?p:null;
            }catch(InvalidPathException ex){return null;}
        }
        for(String dir:Optional.ofNullable(System.getenv("PATH")).orElse("").split(Pattern.quote(File.pathSeparator))){
            try{
                Path p=Paths.get(dir.replace("\"","")).resolve(name);
                if(p.isAbsolute()&&Files.isRegularFile(p)&&Files.isExecutable(p))return p;
            }catch(InvalidPathException ignored){}
        }
        return null;
    }
    boolean installed(){return executable!=null;}
    boolean interactive(){return WINDOWS&&installed()&&Files.isRegularFile(shell)&&
        executable.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".exe");}
    static void isolate(Map<String,String> env,Path home) {
        env.keySet().removeIf(k->{
            String key=k.toUpperCase(Locale.ROOT);
            return key.startsWith("CODEX_")||key.startsWith("INSIGHT_")||key.startsWith("OPENAI_")||
                    key.equals("CHATGPT_TOKEN")||key.equals("CHATGPT_ACCESS_TOKEN");
        });
        env.put("CODEX_HOME",home.toString());
    }
    String run(String action,Path home,String working,String session) {
        if(!ACTIONS.contains(action))throw new ProfileRegistry.Problem("不支持此操作。");
        if(!installed())throw new ProfileRegistry.Problem("未找到 Codex CLI。可复制命令或设置 INSIGHT_CODEX 后重启。");
        boolean status=action.equals("status");
        if(!status&&!interactive())throw new ProfileRegistry.Problem("请复制命令到本机终端执行。");
        if(action.equals("resume")&&(session==null||!session.matches("[a-fA-F0-9]{8}(-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}")))
            throw new ProfileRegistry.Problem("无法定位此会话。");
        Path cwd=working==null||working.trim().isEmpty()||status||action.equals("login")
                ?Paths.get(System.getProperty("user.home")):ProfileRegistry.directory(working);
        // User paths travel as data, never as shell expressions. No prompting in a background process.
        String args=action.equals("login")?" -ArgumentList 'login'":action.equals("resume")?" -ArgumentList 'resume',$env:INSIGHT_SID":"";
        ProcessBuilder pb=status?new ProcessBuilder(executable.toString(),"login","status"):
                new ProcessBuilder(shell.toString(),"-NoProfile","-NonInteractive","-WindowStyle","Hidden","-Command",
                    "$ErrorActionPreference='Stop'; Start-Process -FilePath $env:INSIGHT_BIN -WorkingDirectory $env:INSIGHT_DIR -WindowStyle Normal"+args);
        pb.directory(cwd.toFile());
        Map<String,String> env=pb.environment();
        isolate(env,home);
        if(!status){
            env.put("INSIGHT_BIN",executable.toString());
            env.put("INSIGHT_DIR",cwd.toString());
            if(action.equals("resume"))env.put("INSIGHT_SID",session);
        }
        Process process=null;
        try {
            File sink=new File(WINDOWS?"NUL":"/dev/null");
            process=pb.redirectErrorStream(true).redirectOutput(sink).start();
            process.getOutputStream().close();
            if(!process.waitFor(12,TimeUnit.SECONDS))throw new ProfileRegistry.Problem("CLI 响应超时，请在终端核对。");
            if(status)return process.exitValue()==0?"connected":"unconfirmed";
            if(process.exitValue()!=0)throw new ProfileRegistry.Problem("未能打开终端，请检查 CLI 或使用复制命令。");
            return "launched";
        } catch(java.io.IOException ex){throw new ProfileRegistry.Problem("无法运行 Codex CLI，请检查 INSIGHT_CODEX。");}
        catch(InterruptedException ex){Thread.currentThread().interrupt();throw new ProfileRegistry.Problem("操作已中断。");}
        finally{if(process!=null&&process.isAlive())process.destroyForcibly();}
    }
}
