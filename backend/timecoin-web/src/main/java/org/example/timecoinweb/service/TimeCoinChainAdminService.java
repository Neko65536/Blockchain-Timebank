package org.example.timecoinweb.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.pojo.User;
import org.example.timecoinweb.config.BlockchainProperties;
import org.example.timecoinweb.mapper.UserMapper;
import org.springframework.stereotype.Service;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 管理员时间币：聚合数据库用户与链上余额、事件。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TimeCoinChainAdminService {

    private final TimeCoinChainService timeCoinChainService;
    private final UserMapper userMapper;
    private final BalanceSnapshotStore snapshots;
    private final BlockchainProperties blockchainProperties;
    private final ChainEventIndexService eventIndex;

    public Map<String, Object> overview(int eventLimit) {
        Map<String, Object> out = new HashMap<>();
        List<User> allUsers = userMapper.selectForBalanceOverview();
        if (allUsers == null) {
            allUsers = new ArrayList<>();
        }
        out.put("registeredUsers", allUsers.size());

        if (!timeCoinChainService.isChainReady()) {
            out.put("ready", false);
            out.put("reason", timeCoinChainService.getNotReadyReason());
            out.put("totalCirculating", "0");
            out.put("holdersCount", 0);
            out.put("mintEventCount", 0L);
            out.put("transferEventCount", 0L);
            out.put("events", new ArrayList<>());
            out.put("users", buildUserRowsOffline(allUsers));
            return out;
        }

        out.put("ready", true);
        var snapshot = snapshots.latest().orElse(null);
        List<Map<String, Object>> userRows = new ArrayList<>();
        BigInteger sum = BigInteger.ZERO;
        int holders = 0;
        int missing = 0;
        int mismatches = 0;
        for (User user : allUsers) {
            Map<String, Object> row = baseUserRow(user);
            String id = String.valueOf(user.getId());
            row.put("chainUserId", id);
            var reading = snapshot == null ? null : snapshot.balances().get(id);
            if (reading == null) {
                row.put("coinBalance", null);
                row.put("dbBalance", String.valueOf(user.getCoinBalance() == null ? 0 : user.getCoinBalance()));
                missing++;
            } else {
                if (applyReading(row, reading)) mismatches++;
                BigInteger amount = new BigInteger(reading.chain());
                sum = sum.add(amount);
                if (amount.signum() > 0) holders++;
            }
            userRows.add(row);
        }
        out.put("users", userRows);
        out.put("balanceScanStartedAt", snapshot == null ? null : snapshot.startedAt().toString());
        out.put("balanceScanFinishedAt", snapshot == null ? null : snapshot.finishedAt().toString());
        out.put("unmeasuredUsers", missing);
        boolean complete = snapshot != null && missing == 0;
        out.put("totalCirculating", complete ? sum.toString() : null);
        out.put("holdersCount", complete ? holders : null);

        String platformId = blockchainProperties.getFeeRecipientUserId();
        if (platformId != null && !platformId.isEmpty()) {
            Map<String, Object> platform = new HashMap<>();
            platform.put("accountId", platformId);
            platform.put("username", "平台账户");
            if (snapshot != null && platformId.equals(snapshot.platformId()) && snapshot.platformBalance() != null) {
                if (applyReading(platform, snapshot.platformBalance())) mismatches++;
            } else {
                platform.put("coinBalance", null);
            }
            out.put("platformAccount", platform);
        }
        out.put("balanceMismatchCount", mismatches);

        List<Map<String, Object>> events;
        try {
            events = eventIndex.enabled() ? eventIndex.recent(eventLimit) : timeCoinChainService.listMintTransferEvents(eventLimit);
        } catch (Exception e) {
            log.warn("listMintTransferEvents 失败", e);
            events = new ArrayList<>();
            out.put("eventsError", e.getMessage());
        }
        out.put("events", events);
        long mints = events.stream().filter(m -> "MINT".equals(m.get("type"))).count();
        long transfers = events.stream().filter(m -> "TRANSFER".equals(m.get("type"))).count();
        out.put("mintEventCount", mints);
        out.put("transferEventCount", transfers);
        return out;
    }

    /** 对比同一轮采样时的数据库与链上值。 */
    private static boolean applyReading(Map<String, Object> row, BalanceSnapshotStore.Reading reading) {
        row.put("dbBalance", reading.db());
        row.put("coinBalance", reading.chain());
        boolean matched = reading.db().equals(reading.chain());
        row.put("balanceMatched", matched);
        if (!matched) row.put("balanceDiff", new BigInteger(reading.chain()).subtract(new BigInteger(reading.db())).toString());
        return !matched;
    }

    private static Map<String, Object> baseUserRow(User u) {
        Map<String, Object> row = new HashMap<>();
        row.put("id", u.getId());
        row.put("username", u.getUsername());
        row.put("email", u.getEmail() != null ? u.getEmail() : "");
        row.put("role", u.getRole());
        return row;
    }

    private static List<Map<String, Object>> buildUserRowsOffline(List<User> allUsers) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (User u : allUsers) {
            Map<String, Object> row = baseUserRow(u);
            row.put("chainUserId", String.valueOf(u.getId()));
            row.put("dbBalance", u.getCoinBalance() != null ? String.valueOf(u.getCoinBalance()) : "0");
            row.put("coinBalance", null);
            list.add(row);
        }
        return list;
    }
}
