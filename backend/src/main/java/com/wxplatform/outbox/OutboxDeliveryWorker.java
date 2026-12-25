package com.wxplatform.outbox;

import com.wxplatform.collector.WercClient;
import com.wxplatform.config.WercProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Direct mode delivery: this backend posts approved messages to the local
 * WeRC. In cross-machine mode the Windows collector does it through
 * /api/ingest/outbox instead.
 */
@Component
public class OutboxDeliveryWorker {

    private static final Logger log = LoggerFactory.getLogger(OutboxDeliveryWorker.class);
    private static final int BATCH = 20;

    private final OutboxService outbox;
    private final WercClient wercClient;
    private final WercProperties properties;

    public OutboxDeliveryWorker(OutboxService outbox, WercClient wercClient, WercProperties properties) {
        this.outbox = outbox;
        this.wercClient = wercClient;
        this.properties = properties;
    }

    public boolean isAvailable() {
        return properties.isEnabled() && properties.isConfigured() && properties.isSendEnabled();
    }

    @Scheduled(initialDelayString = "${app.worker-initial-delay-ms:5000}", fixedDelay = 2000)
    public void deliver() {
        if (!isAvailable()) {
            return;
        }
        for (int i = 0; i < BATCH; i++) {
            OutboxService.Delivery delivery = outbox.claim(properties.getAccountId(), "direct", true);
            if (delivery == null) {
                return;
            }
            int status = 0;
            String body = "";
            try {
                WercClient.SendReply reply = wercClient.send(
                        delivery.path(), delivery.deliveryKey(), delivery.requestBody()).block();
                if (reply != null) {
                    status = reply.status();
                    body = reply.body();
                }
            } catch (RuntimeException e) {
                // Unreachable or timed out: retried later with the same key.
                log.warn("outbox item {} could not reach WeRC: {}", delivery.id(), e.getMessage());
            }
            outbox.report(delivery.id(), properties.getAccountId(), delivery.epoch(), status, body);
        }
    }

    /** 查询已提交消息的后续状态，直到有明确结果或超过一天。 */
    @Scheduled(initialDelayString = "${app.worker-initial-delay-ms:5000}", fixedDelay = 5000)
    public void check() {
        if (!isAvailable()) {
            return;
        }
        for (OutboxService.Check check : outbox.checks(properties.getAccountId())) {
            try {
                WercClient.SendReply reply = wercClient.sendStatus(check.operationId(), check.reconcile()).block();
                if (reply != null) {
                    outbox.reportCheck(check.id(), properties.getAccountId(), reply.status(), reply.body());
                }
            } catch (RuntimeException e) {
                log.warn("cannot check outbox item {}: {}", check.id(), e.getMessage());
            }
        }
    }
}
