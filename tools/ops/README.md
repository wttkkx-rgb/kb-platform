# tools/ops —— 本机服务守护（Windows）

`kb-services.ps1` 管的是这台开发机上**必须一起在**的四个进程：

| 端口 | 服务 | 启动方式 | 日志 |
|-|-|-|-|
| 11434 | Ollama | `ollama.exe serve` | `logs\ollama.log` / `.err.log` |
| 8000 | kb-ai | `python -m uvicorn app.main:app` | `logs\kb-ai.log` / `.err.log` |
| 8081 | kb-java | `kb-java\run-dev.cmd`（`mvn spring-boot:run`） | `logs\java.log` / `.err.log` |
| 80 | nginx | `nginx\nginx.cmd start` | `nginx\logs\access.log` / `error.log` |

MySQL84 是 Windows 服务（Automatic），**不归它管**；启动 Java 前只会等 3306 就绪。
Vite（5173）是开发模式才用的，也不在守护范围。

## 为什么要有它

以前四个服务各开一个黑窗口：重启机器全没了、窗口一关日志也没了、Java 到底死在哪只能靠猜。
现在：

- 每个进程的 stdout/stderr 都落到 `logs\`，`logs java -Tail 100` 直接看；
- 启动是幂等的：端口已在监听就跳过，不会起第二份；
- 停 Java 用 `taskkill /T` 杀整棵 `cmd -> mvn -> java` 树，不再留孤儿；
- 失败会写 `logs\supervisor.log` 并以非 0 退出，定时任务/人一眼能看出。

## 用法

```powershell
# 启动全部（已在跑的服务自动跳过；首次 Java 要 20~40 秒编译）
powershell -NoProfile -ExecutionPolicy Bypass -File tools\ops\kb-services.ps1 start

# 看状态（有 DOWN 时退出码 1，可直接给监控用）
powershell -NoProfile -ExecutionPolicy Bypass -File tools\ops\kb-services.ps1 status

# 看日志（Name: java / kb-ai / ollama / nginx / supervisor）
powershell -NoProfile -ExecutionPolicy Bypass -File tools\ops\kb-services.ps1 logs -Name java -Tail 120

# 停（只停这四个，不动 MySQL）
powershell -NoProfile -ExecutionPolicy Bypass -File tools\ops\kb-services.ps1 stop

# 停完再起
powershell -NoProfile -ExecutionPolicy Bypass -File tools\ops\kb-services.ps1 restart
```

> 机器上没有 `pwsh`（PowerShell 7）也能跑，用 `powershell.exe`（5.1）即可；脚本是 ASCII 的，
> 两种版本都能解析。自动启动里用的就是 `powershell.exe`。

### 登录自启

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools\ops\kb-services.ps1 install-autostart
# 取消：
powershell -NoProfile -ExecutionPolicy Bypass -File tools\ops\kb-services.ps1 uninstall-autostart
```

它会在**当前用户**的「启动」文件夹写一个 `kb-platform-services.cmd`，登录时隐藏运行
`start`，输出追加到 `logs\autostart.log`。不需要管理员权限，也不会注册 Windows 服务。

### 崩溃自动拉起（可选）

`watch` 是前台循环，每 `-Interval` 秒检查一次端口，谁掉线就按依赖顺序重启谁：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools\ops\kb-services.ps1 watch -Interval 30
```

想让它也跟着登录常驻，可以把这条命令做成计划任务（当前用户、登录时触发）：

```powershell
schtasks /Create /TN "kb-platform watch" /SC ONLOGON /F ^
  /TR "powershell.exe -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File F:\AllBigProject\kb-platform\tools\ops\kb-services.ps1 watch -Interval 30"
```

## 日志与轮转

- `logs\supervisor.log`：每次 start/stop/restart、超时、错误；
- `logs\<name>.log` / `<name>.err.log`：服务自身的 stdout / stderr；
- `logs\nginx-launch.log` / `nginx-stop.log`：`nginx.cmd` 的输出（nginx 本体仍写 `nginx\logs\`）；
- 单个日志超过 10 MB，下次启动时改名为 `.log.1`（只留一份旧的）；
- `logs\run\<name>.pid`：start 写、stop 删，用于杀整棵进程树。

## 已知边界

- Java 走 `run-dev.cmd` 而不是 `target\*.jar`：jar 是旧构建，`spring-boot:run` 才会带上最新代码。
  代价是每次启动要等 Maven 编译；要快可以自己 `mvn package` 后改脚本里的启动命令。
- `start` 拉起的是常驻子进程。**不要把 `start` 接进 `| Tee-Object` 之类的管道**：子进程会继承
  管道句柄，脚本本身退出了，管道也可能一直不结束。看输出请用 `logs` 子命令；登录自启已经
  重定向到文件，不受影响。
- 这是开发机工具，不是生产守护：没有服务账号、没有开机前启动、没有日志采集。
  生产请用 NSSM / WinSW / 容器编排。
- nginx 的 access/error 日志由 nginx 自己轮转（当前配置未开 `logrotate`，长期跑要清）。