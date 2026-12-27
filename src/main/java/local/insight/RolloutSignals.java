package local.insight;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.JsonDeserializer;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import local.insight.RolloutReader.Event;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extract only typed, bounded signals. Never retain prompts, command strings, error
 * descriptions, attachments, paths from patches, diffs, or tool results in events.
 */
final class RolloutSignals {
    private RolloutSignals() {}

    // Some fields in the event schema are unions. Ignore unsupported forms of a
    // field without losing the rest of the record (e.g. a structured status).
    static class Action {
        public String type, id;
        @JsonAlias("callId") public String call_id;
        @JsonDeserialize(using=Scalar.class) public String status;
        @JsonAlias("exitCode") @JsonDeserialize(using=Scalar.class) public String exit_code;
        @JsonDeserialize(using=Scalar.class) public String success;
        @JsonDeserialize(using=Scalar.class) public String cwd;
        @JsonDeserialize(using=Command.class) public CommandInfo command;
        @JsonAlias("parsedCmd") @JsonDeserialize(using=Reads.class) public boolean parsed_cmd;
        @JsonDeserialize(using=Changes.class) public Changes changes;
        @JsonDeserialize(using=Body.class) public Message message;
        @JsonDeserialize(using=Count.class) public int images;
        @JsonAlias("localImages") @JsonDeserialize(using=Count.class) public int local_images;
    }
    static final class Item extends Action {
        @JsonDeserialize(using=Body.class) public Message content;
        @JsonAlias("clientId") public String client_id;
    }

    static boolean item(Event e, Item item) {
        e.id = first(item.id, item.call_id);
        switch (norm(item.type)) {
            case "contextcompaction": e.type = "compaction"; return true;
            case "usermessage":
                e.type = "message";
                e.id = first(e.id, item.client_id);
                return message(e, item, item.content == null ? item.message : item.content);
            case "commandexecution": e.type = "command"; break;
            case "filechange": e.type = "change"; break;
            case "mcptoolcall":
            case "dynamictoolcall": e.type = "tool"; break;
            default: return false;
        }
        return action(e, item);
    }

    // Legacy events can accompany item_completed in a mixed-version file.
    // The index resolves this per turn, including when an append splits the pair.
    static boolean legacy(Event e, Action action) {
        e.id = first(action.id, action.call_id);
        switch (action.type) {
            case "user_message":
                e.type = "legacyMessage";
                return message(e, action, action.message);
            case "exec_command_end": e.type = "legacyCommand"; break;
            case "patch_apply_end": e.type = "legacyChange"; break;
            case "mcp_tool_call_end":
            case "dynamic_tool_call_end": e.type = "legacyTool"; break;
            default: return false;
        }
        return action(e, action);
    }

    private static boolean action(Event e, Action a) {
        if(a.changes!=null){
            e.files = a.changes.count;
            e.names = a.changes.names;
        }
        e.category = a.command==null ? "other" : a.command.category;
        if (a.command!=null && a.command.signature!=null) {
            // The process working directory distinguishes identical argv in different projects.
            MessageDigest digest = sha256();
            digest.update(a.command.signature);
            if(a.cwd!=null) digest.update(a.cwd.getBytes(StandardCharsets.UTF_8));
            e.commandKey=digest.digest();
            e.readCommand=a.command.read || a.parsed_cmd;
        }
        String status = norm(a.status);
        boolean exitKnown = a.exit_code != null && a.exit_code.matches("-?\\d+");
        if ("failed".equals(status) || "error".equals(status) || "declined".equals(status)
                || "false".equals(a.success) || (exitKnown && !"0".equals(a.exit_code))) {
            e.status = "failed";
        } else if ("completed".equals(status) || "success".equals(status)
                || "true".equals(a.success) || exitKnown) {
            e.status = "completed";
        } else e.status = "unknown";
        return true;
    }

    private static final Pattern REQUEST = Pattern.compile("(?im)^##\\s*My request(?: for Codex)?\\s*:");
    private static final Pattern RESUME = Pattern.compile(
            "(?:继续|接着)(?:吧|啊|哦|呀|啦|呢|干|弄|做|搞|一下|执行|进行|完成|来|处理|操作|走|哈)?(?:吧|啊|哦|呀|啦|呢|哈)?"
            + "|(?:please)?(?:continue|resume|keepgoing|goon|carryon|proceed)(?:please)?");

    private static boolean message(Event e, Action a, Message body) {
        if (body == null && a.images + a.local_images == 0) return false;
        String text = body == null ? "" : body.value.toString().trim();
        int overflow = body == null ? 0 : body.extra;
        e.images = a.images + a.local_images + (body == null ? 0 : body.images);
        if (text.startsWith("<send_user_message_question") || text.startsWith("<request_user_input")
                || text.startsWith("<turn_aborted") || text.startsWith("<environment_context")
                || text.startsWith("<codex_internal_context") || text.startsWith("<subagent_notification")
                || text.startsWith("<user_instructions") || text.startsWith("# AGENTS.md instructions")) return false;
        Matcher request = REQUEST.matcher(text);
        if ((text.startsWith("#") || text.startsWith("<in-app-browser-context")) && request.find()) {
            text = text.substring(request.end()).trim();
        } else if (text.startsWith("<in-app-browser-context")) {
            String end = "</in-app-browser-context>";
            int pos = text.indexOf(end);
            text = pos < 0 ? "" : text.substring(pos + end.length()).trim();
            if (text.isEmpty() && e.images == 0) return false;
        } else if (text.startsWith("# Files mentioned by the user:")) {
            text = "";
        }
        e.chars = text.codePointCount(0, text.length()) + overflow;
        e.resume = e.images == 0 && e.chars <= 64 && RESUME.matcher(
                text.toLowerCase(Locale.ROOT).replaceAll("[\\p{P}\\s]+", "")).matches();
        e.category = topic(text);
        return true;
    }

    // First matching multilingual hint wins. These are presentation hints, not a measure of quality.
    private static final String[] TOPICS = {"debug","review","test","build","docs","data","explain","implement"};
    private static final Pattern[] HINTS = {
        hint("排查|报错|异常|调试|故障|失败|修复|复现|出错|不生效|\\b(debug|fix(?:ing)?|bugs?|error|fail(?:ed|s|ing)?|troubleshoot|exception|crash)\\b"),
        hint("审查|评审|审阅|检查代码|代码检查|\\b(review|audit|inspect)\\b"),
        hint("单测|测试用例|回归测试|跑测试|验证一下|测一下|\\b(tests?|testing|verify|validate|specs?)\\b"),
        hint("打包|构建|部署|编译|上线|发版|发布|\\b(build|compile|deploy|package|release|publish)\\b"),
        hint("文档|说明书|操作手册|写一份|总结|\\b(docs?|document(?:ation)?|readme|summari[sz]e)\\b"),
        hint("数据库|表结构|查询语句|数据表|字段|(?<![a-z0-9_])(?:sql|ddl|database|tables?|query|schema|mysql|postgres(?:ql)?)(?![a-z0-9_])"),
        hint("为啥|为什么|什么意思|啥意思|原理|解释|如何|怎么|分析|理解|研究|\\b(explain|why|what|how|analy[sz]e|investigate)\\b"),
        hint("实现|开发|优化|修改|改成|新增|添加|重构|完善|调整|删除|去掉|创建|生成|\\b(add|implement|create|refactor|change|update|remove|write|make|generate)\\b")
    };
    private static Pattern hint(String expr) { return Pattern.compile(expr, Pattern.CASE_INSENSITIVE); }
    private static String topic(String text) {
        for (int i = 0; i < HINTS.length; i++) if (HINTS[i].matcher(text).find()) return TOPICS[i];
        return "other";
    }

    static final class Source {
        String kind, parent;
    }
    static void metadata(Event e, String threadSource, Source src, String parent, String fork) {
        String ts = norm(threadSource);
        String origin = src == null ? "" : norm(src.kind);
        String agentParent = first(parent, src == null ? null : src.parent);
        if (review(ts) || review(origin)) e.kind = "review";
        else if (agentParent != null || agent(ts) || agent(origin)) e.kind = "agent";
        else if ("user".equals(ts) || "user".equals(origin) || "cli".equals(origin)
                || "vscode".equals(origin) || "appserver".equals(origin)
                || "desktop".equals(origin) || "exec".equals(origin)) e.kind = "user";
        else e.kind = "unknown";
        e.parent = first(agentParent, fork);
    }
    private static boolean review(String s) { return s.contains("guardian") || "review".equals(s); }
    private static boolean agent(String s) { return "agent".equals(s) || s.startsWith("subagent"); }

    static final class Origin extends JsonDeserializer<Source> {
        @Override public Source deserialize(JsonParser p, DeserializationContext context) throws IOException {
            Source result = new Source();
            if (p.isExpectedStartObjectToken()) readOrigin(p, result, 0);
            else result.kind = scalar(p);
            return result;
        }
        private void readOrigin(JsonParser p, Source result, int depth) throws IOException {
            while (p.nextToken() == JsonToken.FIELD_NAME) {
                String key = norm(p.currentName());
                p.nextToken();
                if ("parentthreadid".equals(key)) result.parent = scalar(p);
                else if (agent(key) || "threadspawn".equals(key) || review(key)) {
                    result.kind = review(key) ? "review" : "agent";
                    if (p.isExpectedStartObjectToken() && depth < 3) readOrigin(p, result, depth + 1);
                    else if (review(norm(scalar(p)))) result.kind = "review";
                } else if ("other".equals(key) && review(norm(scalar(p)))) result.kind = "review";
                else p.skipChildren();
            }
        }
    }

    static final class ErrorCode extends JsonDeserializer<String> {
        private static final Pattern TOO_MANY = Pattern.compile("\\b429\\b");
        private static final Pattern DENIED = Pattern.compile("\\b40[13]\\b");
        private static final Pattern SERVER = Pattern.compile("\\b50[0-4]\\b");
        @Override public String deserialize(JsonParser p, DeserializationContext context) throws IOException {
            if (p.hasToken(JsonToken.VALUE_FALSE)) return null;
            StringBuilder result = new StringBuilder();
            readError(p, result, 0);
            String msg = result.toString().toLowerCase(Locale.ROOT).replace('_',' ').trim();
            if (msg.isEmpty() || "false".equals(msg)) return null;
            String id = msg.replace(" ", "");
            if (id.contains("usagelimit") || id.contains("quota")) return "limit";
            if (id.contains("ratelimit") || msg.contains("too many requests") || TOO_MANY.matcher(msg).find()) return "rate";
            if (id.contains("contextwindow") || id.contains("contextlength") || msg.contains("input too long")) return "context";
            if (id.contains("unauthor") || msg.contains("forbidden") || DENIED.matcher(msg).find()
                    || id.contains("accesstoken") || id.contains("refreshtoken")) return "auth";
            if (id.contains("internalserver") || id.contains("serveroverloaded") || msg.contains("bad gateway")
                    || SERVER.matcher(msg).find()) return "server";
            if (msg.contains("connection") || msg.contains("network") || msg.contains("socket")
                    || msg.contains("timeout") || msg.contains("timed out") || msg.contains("stream")) return "network";
            return "other";
        }
        private void readError(JsonParser p, StringBuilder result, int depth) throws IOException {
            if (depth > 3 || result.length() >= 8192) { p.skipChildren(); return; }
            if (p.isExpectedStartObjectToken()) {
                result.append(" error ");
                while (p.nextToken() == JsonToken.FIELD_NAME) {
                    String key = p.currentName();
                    p.nextToken();
                    if (result.length() < 8192) {
                        result.append(' ').append(key);
                        readError(p, result, depth + 1);
                    } else p.skipChildren();
                }
            } else if (p.isExpectedStartArrayToken()) {
                result.append(" error ");
                p.skipChildren();
            } else {
                String s = scalar(p);
                if (s != null) result.append(' ').append(s, 0, Math.min(s.length(), 4096));
            }
        }
    }

    static final class Message {
        private static final int LIMIT = 65536;
        final StringBuilder value = new StringBuilder();
        int images, extra;
        void append(String s) {
            if (s == null || s.isEmpty()) return;
            if (value.length() > 0 && value.length() < LIMIT) value.append('\n');
            int n = Math.min(LIMIT - value.length(), s.length());
            value.append(s, 0, n);
            extra += s.codePointCount(n, s.length());
        }
    }
    static final class Body extends JsonDeserializer<Message> {
        @Override public Message deserialize(JsonParser p, DeserializationContext context) throws IOException {
            Message result = new Message();
            readPart(p, result, 0);
            return result;
        }
        private void readPart(JsonParser p, Message out, int depth) throws IOException {
            if (depth > 4) { p.skipChildren(); return; }
            if (p.hasToken(JsonToken.VALUE_STRING)) {
                out.append(p.getText());
            } else if (p.isExpectedStartArrayToken()) {
                while (p.nextToken() != JsonToken.END_ARRAY) readPart(p, out, depth + 1);
            } else if (p.isExpectedStartObjectToken()) {
                String type = "", text = null;
                while (p.nextToken() == JsonToken.FIELD_NAME) {
                    String key = p.currentName();
                    p.nextToken();
                    if ("type".equals(key)) type = norm(scalar(p));
                    else if ("text".equals(key)) text = scalar(p);
                    else if ("content".equals(key)) readPart(p, out, depth + 1);
                    else p.skipChildren(); // Paths, image_url, and inline image bytes are never materialized.
                }
                if ("image".equals(type) || "localimage".equals(type) || "inputimage".equals(type)) out.images++;
                else if ("text".equals(type) || "inputtext".equals(type) || type.isEmpty()) out.append(text);
            } else p.skipChildren();
        }
    }

    /** Normal indexing counts changes without reading paths. An explicit inspection of
     * one turn can additionally collect bounded basenames, never directories or diffs. */
    static final class Changes extends JsonDeserializer<Changes> {
        int count;
        java.util.Set<String> names;
        private void add(String path){
            if(path==null||names==null||names.size()>=50)return;
            String name=path.substring(1+Math.max(path.lastIndexOf('/'),path.lastIndexOf('\\')))
                    .replaceAll("[\\p{Cntrl}\\p{Cf}]","").trim();
            if(!name.isEmpty()&&!".".equals(name)&&!"..".equals(name))
                names.add(name.substring(0,Math.min(name.length(),180)));
        }
        @Override public Changes deserialize(JsonParser p,DeserializationContext context) throws IOException {
            Changes result=new Changes();
            if(Boolean.TRUE.equals(context.getAttribute("inspectBasenames")))
                result.names=new java.util.LinkedHashSet<>();
            if(p.isExpectedStartArrayToken()){
                while(p.nextToken()!=JsonToken.END_ARRAY){
                    result.count++;
                    if(result.names!=null&&p.isExpectedStartObjectToken()){
                        while(p.nextToken()==JsonToken.FIELD_NAME){
                            String name=p.currentName();
                            p.nextToken();
                            if("path".equals(name))result.add(scalar(p));else p.skipChildren();
                        }
                    }else p.skipChildren();
                }
            }else if(p.isExpectedStartObjectToken()){
                while(p.nextToken()==JsonToken.FIELD_NAME){
                    result.count++; result.add(p.currentName()); p.nextToken();p.skipChildren();
                }
            }else p.skipChildren();
            return result;
        }
    }
    static final class Count extends JsonDeserializer<Integer> {
        @Override public Integer deserialize(JsonParser p, DeserializationContext context) throws IOException {
            int count = 0;
            if (p.isExpectedStartArrayToken()) {
                while (p.nextToken() != JsonToken.END_ARRAY) { count++; p.skipChildren(); }
            } else if (p.isExpectedStartObjectToken()) {
                while (p.nextToken() == JsonToken.FIELD_NAME) { count++; p.nextToken(); p.skipChildren(); }
            } else p.skipChildren();
            return count;
        }
    }

    static MessageDigest sha256() {
        try { return MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException ex) { throw new IllegalStateException(ex); }
    }
    static final class CommandInfo {
        String category = "other";
        byte[] signature;
        boolean read;
    }
    /** Accept the client's own read classification only for entirely read-only sequences. */
    static final class Reads extends JsonDeserializer<Boolean> {
        @Override public Boolean deserialize(JsonParser p,DeserializationContext context) throws IOException {
            if(!p.isExpectedStartArrayToken()){p.skipChildren();return false;}
            boolean any=false,all=true;
            while(p.nextToken()!=JsonToken.END_ARRAY){
                if(!p.isExpectedStartObjectToken()){p.skipChildren();all=false;continue;}
                boolean read=false;
                while(p.nextToken()==JsonToken.FIELD_NAME){
                    String field=p.currentName();
                    p.nextToken();
                    if("type".equals(field))read="read".equals(norm(scalar(p)));
                    else p.skipChildren();
                }
                any=true;all&=read;
            }
            return any&&all;
        }
    }

    /**
     * Recognize a small allowlist of tool invocations, not words anywhere in a
     * command line. In particular, Test-Path, a file named "deploy", and echoing
     * "mvn test" are not evidence of a test or a deployment. This is deliberately
     * conservative; shell aliases, variable expansion and script bodies are not run.
     */
    static final class Command extends JsonDeserializer<CommandInfo> {
        private static final Pattern WORD = Pattern.compile("\"[^\"]*\"|'[^']*'|\\S+");
        private static final Pattern SHELL = Pattern.compile(
                "(?i)^(?:.*[/\\\\])?(?:powershell|pwsh|cmd|sh|bash|zsh)(?:\\.exe)?$");
        private static final Pattern WRAPPER = Pattern.compile("(?i)^(?:-command|-c|-lc|/c)$");
        private static final Pattern SUFFIX = Pattern.compile("\\.(?:cmd|exe|bat|ps1)$");

        private static final Pattern READ = Pattern.compile(
                "(?i)^\\s*(?:[^\\s;|&<>]+[/\\\\])?(?:cat|head|tail|type|get-content|gc|more)(?:\\.exe)?\\s+[^;|&<>\\r\\n]+$");

        @Override public CommandInfo deserialize(JsonParser p, DeserializationContext context) throws IOException {
            CommandInfo result=new CommandInfo();
            MessageDigest digest=sha256();
            if (!p.isExpectedStartArrayToken()) {
                String raw=scalar(p);
                result.category=script(raw);
                if (raw!=null && !raw.trim().isEmpty()) {
                    result.signature=digest.digest(raw.getBytes(StandardCharsets.UTF_8));
                    result.read=READ.matcher(raw).matches();
                }
                return result;
            }
            StringBuilder direct = new StringBuilder();
            boolean shell = false, nextIsScript = false;
            String category = null;
            boolean complete = true;
            digest.update((byte)0);
            while (p.nextToken() != JsonToken.END_ARRAY) {
                String arg = scalar(p);
                // Delimit arguments, including empty values. Never compare just the
                // truncated prefix used by the coarse category classifier.
                if (arg == null || arg.indexOf(0)>=0) { complete=false;continue; }
                digest.update(arg.getBytes(StandardCharsets.UTF_8));
                digest.update((byte)0);
                if (arg.isEmpty() || category!=null || direct.length()>8192) continue;
                if (nextIsScript) {
                    category = script(arg);
                    result.read=READ.matcher(arg).matches();
                }
                else if (direct.length() == 0) shell = SHELL.matcher(arg).matches();
                else if (shell && WRAPPER.matcher(arg).matches()) nextIsScript = true;
                direct.append(arg, 0, Math.min(8192, arg.length())).append(' ');
            }
            if (complete && direct.length()>0) result.signature=digest.digest();
            result.category=category==null ? invocation(direct.toString()) : category;
            if (category==null) result.read=READ.matcher(direct).matches();
            return result;
        }

        private static String script(String s) {
            if (s == null) return "other";
            String command = s.substring(0, Math.min(8192, s.length()));
            if (command.contains("@'") || command.contains("@\"") || command.contains("<<")
                    || command.contains("<#")) return "other";
            char quote = 0;
            int start = 0;
            String category = "other";
            for (int i = 0; i <= command.length(); i++) {
                char ch = i == command.length() ? '\n' : command.charAt(i);
                if (ch == '\u0060' || ch == '\\' && quote != '\'') { i++; continue; }
                if (quote != 0) {
                    if (quote == ch) quote = 0;
                } else if (ch == '"' || ch == '\'') quote = ch;
                else if (ch == '#' || ch == ';' || ch == '\n' || ch == '|'
                        || ch == '&' && i + 1 < command.length() && command.charAt(i + 1) == '&') {
                    String part = invocation(command.substring(start, i));
                    if ("commit".equals(part) || "deploy".equals(part)) return part;
                    if (!"other".equals(part)) category = part;
                    if (ch == '#') {
                        i = command.indexOf('\n', i);
                        if (i < 0) break;
                    }
                    start = i + 1;
                }
            }
            return category;
        }

        private static String invocation(String s) {
            Matcher words = WORD.matcher(s.trim().toLowerCase(Locale.ROOT));
            if (!words.find()) return "other";
            String exe = words.group();
            if ("&".equals(exe) && words.find()) exe = words.group();
            exe = exe.replace("\"","").replace("'","");
            exe = SUFFIX.matcher(exe.substring(1 + Math.max(exe.lastIndexOf('/'), exe.lastIndexOf('\\')))).replaceFirst("");
            switch (exe) {
                case "git": case "svn":
                    return words.find() && words.group().matches("commit|push|ci") ? "commit" : "other";
                case "pytest": case "jest": case "vitest": case "ctest": return "test";
                case "python": case "python3": case "py":
                    return words.find() && "-m".equals(words.group()) && words.find()
                            && words.group().matches("pytest|unittest") ? "test" : "other";
                case "javac": case "make": return "build";
                case "mvn": case "mvnw": case "gradle": case "gradlew":
                case "npm": case "pnpm": case "yarn": case "bun": case "npx":
                case "cargo": case "go": case "dotnet": case "kubectl": case "helm":
                    while (words.find()) {
                        switch (words.group()) {
                            case "test": case "check": case "verify": case "pytest":
                            case "jest": case "vitest": return "test";
                            case "package": case "install": case "compile": case "build":
                            case "assemble": return "build";
                            case "deploy": case "publish": return "deploy";
                            case "apply": return "kubectl".equals(exe) ? "deploy" : "other";
                            case "upgrade": return "helm".equals(exe) ? "deploy" : "other";
                            case "clean": case "run": case "run-script": break;
                            default:
                                if (!words.group().startsWith("-")) return "other";
                        }
                    }
                    break;
                default: break;
            }
            return "other";
        }
    }
    static final class Scalar extends JsonDeserializer<String> {
        @Override public String deserialize(JsonParser p, DeserializationContext context) throws IOException {
            return scalar(p);
        }
    }
    private static String scalar(JsonParser p) throws IOException {
        if (p.currentToken().isScalarValue()) return p.getValueAsString();
        p.skipChildren();
        return null;
    }
    private static String norm(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT).replace("_","").replace("-","");
    }
    private static String first(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value;
    }
}
