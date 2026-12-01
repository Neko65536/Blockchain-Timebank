package org.example.timecoinweb.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.math.BigInteger;

/**
 * TimeCoin 合约 JSON-RPC 配置。私钥仅用于开发环境（合约 owner 发交易）。
 */
@Data
@ConfigurationProperties(prefix = "blockchain")
public class BlockchainProperties {

    /** 为 false 时不连接节点，链相关接口返回明确提示 */
    private boolean enabled = false;

    /** N7：默认联盟链；ethereum 保留历史凭据恢复，仅 dev 显式启用。 */
    private String backend = "fisco";
    private String fiscoConfig = "";
    private String groupId = "group0";
    private String expectedChainId = "chain0";
    private String signerAddress = "";
    private String signerUrl = "http://127.0.0.1:8443/v1/sign";
    private String signerToken = "";
    private boolean governanceEnabled = false;
    /** 部署必填，累计额度是显式人工复核阈值；其余为硬上限。 */
    private BigInteger maxSupply;
    private BigInteger lifetimeMintThreshold;
    private BigInteger globalDailyMintLimit;
    private BigInteger accountDailyMintLimit;

    @jakarta.annotation.PostConstruct
    public void validateIssuanceConfiguration() {
        if(enabled) requireIssuanceLimits();
    }

    public void requireIssuanceLimits() {
        BigInteger[] limits={maxSupply,lifetimeMintThreshold,globalDailyMintLimit,accountDailyMintLimit};
        for(BigInteger limit:limits)if(limit==null || limit.signum()<=0 || limit.bitLength()>63)
            throw new IllegalStateException("四个发行额度必须显式配置为台账范围内的正整数");
        if(lifetimeMintThreshold.compareTo(maxSupply)>0 || globalDailyMintLimit.compareTo(maxSupply)>0
                || accountDailyMintLimit.compareTo(globalDailyMintLimit)>0)
            throw new IllegalStateException("发行额度关系不合法");
    }
    private long proposalLifetimeSeconds = 86400;

    public boolean isFisco() { return "fisco".equals(backend); }

    /** 对账、余额快照与事件索引共用同一个链和合约标识。 */
    public String contractScope() {
        return org.web3j.crypto.Hash.sha3String(String.join(":", backend, expectedChainId, groupId,
                contractAddress.toLowerCase(java.util.Locale.ROOT)));
    }

    private String rpcUrl = "http://127.0.0.1:8545/";

    /** 部署后的 TimeCoin 合约地址（0x...），与 TimeCoinSystem/constants.js 或 hardhat-deploy 输出一致 */
    private String contractAddress = "";

    /**
     * 部署账户私钥（须为合约 owner），例如 Hardhat 本地默认账户 #0。
     * 切勿在生产环境把真实私钥写入配置文件。
     */
    private String privateKey = "";

    /**
     * 老人发布活动时从链上余额扣除的时间币数量；≤0 或未启用链时不扣费。
     */
    private BigInteger oldPublishActivityCost = BigInteger.ZERO;

    /**
     * 扣费转入的业务 userId（合约 string），余额记在合约 mapping 中，便于区分「池」。
     */
    private String feeRecipientUserId = "platform";

    /**
     * 老人向志愿者单次答谢的金额上限（含）；服务端校验与前端提示保持一致。
     * 若为 null、零或负数则视作不限制上限（不推荐生产环境）。
     */
    private BigInteger volunteerRewardMax = BigInteger.valueOf(999);

    /**
     * J3：单次批量答谢允许的最大志愿者人数；<=0 表示不限制。
     */
    private int batchRewardMaxVolunteers = 200;

    /**
     * J3：单次批量答谢的合计时间币上限；null 或 <=0 表示不限制。
     */
    private BigInteger batchRewardTotalCap = BigInteger.valueOf(100000);

    /** 是否启用定时余额对账 */
    private boolean reconcileEnabled = true;

    /** 对账发现不一致时是否以链上余额为准自动修正数据库 */
    private boolean reconcileAutoFix = false;

    /** 定时对账间隔（毫秒），默认 30 分钟 */
    private long reconcileIntervalMs = 1_800_000L;

    /** 应用启动后是否执行一次全量对账（用于初始化余额镜像） */
    private boolean reconcileOnStartup = true;

    /** N5：是否启用链上事件离线索引同步 */
    private boolean eventIndexEnabled = true;

    /** N6：卡单巡检阈值（分钟），超过该时长仍 PREPARED/PROCESSING 即告警 */
    private long stuckAlertMinutes = 30;

    /** 同步确认最多轮询60次，超时保留原交易凭据，不能当作执行失败。 */
    private int receiptAttempts = 60;
    private long receiptPollIntervalMs = 1000;
}
