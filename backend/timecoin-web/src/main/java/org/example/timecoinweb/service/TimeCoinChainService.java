package org.example.timecoinweb.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.pojo.User;
import org.example.timecoinweb.config.BlockchainProperties;
import org.example.timecoinweb.mapper.UserMapper;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.web3j.abi.EventEncoder;
import org.web3j.abi.FunctionEncoder;
import org.web3j.abi.FunctionReturnDecoder;
import org.web3j.abi.TypeReference;
import org.web3j.abi.datatypes.Event;
import org.web3j.abi.datatypes.Function;
import org.web3j.abi.datatypes.Type;
import org.web3j.abi.datatypes.Utf8String;
import org.web3j.abi.datatypes.generated.Uint256;
import org.web3j.crypto.Credentials;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.core.DefaultBlockParameter;
import org.web3j.protocol.core.DefaultBlockParameterName;
import org.web3j.protocol.core.methods.request.EthFilter;
import org.web3j.protocol.core.methods.response.EthBlock;
import org.web3j.protocol.core.methods.response.EthCall;
import org.web3j.protocol.core.methods.response.EthLog;
import org.web3j.protocol.core.methods.response.Log;
import org.web3j.utils.Numeric;

import java.math.BigInteger;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Slf4j
@Service
@RequiredArgsConstructor
public class TimeCoinChainService {

    private final BalanceReadCache balanceCache;
    private final BlockchainProperties blockchainProperties;
    private final ObjectProvider<Web3j> web3jProvider;
    private final ObjectProvider<Credentials> credentialsProvider;
    private final UserMapper userMapper;
    private final ObjectProvider<CoinBalanceLedgerService> coinBalanceLedgerProvider;
    private final ChainTransactionService chainTransactionService;
    @org.springframework.beans.factory.annotation.Autowired
    private ObjectProvider<org.fisco.bcos.sdk.v3.client.Client> fiscoProvider;
    @org.springframework.beans.factory.annotation.Autowired
    private ObjectProvider<GovernanceService> governance;

    private String getUserNameOrDefault(String userIdStr, String defaultValue) {
        if (!StringUtils.hasText(userIdStr) || "平台".equals(userIdStr)) {
            return "平台";
        }
        try {
            Integer userId = Integer.parseInt(userIdStr);
            User user = userMapper.selectById(userId);
            if (user != null && StringUtils.hasText(user.getName())) {
                return user.getName();
            }
            if (user != null && StringUtils.hasText(user.getUsername())) {
                return user.getUsername();
            }
        } catch (Exception e) {
            log.warn("查询用户信息失败 userId={}", userIdStr, e);
        }
        return defaultValue;
    }

    public boolean isChainReady() {
        if (!blockchainProperties.isEnabled()) {
            return false;
        }
        if (!StringUtils.hasText(blockchainProperties.getContractAddress())) {
            return false;
        }
        if (blockchainProperties.isFisco()) return fiscoProvider.getIfAvailable()!=null;
        return web3jProvider.getIfAvailable() != null
                && credentialsProvider.getIfAvailable() != null;
    }

    public String getNotReadyReason() {
        if (!blockchainProperties.isEnabled()) {
            return "区块链未启用（blockchain.enabled=false）";
        }
        if (!StringUtils.hasText(blockchainProperties.getContractAddress())) {
            return "未配置合约地址（blockchain.contract-address），请先部署 TimeCoin 并填写";
        }
        if (blockchainProperties.isFisco()) return "FISCO客户端未就绪，请检查证书、链和群组配置";
        if (web3jProvider.getIfAvailable() == null) {
            return "Web3j 未初始化（请设置 blockchain.enabled=true 且配置私钥）";
        }
        return "未知原因";
    }

    /**
     * @param userId 业务用户标识（与合约中 string 一致，例如数据库主键字符串）
     */
    public String mint(String userId, BigInteger amount) throws Exception {
        return mint(userId, amount, null, null);
    }

    public String mint(String userId, BigInteger amount, String bizType, String bizRef) throws Exception {
        String txHash = confirmMint(userId, amount, bizType, bizRef);
        recordLedgerAfterTx(txHash, () -> coinBalanceLedgerProvider.getObject().recordMint(userId.trim(), amount, txHash, bizType, bizRef));
        return txHash;
    }

    public String confirmMint(String userId, BigInteger amount, String bizType, String bizRef) throws Exception {
        requireReady();
        String normalizedUserId = requireUserId(userId, "userId");
        BigInteger validAmount = requirePositiveAmount(amount);
        if(blockchainProperties.isGovernanceEnabled()) {
            if(!"ADMIN_MINT".equals(bizType) || !StringUtils.hasText(bizRef)) throw new IllegalArgumentException("管理发币必须关联已审批的结算提案");
            return chainTransactionService.send(governance.getObject().mintCalldata(bizRef,normalizedUserId,validAmount),businessKey(bizType,bizRef));
        }
        Function function = new Function(
                "mint",
                Arrays.asList(new Utf8String(normalizedUserId), new Uint256(validAmount)),
                Collections.emptyList());
        return chainTransactionService.send(FunctionEncoder.encode(function), businessKey(bizType, bizRef));
    }

    public String transfer(String fromUserId, String toUserId, BigInteger amount) throws Exception {
        return transfer(fromUserId, toUserId, amount, null, null);
    }

    public String transfer(String fromUserId, String toUserId, BigInteger amount, String bizType, String bizRef) throws Exception {
        String txHash = confirmTransfer(fromUserId, toUserId, amount, bizType, bizRef);
        recordLedgerAfterTx(txHash, () -> coinBalanceLedgerProvider.getObject()
                .recordTransfer(fromUserId.trim(), toUserId.trim(), amount, txHash, bizType, bizRef));
        return txHash;
    }

    /** 只执行链上确认；活动结算在后续短事务中一起提交台账和完成状态。 */
    public String confirmTransfer(String fromUserId, String toUserId, BigInteger amount, String bizType, String bizRef) throws Exception {
        requireReady();
        String normalizedFromUserId = requireUserId(fromUserId, "fromUserId");
        String normalizedToUserId = requireUserId(toUserId, "toUserId");
        if (normalizedFromUserId.equals(normalizedToUserId)) {
            throw new IllegalArgumentException("不能转账给自己");
        }
        BigInteger validAmount = requirePositiveAmount(amount);
        Function function = new Function(
                "transfer",
                Arrays.asList(new Utf8String(normalizedFromUserId), new Utf8String(normalizedToUserId), new Uint256(validAmount)),
                Collections.emptyList());
        String businessKey = businessKey(bizType, bizRef);
        if ("VOLUNTEER_REWARD".equals(bizType) && !StringUtils.hasText(bizRef)) {
            throw new IllegalArgumentException("答谢结算必须提供业务编号");
        }
        return chainTransactionService.send(FunctionEncoder.encode(function), businessKey);
    }

    private String businessKey(String type, String ref) {
        return StringUtils.hasText(type) && StringUtils.hasText(ref) ? type + ":" + ref : null;
    }

    public BigInteger cachedBalanceOf(String userId) {
        return balanceCache.get(userId, () -> {
            try {
                return balanceOf(userId);
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("余额查询失败", e);
            }
        });
    }

    public BigInteger balanceOf(String userId) throws Exception {
        requireReady();
        String normalizedUserId = requireUserId(userId, "userId");
        Web3j web3j = web3jProvider.getIfAvailable();
        Credentials credentials = credentialsProvider.getIfAvailable();
        String contract = blockchainProperties.getContractAddress();

        Function function = new Function(
                "balanceOf",
                Collections.singletonList(new Utf8String(normalizedUserId)),
                Collections.singletonList(new TypeReference<Uint256>() {
                }));

        String encoded = FunctionEncoder.encode(function);
        String value;
        if(blockchainProperties.isFisco()) {
            org.fisco.bcos.sdk.v3.client.protocol.response.Call.CallOutput output=fiscoProvider.getObject().call(
                    new org.fisco.bcos.sdk.v3.client.protocol.request.Transaction(blockchainProperties.getSignerAddress(),contract,Numeric.hexStringToByteArray(encoded))).getCallResult();
            if(output==null || output.getStatus()!=0) throw new IllegalStateException("FISCO余额查询失败");
            value=output.getOutput();
        } else {
        EthCall response = web3j.ethCall(
                org.web3j.protocol.core.methods.request.Transaction.createEthCallTransaction(
                        credentials.getAddress(), contract, encoded),
                DefaultBlockParameterName.LATEST).send();

        if(response.hasError() || response.isReverted()) throw new IllegalStateException("链上余额查询失败");
        value = response.getValue();
        }
        if (value == null || "0x".equals(value) || value.isEmpty()) {
            throw new IllegalStateException("链上余额响应为空，请检查合约地址");
        }
        List<Type> decoded = FunctionReturnDecoder.decode(value, function.getOutputParameters());
        if (decoded.isEmpty()) {
            throw new IllegalStateException("链上余额响应无法解码");
        }
        return (BigInteger) decoded.get(0).getValue();
    }

    public BigInteger totalSupply() throws Exception {
        Function function = new Function("totalSupply", List.of(), List.of(new TypeReference<Uint256>() {}));
        return (BigInteger) callView(function).getFirst().getValue();
    }

    private void requireReady() {
        if (!isChainReady()) {
            throw new IllegalStateException(getNotReadyReason());
        }
    }

    public List<Type> callView(Function function) throws Exception {
        requireReady();
        String encoded=FunctionEncoder.encode(function), value;
        if(blockchainProperties.isFisco()) {
            org.fisco.bcos.sdk.v3.client.protocol.response.Call.CallOutput output=fiscoProvider.getObject().call(
                    new org.fisco.bcos.sdk.v3.client.protocol.request.Transaction(blockchainProperties.getSignerAddress(),blockchainProperties.getContractAddress(),Numeric.hexStringToByteArray(encoded))).getCallResult();
            if(output==null || output.getStatus()!=0) throw new IllegalStateException("FISCO合约查询失败");
            value=output.getOutput();
        } else {
            EthCall output=web3jProvider.getObject().ethCall(org.web3j.protocol.core.methods.request.Transaction.createEthCallTransaction(
                    credentialsProvider.getObject().getAddress(),blockchainProperties.getContractAddress(),encoded),DefaultBlockParameterName.LATEST).send();
            if(output.hasError() || output.isReverted()) throw new IllegalStateException("合约查询失败");
            value=output.getValue();
        }
        if(value==null || value.isEmpty() || "0x".equals(value)) throw new IllegalStateException("合约响应为空");
        List<Type> decoded=FunctionReturnDecoder.decode(value,function.getOutputParameters());
        if(decoded.size()!=function.getOutputParameters().size()) throw new IllegalStateException("合约响应不完整");
        return decoded;
    }

    private static String requireUserId(String userId, String fieldName) {
        if (!StringUtils.hasText(userId)) {
            throw new IllegalArgumentException(fieldName + " 不能为空");
        }
        return userId.trim();
    }

    private static BigInteger requirePositiveAmount(BigInteger amount) {
        if (amount == null || amount.signum() <= 0) {
            throw new IllegalArgumentException("amount 必须大于 0");
        }
        if (amount.bitLength() > 63) throw new IllegalArgumentException("金额超出数据库台账支持范围");
        return amount;
    }

    private static void recordLedgerAfterTx(String txHash, Runnable action) {
        // 台账失败必须阻止业务状态提交；链上凭据独立保存，答谢重试不会再支付。
        try {
            action.run();
        } catch (RuntimeException e) {
            throw new IllegalStateException("链上已确认但台账未完成，请核查原交易，勿另建转账：" + txHash, e);
        }
    }

    /**
     * eth_getLogs 返回的 data 在部分版本为 String，部分反序列化为 byte[]，统一成带 0x 的 hex 再解码。
     */
    private static String logDataToHex(Object raw) {
        if (raw == null) {
            return "";
        }
        if (raw instanceof String) {
            String s = ((String) raw).trim();
            return s.isEmpty() ? "" : (s.startsWith("0x") ? s : ("0x" + s));
        }
        if (raw instanceof byte[]) {
            byte[] bytes = (byte[]) raw;
            return bytes.length == 0 ? "" : Numeric.toHexString(bytes);
        }
        return raw.toString();
    }

    /** Web3j decode 第二参数需要 List(TypeReference(Type))，不能与通配符列表混用。 */
    @SuppressWarnings("unchecked")
    private static TypeReference<Type> upcastRef(TypeReference<?> ref) {
        return (TypeReference<Type>) ref;
    }

    private static List<TypeReference<Type>> mintEventDecodeParams() {
        List<TypeReference<Type>> list = new ArrayList<>(2);
        list.add(upcastRef(new TypeReference<Utf8String>() {}));
        list.add(upcastRef(new TypeReference<Uint256>() {}));
        return list;
    }

    private static List<TypeReference<Type>> transferEventDecodeParams() {
        List<TypeReference<Type>> list = new ArrayList<>(3);
        list.add(upcastRef(new TypeReference<Utf8String>() {}));
        list.add(upcastRef(new TypeReference<Utf8String>() {}));
        list.add(upcastRef(new TypeReference<Uint256>() {}));
        return list;
    }

    private static final Event EVENT_MINT = new Event(
            "Mint",
            Arrays.asList(
                    new TypeReference<Utf8String>() {},
                    new TypeReference<Uint256>() {}));
    private static final Event EVENT_TRANSFER = new Event(
            "Transfer",
            Arrays.asList(
                    new TypeReference<Utf8String>() {},
                    new TypeReference<Utf8String>() {},
                    new TypeReference<Uint256>() {}));
    private static final String TOPIC_MINT = EventEncoder.encode(EVENT_MINT);
    private static final String TOPIC_TRANSFER = EventEncoder.encode(EVENT_TRANSFER);

    /**
     * 合约 Mint / Transfer 事件（本地节点从创世扫描；区块多时可能较慢）。
     */
    public List<Map<String, Object>> listMintTransferEvents(int limit) throws Exception {
        requireReady();
        if (limit <= 0) {
            return Collections.emptyList();
        }
        return readEvents(BigInteger.ZERO, latestBlock(), limit);
    }

    public BigInteger latestBlock() throws Exception {
        requireReady();
        if (blockchainProperties.isFisco()) return fiscoProvider.getObject().getBlockNumber().getBlockNumber();
        var response = web3jProvider.getObject().ethBlockNumber().send();
        if (response.hasError()) throw new IllegalStateException(response.getError().getMessage());
        return response.getBlockNumber();
    }

    public BigInteger indexableBlock() throws Exception {
        if (blockchainProperties.isFisco()) return latestBlock();
        var response = web3jProvider.getObject().ethGetBlockByNumber(DefaultBlockParameter.valueOf("finalized"), false).send();
        if (response.hasError() || response.getBlock() == null) throw new IllegalStateException("以太坊节点未返回已最终确认的区块");
        return response.getBlock().getNumber();
    }

    /** 索引器按完整区块读取，不按事件数截断。 */
    public List<Map<String, Object>> eventsInBlocks(long first, long last) throws Exception {
        return readEvents(BigInteger.valueOf(first), BigInteger.valueOf(last), Integer.MAX_VALUE);
    }

    private List<Map<String, Object>> readEvents(BigInteger first, BigInteger last, int limit) throws Exception {
        Web3j web3j = web3jProvider.getIfAvailable();
        List<Log> logs = new ArrayList<>();
        Map<BigInteger, Long> blockTsCache = new HashMap<>();
        if (blockchainProperties.isFisco()) {
            loadFiscoLogs(first, last, limit, logs, blockTsCache);
        } else {
            EthFilter filter = new EthFilter(DefaultBlockParameter.valueOf(first), DefaultBlockParameter.valueOf(last),
                    blockchainProperties.getContractAddress());
            filter.addOptionalTopics(TOPIC_MINT, TOPIC_TRANSFER);
            EthLog ethLog = web3j.ethGetLogs(filter).send();
            if (ethLog.hasError()) throw new IllegalStateException("eth_getLogs失败: " + ethLog.getError().getMessage());
            for (EthLog.LogResult<?> entry : ethLog.getLogs()) logs.add((Log) entry.get());
        }
        logs.sort(Comparator
                .comparing(Log::getBlockNumber, Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(Log::getLogIndex, Comparator.nullsFirst(Comparator.naturalOrder())));
        Collections.reverse(logs);
        if (logs.size() > limit) {
            logs = new ArrayList<>(logs.subList(0, limit));
        }

        List<Map<String, Object>> out = new ArrayList<>();
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")
                .withZone(ZoneId.of("Asia/Shanghai"));

        for (Log lg : logs) {
            Map<String, Object> row = new HashMap<>();
            row.put("txHash", lg.getTransactionHash());
            row.put("logIndex", lg.getLogIndex().intValueExact());
            row.put("blockNumber", lg.getBlockNumber() != null ? lg.getBlockNumber().toString() : "");
            String topic0 = lg.getTopics() != null && !lg.getTopics().isEmpty()
                    ? lg.getTopics().get(0) : "";

            long tsSec = 0L;
            if (lg.getBlockNumber() != null) {
                tsSec = blockTsCache.computeIfAbsent(lg.getBlockNumber(), bn -> {
                    try {
                        EthBlock blk = web3j.ethGetBlockByNumber(DefaultBlockParameter.valueOf(bn), false).send();
                        if (blk.getBlock() == null || blk.getBlock().getTimestamp() == null) {
                            return 0L;
                        }
                        return blk.getBlock().getTimestamp().longValue();
                    } catch (Exception e) {
                        log.warn("读取区块时间失败 {}", bn, e);
                        return 0L;
                    }
                });
            }
            if (tsSec > 0) {
                row.put("time", fmt.format(Instant.ofEpochSecond(tsSec)));
            } else {
                row.put("time", "—");
            }

            String dataHex = logDataToHex(lg.getData());
            if (!StringUtils.hasText(dataHex) || "0x".equalsIgnoreCase(dataHex.trim())) {
                row.put("type", "UNKNOWN");
                row.put("amount", "0");
                row.put("parties", "—");
                out.add(row);
                continue;
            }

            try {
                if (TOPIC_MINT.equalsIgnoreCase(topic0)) {
                    List<Type> decoded = FunctionReturnDecoder.decode(dataHex, mintEventDecodeParams());
                    if (decoded == null || decoded.size() < 2) {
                        throw new IllegalStateException("Mint 解码结果不足");
                    }
                    String to = decoded.get(0).getValue().toString();
                    BigInteger amt = (BigInteger) decoded.get(1).getValue();
                    row.put("type", "MINT");
                    row.put("toUser", to);
                    row.put("amount", amt.toString());
                    row.put("parties", "平台 → 用户 " + to);
                } else if (TOPIC_TRANSFER.equalsIgnoreCase(topic0)) {
                    List<Type> decoded = FunctionReturnDecoder.decode(dataHex, transferEventDecodeParams());
                    if (decoded == null || decoded.size() < 3) {
                        throw new IllegalStateException("Transfer 解码结果不足");
                    }
                    String from = decoded.get(0).getValue().toString();
                    String to = decoded.get(1).getValue().toString();
                    BigInteger amt = (BigInteger) decoded.get(2).getValue();
                    row.put("type", "TRANSFER");
                    row.put("fromUser", from);
                    row.put("toUser", to);
                    row.put("amount", amt.toString());
                    row.put("parties", "用户 " + from + " → 用户 " + to);
                } else {
                    row.put("type", "UNKNOWN");
                    row.put("amount", "0");
                    row.put("parties", "—");
                }
            } catch (Exception e) {
                log.warn("解析链上日志失败 tx={}", lg.getTransactionHash(), e);
                row.put("type", "PARSE_ERROR");
                row.put("amount", "0");
                row.put("parties", (dataHex.length() > 22 ? dataHex.substring(0, 22) + "…" : dataHex));
            }
            out.add(row);
        }
        return out;
    }

    public List<Map<String, Object>> listUserMintTransferEvents(String userId, int limit) throws Exception {
        requireReady();
        if (limit <= 0 || !StringUtils.hasText(userId)) {
            return Collections.emptyList();
        }
        List<Map<String, Object>> allEvents = listMintTransferEvents(limit * 2);
        
        List<Map<String, Object>> userEvents = new ArrayList<>();
        for (Map<String, Object> event : allEvents) {
            String type = (String) event.get("type");
            String parties = (String) event.get("parties");
            
            if ("MINT".equals(type)) {
                if (parties != null && parties.equals("平台 → 用户 " + userId)) {
                    Map<String, Object> copy = new HashMap<>(event);
                    copy.put("direction", "IN");
                    copy.put("counterparty", "平台");
                    copy.put("counterpartyName", "平台");
                    userEvents.add(copy);
                }
            } else if ("TRANSFER".equals(type)) {
                if (parties != null) {
                    String fromUserIdKey = "用户 ";
                    String toUserIdKey = " → 用户 ";
                    int fromStart = parties.indexOf(fromUserIdKey);
                    int toStart = parties.indexOf(toUserIdKey);
                    
                    if (fromStart != -1 && toStart != -1) {
                        String from = parties.substring(fromStart + fromUserIdKey.length(), toStart);
                        String to = parties.substring(toStart + toUserIdKey.length());
                        
                        if (userId.equals(from)) {
                            String counterparty = "platform".equalsIgnoreCase(to) ? "平台" : to;
                            Map<String, Object> copy = new HashMap<>(event);
                            copy.put("direction", "OUT");
                            copy.put("counterparty", counterparty);
                            copy.put("counterpartyName", getUserNameOrDefault(counterparty, counterparty));
                            userEvents.add(copy);
                        } else if (userId.equals(to)) {
                            String counterparty = "platform".equalsIgnoreCase(from) ? "平台" : from;
                            Map<String, Object> copy = new HashMap<>(event);
                            copy.put("direction", "IN");
                            copy.put("counterparty", counterparty);
                            copy.put("counterpartyName", getUserNameOrDefault(counterparty, counterparty));
                            userEvents.add(copy);
                        }
                    }
                }
            }
            
            if (userEvents.size() >= limit) {
                break;
            }
        }
        
        return userEvents;
    }

    public Map<String, Object> listUserMintTransferEventsPaged(String userId, int page, int pageSize) throws Exception {
        requireReady();
        if (pageSize <= 0 || !StringUtils.hasText(userId)) {
            Map<String, Object> empty = new HashMap<>();
            empty.put("total", 0);
            empty.put("page", page);
            empty.put("pageSize", pageSize);
            empty.put("totalPages", 0);
            empty.put("rows", Collections.emptyList());
            return empty;
        }
        int maxLimit = 2000;
        List<Map<String, Object>> allEvents = listUserMintTransferEvents(userId, maxLimit);
        
        int total = allEvents.size();
        int fromIndex = (page - 1) * pageSize;
        int toIndex = Math.min(fromIndex + pageSize, total);
        
        Map<String, Object> result = new HashMap<>();
        result.put("total", total);
        result.put("page", page);
        result.put("pageSize", pageSize);
        result.put("totalPages", (int) Math.ceil((double) total / pageSize));
        
        if (fromIndex >= total) {
            result.put("rows", Collections.emptyList());
        } else {
            result.put("rows", allEvents.subList(fromIndex, toIndex));
        }
        
        return result;
    }

    /** 从最新区块回扫；演示查询有明确上限，不能伪装成完整历史索引。 */
    private void loadFiscoLogs(BigInteger first, BigInteger current, int limit,List<Log> logs,Map<BigInteger,Long> timestamps) {
        org.fisco.bcos.sdk.v3.client.Client client=fiscoProvider.getObject();

        String contract = Numeric.cleanHexPrefix(blockchainProperties.getContractAddress());
        int scanned=0;
        while(current.compareTo(first)>=0 && logs.size()<limit) {
            if(++scanned>10000) throw new IllegalStateException("事件查询超过10000区块，请使用离线索引查询历史");
            org.fisco.bcos.sdk.v3.client.protocol.response.BcosBlock.Block block=client.getBlockByNumber(current,false,true).getBlock();
            if(block==null) throw new IllegalStateException("FISCO区块查询失败");
            timestamps.put(current,block.getTimestamp()/1000);
            int index=0;
            for(org.fisco.bcos.sdk.v3.client.protocol.response.BcosBlock.TransactionHash hash:block.getTransactionHashes()) {
                org.fisco.bcos.sdk.v3.model.TransactionReceipt receipt=client.getTransactionReceipt(hash.get(),false).getTransactionReceipt();
                if(receipt==null) throw new IllegalStateException("FISCO事件回执缺失");
                if(receipt.getStatus()!=0) continue;
                for(org.fisco.bcos.sdk.v3.model.TransactionReceipt.Logs entry:receipt.getLogEntries()) {
                    int logIndex=index++;
                    if(!contract.equalsIgnoreCase(Numeric.cleanHexPrefix(entry.getAddress())) || entry.getTopics()==null || entry.getTopics().isEmpty()) continue;
                    String topic=entry.getTopics().get(0);
                    if(!TOPIC_MINT.equalsIgnoreCase(topic)&&!TOPIC_TRANSFER.equalsIgnoreCase(topic)) continue;
                    Log event=new Log();event.setAddress(entry.getAddress());event.setTopics(entry.getTopics());event.setData(entry.getData());
                    event.setTransactionHash(hash.get());event.setBlockNumber(Numeric.encodeQuantity(current));event.setLogIndex(Numeric.encodeQuantity(BigInteger.valueOf(logIndex)));
                    logs.add(event);
                }
            }
            current=current.subtract(BigInteger.ONE);
        }
    }
}
