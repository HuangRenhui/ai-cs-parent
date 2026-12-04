# CloudBase 单容器（all-in-one）部署记录

> 目标：任何终端、任何电脑克隆本仓库后，都能按同一套流程把 ai-cs-parent 的所有组件部署到同一个 CloudBase 云托管容器。
> 本文记录 2026-12-04 从零恢复到可构建、可启动的全过程，以及踩过的每一个坑。
> **凭据不写入仓库**：口令、JWT 密钥一律由部署环境变量注入；本文只写变量名。

## 1. 部署产物

`deploy/cloudbase/` 下的五个文件是唯一权威部署资产，换机器不需要重新拼：

| 文件 | 作用 |
|---|---|
| `Dockerfile.allinone` | 三阶段构建：Maven 编译 11 个模块 → Vite 构建前端 → 运行镜像 |
| `allinone-entrypoint.sh` | 按依赖顺序拉起 nginx、MySQL、Redis、etcd、MinIO、Milvus、9 个 JVM |
| `nginx-allinone.conf` | 对外 80 端口，静态资源 + `/api/` → 8080 + `/ws/` → 8081；放行 `/__boot`、`/__log` |
| `maven-settings.xml` | 云端 Maven 走阿里云镜像，规避 Maven Central 429 |
| `stage.js` | 把源码/SQL/部署文件拼成云托管构建上下文，排除 node_modules、target、config/ 私有配置 |

运行镜像内组件与端口（全部绑定容器内回环，对外只有 80）：

| 组件 | 端口 | 组件 | 端口 |
|---|---|---|---|
| nginx | 80 | Redis | 6379 |
| gateway | 8080 | etcd | 2379/2380 |
| websocket | 8081 | MinIO | 9000/9001 |
| agent / knowledge / base-service | 8082 / 8083 / 8084 | Milvus | 19530 |
| workorder / open / ops / job | 8085 / 8086 / 8087 / 8088 | MySQL | 3306 |

## 2. 一键部署

在仓库根目录执行（Node 18+，需已安装并登录 `@cloudbase/cli`）：

```powershell
node deploy/cloudbase/stage.js "$env:TEMP\ai-cs-stage"
```

然后用 CLI 发布（**必须用 Node 传参数组，不要在 PowerShell 里直接拼 JSON**）：

```js
// 见 skills/ai-cs-allinone-deploy/scripts/deploy.js；核心参数：
// -e <envId> -s ai-cs-allinone --source <stageDir>
// --port 80 --min-num 1 --max-num 1
// --env-params <完整 JSON> --open-access-types PUBLIC --force --wait --json
```

必填环境变量（缺一容器即拒绝启动）：

- `MYSQL_PASSWORD`、`REDIS_PASSWORD`
- `MYSQL_DATABASE`（默认 `ai_customer_service`）、`MYSQL_USER`（默认 `ai_cs_user`）
- `JWT_SECRET`、`MINIO_ROOT_USER` / `MINIO_ROOT_PASSWORD`
- `DB_USERNAME` / `DB_PASSWORD`
- `SPRING_DATASOURCE_URL`（entrypoint 已有容器内默认值）
- `SPRING_MAIN_ALLOW_BEAN_DEFINITION_OVERRIDING`（entrypoint 默认 `true`）

**发布命令按 skill 中的脚本执行，不要手工敲 `tcb cloudrun deploy --env-params`。**

## 3. 启动顺序与耗时基线

`/__boot` 暴露 `/tmp/boot.txt`，`/__log` 暴露 `/tmp/app.log`（9 个模块日志汇总）：

1. nginx 立即启动 → 平台 2 秒探针立刻可达（前端先出页面属正常）
2. MySQL 初始化数据目录、导入 `seed/*.sql`（约 10 秒）
3. Redis / etcd / MinIO / Milvus 依次启动
4. **Milvus 就绪等待最多 180 秒**，即使未就绪也会继续启动 JVM（不阻塞后端）
5. 9 个 JVM 并行拉起，Spring Boot 初始化约 40~60 秒

因此从部署完成到 `/api/health` 可用，通常需要 **4~5 分钟**；这段时间内 API 返回 502 是正常现象，先看 `/__boot` 进度再看 `/__log`。

## 4. 本次踩坑清单（按出现顺序，全部已固化到资产中）

| # | 现象 | 根因 | 修复方式（已落地） |
|---|---|---|---|
| 1 | `COPY --from=minio ... /usr/bin/minio: not found` | 新版 MinIO 二进制已移到 `/opt/bin/minio` | Dockerfile 改从 `/opt/bin/minio` 复制 |
| 2 | `JwtUtilTest.java:81 getUserId is ambiguous` | `-DskipTests` 只跳过执行、仍编译测试；`getUserId(null)` 在两个重载间歧义 | 测试改为 `getUserId((String) null)`；构建改用 `-Dmaven.test.skip=true` |
| 3 | 9 个 jar `no main manifest attribute` | 父 pom 没有 `spring-boot-maven-plugin`，`mvn package` 只产出普通 jar | 不改 pom：`mvn install` 后用 `dependency:copy-dependencies` + `java -cp <jar>:<lib>/* <主类>` 启动 |
| 4 | `spring-boot:repackage` 报 `Source file must not be null` | 命令行直接调用插件，缺少 pom 内声明的 repackage 执行上下文 | 放弃 repackage 方案，改用上一条 |
| 5 | `Spring MVC found on classpath, incompatible with Spring Cloud Gateway` | 共享依赖目录把其他模块的 `spring-boot-starter-web` 带进 WebFlux 网关 | gateway 使用独立的 `gateway-lib`，其余 8 模块共享 `lib` |
| 6 | `The bean 'ai-cs-open.FeignClientSpecification' could not be registered` | 多个 Feign 客户端同名 bean，Spring Boot 3 默认禁止覆盖 | gateway `application.yml` 加 `spring.main.allow-bean-definition-overriding: true`，entrypoint 同步导出该环境变量 |
| 7 | `Failed to configure a DataSource: 'url' attribute is not specified` | 容器化后数据源地址没随环境切换 | 5 个带数据库的模块 `application.yml` 改为 `${SPRING_DATASOURCE_URL:...}`；entrypoint 内置 `127.0.0.1:3306` 默认值 |
| 8 | 全站 502、`SERVICE_FORBIDDEN: Your server is isolated` | **平台侧问题**：云托管资源配额/隔离（不是应用错误） | 需在腾讯云 CloudBase 控制台解除隔离或提升配额；应用侧无需改代码 |
| 9 | 镜像推送 `broken pipe` | 云端推镜像网络中断，镜像层已缓存 | 直接重跑发布脚本 |

## 5. 平台边界（不要试图绕过）

- 数据在容器临时磁盘：**每次重新部署回到种子数据**，需要持久化必须改外部数据库方案。
- 只能单副本 `min=max=1`：多副本会产生多份互不可见的 MySQL。
- 探针窗口只有 2 秒：靠 nginx 最先启动占住 80 端口规避，不要调整顺序。
- 体验版环境的云托管配额有限；9 个 JVM + Milvus 属于重负载，构建/运行次数过多可能触发平台隔离。若再次隔离，先降 JVM 堆（当前每模块 `-Xmx192m`）或减少同时启动的模块，再重发。
- 外部 LLM（Dashscope）为硬编码地址：`llmDegraded=true` 时会降级为繁忙话术，不影响其余功能。

## 6. 验证清单

```text
前端首页        https://<服务域名>/                      → 200 且含 <div id="app">
启动进度        https://<服务域名>/__boot               → 出现“全部组件已启动”
后端日志        https://<服务域名>/__log                → 有 Started *Application，无 APPLICATION FAILED
接口健康        https://<服务域名>/api/health           → 200
```

若只看到前端页面而 API 502：先看 `/__boot` 是否走到“启动后端模块”，再看 `/__log` 最后一个 `APPLICATION FAILED TO START` 的具体原因。
