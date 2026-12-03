package com.xksystem.acceptance.driver005;

import com.xksystem.acceptance.d06.D06HttpConfiguration;
import com.xksystem.logistics.LogisticsApplication;
import com.xksystem.logistics.support.Driver005Database;
import java.util.List;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.MapPropertySource;

/** Test-classpath-only native-PG launcher; no normal application flag imports it. */
public final class Driver005E2eApplication {
    private Driver005E2eApplication() {}
    public static SpringApplication createApplication() {
        var database = Driver005Database.applicationProperties();
        var application = new SpringApplication(LogisticsApplication.class);
        // D06 remains a dispatcher-only fixture setup protocol; no M4 management providers are enabled.
        application.addPrimarySources(List.of(D06HttpConfiguration.class, Driver005HttpConfiguration.class));
        application.addInitializers(context -> context.getEnvironment().getPropertySources()
                .addFirst(new MapPropertySource("driver005-owned-native-database", database)));
        return application;
    }
    public static void main(String[] args) {
        for (String argument : args) if (argument.startsWith("--upms.command=")) {
            throw new IllegalArgumentException("005 acceptance launcher does not run account commands");
        }
        if (System.getenv("UPMS_COMMAND") != null) throw new IllegalArgumentException("005 acceptance launcher refuses account command environment input");
        createApplication().run(args);
    }
}
