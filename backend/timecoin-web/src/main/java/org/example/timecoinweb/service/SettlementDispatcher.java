package org.example.timecoinweb.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.example.timecoinweb.config.SettlementMessaging;
import org.springframework.amqp.AmqpRejectAndDontRequeueException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "settlement.mq-enabled", havingValue = "true")
public class SettlementDispatcher {
    private final JdbcTemplate jdbc;
    private final RabbitTemplate rabbit;
    private final SettlementService settlements;
    private final org.example.timecoinweb.config.ShardRouting routing;
    /** 每轮扫描的 outbox 批次大小，避免积压时吞吐受限。 */
    @org.springframework.beans.factory.annotation.Value("${settlement.dispatch-batch-size:100}") private int batchSize;

    /** confirm仅表示broker接收；未完成订单仍定期重投，覆盖发布后崩溃、broker恢复等窗口。 */
    @Scheduled(fixedDelayString = "${settlement.dispatch-ms:1000}", initialDelayString = "${settlement.dispatch-initial-ms:1000}")
    public void dispatch() {
        List<Delivery> due = jdbc.query("select o.order_id,o.created_at,o.send_count from settlement_outbox o join settlement_order s on s.id=o.order_id"+routing.bindingCondition()
                + "where "+routing.all("o.created_at")+" and "+routing.all("s.created_at")+" and o.next_send<=CURRENT_TIMESTAMP and ((s.state in ('PENDING','RETRY') and s.next_attempt<=CURRENT_TIMESTAMP) "
                + "or (s.state='PROCESSING' and s.lease_until<CURRENT_TIMESTAMP)) order by o.next_send limit ?",
                (rs, n) -> new Delivery(rs.getString("order_id"), rs.getTimestamp("created_at"), rs.getInt("send_count")), batchSize);
        for (Delivery delivery : due) {
            String id = delivery.id();
            try {
                // 用本行的分片键和数据库时钟抢占本轮发送。抢占后宕机也会在截止时重新可投。
                int delaySeconds = Math.min(300, 10 << Math.min(delivery.confirmations(), 5));
                int claimed = jdbc.update("update settlement_outbox set next_send=timestampadd(second,?,CURRENT_TIMESTAMP) "
                                + "where created_at=? and order_id=? and send_count=? and next_send<=CURRENT_TIMESTAMP",
                        delaySeconds, delivery.createdAt(), id, delivery.confirmations());
                if (claimed == 0) continue;
                publish(id);
                jdbc.update("update settlement_outbox set confirmed_at=CURRENT_TIMESTAMP,send_count=send_count+1 "
                                + "where created_at=? and order_id=? and send_count=?",
                        delivery.createdAt(), id, delivery.confirmations());
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                log.warn("结算消息尚未确认，outbox保留重试 orderId={}", id);
                // 停止本轮，避免broker故障期间每笔订单都阻塞调度线程。
                break;
            }
        }
    }

    private record Delivery(String id, Timestamp createdAt, int confirmations) {}

    public void publish(String id) throws Exception {
        CorrelationData correlation = new CorrelationData(UUID.randomUUID().toString());
        rabbit.convertAndSend(SettlementMessaging.EXCHANGE, SettlementMessaging.ROUTING_KEY, id, message -> {
            message.getMessageProperties().setMessageId(id);
            message.getMessageProperties().setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            return message;
        }, correlation);
        CorrelationData.Confirm confirmed = correlation.getFuture().get(3, TimeUnit.SECONDS);
        if (!confirmed.isAck() || correlation.getReturned() != null) throw new IllegalStateException("结算消息未可靠路由");
    }

    @RabbitListener(queues = SettlementMessaging.QUEUE, concurrency = "${settlement.consume-concurrency:1}")
    public void consume(Message message) {
        String id = new String(message.getBody(), StandardCharsets.UTF_8);
        try { UUID.fromString(id); }
        catch (IllegalArgumentException invalid) { throw new AmqpRejectAndDontRequeueException("无效结算编号"); }
        // AUTO ack在方法返回后发生。数据库不可用时抛异常进入DLQ，outbox仍会重新投递。
        settlements.process(id);
    }

    /** 死信告警：不重投、不自动恢复，仅记录供人工按 orderId 核查；正常兜底依赖 outbox 重投。 */
    @RabbitListener(queues = SettlementMessaging.QUEUE + ".dead")
    public void consumeDead(Message message) {
        String id = new String(message.getBody(), StandardCharsets.UTF_8);
        log.error("结算消息进入死信队列，需人工核查 orderId={}", id);
    }
}
