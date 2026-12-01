package org.example.timecoinweb.schedule;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.timecoinweb.config.BlockchainProperties;
import org.example.timecoinweb.service.ChainEventIndexService;
import org.example.timecoinweb.service.IndexedLedgerAudit;
import org.example.timecoinweb.service.OpsAlertService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/** N5：后台定时同步链上事件到离线索引，用户查询只读索引。 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "blockchain.enabled", havingValue = "true")
public class ChainEventIndexTask {
    private final ChainEventIndexService index;
    private final BlockchainProperties props;
    private final IndexedLedgerAudit audit;
    private final OpsAlertService alerts;

    @Scheduled(fixedDelayString = "${blockchain.event-index-ms:300000}", initialDelayString = "${blockchain.event-index-initial-ms:10000}")
    public synchronized void sync() throws Exception {
        if (!props.isEventIndexEnabled()) return;
        var committed = index.syncBatch();
        if (committed.isEmpty() || committed.get().eventCount() == 0) return;
        var batch = committed.get();
        log.info("区块{}至{}新增{}条链上事件", batch.firstBlock(), batch.lastBlock(), batch.eventCount());
        if (!props.isReconcileEnabled()) return;
        var result = audit.checkBatch(batch);
        if (result.mismatchCount() > 0) {
            String detail = "区块" + batch.firstBlock() + "至" + batch.lastBlock() + "发现"
                    + result.mismatchCount() + "项差异，示例交易：" + result.examples().getFirst().txHash();
            alerts.raise("RECONCILE_MISMATCH", props.contractScope(), "CRITICAL", detail);
            log.warn("{}", detail);
        }
    }
}
