package org.example.timecoinweb.agent;

import lombok.RequiredArgsConstructor;
import org.example.timecoinweb.service.BatchRewardService;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

import java.util.Map;

/** 老人确认预检提案后创建批量答谢作业，逐笔发放进度由结算链路记录。 */
@Service
@RequiredArgsConstructor
public class SettlementConfirmation {
    private final SettlementAgent agent;
    private final JdbcTemplate jdbc;
    private final BatchRewardService batches;
    private final PublishAgent audit;
    private final PlatformTransactionManager manager;

    public Object confirm(int actor, String id, int revision, boolean confirmed) {
        agent.requireElder(actor);
        if (!confirmed) throw new IllegalArgumentException("必须由老人明确确认答谢发放");
        return new TransactionTemplate(manager).execute(tx -> {
            var rows = jdbc.queryForList("select * from agent_settlement where id=? and owner_id=? for update", id, actor);
            if (rows.isEmpty()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "提案不存在");
            Map<String, Object> row = rows.get(0);
            if (((Number) row.get("revision")).intValue() != revision)
                throw new ResponseStatusException(HttpStatus.CONFLICT, "提案已变化，请重新核对");
            if ("CONFIRMED".equals(row.get("state")))
                return agent.read((String) row.get("result_json"));
            if (!"PREPARED".equals(row.get("state")))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "提案状态不允许发放");

            JsonNode proposal = agent.read((String) row.get("proposal"));
            if (!proposal.path("eligible").asBoolean(false))
                throw new ResponseStatusException(HttpStatus.CONFLICT, "预检未通过：活动未结束、无已签到志愿者或预算/余额不满足，不能发放");
            int activityId = proposal.path("activityId").intValue();
            if (!proposal.path("recipientIds").isArray())
                throw new ResponseStatusException(HttpStatus.CONFLICT, "此提案缺少确认名单，请重新预检");
            var recipients = new java.util.ArrayList<Integer>();
            proposal.path("recipientIds").forEach(value -> recipients.add(value.intValue()));
            String job = batches.submit(actor, activityId, recipients, proposal.path("rewardPerVolunteer").intValue());
            var result = Map.of("jobId", job);
            jdbc.update("update agent_settlement set state='CONFIRMED',result_json=? where id=?", agent.encode(result), id);
            audit.audit(id, actor, "HUMAN_CONFIRM_SETTLEMENT", "老人确认答谢；结果以逐笔结算状态为准");
            return result;
        });
    }
}
