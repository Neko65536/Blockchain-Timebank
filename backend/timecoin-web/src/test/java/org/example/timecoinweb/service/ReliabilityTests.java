package org.example.timecoinweb.service;

import org.example.timecoinweb.config.BlockchainProperties;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.dao.DuplicateKeyException;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.ArrayList;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** P1 专项：N6 运维告警幂等/恢复、N5 事件索引幂等、N7 默认后端为 fisco。 */
class ReliabilityTests {
    JdbcTemplate jdbc;

    @BeforeEach
    void setup() {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:rel" + UUID.randomUUID()
                + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1", "sa", "");
        new ResourceDatabasePopulator(
                new ClassPathResource("schema-h2.sql"),
                new ClassPathResource("schema-agent.sql")).execute(ds);
        jdbc = new JdbcTemplate(ds);
    }

    @Test
    void n7DefaultBackendIsFisco() {
        assertEquals("fisco", new BlockchainProperties().getBackend());
    }

    @Test
    void n6AlertIsIdempotentAndCanRecover() {
        OpsAlertService alerts = new OpsAlertService(jdbc);
        alerts.raise("STUCK_SUBMISSION", "0xabc", "WARN", "card");
        alerts.raise("STUCK_SUBMISSION", "0xabc", "WARN", "card again");
        assertEquals(1, jdbc.queryForObject("select count(*) from ops_alert where kind='STUCK_SUBMISSION' and resolved=0", Integer.class));
        assertEquals(1, alerts.openAlerts(10).size());
        alerts.resolve("STUCK_SUBMISSION", "0xabc");
        assertEquals(0, alerts.openAlerts(10).size());
        // 恢复后可重新告警
        alerts.raise("STUCK_SUBMISSION", "0xabc", "WARN", "new");
        assertEquals(1, alerts.openAlerts(10).size());
    }

    @Test
    void reconciliationKeepsOneIncidentUntilACompleteCleanRun() {
        var alerts = new OpsAlertService(jdbc);
        alerts.recordReconciliation("contract-a", OpsAlertService.CheckStatus.COMPLETE, 2);
        alerts.recordReconciliation("contract-a", OpsAlertService.CheckStatus.COMPLETE, 3);
        alerts.recordReconciliation("contract-a", OpsAlertService.CheckStatus.PENDING, 0);
        assertEquals(1, alerts.openAlerts(10).size());
        alerts.recordReconciliation("contract-a", OpsAlertService.CheckStatus.FAILED, 0);
        assertEquals(2, alerts.openAlerts(10).size());
        alerts.recordReconciliation("contract-b", OpsAlertService.CheckStatus.COMPLETE, 0);
        assertEquals(2, alerts.openAlerts(10).size());
        alerts.recordReconciliation("contract-a", OpsAlertService.CheckStatus.COMPLETE, 0);
        assertTrue(alerts.openAlerts(10).isEmpty());
    }

    @Test
    void stuckScanFindsBroadcastTransactionsAcrossPagesAndResolvesTerminalReceipts() {
        new ResourceDatabasePopulator(new ClassPathResource("schema-chain-submission.sql")).execute(jdbc.getDataSource());
        jdbc.update("""
                insert into chain_submission(request_key,scope_key,payload_hash,tx_hash,raw_tx,state,created_at)
                select concat('req',x),'scope','payload',concat('hash',x),'raw',
                       case when x=1 then 'PREPARED' else 'SUBMITTED' end,dateadd('HOUR',-1,current_timestamp)
                from system_range(1,101) as numbers(x)
                """);
        var task = new org.example.timecoinweb.schedule.StuckSubmissionTask(
                new org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate(jdbc),
                new OpsAlertService(jdbc), new org.example.timecoinweb.config.ShardRouting(jdbc));
        ReflectionTestUtils.setField(task, "stuckMinutes", 30L);
        task.scan();
        assertEquals(101, jdbc.queryForObject("select count(*) from ops_alert where resolved=0", Integer.class));
        jdbc.update("update chain_submission set state='CONFIRMED' where tx_hash='hash1'");
        jdbc.update("update chain_submission set state='FAILED' where tx_hash='hash99'");
        task.scan();
        assertEquals(List.of("hash1", "hash99"), jdbc.queryForList("select ref from ops_alert where resolved=1 order by ref", String.class));
    }

    @Test
    void concurrentAlertsCreateOnceAndReopenResolvedRow() throws Exception {
        int writers = 8;
        var barrier = new CyclicBarrier(writers);
        // Force all writers to reach the INSERT together (also reproduces the old check/insert race).
        JdbcTemplate simultaneous = new JdbcTemplate(jdbc.getDataSource()) {
            @Override public int update(String sql, Object... args) {
                if (sql.startsWith("insert into ops_alert")) {
                    try { barrier.await(10, TimeUnit.SECONDS); }
                    catch (Exception e) { throw new IllegalStateException(e); }
                }
                return super.update(sql, args);
            }
        };
        var alerts = new OpsAlertService(simultaneous);
        try (var pool = Executors.newFixedThreadPool(writers)) {
            String originalId = null;
            for (int round = 0; round < 2; round++) {
                String detail = "round-" + round;
                var futures = new ArrayList<Future<?>>();
                for (int i = 0; i < writers; i++) {
                    futures.add(pool.submit(() -> alerts.raise("RECONCILE_MISMATCH", "same-run", "CRITICAL", detail)));
                }
                for (var f : futures) f.get(15, TimeUnit.SECONDS);
                assertEquals(1, jdbc.queryForObject("select count(*) from ops_alert", Integer.class));
                var row = jdbc.queryForMap("select * from ops_alert");
                assertEquals(0, ((Number) row.get("resolved")).intValue());
                assertNull(row.get("resolved_at"));
                assertEquals(detail, row.get("detail"));
                if (originalId == null) originalId = (String) row.get("id");
                else assertEquals(originalId, row.get("id"));
                // A duplicate must not overwrite the first open alert.
                new OpsAlertService(jdbc).raise("RECONCILE_MISMATCH", "same-run", "WARN", "duplicate");
                assertEquals(detail, jdbc.queryForObject("select detail from ops_alert", String.class));
                if (round == 0) alerts.resolve("RECONCILE_MISMATCH", "same-run");
            }
        }
    }

    @Test
    void eventIndexAdvancesAcrossEmptyBlocksAndRetriesWholeFailedBatch() throws Exception {
        var props = new BlockchainProperties();
        props.setEnabled(true);
        props.setContractAddress("0x01");
        var chain = mock(TimeCoinChainService.class);
        var index = new ChainEventIndexService(jdbc, chain, props, new TransactionTemplate(
                new DataSourceTransactionManager(jdbc.getDataSource())));
        ReflectionTestUtils.setField(index, "batchBlocks", 2);
        when(chain.isChainReady()).thenReturn(true);
        when(chain.indexableBlock()).thenReturn(BigInteger.valueOf(3));
        var mint = Map.<String,Object>of("txHash","hash","type","MINT","blockNumber","3","logIndex",0,"amount","5","toUser","1");
        var transfer = Map.<String,Object>of("txHash","hash","type","TRANSFER","blockNumber","3","logIndex",1,"amount","2","fromUser","1","toUser","2");
        when(chain.eventsInBlocks(2,3))
                .thenReturn(List.of(mint,mint)).thenReturn(List.of(mint,transfer));

        assertEquals(0, index.sync()); // 区块0和1为空，游标也应推进。
        assertThrows(DuplicateKeyException.class, index::sync);
        assertTrue(index.query(10).isEmpty());
        assertEquals(new ChainEventIndexService.IndexedBatch(2, 3, 2), index.syncBatch().orElseThrow());
        assertEquals(List.of("TRANSFER", "MINT"), index.query(10).stream().map(e -> e.get("eventType")).toList());
        assertEquals(0, index.sync());
        var page = index.historyPage("1", 1, 1);
        assertEquals(2L, page.get("total"));
        assertEquals("OUT", index.history("1", 1, 0).getFirst().get("direction"));
        assertEquals("平台", index.history("1", 1, 1).getFirst().get("counterparty"));
        assertEquals(0L, index.historyPage("11", 1, 10).get("total"));
        props.setContractAddress("0x02");
        assertTrue(index.query(10).isEmpty());
    }

    @Test
    void n4JobProgressTableRoundTrip() {
        jdbc.update("insert into batch_reward_job(job_id,owner_id,activity_id,state,total) values(?,?,?,?,?)",
                "job-1", 1, 10, "QUEUED", 3);
        jdbc.update("update batch_reward_job set state='DONE',done=3,failed=0,result_json='{}' where job_id='job-1'");
        var row = jdbc.queryForMap("select state,done,failed from batch_reward_job where job_id='job-1'");
        assertEquals("DONE", row.get("STATE") == null ? row.get("state") : row.get("STATE"));
        assertEquals(3, ((Number) (row.get("DONE") == null ? row.get("done") : row.get("DONE"))).intValue());
    }
}
