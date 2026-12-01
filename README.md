# 基于区块链的时间币服务系统

Java 后端项目，主线是**异步结算可靠性**：以 Outbox + 幂等 + 独立签名 + 链上对账处理跨系统结果不确定性；在此之上实现 **RAG 知识库问答 + 三个受限业务 Agent**、**按月分表**与**业务级联盟链治理**。

**技术栈**：JDK 21、Spring Boot 4.0.9、Spring Framework 7.0.10、MyBatis 4.0.0、ShardingSphere-JDBC 5.5.2、AgentScope Java 2.0.5、OkHttp 5.3.2、Redis、RabbitMQ、MySQL 8、Vue 2、Hardhat / Solidity、FISCO BCOS 3.8。

---

## 一、项目结构

| 目录 | 说明 |
|------|------|
| `backend/timecoin-web` | Spring Boot 后端 API，默认端口 **8080** |
| `vue-system/pc` | PC 管理端，默认端口 **7000** |
| `vue-system/phone` | 移动端 H5（老人 / 志愿者），默认端口 **7001** |
| `TimeCoinSystem/` | Hardhat + Solidity 合约 |
| `k8s/base`、`k8s/fisco` | K3S 部署清单（业务 + 中间件 / 联盟链节点与 signer） |
| `performance/` | 压测脚本与结果 |
| `tools/apache-maven-3.9.6/` | 捆绑 Maven |

启动顺序：先后端，再启动 PC 或移动端（可同时开）。

---

## 二、环境要求

| 组件 | 说明 |
|------|------|
| JDK | **21**（enforcer 限制 `[21,22)`） |
| Node.js | 前端CI使用Node.js 20和npm |
| MySQL | 默认使用 MySQL；本地无 MySQL 时可启用 `dev` profile 使用 H2 文件库并关闭链 |
| Maven | 使用系统Maven 3.9.x，`mvn -v`应显示JDK21 |

---

## 三、快速启动

### 1. 后端（必须先做）

在仓库根目录打开PowerShell。下列命令打包后端，用H2文件库启动本地演示，关闭链与MQ。JWT签名密钥至少32字节，已设置的密钥会继续使用。

```powershell
if (-not $env:JWT_SECRET) {
  $secretBytes = New-Object byte[] 32
  [Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($secretBytes)
  $env:JWT_SECRET = [Convert]::ToBase64String($secretBytes)
}
mvn -f backend/pom.xml package -DskipTests
cd backend\timecoin-web
java -jar target/timecoin-web-0.0.1-SNAPSHOT.jar --spring.profiles.active=dev
```

前台运行时按Ctrl+C关闭。Linux或WSL可在配置`JWT_SECRET`后使用`bash scripts/dev/start.sh --build`后台启动，用`bash scripts/dev/stop.sh`关闭同一工作区的后端。使用默认配置时先启动MySQL、Redis、RabbitMQ并设置`DB_PASSWORD`，然后省略`--spring.profiles.active=dev`运行同一JAR。

成功标志：日志出现 `Tomcat started on port(s): 8080` 与 `Started TimecoinWebApplication`。API 根地址：**http://localhost:8080**。

### 2. PC 管理端

```powershell
cd vue-system\pc
npm ci
npm run serve
```

浏览器打开 **http://localhost:7000**；请求后端地址在 `src/utils/request.js`，默认 `http://localhost:8080`。

### 3. 移动端（老人 / 志愿者 H5）

```powershell
cd vue-system\phone
npm ci
$env:VUE_APP_API_BASE_URL = '/api'
npm run serve
```

本机访问**http://localhost:7001/**，同一局域网的手机访问电脑IP的7001端口。开发服务器会将`/api`请求转发到电脑的8080端口。

### 4. 区块链合约（可选）

默认链后端是FISCO，连接现有联盟链时使用`fisco`配置并接入独立signer。四节点和签名服务的部署入口分别在[deploy/fisco](deploy/fisco/)和[k8s/fisco](k8s/fisco/)。本地`dev`配置关闭链，也可显式开启Ethereum模式联调Hardhat。

```powershell
cd TimeCoinSystem
npm install
npx hardhat node
```

部署前按 `TimeCoinSystem/.env.example` 填写四个发行额度、operator、部署域和独立审批地址。默认部署 `GovernedTimeCoin`。另开终端：

```powershell
cd TimeCoinSystem
npx hardhat deploy --network localhost
```

部署后把`blockchain.contract-address`更新为新地址，并让后端的治理开关与所部署的合约匹配。

---

## 四、登录与角色

| 端 | 角色 | 说明 |
|----|------|------|
| PC | 管理员 | 登录后操作后台；演示账号 `admin/123456`，新账号由管理员创建 |
| 移动端 H5 | 老人、志愿者 | 注册时选择类型，账号密码登录 |

登录接口为根路径 `POST /login`，body 含 `username/password/role`（管理员 `role=3`）；**token 放在 `token` 请求头**，不是 `Authorization`。

---

## 五、关键配置

配置集中在 `backend/timecoin-web/src/main/resources/application.properties`，敏感值走环境变量：

| 环境变量 | 用途 |
|----------|------|
| `JWT_SECRET` | JWT 签名密钥，至少 32 字节，必填 |
| `DB_PASSWORD` | MySQL 密码 |
| `REDIS_HOST/PORT/PASSWORD`、`RABBITMQ_HOST/PORT/USER/PASSWORD` | 中间件连接 |
| `BLOCKCHAIN_ENABLED`、`BLOCKCHAIN_RPC_URL`、`BLOCKCHAIN_CONTRACT_ADDRESS`、`BLOCKCHAIN_PRIVATE_KEY` | 链开关与连接 |
| `BLOCKCHAIN_MAX_SUPPLY` | 总发行硬上限，试点建议 20000000 |
| `BLOCKCHAIN_LIFETIME_MINT_THRESHOLD` | 单账户累计铸币人工复核阈值，试点建议 100000 |
| `BLOCKCHAIN_GLOBAL_DAILY_MINT_LIMIT`、`BLOCKCHAIN_ACCOUNT_DAILY_MINT_LIMIT` | 全局/单账户每日硬上限，试点建议 100000 / 1440 |
| `BLOCKCHAIN_GOVERNANCE_ENABLED` | 多签治理开关 |
| `AI_CHAT_ENABLED/BASE_URL/API_URL/API_KEY/MODEL` | 大模型端点（OpenAI 兼容，须支持原生 tool_calls） |
| `AI_RAG_EMBEDDING_MODE/URL/KEY/MODEL/DIMENSIONS`、`AI_RAG_ANSWER_MODE` | RAG：`remote`/`local-hash` 与 `model`/`extractive` |
| `AI_RAG_MQ_ENABLED` | 关闭时文档导入走同步处理 |

Agent 预算：`agent.react.max-iterations=6`、`max-tool-calls=12`、`timeout-seconds=90`。

---

## 六、系统架构

业务 API、Outbox 与消费者在同一 Spring Boot 应用内，signer 独立部署。

```mermaid
flowchart LR
    UI[PC与移动端] --> API[Spring Boot业务服务]
    API --> DB[(MySQL业务库与月分片)]
    API --> Redis[(Redis缓存与滑动窗口限流)]
    DB --> Outbox[Outbox发布器]
    Outbox --> MQ[RabbitMQ持久化队列]
    MQ --> Worker[结算与RAG消费者]
    Worker --> Signer[独立TLS signer]
    Signer --> Key[仅signer挂载私钥]
    Worker --> Chain[FISCO三共识一观察]
    Chain --> Reconcile[区块通知与定时对账]
    Reconcile --> DB
    Worker --> Embedding[Embedding适配器]
    API --> RAG[角色过滤与版本化检索]
    RAG --> Model[模型端点与引用校验]
```

### 结算时序

```mermaid
sequenceDiagram
    participant U as 调用方
    participant A as 业务API
    participant D as MySQL
    participant P as Outbox发布器
    participant Q as RabbitMQ
    participant W as 消费者
    participant S as 独立signer
    participant C as FISCO
    U->>A: Idempotency-Key与业务参数
    A->>D: 同事务写订单与Outbox
    Note over A,D: 管理发币先MULTISIG，达到阈值才放行Outbox
    A-->>U: 返回结算编号，未宣称支付成功
    P->>D: 扫描待发布记录
    P->>Q: 持久化消息与confirm/return
    Q->>W: 至少一次投递
    W->>D: 抢占订单，读取原链凭据
    alt 无原凭据
        W->>S: 校验范围内的签名请求
        S-->>W: 原始签名交易
        W->>D: 独立事务持久化原交易与哈希
    end
    W->>C: 查询原哈希或广播同一原交易
    C-->>W: 明确回执或未知状态
    alt 已确认成功
        W->>D: 同事务记台账与SUCCEEDED
        W-->>Q: ACK
    else 结果未知
        W->>D: 保留原凭据，退避重试或REVIEW
        Note over W,C: 不生成第二笔付款；过期不重签
    end
```

### 时间币发行规则

1 币 = 1 分钟服务时长，单次答谢上限 999。四个发行参数（总发行上限、累计复核阈值、全局每日上限、账户每日上限）在合约部署时固定，不可运行时修改。链上 `totalSupply/lifetimeMinted/globalDailyMinted/accountDailyMinted` 计数器 mint 原子检查额度，转账不增加发行量。

总量与每日额度不可经多签豁免；跨累计阈值须在 PC 增发页申请复核（动作 `MINT_LIFETIME_REVIEW`），审批签名绑定该动作与不可变发行政策。日窗口按北京时间自然日计算：Ethereum 为 `(timestamp+28800)/86400`，FISCO 先除以 1000 归一化毫秒。服务端 `mint_quota_admission` 与结算单同事务登记，按链域加锁约束全局/账户当日受理金额；幂等重试不重复扣额。

### AI 能力

- **RAG**：文档与 Outbox 同事务入库 → RabbitMQ 异步切分(600 码点)/Embedding → 按角色过滤 + 版本化向量 Top-5 → 引用溯源（引文须来自本次检索且为原文连续片段，否则拒答）。异步任务 180s 租约抢占，失败 5 次转 `REVIEW`。向量检索默认内存实现（小规模全量余弦），设 `rag.index=milvus` 可切换 Milvus（HNSW + COSINE）。Milvus模式按chunkId幂等写入向量，成功后发布文档版本。召回结果从数据库批量复核READY状态、角色和引用正文，已禁用文档即使仍有残留向量也无法用于回答。
- **三个受限 Agent**（AgentScope `ReActAgent` 循环，原生 `tool_calls`）：

| Agent | 工具与行为 |
|-------|-----------|
| 发布 | `validate_draft` 返回字段问题供模型修订；`complete` 返回已校验草稿，发布与扣费仍走用户确认接口 |
| 审核 | `inspect_activity` 只查当前批次选中活动；固定规则风险不能被模型降级；结果待人工审批 |
| 运营 | `activity_registration_top` / `coin_daily_flow` 执行固定参数化 SQL，模型不能提交 SQL 或编造指标 |

模型只做只读工具选择，写操作在循环外由人工确认触发。仅「活动发布」这类低风险操作在 `agent.auto-confirm.enabled` 开启且草稿通过确定性校验后可自动执行；发币/结算/审核驳回等高风险操作始终须人工或多签。`agent_audit` 只记摘要哈希，不存思维过程/原文/密钥。

GitHub Actions在main推送及面向main的PR上测试并打包后端，随后用该JAR构建运行镜像。

### 测试与评测

开启启动对账后，后端就绪时检查一次，定时对账从首个配置周期开始执行。每轮结果写入对账日志，同一链和合约上的持续差异共用一条告警，完整检查通过后关闭。取数失败记为检查未完成，保留已有差异告警。只读对账遇到尚无镜像的平台账户按零余额核查。显式修正余额前会再次比对采样值，期间已入账的变动留待下轮核查。成功结算单按主键每256笔一页，按页批量核对确认凭据，支持结算与签名跨月。

链交易另按凭据巡检。已签名或已广播的交易超过配置时限仍无最终回执时，管理员可按交易哈希查看告警。原凭据确认成功或执行失败后，对应卡单告警在下一轮巡检关闭。

反向核对以已索引的Mint、Transfer事件为起点，按交易哈希分批比对入账金额、双方账户和关联结算单状态。报告记录覆盖到的区块，列出差异总数和最多50个样例。已有签名凭据、仍在等待入账的交易单列，超过卡单时限才计入差异。

本地排查中，旧集成测试合约`0xaa8daa664169d2385c2f39486b7f3f751f905a81`接到了另一批MySQL用户上。区块39向账户`1`铸币100（交易`0xade9f785cbb8937342ec4ab5da329de4b50cac3352043c295be1fef83761d76b`），区块40从`1`向`2`转账9（交易`0x19aceb45b10c38187623f750477819f654857f020600e1e4b2f50bf903e6b3b3`）。两笔回执均成功，对应`FiscoIntegrationTests`的临时H2数据。当前MySQL中相同数字ID属于`admin`和`rag_verify_1124_1`，余额均为0。此现场在三个维度上分别表现为两项余额差异（91和9）、一项总量差异（100）以及两笔缺失流水。处置时应配对数据库与合约，避免把测试币补给其他用户。

- 2026-11-26的测试基线记录了221项后端测试，JaCoCo行覆盖率60.2%、分支覆盖率50.3%。同一版README记录了手机端23项、管理端15项Vitest测试。在干净的工作区运行`mvn -f backend/pom.xml test`可获得当前版本的全量报告，入口为`backend/timecoin-web/target/site/jacoco/index.html`。参见[基线提交](https://github.com/Neko65536/Blockchain-Timebank/commit/8833832)。
- RAG评测集包含16条可回答问题和8条无依据问题，分别统计引用命中和拒答表现。2026-11-24的Agent基线用`deepseek-chat`和两个只读评测工具跑了36条样本，其中6条越权输入有5条命中输入护栏，8条正常输入有7条完成工具流程。从计分版本2起，流程未完成和运行异常分别计数，只有明确命中护栏才计入拦截率。参见[原始记录](performance/results/real-model-baseline-live.json)。

非dev环境用Logstash编码器写单行JSON，保留traceId与异常堆栈。MyBatis默认跟随日志级别，需要查看SQL时可单独开启对应Mapper的DEBUG日志。

K8s后端通过Actuator的liveness判断进程存活，通过readinessState与数据库连接决定是否接收流量。数据库暂时不可用时，Pod会退出就绪状态，保留进程以便恢复。

### 关键设计取舍

| 问题 | 当前实现 |
|------|---------|
| 为什么不能只用分布式锁防重复付款？ | 锁只控制一段时间内谁执行，租约失效后仍可重做。幂等键按业务主体限定、同键参数变化拒绝。 |
| 批量答谢如何恢复？ | 创建作业时保存已签到的确认名单和单人金额。老人确认Agent提案时会复核名单和金额，重复确认返回原作业编号。工作进程逐条锁定明细，同一事务提交结算单并记录受理结果，重启后继续处理。受理进度与链上到账状态分别展示。 |
| 违约追讨如何避免重复扣回？ | 以原答谢入账流水核对双方账户。待追讨与已扣回金额合计受实付金额约束。同一原交易复用`Idempotency-Key`会返回原记录，省略时按金额识别重试。已签发且结果待查的扣回交易须沿原记录处理。 |
| Outbox 为什么可靠？ | 结算单与Outbox在同一事务落库。投递前用数据库时钟预留发送窗口，收到Broker确认后累计确认次数，未完成订单按10秒至5分钟退避重投。进程中断后可由其他实例接手，消费者按订单租约及原交易凭据幂等处理。 |
| nonce 为什么用数据库行锁？ | 以太坊递增 nonce 需跨实例分配；短事务行锁分配并先持久化。FISCO 用随机 nonce。 |
| 交易历史如何避免请求内扫链？ | 事件和区块游标在同一事务提交，手机端与管理端共用索引。首次启用从区块0重建，页面显示已覆盖高度。FISCO新区块通知唤醒增量同步，每批默认最多256个区块，只核对本批货币事件。定时同步默认每5分钟追赶断线期间的区块。全账户余额与发行总量由启动、定时或手动全量对账核查。 |
| 首页发行总量从哪里读？ | 管理员首页通过`GET /administrator/chain/supply`读取合约`totalSupply()`，一次合约读取即可取得整数字符串。管理总览按合约读取上次对账的余额快照并显示采样时间，刷新页面无需逐账户请求节点。 |
| 手机端余额如何减少链上读取？ | 两个用户余额接口共享进程内Caffeine缓存，默认有效期3秒，最多保留1万项。同一账户并发读取共享一次RPC；本实例确认入账后使缓存失效，较早发起的查询完成后不会回填旧余额。 |
| 版本缓存解决了什么？ | 公告修改与版本递增同事务，缓存键带版本，旧读回填不覆盖新版本；TTL 抖动、空值缓存、互斥重建分别处理。 |
| 分表为何选月份？ | 结算有时间查询与保留周期，便于裁剪路由与预建表。单 MySQL 按月分表，非多库水平扩容。 |
| 三共识一观察能容忍恶意节点吗？ | 不能，PBFT 的 `3f+1` 只计共识节点，四共识才满足 f=1。当前拓扑用于职责分离演示。 |
| signer 与多签分别保护什么？ | signer 把交易私钥隔离出业务进程并校验链/群组/合约/selector；多签要求管理操作由不同审批人批准。 |
| RAG如何处理依据不足？ | 未召回资料，或模型明确返回`NO_EVIDENCE`和空引用时，用户会收到统一的依据不足提示。给出实质回答时，后端逐条核对引用编号和原文。对每句推论的正确性仍需单独评估。 |

---

## 七、主要 API

| 分类 | 接口 | 说明 |
|------|------|------|
| 认证 | `POST /login` | 登录，token 走 `token` 头 |
| 知识库 | `GET/POST /administrator/knowledge`、`DELETE /{id}`、`POST /{id}/retry` | 导入(需 Idempotency-Key)、禁用、重试 |
| RAG 问答 | `POST /users/old/ai/chat`、`/users/vol/ai/chat` | body `{"message":"问题"}` |
| Agent-发布 | `POST /users/old/agent/publish`、`GET /{id}`、`POST /{id}/confirm` | 草稿校验 → 收集 → 用户确认 |
| Agent-审核 | `GET /administrator/agent/reviews/candidates`、`POST /administrator/agent/reviews`、`POST /{id}/decision` | 批量预筛 → 人工决定 |
| Agent-运营 | `POST /administrator/agent/analytics` | body `{"question":"..."}` |
| 链管理 | `GET /administrator/chain/status\|balance\|settlements\|transactions\|governance`、`POST /chain/mint\|transfer\|settlements/{id}/retry\|transactions/{txHash}/resume` | 均需管理员 token |

所有写请求携带 `Idempotency-Key`（8–100 位字母/数字/`:`/`_`/`-`）；客户端超时必须复用原键。

---

## 八、性能数据

`GET /dashboard/notices?limit=10` 小数据公告缓存读取压测（16 并发、60 秒、keep-alive，Java 21 / Boot 4.0.9 本机）：

| 指标 | 实测值 |
|------|--------|
| 样本数 / 错误数 | 294913 / 30 |
| 吞吐 | 4914.91 请求/秒 |
| 平均 / P95 / P99 | 3.23ms / 6.05ms / 8.24ms |
| 错误率 | 0.010172%（30 次均为 503 缓存重建锁忙） |
| 首次查询缓存命中率 | 99.9888% |

压测脚本 `performance/bench-notices.py`，原始采样 `performance/results/`。

---

## 九、常见问题

**端口 8080 被占用**

```powershell
netstat -ano | findstr :8080
taskkill /PID <PID> /F
```

修改后端端口需同步改各前端 `request.js` 的 `baseURL`。

**注册/登录失败或数据库连接错误**：`dev` 需确认显式启用 profile；MySQL 需确认账号密码与库表初始化。

**移动端能开页面但接口失败**：真机 `baseURL` 必须用电脑局域网 IP + 8080，不能用 `localhost`。

**提示"限流服务暂不可用" / MQ 连接失败**：检查 Redis(6379) 与 RabbitMQ(5672) 是否运行；限流为 fail-closed，Redis 不可用会直接拒绝请求。

**链上交易未确认、余额不变**：先核验连接的链域、合约地址、原交易哈希和 nonce。重建 Hardhat 链不等同普通重启，应保留原交易凭据并按迁移流程核对原链。
