package org.example.timecoinweb.schedule;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.timecoinweb.config.ShardRouting;
import org.example.timecoinweb.service.OpsAlertService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashSet;
import java.util.Map;

/** 按凭据创建时间检查未取得最终回执的交易，终态回执关闭对应告警。 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "blockchain.enabled", havingValue = "true")
public class StuckSubmissionTask {
    private static final int PAGE_SIZE = 100;
    private final NamedParameterJdbcTemplate jdbc;
    private final OpsAlertService alerts;
    private final ShardRouting routing;

    @org.springframework.beans.factory.annotation.Value("${blockchain.stuck-alert-minutes:30}")
    private long stuckMinutes;

    @Scheduled(fixedDelayString = "${blockchain.stuck-scan-ms:600000}", initialDelayString = "${blockchain.stuck-scan-ms:600000}")
    public void scan() {
        Timestamp cutoff = Timestamp.from(Instant.now().minusSeconds(stuckMinutes * 60));
        String range = routing.all("created_at");
        String after = "";
        while (true) {
            var rows = jdbc.query("select tx_hash,state,created_at from chain_submission where " + range
                            + " and state in ('PREPARED','SUBMITTED','PROCESSING') and created_at < :cutoff "
                            + "and tx_hash > :after order by tx_hash limit :size",
                    Map.of("cutoff", cutoff, "after", after, "size", PAGE_SIZE),
                    (rs, n) -> new Pending(rs.getString(1), rs.getString(2), rs.getTimestamp(3)));
            if (rows.isEmpty()) break;
            var hashes = rows.stream().map(Pending::hash).toList();
            var open = new HashSet<>(jdbc.queryForList("select ref from ops_alert where kind='STUCK_SUBMISSION' "
                    + "and resolved=0 and ref in (:hashes)", Map.of("hashes", hashes), String.class));
            for (Pending row : rows) {
                if (open.contains(row.hash())) continue;
                alerts.raise("STUCK_SUBMISSION", row.hash(), "WARN", "state=" + row.state() + ",createdAt=" + row.created());
                log.warn("链交易尚未取得最终回执 txHash={} state={}", row.hash(), row.state());
            }
            if (rows.size() < PAGE_SIZE) break;
            after = rows.getLast().hash();
        }
        resolveFinished(range);
    }

    private record Pending(String hash, String state, Timestamp created) {}

    private void resolveFinished(String range) {
        String after = "";
        while (true) {
            var open = jdbc.queryForList("select ref from ops_alert where kind='STUCK_SUBMISSION' and resolved=0 "
                            + "and ref > :after order by ref limit :size", Map.of("after", after, "size", PAGE_SIZE), String.class);
            if (open.isEmpty()) return;
            var finished = jdbc.queryForList("select tx_hash from chain_submission where " + range
                            + " and state in ('CONFIRMED','FAILED') and tx_hash in (:hashes)",
                    Map.of("hashes", open), String.class);
            for (String hash : finished) alerts.resolve("STUCK_SUBMISSION", hash);
            if (open.size() < PAGE_SIZE) return;
            after = open.getLast();
        }
    }
}
