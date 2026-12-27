// Windows x64 entry point for the self-contained package. No shell or system Java required.
using System;
using System.Diagnostics;
using System.IO;
using System.Net;
using System.Net.Sockets;
using System.Text;
using System.Threading;
using System.Windows.Forms;
using System.Web.Script.Serialization;
using System.Collections.Generic;
using System.Reflection;

[assembly: AssemblyTitle("Codex Insight")]
[assembly: AssemblyProduct("Codex Insight")]
[assembly: AssemblyVersion("3.1.0.0")]
[assembly: AssemblyFileVersion("3.1.0.0")]

internal static class Launcher {
    static readonly string Root = AppDomain.CurrentDomain.BaseDirectory;
    static readonly string Java = Path.Combine(Root, @"runtime\bin\java.exe");
    static readonly string Jar = Path.Combine(Root, "codex-insight.jar");
    static readonly string Data = Path.Combine(Root, "data");
    static readonly JavaScriptSerializer Json = new JavaScriptSerializer();
    static string Url, PidPath, SessionPath;
    static int Port;

    [STAThread]
    static int Main(string[] args) {
        bool quiet = Array.IndexOf(args, "--quiet") >= 0;
        try {
            string raw = Environment.GetEnvironmentVariable("INSIGHT_PORT") ?? "17836";
            if (!Int32.TryParse(raw, out Port) || Port < 1 || Port > 65535)
                throw new Exception("INSIGHT_PORT 需在 1 到 65535 之间。");
            Url = "http://127.0.0.1:" + Port + "/";
            Directory.CreateDirectory(Data);
            PidPath = Path.Combine(Data, "server-" + Port + ".pid");
            SessionPath = PidPath + ".instance";
            using (Acquire()) {
                Process server = Existing();
                if (Array.IndexOf(args, "--stop") >= 0) {
                    if (server != null) Stop(server);
                    return 0;
                }
                if (!File.Exists(Java) || !File.Exists(Jar))
                    throw new Exception("程序文件不完整。请重新安装或完整解压 Windows 运行包。");
                if (server == null) {
                    using (var socket = new TcpClient()) {
                        try { socket.Connect(IPAddress.Loopback, Port); }
                        catch (SocketException) { }
                        if (socket.Connected) throw new Exception("端口 " + Port + " 已被占用。请先退出旧版，或设置 INSIGHT_PORT 后重试。");
                    }
                    server = Start();
                }
                string id = WaitForReady(server);
                File.WriteAllText(SessionPath, id, Encoding.ASCII);
                if (Array.IndexOf(args, "--no-browser") < 0)
                    Process.Start(new ProcessStartInfo(Url) { UseShellExecute = true });
                return 0;
            }
        } catch (Exception e) {
            if (!quiet) MessageBox.Show(e.Message, "Codex Insight", MessageBoxButtons.OK, MessageBoxIcon.Warning);
            return 1;
        }
    }
    static FileStream Acquire() {
        for (int n = 0; ; n++) {
            try { return File.Open(PidPath + ".lock", FileMode.OpenOrCreate, FileAccess.ReadWrite, FileShare.None); }
            catch (IOException) { if (n >= 300) throw; Thread.Sleep(200); }
        }
    }
    static Process Existing() {
        int pid;
        if (!File.Exists(PidPath) || !Int32.TryParse(File.ReadAllText(PidPath), out pid) || pid <= 0) return null;
        try {
            Process p = Process.GetProcessById(pid);
            if (!p.HasExited && String.Equals(p.MainModule.FileName, Java, StringComparison.OrdinalIgnoreCase)) return p;
        } catch (ArgumentException) { }
          catch (InvalidOperationException) { }
          catch (System.ComponentModel.Win32Exception) { }
        return null;
    }
    static string Call(string api, string key) {
        return (string)Request(api, null, null)[key];
    }
    static Dictionary<string, object> Request(string api, string token, string body) {
        var req = (HttpWebRequest)WebRequest.Create(Url + "api/" + api);
        req.Proxy = null;
        req.AllowAutoRedirect = false;
        req.Timeout = 4000;
        req.ReadWriteTimeout = 4000;
        if (body != null) {
            req.Headers["X-Insight-Token"] = token;
            req.Method = "POST";
            req.ContentType = "application/json";
            byte[] data = Encoding.UTF8.GetBytes(body);
            req.ContentLength = data.Length;
            using (var output = req.GetRequestStream()) output.Write(data, 0, data.Length);
        }
        using (var response = req.GetResponse())
        using (var reader = new StreamReader(response.GetResponseStream()))
            return Json.Deserialize<Dictionary<string, object>>(reader.ReadToEnd());
    }
    static string WaitForReady(Process p) {
        var watch = Stopwatch.StartNew();
        while (watch.Elapsed.TotalSeconds < 90 && !p.HasExited) {
            try {
                string id = Call("status", "instance");
                Guid instance;
                if (!p.HasExited && Guid.TryParse(id, out instance)) return id;
            } catch (WebException) { }
            Thread.Sleep(250);
        }
        throw new Exception("启动失败或等待超时。请检查端口、安装目录权限与 data 文件夹中的日志。");
    }
    static void Stop(Process p) {
        string id = Call("status", "instance");
        if (!File.Exists(SessionPath) || id != File.ReadAllText(SessionPath) || p.HasExited)
            throw new Exception("当前服务与启动记录不匹配。请从系统托盘退出。");
        Request("tray/exit", Call("profiles", "token"), Json.Serialize(new { instance = id }));
        if (!p.WaitForExit(30000)) throw new Exception("服务尚在退出，请稍后重试。");
        File.WriteAllText(PidPath, "0", Encoding.ASCII);
        File.Delete(SessionPath);
    }
    static Process Start() {
        var info = new ProcessStartInfo(Java,
            "-Xms32m -Xmx384m -Dfile.encoding=UTF-8 -jar \"" + Jar + "\" --server.port=" +
            Port + " --logging.file.name=./data/server-" + Port + ".log");
        info.WorkingDirectory = Root;
        info.UseShellExecute = false;
        info.CreateNoWindow = true;
        foreach (var key in new[] { "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS", "JDK_JAVA_OPTIONS", "CLASSPATH" })
            info.EnvironmentVariables.Remove(key);
        if (String.IsNullOrEmpty(info.EnvironmentVariables["INSIGHT_CODEX"])) {
            string cli = StoreClient();
            if (cli != null) info.EnvironmentVariables["INSIGHT_CODEX"] = cli;
        }
        if (String.IsNullOrWhiteSpace(info.EnvironmentVariables["INSIGHT_TRAY"]))
            info.EnvironmentVariables["INSIGHT_TRAY"] = "true";
        var child = Process.Start(info);
        File.WriteAllText(PidPath, child.Id.ToString(), Encoding.ASCII);
        return child;
    }
    // Preserve PATH precedence. Codex Desktop may also ship a CLI outside PATH.
    static string StoreClient() {
        try {
            foreach (string dir in (Environment.GetEnvironmentVariable("PATH") ?? "").Split(';')) {
                string path = dir.Trim().Trim('"');
                if (Path.IsPathRooted(path) && File.Exists(Path.Combine(path, "codex.exe"))) return null;
            }
            string shell = Path.Combine(Environment.SystemDirectory, @"WindowsPowerShell\v1.0\powershell.exe");
            if (!File.Exists(shell)) return null;
            var info = new ProcessStartInfo(shell, "-NoProfile -NonInteractive -Command \"[Console]::OutputEncoding=[Text.Encoding]::UTF8; (Get-AppxPackage -Name OpenAI.Codex -ErrorAction SilentlyContinue | Select-Object -First 1).InstallLocation\"");
            info.UseShellExecute = false;
            info.CreateNoWindow = true;
            info.RedirectStandardOutput = true;
            info.StandardOutputEncoding = Encoding.UTF8;
            using (var query = Process.Start(info)) {
                if (!query.WaitForExit(4500)) { query.Kill(); return null; }
                string dir = query.StandardOutput.ReadToEnd().Trim();
                string binary = Path.Combine(dir, @"app\resources\codex.exe");
                if (Path.IsPathRooted(dir) && File.Exists(binary)) return binary;
            }
        } catch (Exception) { /* Optional desktop client. Log analysis works without it. */ }
        return null;
    }
}
