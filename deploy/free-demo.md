# 本机免费演示版

本方案供少量同学体验现有平台。复用本机 MySQL 和 Ollama，通过现有 cpolar 免费隧道访问；新增云服务器费用为 0，没有调用收费模型。

## 当前实例

- 本机入口：[http://127.0.0.1:18083](http://127.0.0.1:18083)。公网地址以 cpolar 中 `kb-demo` 的在线 HTTPS 地址为准；免费随机地址可能变化。
- 普通账号为 `demo`。实际密码及可转发的体验说明保存在本机 `.data/free-demo/demo-access.txt`，不写入源码或前端构建。
- 独立 MySQL 演示库及受限数据库账号、Java `18081`、Python `18082`、独立文件目录和 SQLite；原业务数据库和工作台不受影响。
- 只导入 `demo/docs/` 内四份自制模拟制度文档。访客对示例库只有 READ 权限，可提问、浏览、预览和下载；网关阻断管理、上传、建库、改密和模型地址配置。
- 沿用已安装的 `qwen2.5:3b` 对话模型与 `qwen3-embedding:4b` 向量模型，通过本机 Ollama 调用，没有自动下载模型。

前端使用 `VITE_DEMO_MODE=true` 编译：隐藏开发种子账号提示、个人 AI 设置、修改密码和新建库入口，显示只读演示范围。此开关仅控制界面，访问限制由网关及 Java 权限校验执行。默认不设置该变量时，原本机界面保持原有行为。

## 启动、状态和停止（Windows）

演示控制器使用系统 Python，其依赖与 AI 服务的虚拟环境分开。先在选定的解释器安装：

```powershell
python -m pip install -r tools/ops/requirements-demo.txt
```

下文描述本机已准备的演示实例；新克隆不包含私有运行目录、数据库、模型或隧道配置。

当前实例已经初始化，不需要重复建库或重新导入。请在项目根目录执行：

```powershell
# 独立后台启动已准备的实例，关闭终端后继续运行；不注册开机启动或计划任务
powershell.exe -NoProfile -ExecutionPolicy Bypass -File tools\ops\Start-Free-Demo.ps1

# 检查三个端口和记录的进程身份
python tools/ops/free-demo.py status

# 只停止本演示的网页、Java、Python；保留演示数据、MySQL、Ollama 和已有隧道
python tools/ops/free-demo.py stop
```

启动器通过 Windows WMI 隐藏启动，避免终端关闭时清理子进程；控制器记录 PID 与创建时间，停止前在同一进程句柄内核对身份。Java 优先使用 `JAVA_HOME/bin/java.exe`，避免 Oracle PATH 启动器创建的中间进程干扰 PID 管理。

保持电脑开机、联网且不休眠。电脑重启后重新运行启动命令；cpolar 自身也需要运行。若想停止公网分享，在 cpolar 中只关闭 `kb-demo`，不要停止整个 cpolar 服务，以免影响原有隧道。

日志位于 `.data/free-demo/logs/`；该目录限制到当前 Windows 用户和 SYSTEM。整个 `.data/` 都被 Git 忽略，包含数据库凭据、内部密钥和演示口令，不应打包或提交。只把 `demo-access.txt` 中的普通演示账号信息转发给同学。

## cpolar 地址变化

打开 [本机 cpolar 控制台](http://localhost:9200)，在“状态 → 在线隧道列表”找到 `kb-demo`，复制 HTTPS 地址。隧道配置应为：HTTP、本地地址 `127.0.0.1:18083`、随机域名、免费地区；不需要购买域名或升级套餐。

本机 `.data/free-demo/public-url.txt` 记录最近一次验证的地址；它不会自动跟踪 cpolar 的随机地址变化。地址变化后，以控制台当前值为准，并同步转发给同学。

## 可以怎样演示

1. 用普通账号登录，打开“智能问答”。
2. 问“公司年假有几天？怎么算的？”，观察逐步输出和引用。
3. 点击来源，核对员工手册中的年假规定；也可在“文档”页预览和下载。
4. 问“公司的股票代码是多少？”，查看资料不包含答案时的实际响应；不要把模型回答当作真实企业制度。

当前只有一个共享体验账号，所有使用者共用会话历史；不适合输入私人资料。需要独立历史时，可由本机管理员创建不同普通账号并授权，这不属于公开注册功能。

## 验证与边界

历史接口与浏览器结果保留在本地 `deploy/free-demo-verification.md`，不随本轮运行源码发布；本轮只验证隔离的登录网关与脚本回归。免费隧道的公网稳定性与本机性能会影响体验；一次验收不代表长时间持续可用。此次没有发布到 Sites 或部署到云服务器，公网入口由现有 cpolar 提供。

隔离运行脚本的回归测试：

```powershell
python -B -m unittest discover -s tools/ops -p test_free_demo.py -v
```

### 登录保护与升级本次配置

cpolar 连接本机 nginx 后，`$remote_addr` 是隧道客户端地址，并非每位访客地址。
当前未验证 cpolar 对自带转发头的清洗规则，因此不采信公网 `X-Forwarded-For` / `Forwarded`；
nginx 清空这两个头，并用连接对端覆盖 `X-Real-IP`。这里把登录视为**共享入口**，不宣称逐访客隔离。

共享入口以 `1 请求/秒、burst=5、立即拒绝超额请求` 限速，最多允许 5 个 nginx 在途登录请求；
超额返回 HTTP 429，不会让非登录接口共享该配额。Java 仍启用账号限流：同一账号 5 次失败/300 秒；
共享来源的失败窗口改为 20 次/1 秒，避免轮换 20 个用户名后触发原来的 5 分钟全站来源锁。
这些参数必须一起发布。正常在途请求上限加 1 秒内准入量小于 20；客户端提前断连后，Java 已开始的密码校验可能继续执行，
不能把 nginx 的在途上限当作 Java 线程池上限。

持续攻击仍可能占满共享入口、造成短时 429；针对共享 `demo` 账号的失败仍可能锁住该账号 300 秒。
需要按访客公平限流时，必须先验证可信代理链，再设计服务端策略，不能靠浏览器提供的 IP 头或任意 Cookie 伪装来源。

源文件修改不会自动更新运行中的实例。已有演示升级时，在维护窗口依次运行（本次仅进行了离线测试，未运行以下操作）：

```powershell
python tools/ops/free-demo.py stop
python tools/ops/free-demo.py prepare
powershell.exe -NoProfile -ExecutionPolicy Bypass -File tools\ops\Start-Free-Demo.ps1
```

此处 `prepare` 复用现有状态重新生成配置，不重新建库；必须先停止，再生成，并完整启动 Java 与 nginx，
不能只重新生成 nginx 配置或只改 Java 窗口。不要删除已有演示数据或重新执行初始化来升级限流。

另有可选的真实 nginx + 假后端测试，仅使用临时目录、随机回环端口和测试口令，不访问 MySQL、Java 或 cpolar：

```powershell
$env:KB_TEST_NGINX = (Resolve-Path '.data/free-demo/bin/nginx/nginx.exe').Path
python -B -m unittest discover -s tools/ops -p 'test*demo*.py' -v
Remove-Item Env:KB_TEST_NGINX
```

未设置 `KB_TEST_NGINX` 且 PATH 中没有 nginx 时，集成测试明确跳过。Compose 测试把 Docker DNS 上游替换为本地假后端，
验证真实 location、限速、并发和头清理；不代表已验证 Docker 容器部署或公网链路。

脚本的 `prepare` 和 `provision` 是本次实例初始化步骤，正常启停不用再运行；不要手动删除数据目录来重新初始化。首次创建会生成新演示库并修改该库的种子账号，绝不复用原 `kb_platform` 数据。
