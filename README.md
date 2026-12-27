# Codex Insight

在同一个页面看清每个 Codex 会话已经消耗的 Token、目前占用的上下文，以及压缩后释放了多少空间。

[下载 Windows 运行包](https://github.com/mumubuku/codex-insight/releases/latest) · [构建源码](#二次开发) · [统计口径](#口径)

![用模拟数据演示会话排序、用量拆分和上下文走势](docs/dashboard.png)

上图使用模拟数据。工具独立运行，无须改动业务代码，适用于不同工作目录、开发语言以及 Git、SVN 或无版本库的项目。默认每两秒读一次本地新增记录，不调用模型。

| 想了解的问题 | 查看位置 |
| --- | --- |
| 哪些会话正在消耗 Token？ | 在会话监控中选择“活跃”，按“今日用量”排序 |
| 哪些会话接近窗口上限？ | 选择“高占用”，点开会话查看已用量、剩余容量和采样时间 |
| 用量为何和上下文不同？ | 右侧查看输入、缓存、输出拆分和最近 60 次窗口采样 |
| 压缩花了多久？ | 打开“压缩记录”，按耗时排序或跳回对应会话 |

## 运行

1. 在 GitHub Releases 的 Assets 里下载名称含 `windows-x64` 的 ZIP。GitHub 自动生成的 Source code 压缩包和仓库源码均不含 JAR，需先构建。
2. 解压到可写目录，保留 `Start.cmd`、`Stop.cmd`、`control.ps1` 和 `codex-insight.jar` 在一起。双击 `Start.cmd`，浏览器会打开 [会话监控](http://127.0.0.1:17836)。再次双击可复用当前实例。
3. 关闭浏览器后仍会继续采集。双击 `Stop.cmd` 停止通过脚本启动的实例。默认不注册开机自启。

运行环境优先使用 Java 8，已经过 Windows x64 的 Temurin 8 验证。可将 `INSIGHT_JAVA` 设为 java.exe 的绝对路径。运行无需 Node、Maven 或 Python。若本机策略限制脚本，可在解压目录的 PowerShell 或 CMD 中直接运行以下命令，浏览器打开上面的地址，用 Ctrl+C 停止。

```shell
java -Xmx320m "-Dfile.encoding=UTF-8" -jar codex-insight.jar
```

首次启动会读历史日志。后续从独立索引的断点继续。默认目录为当前用户的 `.codex`，可在启动前设置以下环境变量。改变来源后先停止原实例再启动。

| 环境变量 | 默认值 | 用途 |
| --- | --- | --- |
| `CODEX_HOME` | 当前用户目录下的 `.codex` | 包含 sessions 和本机 state 库的目录，并非业务项目目录 |
| `INSIGHT_DATA` | 程序目录下的 data | 独立 SQLite 统计索引根目录，按日志根路径分开保存 |
| `INSIGHT_PORT` | 17836 | 本地 HTTP 端口。用停止脚本时沿用相同端口 |

“全部目录”按工作目录分组。同一个项目若在多个子目录启动会话，会有多个筛选项。分组只筛选列表，顶栏和用量分析显示全部目录的统计。搜索支持标题、模型、目录名或会话 ID。活跃表示近 5 分钟有事件。高占用表示最近一次已知窗口占用达到 80%，不代表一定会触发压缩。

## 口径

- 后端约每 2 秒检查新增记录，通过 SSE 通知浏览器，断线后自动重连并定期回查。数据随 Codex 落盘更新，不能按模型生成的每个字实时显示。标题和目录信息由只读目录库定期补充。
- 从 `sessions` 和 `archived_sessions` 发现文件名含会话 UUID 的 JSONL 和 JSONL.ZST。每条 `token_usage_record` 按 response_id 去重，仅汇总 usage 的输入和输出。缓存、推理都是子项，不重复相加。分支不继承父会话的累计量。未记录响应级数据的旧会话无法重建精确用量。
- 上下文取最近一次 `token_count.info.last_token_usage.total_tokens` 相对于 `model_context_window` 的比例。界面另有客户端基线、工具输出和运行时估算，百分比可能有差异。压缩或容量切换后等待新采样，未采样不当作 0%。走势按采样顺序绘制，时间间隔不等。
- 压缩记录按 item_completed 中的 contextCompaction 事件 ID 去重。时长使用起止毫秒差，可能包括后台工作。没有起止值时不估算。历史金额、订阅额度、未同步的远程会话不属于本工具的测量范围。日期以服务所在电脑本地时区统计。
- 以当前 Codex 桌面端本地日志格式验证。若无本地会话目录、无兼容记录或未来字段变更，会缺数据。索引针对追加式日志，支持未写完的行、文件截短和归档格式切换。若手工改写历史内容，可停止程序，保留原数据，指定一个新的空 `INSIGHT_DATA` 再启动以重新建立索引。

## 隐私

本工具没有模型调用或远端分析服务。标题、目录标签和模型可由本机网页读取，右上眼睛图标只影响界面显示。原始消息、命令参数、文件内容和标题不写入统计库。标题只在内存中显示。索引及导出文件包含会话标识和时间，分享程序请只分享干净的发行包。日志位于 data 下。不要把未鉴权的本地服务转发到公网。

## 常见问题

- **启动后没有会话**　检查 `CODEX_HOME`，其中应包含 `sessions` 或有效归档文件。仅有云端历史时无法从本机重建。
- **列表能显示但没有标题**　当 `state_*.sqlite` 缺失、不可读或字段不兼容时，界面使用短 ID，数据仍从会话文件采集。
- **显示“—”**　用量或采样不可用。不同版本的 Codex 日志结构可能不同，旧数据不做推算。
- **切换数据源**　停止服务后再修改环境变量并启动。多个实例使用不同端口，同一索引只允许一个写入者。
- **启动失败**　查看 `data/server-端口.log` 和 `data/server-端口.err`，检查 Java 路径、目录写权限及端口占用。反馈问题时请勿提交原始日志或数据库。

## 二次开发

- 后端采用 JDK 8、Spring Boot 2.7.18、SQLite JDBC 和 zstd-jni。前端使用 Vue 3、Vite、ECharts、Element Plus 和 Lucide 图标。
- 安装 JDK 8、Maven 3.6+、Node.js 22 或 24。停止运行中的实例，执行 `./build.ps1`。也可以指定 `-Java8Home` 和 `-Maven`，后者指向 mvn.cmd。构建脚本检查 Maven JVM，使用锁文件安装前端依赖并打包，运行 Java 测试，再生成根目录的 `codex-insight.jar`。首次构建需要从 npm 和 Maven Central 下载依赖。
- 手动构建时，先在 frontend 下执行 `npm ci --ignore-scripts` 和 `npm run build`，再在项目根目录确认 `java -version` 和 `mvn -version` 均使用 Java 8，执行 `mvn clean package`。JAR 位于 target 目录。
- Windows 集成测试使用临时模拟会话，启动独立进程并检查网页资源、增量采集、压缩重算和重复响应去重。先构建，再运行 `./scripts/smoke-test.ps1`。手动构建时加上 `-Jar ./target/codex-insight.jar`。
- `GET /api/status` 为采集心跳，`GET /api/overview` 获取会话列表及用量汇总，`GET /api/session/{id}` 获取采样与响应详情，`GET /api/events` 接收 SSE 事件 scan。

这是独立的个人工具，与 OpenAI 官方客户端分开维护。第三方依赖声明见 [THIRD_PARTY.txt](THIRD_PARTY.txt)。
