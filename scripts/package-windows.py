"""Build an offline, per-user MSI and a portable ZIP. Run build.ps1 first.
Python 3.10+ and .NET Framework 4.x. Use --cache for pinned/offline inputs.
No local JVM, user configuration or runtime data is copied into the packages.
"""
from pathlib import Path
import argparse
import hashlib
import os
import shutil
import subprocess
import tempfile
import urllib.request
import uuid
import xml.etree.ElementTree as ET
import zipfile

APP = Path(__file__).resolve().parent.parent
SRC = APP / "scripts" / "windows"
JAVA = "https://github.com/adoptium/temurin8-binaries/releases/download/jdk8u504-b01/"
JRE = (JAVA + "OpenJDK8U-jre_x64_windows_hotspot_8u504b01.zip",
       "82e2cdc6693737c5998445b31f69668fa0da77c7705121053f6508ac84961123")
SOURCES = (JAVA + "OpenJDK8U-jdk-sources_8u504b01.tar.gz",
           "86cd14f299616dddca13268cc2fa794eb4d28fc732dedaad8c5b8a3078e5d3c9")
WIX = ("https://github.com/wixtoolset/wix3/releases/download/wix3141rtm/wix314-binaries.zip",
       "6ac824e1642d6f7277d0ed7ea09411a508f6116ba6fae0aa5f2c7daa2ff43d31")
UPGRADE = uuid.UUID("74c259c6-466d-4f6a-beb0-6893b4a6a19f")
E = ET.SubElement


def acquire(cache, spec):
    url, digest = spec
    target = cache / url.rsplit("/", 1)[1]
    if not target.exists():
        print("Downloading", target.name, flush=True)
        req = urllib.request.Request(url, headers={"User-Agent": "Codex-Insight-Windows-Builder"})
        with urllib.request.urlopen(req, timeout=180) as stream, tempfile.TemporaryFile() as tmp:
            shutil.copyfileobj(stream, tmp)
            tmp.seek(0)
            if hashlib.sha256(tmp.read()).hexdigest() != digest:
                raise ValueError("Download checksum mismatch: " + target.name)
            tmp.seek(0)
            with target.open("xb") as f:
                shutil.copyfileobj(tmp, f)
    if hashlib.sha256(target.read_bytes()).hexdigest() != digest:
        raise ValueError("Invalid cached dependency: " + target.name)
    return target


def wix_source(payload, version):
    wix = ET.Element("Wix", xmlns="http://schemas.microsoft.com/wix/2006/wi")
    app = E(wix, "Product", Id="*", Name="Codex Insight", Version=version,
            Language="2052", Codepage="936", Manufacturer="Codex Insight", UpgradeCode=str(UPGRADE))
    E(app, "Package", InstallerVersion="500", Compressed="yes", InstallScope="perUser",
      InstallPrivileges="limited", Platform="x64", Languages="2052", SummaryCodepage="936")
    E(app, "MediaTemplate", EmbedCab="yes", CompressionLevel="mszip")
    E(app, "MajorUpgrade", DowngradeErrorMessage="已安装较新版本。", Schedule="afterInstallInitialize")
    E(app, "Condition", Message="需要 64 位 Windows。").text = "Installed OR VersionNT64"
    E(app, "Icon", Id="app.ico", SourceFile=str(SRC / "app.ico"))
    E(app, "Property", Id="ARPPRODUCTICON", Value="app.ico")
    E(app, "Property", Id="ARPURLINFOABOUT", Value="https://github.com/mumubuku/codex-insight")
    E(app, "Property", Id="WIXUI_INSTALLDIR", Value="INSTALLFOLDER")
    # Repair, major upgrade and removal must resolve to the user's original selection.
    saved = E(app, "Property", Id="INSTALLFOLDER", Secure="yes")
    E(saved, "RegistrySearch", Id="PreviousInstallPath", Root="HKCU",
      Key=r"Software\Codex Insight", Name="InstallPath", Type="raw", Win64="yes")
    ui = E(app, "UI")
    E(ui, "UIRef", Id="WixUI_InstallDir")
    # Show the folder choice directly. Do not present WiX's placeholder license.
    for dialog, control, target in (("WelcomeDlg", "Next", "InstallDirDlg"),
                                    ("InstallDirDlg", "Back", "WelcomeDlg")):
        E(ui, "Publish", Dialog=dialog, Control=control, Event="NewDialog", Value=target,
          Order="10").text = "NOT Installed AND NOT PATCH"
    root = E(app, "Directory", Id="TARGETDIR", Name="SourceDir")
    programs = E(root, "Directory", Id="LocalAppDataFolder")
    base = E(programs, "Directory", Id="INSTALLFOLDER", Name="Codex Insight")
    menu = E(root, "Directory", Id="ProgramMenuFolder")
    feature = E(app, "Feature", Id="Application", Title="Codex Insight", Level="1")
    def component(directory, key):
        guid = uuid.uuid5(UPGRADE, key.lower())
        ident = "C" + guid.hex
        comp = E(directory, "Component", Id=ident, Guid=str(guid), Win64="yes")
        E(feature, "ComponentRef", Id=ident)
        E(comp, "RegistryValue", Root="HKCU", Key=r"Software\Codex Insight\Components",
          Name=ident, Type="integer", Value="1", KeyPath="yes")
        return comp

    def folder(parent, path):
        for f in sorted(path.iterdir()):
            key = f.relative_to(payload).as_posix()
            ident = uuid.uuid5(UPGRADE, key.lower()).hex
            if f.is_dir():
                branch = E(parent, "Directory", Id="D" + ident, Name=f.name)
                comp = component(branch, key + "/")
                E(comp, "CreateFolder")
                E(comp, "RemoveFolder", Id="R" + ident, On="uninstall")
                folder(branch, f)
            else:
                comp = component(parent, key)
                E(comp, "File", Id="F" + ident, Source=str(f), Name=f.name)
    folder(base, payload)
    shortcuts = component(menu, "menu")
    E(shortcuts, "RegistryValue", Root="HKCU", Key=r"Software\Codex Insight",
      Name="InstallPath", Type="string", Value="[INSTALLFOLDER]")
    E(shortcuts, "Shortcut", Id="OpenApp", Name="Codex Insight", Target="[INSTALLFOLDER]Codex Insight.exe",
      WorkingDirectory="INSTALLFOLDER", Icon="app.ico", Description="打开本机 Codex 任务工作台")
    E(shortcuts, "RemoveFolder", Id="DropEmptyAppDir", Directory="INSTALLFOLDER", On="uninstall")
    return ET.ElementTree(wix)


def run(out, cache):
    jar = APP / "codex-insight.jar"
    version = ET.parse(APP / "pom.xml").findtext("{*}version")
    prefix = "Codex-Insight-" + version + "-windows-x64"
    with zipfile.ZipFile(jar) as bundle:
        manifest = bundle.read("META-INF/MANIFEST.MF").decode("utf8")
        if "Implementation-Version: " + version not in manifest or "Build-Jdk-Spec: 1.8" not in manifest:
            raise ValueError("Please run build.ps1 using JDK 8 before packaging.")
    cache.mkdir(exist_ok=True, parents=True)
    out.mkdir(exist_ok=True, parents=True)
    runtime = acquire(cache, JRE)
    tool_zip = acquire(cache, WIX)
    sources = acquire(cache, SOURCES)
    if out != cache:
        shutil.copyfile(sources, out / sources.name)
    with tempfile.TemporaryDirectory(prefix="insight-package-") as scratch:
        work = Path(scratch)
        payload = work / "Codex-Insight"
        payload.mkdir()
        for item in ["Start.cmd", "Stop.cmd", "control.ps1", "codex-insight.jar",
                     "README.md", "THIRD_PARTY.txt", "RUNTIME.txt"]:
            shutil.copyfile(APP / item, payload / item)
        (payload / "docs").mkdir()
        for name in ("branches", "dashboard", "portrait", "recovery", "search", "tokens", "workdesk"):
            shutil.copyfile(APP / "docs" / (name + ".png"), payload / "docs" / (name + ".png"))
        with zipfile.ZipFile(runtime) as z:
            z.extractall(work)
        (work / "jdk8u504-b01-jre").rename(payload / "runtime")
        csc = Path(os.environ["SystemRoot"]) / "Microsoft.NET/Framework64/v4.0.30319/csc.exe"
        subprocess.run([csc, "/nologo", "/target:winexe", "/platform:x64", "/optimize+",
                        "/codepage:65001", "/reference:System.Windows.Forms.dll",
                        "/reference:System.Web.Extensions.dll", "/win32icon:" + str(SRC / "app.ico"),
                        "/out:" + str(payload / "Codex Insight.exe"), SRC / "Launcher.cs"], check=True, cwd=work)
        with zipfile.ZipFile(tool_zip) as z:
            z.extractall(work / "wix")
        tool = work / "wix"
        wix_source(payload, version).write(work / "app.wxs", encoding="utf-8", xml_declaration=True)
        subprocess.run([tool / "candle.exe", "-nologo", "-arch", "x64", "app.wxs"], cwd=work, check=True)
        # This package is deliberately per-user only, never an ALLUSERS installation.
        subprocess.run([tool / "light.exe", "-nologo", "-sice:ICE91", "-ext", tool / "WixUIExtension.dll", "-cultures:zh-cn",
                        "-spdb", "-out", prefix + ".msi", "app.wixobj"], cwd=work, check=True)
        with zipfile.ZipFile(work / (prefix + ".zip"), "w", zipfile.ZIP_DEFLATED) as z:
            for f in sorted(payload.rglob("*")):
                z.write(f, f.relative_to(work))
        for ext in (".zip", ".msi"):
            file = work / (prefix + ext)
            shutil.copyfile(file, out / file.name)
            print(file.name, file.stat().st_size, hashlib.sha256(file.read_bytes()).hexdigest())


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, default=APP / "target" / "windows")
    parser.add_argument("--cache", type=Path, default=APP / "target" / "package-cache")
    args = parser.parse_args()
    run(args.out.resolve(), args.cache.resolve())
