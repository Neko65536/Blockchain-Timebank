package org.example.timecoinweb.service;

import lombok.RequiredArgsConstructor;
import org.example.pojo.Activity;
import org.example.pojo.Vol;
import org.example.pojo.VolActivity;
import org.example.timecoinweb.config.BlockchainProperties;
import org.example.timecoinweb.mapper.ActivityMapper;
import org.example.timecoinweb.mapper.OldMapper;
import org.example.timecoinweb.mapper.VolMapper;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.ObjectMapper;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
public class BatchRewardService {
    private final JdbcTemplate jdbc;
    private final VolMapper volMapper;
    private final ActivityMapper activityMapper;
    private final OldMapper oldMapper;
    private final UserService userService;
    private final BlockchainProperties props;
    private final TransactionTemplate transactions;
    private final ObjectMapper json;

    @Transactional
    public String submit(Integer ownerId, Integer activityId, List<Integer> confirmedUsers, Integer confirmedReward) {
        Activity activity = activityMapper.lockById(activityId);
        if (activity == null) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "活动不存在");
        if (!Integer.valueOf(activity.getOldId()).equals(oldMapper.selectOldId(ownerId)))
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "只能答谢本人发布的活动");
        if (activity.getDate() == null || activity.getEnd() == null
                || LocalDateTime.now().isBefore(LocalDateTime.of(activity.getDate(), activity.getEnd())))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "活动尚未结束");

        var active = jdbc.queryForList("select j.job_id from batch_reward_job j where owner_id=? and activity_id=? "
                + "and state in ('QUEUED','RUNNING') and exists (select 1 from batch_reward_item i where i.job_id=j.job_id) limit 1",
                String.class, ownerId, activityId);
        if (!active.isEmpty()) {
            String id = active.getFirst();
            var items = jdbc.queryForList("select user_id,reward from batch_reward_item where job_id=?",id);
            var existingUsers = items.stream().map(item -> ((Number)item.get("user_id")).intValue()).toList();
            requireConfirmation(confirmedUsers, confirmedReward, existingUsers, ((Number)items.getFirst().get("reward")).intValue());
            return id;
        }

        List<Integer> pending = volMapper.selectUsers(activityId).stream()
                .filter(v -> Short.valueOf((short) 1).equals(v.getSign()) && !Short.valueOf((short) 1).equals(v.getStatus()))
                .map(Vol::getId).toList();
        if (pending.isEmpty()) throw new ResponseStatusException(HttpStatus.CONFLICT, "没有已签到且待答谢的志愿者");
        int max = props.getBatchRewardMaxVolunteers();
        if (max > 0 && pending.size() > max)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "待答谢人数超过单次上限 " + max);
        int reward = activity.getVolunteerReward() == null ? 0 : activity.getVolunteerReward();
        requireConfirmation(confirmedUsers, confirmedReward, pending, reward);
        long totalCost = (long) reward * pending.size();
        BigInteger cap = props.getBatchRewardTotalCap();
        if (cap != null && cap.signum() > 0 && BigInteger.valueOf(totalCost).compareTo(cap) > 0)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "批量答谢合计超过上限 " + cap);
        Long balance = jdbc.queryForObject("select coin_balance from `user` where id=?", Long.class, ownerId);
        if (balance == null || balance < totalCost)
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "余额不足，本次需 " + totalCost);

        String id = UUID.randomUUID().toString();
        jdbc.update("insert into batch_reward_job(job_id,owner_id,activity_id,state,total) values(?,?,?,'QUEUED',?)",
                id, ownerId, activityId, pending.size());
        jdbc.batchUpdate("insert into batch_reward_item(job_id,user_id,reward) values(?,?,?)",
                pending, 100, (ps, user) -> { ps.setString(1,id); ps.setInt(2,user); ps.setInt(3,reward); });
        return id;
    }

    private void requireConfirmation(List<Integer> confirmedUsers, Integer confirmedReward, List<Integer> pending, int reward) {
        if ((confirmedReward != null && confirmedReward != reward) || (confirmedUsers != null
                && (confirmedUsers.size() != pending.size() || !new java.util.HashSet<>(confirmedUsers).containsAll(pending))))
            throw new ResponseStatusException(HttpStatus.CONFLICT, "待答谢名单或金额已变化，请刷新后重新确认");
    }

    /** 每笔仅创建本地结算单，链上交易仍由结算Outbox消费。 */
    @Scheduled(fixedDelayString = "${settlement.batch-job-poll-ms:1000}", initialDelayString = "${settlement.batch-job-initial-ms:1000}")
    public void dispatch() {
        for (int count = 0; count < 20; count++) {
            try {
                if (!Boolean.TRUE.equals(transactions.execute(status -> processNext()))) return;
            } catch (RejectedItem rejected) {
                // 单笔业务事务已回滚。若其他实例已成功处理，条件更新不会覆盖其结果。
                transactions.executeWithoutResult(status -> finish(rejected.item, false, null, rejected.getMessage()));
            }
        }
    }

    private record Item(String job, int user, int reward) {}
    private static class RejectedItem extends RuntimeException {
        final Item item;
        RejectedItem(Item item, RuntimeException cause) { super(cause.getMessage(), cause); this.item = item; }
    }

    private boolean processNext() {
        var items = jdbc.query("select job_id,user_id,reward from batch_reward_item where state='PENDING' "
                + "order by created_at,job_id,user_id limit 1 for update skip locked",
                (rs,n) -> new Item(rs.getString(1),rs.getInt(2),rs.getInt(3)));
        if (items.isEmpty()) return false;
        var item = items.getFirst();
        var job = jdbc.queryForMap("select activity_id,owner_id from batch_reward_job where job_id=?", item.job());
        int activityId = ((Number) job.get("activity_id")).intValue();
        Activity activity = activityMapper.lockById(activityId);
        Map<String,Object> accepted;
        try {
            if (activity == null || (activity.getVolunteerReward() == null ? 0 : activity.getVolunteerReward()) != item.reward())
                throw new IllegalStateException("活动或答谢金额已变化，请重新确认");
            var change = new VolActivity();
            change.setUserId(item.user()); change.setActivityId(activityId); change.setStatus((short) 1);
            accepted = userService.updateVolActivity(change, ((Number) job.get("owner_id")).intValue());
        } catch (IllegalArgumentException | IllegalStateException rejected) {
            throw new RejectedItem(item, rejected);
        }
        finish(item, true, (String) accepted.get("settlementId"), null);
        return true;
    }

    private void finish(Item item, boolean accepted, String settlement, String reason) {
        int changed = jdbc.update("update batch_reward_item set state=?,settlement_id=?,reason=? where job_id=? and user_id=? and state='PENDING'",
                accepted ? "ACCEPTED" : "FAILED", settlement, reason, item.job(), item.user());
        if (changed == 0) return;
        jdbc.update("update batch_reward_job set state='RUNNING',done=done+?,failed=failed+? where job_id=?",
                accepted ? 1 : 0, accepted ? 0 : 1, item.job());
        jdbc.update("update batch_reward_job set state='DONE',finished_at=CURRENT_TIMESTAMP where job_id=? and done+failed=total",item.job());
    }

    @Transactional(readOnly = true)
    public Map<String,Object> progress(Integer actor, String jobId) {
        var jobs = jdbc.queryForList("select owner_id,total,done,failed,state,result_json from batch_reward_job where job_id=?",jobId);
        if (jobs.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "作业不存在");
        var job = jobs.getFirst();
        if (!actor.equals(job.get("owner_id"))) throw new ResponseStatusException(HttpStatus.FORBIDDEN, "无权查看他人作业");
        var view = new LinkedHashMap<String,Object>();
        view.put("jobId", jobId);
        for (String key : List.of("state","total","done","failed")) view.put(key, job.get(key));
        view.put("result", job.get("result_json"));
        var items = jdbc.queryForList("select user_id as userId,state,settlement_id as settlementId,reason from batch_reward_item where job_id=? order by user_id",jobId);
        view.put("items", items);
        if (!items.isEmpty()) {
            var failed = items.stream().filter(i -> "FAILED".equals(i.get("state"))).toList();
            view.put("result", failed.isEmpty() ? "{}" : json.writeValueAsString(failed));
        } else if (!"DONE".equals(job.get("state"))) {
            // 旧版本未保存确认名单，不能用当前报名表猜测并续发。
            view.put("state","REVIEW");
        }
        return view;
    }
}
