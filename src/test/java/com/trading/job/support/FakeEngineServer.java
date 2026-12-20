package com.trading.job.support;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 【職責】假 Engine：在隨機埠回應 {@code POST /api/v1/orders}，狀態碼與 body 由測試指定，並記錄收到的 {@code Idempotency-Key}。
 * <p>【技巧】JDK 內建 {@link HttpServer}，不加任何測試依賴；讓真的 {@code EngineOrderReplayClient}（RestClient）走真 HTTP。
 * <p>【概念】要驗證「下游回 409＝已處理」這種 HTTP 語意，必須讓 client 真的收到 409，Mock Port 驗不到狀態碼對應。
 */
public final class FakeEngineServer implements AutoCloseable {

    private final HttpServer server;
    private final List<String> idempotencyKeys = new CopyOnWriteArrayList<>();
    private volatile int status = 201;
    private volatile String body = "{}";

    private FakeEngineServer(HttpServer server) {
        this.server = server;
    }

    /** 【職責】在 127.0.0.1 隨機埠啟動假 Engine。 */
    public static FakeEngineServer start() {
        try {
            HttpServer http = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            FakeEngineServer fake = new FakeEngineServer(http);
            http.createContext("/api/v1/orders", exchange -> {
                exchange.getRequestBody().readAllBytes();
                String key = exchange.getRequestHeaders().getFirst("Idempotency-Key");
                fake.idempotencyKeys.add(key == null ? "" : key);
                byte[] bytes = fake.body.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/json");
                exchange.sendResponseHeaders(fake.status, bytes.length);
                try (OutputStream os = exchange.getResponseBody()) {
                    os.write(bytes);
                }
            });
            http.start();
            return fake;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 【職責】指定下一次（之後每次）回應的狀態碼與 JSON body。 */
    public void respondWith(int httpStatus, String jsonBody) {
        this.status = httpStatus;
        this.body = jsonBody;
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** 收到的 Idempotency-Key（依到達順序）。 */
    public List<String> idempotencyKeys() {
        return idempotencyKeys;
    }

    public void reset() {
        idempotencyKeys.clear();
        status = 201;
        body = "{}";
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
