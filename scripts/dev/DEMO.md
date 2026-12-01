# 现场演示 / 可复现运行说明

> 目标：在一台干净机器上跑通「编译 → 测试 → 后端启动 → Mint 端到端结算」，不依赖本机缓存。
> 这是**演示与回归说明**，不是生产部署文档；生产编排见 `k8s/`。

## 1. 前置环境

| 组件 | 版本 | 说明 |
|------|------|------|
| JDK | 21（`<22`） | Maven enforcer 强制 `[21,22)`；可用 `JAVA_HOME` 指定 |
| Maven | 3.9.x | 使用系统Maven，运行`mvn -v`确认JDK21 |
| MySQL | 8.0+ | 3306；表由 `schema-mysql.sql` 等自动初始化 |
| Redis | 6+ | 6379；限流/缓存用 |
| RabbitMQ | 3.12+ | 5672；Outbox 唤醒用 |
| Node | 20 | 前端CI使用的版本 |
| 区块链 | 可选 | FISCO使用独立signer，本地Ethereum开发可使用Hardhat |

设置环境变量（演示用，密钥不要入库）：

```bash
export JAVA_HOME=/path/to/jdk-21
export PATH="$JAVA_HOME/bin:$PATH"
export JWT_SECRET="$(openssl rand -base64 32)"
# 链与 AI 均为可选
export BLOCKCHAIN_ENABLED=false          # 无链演示设 false
# dev的RAG默认做本地检索和摘录，ReAct Agent需要另配模型端点、名称及密钥。
```

## 2. 一键编译与测试

```bash
# 从仓库根目录执行，产出可运行JAR
mvn -f backend/pom.xml package -DskipTests
```

需要同时执行测试时，去掉`-DskipTests`即可，结果位于各模块的`target/surefire-reports`。Windows前台启动命令见[项目README](../../README.md)。

关键测试类（可单独跑，验证业务正确性而非仅"能启动"）：

| 测试 | 覆盖 |
|------|------|
| `TimecoinWebApplicationTests` | 注册/登录/报名/签到/答谢/转账/冻结全链路 |
| `MintQuotaTests` | J1 发行三上限（总量/单人/每日） |
| `RagEvaluationTests` | RAG 24 题标注评测（引用命中/无依据召回） |
| `AgentEvaluationTests` | Agent 协议层 36 题（工具选择/注入/越权/规则覆盖） |
| `AgentRuntimeTests` | ReAct 预算/身份伪造/超时/独立 trace |
| `SettlementAgentTests` | 结算答谢只读预检 + 人工确认发放 |
| `AgreementServiceTests` | 用户协议版本留痕 |
| `GovernanceTests` / `ShardingIntegrationTests` | 多签治理 / 按月分表 |

## 3. 启动后端

无链模式（最快，验证业务/AI/RAG）：

```bash
bash scripts/dev/start.sh
bash scripts/dev/stop.sh --status
# 演示结束后执行
bash scripts/dev/stop.sh
```

启动脚本等待应用就绪，默认端口8080。它把进程编号和日志保存在`backend/timecoin-web/target/dev-run/`。

带链模式需要MySQL、Redis、RabbitMQ和配套的节点及合约。FISCO使用`fisco`配置，节点、signer和四项发行额度的配置名见[k8s/fisco/runtime.env.example](../../k8s/fisco/runtime.env.example)。

## 4. 端到端 Mint 结算（带链时）

1. 管理员为测试账户提交发币请求。治理模式下完成多签审批后，原结算单进入Outbox。
2. 消费者复用原业务键签名并广播。按原结算编号核对`SUCCEEDED`状态、交易哈希和入账流水。
3. 管理员以`POST /administrator/chain/reconcile?autoFix=false`核对余额、`settlementMismatchCount`和`supplyConservation.balanced`，并查看事件索引已核对到的区块。

**nonce排障**。若Hardhat重置后出现`Nonce too high`，先按原交易哈希核对链、合约和签名账户，恢复配套的链与数据库。需要从头演示时使用隔离的新测试库和新合约，保留原凭据供核对。

## 5. 现场演示脚本（可选）

从仓库根目录执行`bash scripts/dev/start.sh --build`可一次完成打包和后台启动。`--tests`会在打包时执行测试。手机端和管理端分别在自己的目录使用`npm ci`和`npm run serve`启动。

## 6. 措辞红线（演示时不要夸大）

- 向量检索默认使用内存余弦检索，配置`rag.index=milvus`后使用Milvus。演示时应说明实际运行的后端。
- 三个 Agent 是 **AgentScope ReAct 有界循环 + 人在环中**，不是通用多 Agent 平台。
- 签名是**独立 signer 进程**，不是云 KMS/HSM。
- J1 额度默认值在 `application.properties` 为空串，带链时须显式配置。
- RAG/Agent 评测是**脚本/标注小样本基线**，不是真实付费模型准确率结论。
