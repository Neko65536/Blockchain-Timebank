package org.example.timecoinweb.service;

import lombok.RequiredArgsConstructor;
import org.example.timecoinweb.config.BlockchainProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Optional;

@Service
@RequiredArgsConstructor
public class ChainEventIndexService {
    private final JdbcTemplate jdbc;
    private final TimeCoinChainService chain;
    private final BlockchainProperties props;
    private final TransactionTemplate transactions;

    @Value("${blockchain.event-index-blocks:256}")
    private int batchBlocks;

    private String scope() {
        return props.contractScope();
    }

    public record IndexedBatch(long firstBlock, long lastBlock, int eventCount) {}

    public int sync() throws Exception {
        return syncBatch().map(IndexedBatch::eventCount).orElse(0);
    }

    /** 仅提交游标和事件的实例返回本次覆盖区间，RPC位于事务外。 */
    public Optional<IndexedBatch> syncBatch() throws Exception {
        if (!props.isEnabled() || !chain.isChainReady()) return Optional.empty();
        if (batchBlocks < 1 || batchBlocks > 10000) throw new IllegalArgumentException("事件同步批次须为1到10000个区块");
        String scope = scope();
        jdbc.update("insert into chain_index_progress(scope_id,next_block) values(?,0) "
                + "on duplicate key update scope_id=values(scope_id)", scope);
        long first = jdbc.queryForObject("select next_block from chain_index_progress where scope_id=?", Long.class, scope);
        long last = Math.min(chain.indexableBlock().longValueExact(), first + batchBlocks - 1);
        if (last < first) return Optional.empty();
        var events = chain.eventsInBlocks(first, last);
        return transactions.execute(status -> {
            int moved = jdbc.update("update chain_index_progress set next_block=? where scope_id=? and next_block=?",
                    last + 1, scope, first);
            if (moved == 0) return Optional.empty();
            jdbc.batchUpdate("insert into chain_index_event(scope_id,block_number,log_index,tx_hash,event_type,event_time,amount,parties,from_user,to_user)"
                            + " values(?,?,?,?,?,?,?,?,?,?)", events, 256, (ps, event) -> {
                        ps.setString(1, scope);
                        ps.setLong(2, Long.parseLong((String) event.get("blockNumber")));
                        ps.setInt(3, (int) event.get("logIndex"));
                        ps.setString(4, (String) event.get("txHash"));
                        ps.setString(5, (String) event.get("type"));
                        ps.setString(6, (String) event.get("time"));
                        ps.setString(7, (String) event.get("amount"));
                        ps.setString(8, (String) event.get("parties"));
                        ps.setString(9, (String) event.get("fromUser"));
                        ps.setString(10, (String) event.get("toUser"));
                    });
            return Optional.of(new IndexedBatch(first, last, events.size()));
        });
    }

    public List<Map<String, Object>> query(int limit) {
        return recent(Math.clamp(limit, 1, 200)).stream().map(event -> {
            event.put("eventType", event.remove("type"));
            event.put("eventTime", event.remove("time"));
            return event;
        }).toList();
    }

    public boolean enabled() {
        return props.isEnabled() && props.isEventIndexEnabled();
    }

    private static final String EVENT_COLUMNS =
            "tx_hash as txHash,event_type as type,block_number as blockNumber,log_index as logIndex,event_time as time,amount,parties";
    private static final String NEWEST = " order by block_number desc,log_index desc";

    public List<Map<String, Object>> recent(int limit) {
        var rows = jdbc.queryForList("select " + EVENT_COLUMNS + " from chain_index_event where scope_id=?" + NEWEST + " limit ?",
                scope(), limit);
        rows.forEach(row -> row.put("blockNumber", row.get("blockNumber").toString()));
        return rows;
    }

    private static final String ACCOUNT_FILTER = " where scope_id=? and (from_user=? or to_user=?)";

    public List<Map<String, Object>> history(String account, int limit, long offset) {
        var rows = jdbc.queryForList("select " + EVENT_COLUMNS + ",from_user,to_user from chain_index_event"
                + ACCOUNT_FILTER + NEWEST + " limit ? offset ?", scope(), account, account, limit, offset);
        for (var row : rows) {
            row.put("blockNumber", row.get("blockNumber").toString());
            Object from = row.remove("from_user");
            Object to = row.remove("to_user");
            boolean outgoing = account.equals(from);
            Object other = outgoing ? to : from;
            row.put("direction", outgoing ? "OUT" : "IN");
            row.put("counterparty", other == null || "platform".equals(other) ? "平台" : other);
            row.put("counterpartyName", row.get("counterparty"));
        }
        var ids = rows.stream().map(r -> r.get("counterparty").toString())
                .filter(id -> id.matches("[1-9][0-9]{0,9}")).distinct().toList();
        if (!ids.isEmpty()) {
            var names = new java.util.HashMap<String,String>();
            String parameters = String.join(",", java.util.Collections.nCopies(ids.size(), "?"));
            // 仅加载当前页涉及的对手方。平台或其他非数字合约账户保留原标识。
            jdbc.query("select id,coalesce(nullif(name,''),username) from `user` where id in (" + parameters + ")",
                    rs -> { names.put(rs.getString(1), rs.getString(2)); }, ids.toArray());
            rows.forEach(row -> row.computeIfPresent("counterpartyName", (key, id) -> names.getOrDefault(id.toString(), id.toString())));
        }
        return rows;
    }

    @org.springframework.transaction.annotation.Transactional(readOnly = true)
    public Map<String, Object> historyPage(String account, int page, int size) {
        int safePage = Math.max(1, page);
        long total = jdbc.queryForObject("select count(*) from chain_index_event" + ACCOUNT_FILTER,
                Long.class, scope(), account, account);
        long indexedThrough = jdbc.queryForObject("select coalesce(max(next_block),0)-1 from chain_index_progress where scope_id=?",
                Long.class, scope());
        return Map.of("total", total, "page", safePage, "pageSize", size, "totalPages", Math.ceilDiv(total, size),
                "indexedThroughBlock", indexedThrough, "rows", history(account, size, (long) (safePage - 1) * size));
    }
}
