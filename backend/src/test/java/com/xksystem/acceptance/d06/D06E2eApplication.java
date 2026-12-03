package com.xksystem.acceptance.d06;

import com.xksystem.logistics.support.TmsE2eApplication;
import java.util.List;
import org.springframework.boot.SpringApplication;

/** Explicit acceptance-only external launcher, absent from the ordinary production JAR. */
public final class D06E2eApplication {
    private D06E2eApplication() {}
    public static SpringApplication createApplication() {
        SpringApplication application = TmsE2eApplication.createApplication();
        application.addPrimarySources(List.of(D06HttpConfiguration.class));
        return application;
    }
    public static void main(String[] args) {
        for (String argument : args) if (argument.startsWith("--upms.command=")) {
            throw new IllegalArgumentException("The D06 acceptance launcher does not run account commands");
        }
        createApplication().run(args);
    }
}
