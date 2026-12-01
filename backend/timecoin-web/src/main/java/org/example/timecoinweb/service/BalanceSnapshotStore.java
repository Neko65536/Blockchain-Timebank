package org.example.timecoinweb.service;

import lombok.RequiredArgsConstructor;
import org.example.timecoinweb.config.BlockchainProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.web3j.crypto.Hash;
import tools.jackson.databind.ObjectMapper;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/** 只保留每个链/合约最近一轮已完成的余额采样。整轮发布，避免总览混用不同轮次。 */
@Service
@RequiredArgsConstructor
public class BalanceSnapshotStore {
    public record Reading(String db, String chain) {}
    public record Snapshot(LocalDateTime startedAt, LocalDateTime finishedAt, Map<String, Reading> balances,
                           String platformId, Reading platformBalance) {}

    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final BlockchainProperties properties;

    private String scope() {
        return Hash.sha3String(String.join(":", properties.getBackend(), properties.getExpectedChainId(),
                properties.getGroupId(), properties.getContractAddress().toLowerCase(Locale.ROOT)));
    }

    public void publish(Snapshot snapshot) {
        jdbc.update("insert into chain_balance_snapshot(scope_id,started_at,snapshot_json) values(?,?,?) "
                        + "on duplicate key update snapshot_json=case when values(started_at)>started_at "
                        + "then values(snapshot_json) else snapshot_json end,started_at=greatest(started_at,values(started_at))",
                scope(), Timestamp.valueOf(snapshot.startedAt()), json.writeValueAsString(snapshot));
    }

    public Optional<Snapshot> latest() {
        return jdbc.queryForList("select snapshot_json from chain_balance_snapshot where scope_id=?", String.class, scope())
                .stream().findFirst().map(value -> json.readValue(value, Snapshot.class));
    }
}
