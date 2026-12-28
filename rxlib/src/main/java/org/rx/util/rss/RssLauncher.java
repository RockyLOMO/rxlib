package org.rx.util.rss;

import lombok.extern.slf4j.Slf4j;
import org.rx.codec.NativeCrypto;
import org.rx.core.Reflects;
import org.rx.core.Sys;
import org.rx.diagnostic.DiagnosticMonitor;

import java.util.Map;

import static org.rx.core.Extends.eq;

@Slf4j
public final class RssLauncher {
    private RssLauncher() {}

    static void bootstrapRuntime() throws ClassNotFoundException {
        Class.forName(Sys.class.getName());
        NativeCrypto.warmup();
        DiagnosticMonitor.startDefaultIfEnabled();
    }

    public static void main(String[] args) {
        try {
            bootstrapRuntime();

            Map<String, String> options = Sys.mainOptions(args);
            Integer port = Reflects.convertQuietly(options.get("port"), Integer.class);
            if (port == null || port < 0 || port > 65535) {
                log.info("Invalid port arg");
                return;
            }

            RssLinux.tuneRmem();
            String mode = options.get("shadowMode");
            if (eq(mode, "1")) {
                RssServer.launch(options, port);
                return;
            }
            RssClient.launch(options, port);
        } catch (Throwable e) {
            log.error("Main error", e);
            System.exit(-1);
        }
    }
}
