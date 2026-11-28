package com.dtc.web;

import com.dtc.core.AuthService;
import com.dtc.core.Db;
import com.dtc.core.Env;
import com.dtc.core.Startup;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.web.context.WebServerInitializedEvent;
import org.springframework.context.ApplicationListener;
import org.springframework.stereotype.Component;

import java.net.Inet4Address;
import java.net.NetworkInterface;
import java.util.Collections;

/**
 * Before the port opens: wait for PostgreSQL, apply migrations, first-run
 * bootstrap (server.js start()). After it opens: print the addresses to use.
 */
@Component
public class StartupTasks implements SmartInitializingSingleton, ApplicationListener<WebServerInitializedEvent> {
    private final Db db;
    private final Env env;
    private final AuthService auth;
    private final AppPaths paths;

    public StartupTasks(Db db, Env env, AuthService auth, AppPaths paths) {
        this.db = db;
        this.env = env;
        this.auth = auth;
        this.paths = paths;
    }

    @Override
    public void afterSingletonsInstantiated() {
        try {
            Startup.run(db, env, auth, paths.nodeDbDir());
        } catch (Exception e) {
            throw new IllegalStateException("Failed to start server: " + e.getMessage(), e);
        }
    }

    @Override
    public void onApplicationEvent(WebServerInitializedEvent event) {
        int port = event.getWebServer().getPort();
        System.out.println("Design to Cost (Spring Boot) listening on http://localhost:" + port);
        System.out.println();
        System.out.println("  Open the app on this laptop : http://localhost:" + port);
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                ni.inetAddresses().filter(a -> a instanceof Inet4Address)
                        .forEach(a -> System.out.println("  Colleagues on office LAN    : http://" + a.getHostAddress() + ":" + port));
            }
        } catch (Exception ignore) {
            // addresses are only informational
        }
        System.out.println();
        System.out.println("  App file : " + paths.appHtml());
        System.out.println("  Keep this window open. Press Ctrl+C to stop.");
    }
}
