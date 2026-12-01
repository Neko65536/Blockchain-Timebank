package org.example.timecoinweb.service;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.UUID;

/** N6：运维告警落表。卡单巡检与对账不一致统一入口，支持幂等与恢复。 */
@Service
@RequiredArgsConstructor
public class OpsAlertService {
    private final JdbcTemplate jdbc;

    /** 同一 (kind,ref) 未恢复时不重复告警；恢复过可重新告警。 */
    public void raise(String kind, String ref, String severity, String detail) {
        // 由(kind,ref)唯一键原子仲裁跨线程/跨实例竞争。未恢复时保留首次告警；
        // 恢复后原位重开，避免先查后插的竞态及删除造成的空窗。resolved必须最后更新。
        jdbc.update("insert into ops_alert(id,kind,ref,severity,detail,resolved,created_at) "
                        + "values(?,?,?,?,?,0,CURRENT_TIMESTAMP) on duplicate key update "
                        + "severity=case when resolved=1 then values(severity) else severity end,"
                        + "detail=case when resolved=1 then values(detail) else detail end,"
                        + "created_at=case when resolved=1 then CURRENT_TIMESTAMP else created_at end,"
                        + "resolved_at=null,resolved=0",
                UUID.randomUUID().toString(), kind, ref, severity, detail);
    }

    public void resolve(String kind, String ref) {
        jdbc.update("update ops_alert set resolved=1,resolved_at=CURRENT_TIMESTAMP where kind=? and ref=? and resolved=0",
                kind, ref);
    }

    public enum CheckStatus { COMPLETE, PENDING, FAILED }

    @org.springframework.transaction.annotation.Transactional
    public void recordReconciliation(String scope, CheckStatus status, int mismatches) {
        if (status == CheckStatus.COMPLETE) {
            resolve("RECONCILE_INCOMPLETE", scope);
        } else if (status == CheckStatus.FAILED) {
            raise("RECONCILE_INCOMPLETE", scope, "WARN", "对账未完成，详情见chain_reconcile_log");
        }
        if (mismatches > 0) {
            raise("RECONCILE_MISMATCH", scope, "CRITICAL", "账链不一致，差异明细见chain_reconcile_log");
        } else if (status == CheckStatus.COMPLETE) {
            resolve("RECONCILE_MISMATCH", scope);
        }
    }

    public List<java.util.Map<String, Object>> openAlerts(int limit) {
        return jdbc.queryForList("select kind,ref,severity,detail,created_at from ops_alert "
                + "where resolved=0 order by created_at desc limit ?", limit);
    }
}
