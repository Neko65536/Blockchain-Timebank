package org.example.timecoinweb.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.web3j.crypto.Credentials;
import org.web3j.protocol.Web3j;
import org.web3j.protocol.http.HttpService;

@Slf4j
@Configuration
@ConditionalOnProperty(name = "blockchain.backend", havingValue = "ethereum")
public class BlockchainConfig {

    @Bean
    @ConditionalOnProperty(name = "blockchain.enabled", havingValue = "true")
    public Web3j web3j(BlockchainProperties props,
                       @org.springframework.beans.factory.annotation.Value("${blockchain.rpc-connect-timeout-ms:2000}") long connectMs,
                       @org.springframework.beans.factory.annotation.Value("${blockchain.rpc-read-timeout-ms:3000}") long readMs,
                       @org.springframework.beans.factory.annotation.Value("${blockchain.rpc-call-timeout-ms:5000}") long callMs) {
        log.info("Blockchain RPC: {}", props.getRpcUrl());
        // 显式 RPC 超时：链节点挂起时快速失败，避免结算消费者线程长时间阻塞（OkHttp 默认 10s）
        okhttp3.OkHttpClient client = new okhttp3.OkHttpClient.Builder()
                .connectTimeout(java.time.Duration.ofMillis(connectMs))
                .readTimeout(java.time.Duration.ofMillis(readMs))
                .writeTimeout(java.time.Duration.ofMillis(readMs))
                .callTimeout(java.time.Duration.ofMillis(callMs))
                .build();
        return Web3j.build(new HttpService(props.getRpcUrl(), client));
    }

    @Bean
    @ConditionalOnProperty(name = "blockchain.enabled", havingValue = "true")
    public Credentials blockchainCredentials(BlockchainProperties props) {
        String pk = props.getPrivateKey();
        if (pk == null || pk.isBlank()) {
            throw new IllegalStateException("blockchain.enabled=true 但 blockchain.private-key 为空");
        }
        String normalized = pk.startsWith("0x") ? pk : "0x" + pk;
        return Credentials.create(normalized);
    }
}
