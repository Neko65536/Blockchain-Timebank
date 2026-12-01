package org.example.timecoinweb.schedule;

import org.example.timecoinweb.config.BlockchainProperties;
import org.fisco.bcos.sdk.v3.BcosSDK;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.*;
import org.springframework.stereotype.Component;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.*;
import jakarta.annotation.PreDestroy;

/** 合并区块通知，唤醒增量索引和对账。断线期间的区块由同一持久化游标追赶。 */
@Component
@ConditionalOnProperty(name="blockchain.backend",havingValue="fisco")
@ConditionalOnExpression("${blockchain.enabled:false}")
public class FiscoBlockReconcile implements ApplicationRunner {
    private static final org.slf4j.Logger log=org.slf4j.LoggerFactory.getLogger(FiscoBlockReconcile.class);
    private final BcosSDK sdk;
    private final BlockchainProperties properties;
    private final ChainEventIndexTask indexTask;
    private final AtomicBoolean pending=new AtomicBoolean();
    private final ScheduledExecutorService worker=Executors.newSingleThreadScheduledExecutor();
    public FiscoBlockReconcile(BcosSDK sdk, BlockchainProperties properties, ChainEventIndexTask indexTask) {
        this.sdk = sdk;
        this.properties = properties;
        this.indexTask = indexTask;
    }
    @Override public void run(ApplicationArguments arguments) {
        if (!properties.isEventIndexEnabled()) return;
        sdk.registerBlockNotifier(properties.getGroupId(),(group,height)->pending.set(true));
        worker.scheduleWithFixedDelay(()->{
            if(pending.getAndSet(false)) {
                try {indexTask.sync();} catch(Exception failure) {pending.set(true);log.warn("FISCO区块增量处理失败",failure);}
            }
        },5,5,TimeUnit.SECONDS);
    }
    @PreDestroy public void close() {worker.shutdownNow();}
}
