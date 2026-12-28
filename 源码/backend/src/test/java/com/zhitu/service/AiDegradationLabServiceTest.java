package com.zhitu.service;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * AI 降级实验探针单测：用真实本地 HTTP Server 验证 200 正常、503 服务不可用、Socket 读超时三类结果的真实分类。
 */
class AiDegradationLabServiceTest {

    @Test
    void probeChatOnceDistinguishesOk503AndTimeout() throws Exception {
        AiDegradationLabService svc = new AiDegradationLabService(null, null, null, null);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        StringBuilder path = new StringBuilder("/v1/ok");
        server.createContext("/v1/ok/chat/completions", ex -> write(ex, 200, "{\"choices\":[{\"message\":{\"content\":\"ok\"}}]}"));
        server.createContext("/v1/503/chat/completions", ex -> write(ex, 503, "{\"error\":\"down\"}"));
        server.createContext("/v1/timeout/chat/completions", ex -> {
            try { Thread.sleep(900); } catch (InterruptedException ignored) {}
            write(ex, 200, "{\"choices\":[{\"message\":{\"content\":\"late\"}}]}");
        });
        server.start();
        int port = server.getAddress().getPort();
        try {
            Map<String, Object> ok = svc.probeChatOnce("http://127.0.0.1:" + port + "/v1/ok", 1000);
            assertThat(ok.get("ok")).isEqualTo(true);
            assertThat(ok.get("httpStatus")).isEqualTo(200);

            Map<String, Object> s503 = svc.probeChatOnce("http://127.0.0.1:" + port + "/v1/503", 1000);
            assertThat(s503.get("ok")).isEqualTo(false);
            assertThat(s503.get("errorType")).isEqualTo("HTTP_503");

            Map<String, Object> to = svc.probeChatOnce("http://127.0.0.1:" + port + "/v1/timeout", 250);
            assertThat(to.get("ok")).isEqualTo(false);
            assertThat(to.get("timeoutHit")).isEqualTo(true);
            assertThat(to.get("errorType")).isEqualTo("TIMEOUT");
        } finally {
            server.stop(0);
        }
    }

    private static void write(com.sun.net.httpserver.HttpExchange ex, int code, String body) {
        try {
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(code, b.length);
            ex.getResponseBody().write(b);
            ex.close();
        } catch (Exception ignored) {}
    }
}
