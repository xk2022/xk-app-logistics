package com.xksystem.acceptance.d06;

import com.xksystem.logistics.tms.internal.D06ProductionBridge;
import com.xksystem.logistics.upms.internal.UpmsService;
import com.xksystem.logistics.upms.security.HeaderOnlyCsrfRequestHandler;
import com.xksystem.logistics.upms.security.SecurityResponses;
import com.xksystem.logistics.upms.security.UpmsAccessFilter;
import com.xksystem.logistics.upms.security.UpmsAuthenticationFilter;
import java.time.Clock;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;

/**
 * Explicitly imported test configuration outside the normal application scan.
 * No production profile, configuration property or normal-JAR switch loads it.
 */
@Configuration(proxyBeanMethods = false)
public class D06HttpConfiguration {
    @Bean
    public D06ProductionBridge d06ProductionBridge(ApplicationContext context) {
        Clock acceptanceClock = context.containsBean("d06AcceptanceClock")
                ? context.getBean("d06AcceptanceClock", Clock.class) : Clock.systemUTC();
        return D06ProductionBridge.create(context, acceptanceClock);
    }

    @Bean
    public D06HttpController d06HttpController(D06ProductionBridge bridge) {
        return new D06HttpController(bridge);
    }

    @Bean
    @Order(0)
    public SecurityFilterChain d06AcceptanceSecurity(HttpSecurity http, D06ProductionBridge bridge,
            UpmsService service, SecurityResponses responses, HttpSessionCsrfTokenRepository csrfTokens,
            ApplicationContext context) throws Exception {
        bridge.policies().requireDatabase();
        Clock authenticationClock = context.getBean("clock", Clock.class);
        // Only these five known acceptance paths; all other v2 traffic keeps the normal denyAll.
        http.securityMatcher(request -> request.getServletPath().matches(
                "/api/v2/tms/(?:tasks/[^/]+/(?:recommendations|dispatch-exceptions|dispatch-confirmations)"
                + "|dispatches/[^/]+/(?:reassign|revoke))"));
        http.formLogin(form -> form.disable()).httpBasic(basic -> basic.disable()).logout(logout -> logout.disable());
        http.requestCache(cache -> cache.disable());
        http.securityContext(security -> security.securityContextRepository(new NullSecurityContextRepository()));
        http.sessionManagement(session -> session.requireExplicitAuthenticationStrategy(true));
        http.csrf(csrf -> csrf.csrfTokenRepository(csrfTokens)
                .csrfTokenRequestHandler(new HeaderOnlyCsrfRequestHandler(request -> true)));
        http.exceptionHandling(errors -> errors
                .authenticationEntryPoint((request, response, failure) -> responses.error(request, response, 401,
                        "UNAUTHENTICATED", "登入已失效，請重新登入"))
                .accessDeniedHandler((request, response, failure) -> responses.error(request, response, 403,
                        failure instanceof CsrfException ? "CSRF_INVALID" : "FORBIDDEN", "無權操作或安全驗證已失效")));
        http.authorizeHttpRequests(auth -> auth
                .requestMatchers(HttpMethod.POST, "/api/v2/tms/tasks/*/dispatch-exceptions").hasRole("ADMIN")
                .anyRequest().hasAnyRole("ADMIN", "DISPATCHER"));
        http.addFilterBefore(new UpmsAuthenticationFilter(service, authenticationClock, responses), CsrfFilter.class);
        http.addFilterBefore(new UpmsAccessFilter(responses), AuthorizationFilter.class);
        return http.build();
    }
}
