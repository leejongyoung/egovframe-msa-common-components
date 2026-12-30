package egovframework.com.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import lombok.extern.slf4j.Slf4j;
import org.apache.hc.client5.http.auth.AuthScope;
import org.apache.hc.client5.http.auth.UsernamePasswordCredentials;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.impl.DefaultAuthenticationStrategy;
import org.apache.hc.client5.http.impl.async.HttpAsyncClientBuilder;
import org.apache.hc.client5.http.impl.auth.BasicCredentialsProvider;
import org.apache.hc.client5.http.impl.nio.PoolingAsyncClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpHost;
import org.apache.hc.core5.http.nio.ssl.TlsStrategy;
import org.apache.hc.core5.ssl.SSLContextBuilder;
import org.apache.hc.core5.util.Timeout;
import org.opensearch.client.json.jackson.JacksonJsonpMapper;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.transport.httpclient5.ApacheHttpClient5Transport;
import org.opensearch.client.transport.httpclient5.ApacheHttpClient5TransportBuilder;
import org.opensearch.client.transport.httpclient5.internal.Node;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Lazy;

import javax.net.ssl.SSLContext;
import java.net.URI;
import java.util.Arrays;
import java.util.LinkedHashSet;

/**
 * OpenSearch 클라이언트 설정
 */
@Configuration
@Slf4j
public class EgovSearchClient {

        @Value("${opensearch.protocol}")
        private String protocol;

        @Value("${opensearch.url}")
        private String url;

        @Value("${opensearch.port}")
        private int port;

        @Value("${opensearch.additional-hosts:}")
        private String additionalHosts;

        @Value("${opensearch.username}")
        private String username;

        @Value("${opensearch.password}")
        private String password;

        @Value("${opensearch.text.indexname}")
        private String textIndex;

        @Value("${opensearch.vector.indexname}")
        private String vectorIndex;

        @Value("${opensearch.search.response-timeout-ms}")
        private int responseTimeoutMs;

        @Value("${opensearch.search.deadline-ms}")
        private int searchDeadlineMs;

        @Value("${opensearch.tls.handshake-timeout-ms}")
        private long handshakeTimeoutMs;

        @Value("${opensearch.keystore.path:}")
        private String keystorePath;

        @Value("${opensearch.keystore.password:changeit}")
        private String keystorePassword;

        private HttpHost[] hosts() {
                HttpHost primary = new HttpHost(protocol, url, port);
                if (additionalHosts == null || additionalHosts.isBlank()) {
                        return new HttpHost[] { primary };
                }

                var hosts = new LinkedHashSet<HttpHost>();
                hosts.add(primary);
                for (String address : additionalHosts.split(",", -1)) {
                        URI endpoint = URI.create("//" + address.strip());
                        if (endpoint.getHost() == null || endpoint.getPort() < 1 || endpoint.getPort() > 65535
                                        || endpoint.getUserInfo() != null || !endpoint.getPath().isEmpty()
                                        || endpoint.getQuery() != null || endpoint.getFragment() != null) {
                                throw new IllegalArgumentException("opensearch.additional-hosts requires host:port entries");
                        }
                        hosts.add(new HttpHost(protocol, endpoint.getHost(), endpoint.getPort()));
                }
                return hosts.toArray(HttpHost[]::new);
        }

        @Bean
        @Lazy
        OpenSearchClient openSearchClient() throws Exception {
                log.info("=== OpenSearch Client Bean 초기화 시작 ===");

                if (responseTimeoutMs <= 0 || searchDeadlineMs <= 0) {
                        throw new IllegalArgumentException("opensearch.search.response-timeout-ms and deadline-ms must be positive");
                }
                final HttpHost[] hosts = hosts();
                log.info("OpenSearch 연결 대상: {}개", hosts.length);

                ObjectMapper objectMapper = new ObjectMapper();
                objectMapper.registerModule(new JavaTimeModule());
                objectMapper.disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);
                var mapper = new JacksonJsonpMapper(objectMapper);

                // SDK 기본 연결·응답 제한을 유지하고 gzip 해제와 재시도는 SDK에 맡깁니다.
                var http = HttpAsyncClientBuilder.create()
                                .setDefaultRequestConfig(RequestConfig.custom()
                                                .setConnectTimeout(Timeout.ofMilliseconds(ApacheHttpClient5TransportBuilder.DEFAULT_CONNECT_TIMEOUT_MILLIS))
                                                .setResponseTimeout(Timeout.ofMilliseconds(ApacheHttpClient5TransportBuilder.DEFAULT_RESPONSE_TIMEOUT_MILLIS))
                                                .build())
                                .setTargetAuthenticationStrategy(DefaultAuthenticationStrategy.INSTANCE)
                                .disableContentCompression()
                                .disableAutomaticRetries();
                var pool = PoolingAsyncClientConnectionManagerBuilder.create();
                if ("http".equalsIgnoreCase(protocol)) {
                        pool.setMaxConnPerRoute(ApacheHttpClient5TransportBuilder.DEFAULT_MAX_CONN_PER_ROUTE)
                                        .setMaxConnTotal(ApacheHttpClient5TransportBuilder.DEFAULT_MAX_CONN_TOTAL);
                } else {
                        configureTls(hosts, http, pool);
                }

                // 노드 제외 기록은 SDK 전송 객체마다 다르지만 연결 풀과 I/O 스레드는 공유합니다.
                var nodes = Arrays.stream(hosts).map(Node::new).toList();
                var client = http.setConnectionManager(pool.build()).build();
                var searches = new BoundedSearchClient(
                                () -> new ApacheHttpClient5Transport(client, new Header[0], nodes, mapper,
                                                null, null, null, null, false, false, false),
                                hosts.length, responseTimeoutMs, searchDeadlineMs, textIndex, vectorIndex);
                client.start();
                return searches;
        }

        private void configureTls(HttpHost[] hosts, HttpAsyncClientBuilder http,
                        PoolingAsyncClientConnectionManagerBuilder pool) throws Exception {

                if (handshakeTimeoutMs <= 0) {
                        throw new IllegalArgumentException("opensearch.tls.handshake-timeout-ms must be positive");
                }

                final BasicCredentialsProvider credentialsProvider = new BasicCredentialsProvider();
                final var credentials = new UsernamePasswordCredentials(username, password.toCharArray());
                for (HttpHost host : hosts) {
                        credentialsProvider.setCredentials(new AuthScope(host), credentials);
                }

                SSLContextBuilder sslContextBuilder = SSLContextBuilder.create();
                if (keystorePath != null && !keystorePath.isBlank()) {
                        sslContextBuilder.loadTrustMaterial(
                                new java.io.File(keystorePath),
                                keystorePassword.toCharArray());
                        log.info("SSLContext 생성 완료 (키스토어: {})", keystorePath);
                } else {
                        log.info("SSLContext 생성 완료 (JVM 기본 TrustStore 사용)");
                }
                final SSLContext sslContext = sslContextBuilder.build();

                final TlsStrategy tlsStrategy = ClientTlsStrategyBuilder.create()
                                .setSslContext(sslContext)
                                .build();
                pool.setTlsStrategy(tlsStrategy)
                                .setDefaultTlsConfig(TlsConfig.custom()
                                                .setHandshakeTimeout(Timeout.ofMilliseconds(handshakeTimeoutMs))
                                                .build());
                http.setDefaultCredentialsProvider(credentialsProvider);
        }
}
