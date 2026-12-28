package org.rx.util.rss;

import org.junit.jupiter.api.Test;
import org.rx.net.Sockets;
import org.rx.net.http.HttpClient;
import org.rx.net.http.HttpServer;
import org.rx.net.http.HttpServerConfig;
import org.rx.util.Lazy;

import java.net.InetSocketAddress;
import java.net.ServerSocket;

import static org.junit.jupiter.api.Assertions.*;

class RssServerStartupTest {
    @Test
    void firstHfRequestCreatesClientOffEventLoop() throws Exception {
        InetSocketAddress address;
        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            address = (InetSocketAddress) socket.getLocalSocketAddress();
        }
        String base = "http://127.0.0.1:" + address.getPort();
        Lazy<HttpClient> hfClient = new Lazy<>(() -> {
            assertFalse(Sockets.isEventLoopThread());
            return new HttpClient();
        });
        try (HttpServer server = new HttpServer(address.getPort(), false, new HttpServerConfig().setBindAddress(address));
             HttpClient caller = new HttpClient()) {
            RssServer.registerHttpRoutes(server, hfClient);
            try (HttpClient.Response direct = caller.get(base + "/getPublicIp")) {
                assertTrue(direct.bodyAsString().contains("127.0.0.1"));
                assertFalse(hfClient.isValueCreated());
            }
            server.requestMapping("/data", (request, response) -> response.jsonBody("{\"ok\":true}"));
            try (HttpClient.Response forwarded = caller.get(base + "/hf?fu=" + base + "/data")) {
                assertEquals("{\"ok\":true}", forwarded.bodyAsString());
                assertTrue(hfClient.isValueCreated());
            }
        } finally {
            if (hfClient.isValueCreated()) {
                hfClient.getValue().close();
            }
        }
    }
}
