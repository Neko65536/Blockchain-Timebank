package org.example.timecoinweb.service;

import lombok.RequiredArgsConstructor;
import org.example.pojo.CompensationRecord;
import org.example.timecoinweb.config.BlockchainProperties;
import org.example.timecoinweb.config.ShardRouting;
import org.example.timecoinweb.mapper.CompensationMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.web3j.crypto.Hash;

import java.math.BigInteger;
import java.time.LocalDateTime;

/**
 * J5：违约补偿闭环。
 * 答谢后服务未履约 → 管理员创建追讨记录 → 链上从志愿者账户扣回时间币至老人账户 → 状态 1；
 * 扣回失败时保留待追讨状态并向管理员返回原因。已签发的交易按原凭据恢复。
 * 状态机 0(待追讨) → 1(已追讨)/2(平台核销)，终态不可重复处理，保证幂等。
 */
@Service
@RequiredArgsConstructor
public class CompensationService {
    private final CompensationMapper mapper;
    private final TimeCoinChainService chain;
    private final BlockchainProperties properties;
    private final JdbcTemplate jdbc;
    private final ShardRouting routing;

    private record Reward(int payer, int recipient, long amount, String hash) {}

    private Reward paidReward(int activity, int volunteer, boolean lock) {
        var rows = jdbc.query("select from_account,to_account,amount,tx_hash from chain_tx_log "
                        + "where biz_type='VOLUNTEER_REWARD' and biz_ref=? and tx_type='TRANSFER' "
                        + "and tx_hash is not null and tx_hash<>''" + (lock ? " for update" : ""),
                (rs, n) -> new Reward(Integer.parseInt(rs.getString(1)), Integer.parseInt(rs.getString(2)),
                        rs.getLong(3), rs.getString(4)), "activity:" + activity + ",vol:" + volunteer);
        if (rows.size() != 1) throw new IllegalStateException("未找到唯一的原答谢入账流水，请核查原交易");
        return rows.getFirst();
    }

    private long reserved(int activity, int volunteer, Reward paid) {
        return jdbc.queryForObject("select coalesce(sum(amount),0) from compensation_record "
                        + "where activity_id=? and volunteer_table_id=? and elder_user_id=? "
                        + "and (volunteer_user_id=? or volunteer_user_id is null) and status in (0,1)",
                Long.class, activity, volunteer, paid.payer(), paid.recipient());
    }

    @Transactional
    public CompensationRecord create(int activityId, int volunteerTableId, Integer volunteerUserId,
                                     int elderUserId, int amount) {
        return create(activityId, volunteerTableId, volunteerUserId, elderUserId, amount, null);
    }

    @Transactional
    public CompensationRecord create(int activityId, int volunteerTableId, Integer volunteerUserId,
                                     int elderUserId, int amount, String requestId) {
        if (amount <= 0) throw new IllegalArgumentException("追讨金额必须为正");
        if (requestId != null && !requestId.matches("[a-zA-Z0-9:_-]{8,100}"))
            throw new IllegalArgumentException("请求编号应为8至100位字母、数字、冒号、下划线或连字符");
        Reward paid = paidReward(activityId, volunteerTableId, true);
        if (paid.payer() != elderUserId || (volunteerUserId != null && paid.recipient() != volunteerUserId))
            throw new IllegalArgumentException("收付款人与原答谢流水不一致");
        String key = Hash.sha3String(paid.hash() + ":" + (requestId == null ? "amount:" + amount : "request:" + requestId));
        var previous = jdbc.queryForList("select record_id from compensation_request where request_key=?", Integer.class, key);
        if (!previous.isEmpty()) {
            CompensationRecord record = mapper.lockById(previous.getFirst());
            if (record.getAmount() != amount) throw new IllegalArgumentException("同一请求编号不能修改追讨金额");
            return record;
        }
        if (amount > paid.amount() - reserved(activityId, volunteerTableId, paid))
            throw new IllegalArgumentException("累计追讨金额超过原答谢实付金额");
        CompensationRecord record = new CompensationRecord();
        record.setActivityId(activityId);
        record.setVolunteerTableId(volunteerTableId);
        record.setVolunteerUserId(paid.recipient());
        record.setElderUserId(paid.payer());
        record.setAmount(amount);
        record.setStatus((short) 0);
        record.setCreateTime(LocalDateTime.now());
        record.setUpdateTime(LocalDateTime.now());
        mapper.insert(record);
        jdbc.update("insert into compensation_request(request_key,record_id) values(?,?)", key, record.getId());
        return record;
    }

    /**
     * 处理追讨：action=1 执行链上扣回（志愿者→老人），成功置 1；
     * action=2 平台核销置 2（不执行链上操作）。终态重复处理直接返回当前状态（幂等）。
     */
    @Transactional
    public short process(int id, short action) {
        CompensationRecord record = mapper.lockById(id);
        if (record == null) throw new IllegalStateException("追讨记录不存在");
        if (record.getStatus() != null && record.getStatus() != 0) {
            // 终态幂等：不重复扣回
            return record.getStatus();
        }
        if (action != 1 && action != 2) throw new IllegalArgumentException("action 必须为 1(追讨) 或 2(核销)");
        short next;
        if (action == 1) {
            if (!properties.isEnabled()) throw new IllegalStateException("区块链未启用，无法执行链上扣回");
            Reward paid = paidReward(record.getActivityId(), record.getVolunteerTableId(), false);
            if (record.getElderUserId() != paid.payer()
                    || (record.getVolunteerUserId() != null && record.getVolunteerUserId() != paid.recipient())
                    || reserved(record.getActivityId(), record.getVolunteerTableId(), paid) > paid.amount())
                throw new IllegalStateException("追讨记录的账户或累计金额与原答谢不符，请复核");
            try {
                chain.transfer(String.valueOf(paid.recipient()), String.valueOf(paid.payer()),
                        BigInteger.valueOf(record.getAmount()), "COMPENSATION", "compensation:" + id);
            } catch (Exception e) {
                throw new IllegalStateException("链上扣回失败，记录保持待追讨：" + e.getMessage(), e);
            }
            next = 1;
        } else {
            String key = Hash.sha3String("business:COMPENSATION:compensation:" + id);
            Integer submitted = jdbc.queryForObject("select count(*) from chain_submission where "
                    + routing.at("chain-request", key) + " and request_key=? and state<>'FAILED'", Integer.class, key);
            if (submitted > 0) throw new IllegalStateException("扣回交易已签发，请按原记录核实交易后完成追讨");
            next = 2;
        }
        mapper.updateStatus(id, next, LocalDateTime.now());
        return next;
    }
}
