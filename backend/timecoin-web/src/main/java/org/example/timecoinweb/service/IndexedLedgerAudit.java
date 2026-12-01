package org.example.timecoinweb.service;

import lombok.RequiredArgsConstructor;
import org.example.timecoinweb.config.BlockchainProperties;
import org.example.timecoinweb.config.ShardRouting;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.*;

/** 在同一数据库快照中，按已完成索引的区块核对链事件与入账流水。 */
@Service
@RequiredArgsConstructor
public class IndexedLedgerAudit {
    private static final int PAGE_SIZE = 256;
    private static final int DETAIL_LIMIT = 50;
    private final NamedParameterJdbcTemplate jdbc;
    private final BlockchainProperties properties;
    private final ShardRouting routing;

    @Value("${blockchain.stuck-alert-minutes:30}") private long stuckMinutes;

    public record Entry(String type, String from, String to, String amount) {
        boolean matches(Entry ledger) {
            return type.equals(ledger.type) && Objects.equals(amount, ledger.amount)
                    && Objects.equals(to, ledger.to) && ("MINT".equals(type) || Objects.equals(from, ledger.from));
        }
    }
    private record Event(long block, int ordinal, String hash, Entry entry) {}
    private static final Set<String> SETTLEMENT_TYPES =
            Set.of("ADMIN_MINT", "USER_TRANSFER", "ADMIN_TRANSFER", "PUBLISH_FEE", "VOLUNTEER_REWARD");
    private record Posting(String business, Entry money) {}
    private record Order(String id, String business, String state, Entry money) {}
    public record Issue(long block, int logIndex, String txHash, String reason, Entry event, Entry ledger) {}
    public record Result(String status, Long indexedThroughBlock, long awaitingLedger, int mismatchCount, List<Issue> examples) {}

    @Transactional(readOnly = true)
    public Result check() {
        if (!properties.isEventIndexEnabled()) return new Result("DISABLED", null, 0, 0, List.of());
        String scope = properties.contractScope();
        Long next = jdbc.queryForObject("select coalesce(max(next_block),0) from chain_index_progress where scope_id=:scope",
                Map.of("scope", scope), Long.class);
        if (next == 0) return new Result("WAITING_FOR_INDEX", null, 0, 0, List.of());
        return checkRange(scope, 0, next);
    }

    @Transactional(readOnly = true)
    public Result checkBatch(ChainEventIndexService.IndexedBatch batch) {
        return checkRange(properties.contractScope(), batch.firstBlock(), batch.lastBlock() + 1);
    }

    private Result checkRange(String scope, long first, long next) {
        var examples = new ArrayList<Issue>();
        int mismatches = 0;
        long awaiting = 0;
        Timestamp cutoff = Timestamp.from(Instant.now().minus(stuckMinutes, ChronoUnit.MINUTES));
        long block = first;
        int ordinal = -1;
        while (true) {
            var events = jdbc.query("select block_number,log_index,tx_hash,event_type,from_user,to_user,amount "
                            + "from chain_index_event where scope_id=:scope and block_number<:end and event_type in ('MINT','TRANSFER') "
                            + "and (block_number>:block or (block_number=:block and log_index>:ordinal)) "
                            + "order by block_number,log_index limit :size",
                    Map.of("scope", scope, "end", next, "block", block, "ordinal", ordinal, "size", PAGE_SIZE),
                    (rs, n) -> new Event(rs.getLong(1), rs.getInt(2), rs.getString(3),
                            new Entry(rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7))));
            if (events.isEmpty()) break;
            var hashes = events.stream().map(Event::hash).distinct().toList();
            Map<String, List<Posting>> ledger = new HashMap<>();
            jdbc.query("select tx_hash,tx_type,from_account,to_account,amount,biz_type from chain_tx_log where tx_hash in (:hashes)",
                    Map.of("hashes", hashes), rs -> {
                        ledger.computeIfAbsent(rs.getString(1), k -> new ArrayList<>())
                                .add(new Posting(rs.getString(6), new Entry(rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5))));
                    });
            Map<String, List<Order>> orders = new HashMap<>();
            jdbc.query("select tx_hash,id,biz_type,state,from_user,to_user,amount from settlement_order where "
                            + routing.all("created_at") + " and tx_hash in (:hashes)", Map.of("hashes", hashes), rs -> {
                        String business = rs.getString(3);
                        var money = new Entry("ADMIN_MINT".equals(business) ? "MINT" : "TRANSFER",
                                rs.getString(5), rs.getString(6), rs.getString(7));
                        orders.computeIfAbsent(rs.getString(1), k -> new ArrayList<>())
                                .add(new Order(rs.getString(2), business, rs.getString(4), money));
                    });
            var missing = hashes.stream().filter(hash -> !ledger.containsKey(hash)).toList();
            Set<String> pending = missing.isEmpty() ? Set.of() : new HashSet<>(jdbc.queryForList(
                    "select tx_hash from chain_submission where " + routing.all("created_at")
                            + " and tx_hash in (:hashes) and ledger_applied=0 and state in ('PREPARED','SUBMITTED','CONFIRMED') "
                            + "and created_at>=:cutoff", Map.of("hashes", missing, "cutoff", cutoff), String.class));
            for (Event event : events) {
                var entries = ledger.getOrDefault(event.hash, List.of());
                var linked = orders.getOrDefault(event.hash, List.of());
                if (pending.contains(event.hash) && linked.isEmpty()) {
                    awaiting++;
                    continue;
                }
                String reason = discrepancy(event.entry, entries, linked);
                if (reason == null) continue;
                mismatches++;
                if (examples.size() < DETAIL_LIMIT) {
                    examples.add(new Issue(event.block, event.ordinal, event.hash, reason, event.entry,
                            entries.size() == 1 ? entries.getFirst().money : null));
                }
            }
            if (events.size() < PAGE_SIZE) break;
            block = events.getLast().block;
            ordinal = events.getLast().ordinal;
        }
        return new Result("INDEXED_BLOCKS", next - 1, awaiting, mismatches, examples);
    }

    private static String discrepancy(Entry event, List<Posting> postings, List<Order> orders) {
        if (postings.isEmpty()) return "缺少入账流水";
        if (postings.size() > 1) return "重复入账流水";
        var posting = postings.getFirst();
        if (!event.matches(posting.money)) return "入账要素不符";
        if (orders.isEmpty()) {
            return posting.business != null && SETTLEMENT_TYPES.contains(posting.business)
                    ? "业务流水缺少关联结算单，请核查原订单或历史直付记录" : null;
        }
        if (orders.size() > 1) return "同一交易关联多笔结算单";
        var order = orders.getFirst();
        if (!"SUCCEEDED".equals(order.state) || !order.business.equals(posting.business) || !event.matches(order.money))
            return "结算单状态或收付要素不符：" + order.id;
        return null;
    }
}
