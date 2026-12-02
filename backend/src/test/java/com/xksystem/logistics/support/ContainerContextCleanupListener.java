package com.xksystem.logistics.support;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.test.annotation.DirtiesContext.HierarchyMode;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.support.AbstractTestExecutionListener;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Close cached application resources before a class's database container stops.
 * These integration tests declare Testcontainers before SpringBootTest: JUnit's
 * reverse afterAll callback order therefore runs Spring's afterTestClass first.
 * Running last among Spring listeners lets their normal after-class work finish
 * before the cached server, persistence context and connection pool are closed.
 * This listener and its registration exist only on the test classpath.
 */
public final class ContainerContextCleanupListener extends AbstractTestExecutionListener {
    private static final Logger logger = LoggerFactory.getLogger(ContainerContextCleanupListener.class);

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public void afterTestClass(TestContext testContext) {
        if (AnnotatedElementUtils.hasAnnotation(testContext.getTestClass(), Testcontainers.class)
                && testContext.hasApplicationContext()) {
            testContext.markApplicationContextDirty(HierarchyMode.CURRENT_LEVEL);
            logger.info("Closed cached Testcontainers application context for {}", testContext.getTestClass().getName());
        }
    }
}
