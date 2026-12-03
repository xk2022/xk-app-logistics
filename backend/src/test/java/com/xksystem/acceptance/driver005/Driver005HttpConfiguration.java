package com.xksystem.acceptance.driver005;

import com.xksystem.logistics.tms.internal.Driver005Bridge;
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
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.context.NullSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfException;
import org.springframework.security.web.csrf.CsrfFilter;
import org.springframework.security.web.csrf.HttpSessionCsrfTokenRepository;
import tools.jackson.databind.json.JsonMapper;

/** Imported only by an explicit external test launcher/test class. */
@Configuration(proxyBeanMethods = false)
public class Driver005HttpConfiguration {
    @Bean public Driver005Bridge driver005Bridge(ApplicationContext context) { return Driver005Bridge.create(context); }
    @Bean public Driver005HttpController driver005Controller(Driver005Bridge bridge, JsonMapper json) {
        return new Driver005HttpController(bridge, json);
    }
    @Bean public Driver005ErrorRenderer driver005ErrorRenderer(JsonMapper json) { return new Driver005ErrorRenderer(json); }

    @Bean @Order(-1)
    public SecurityFilterChain driver005AcceptanceSecurity(HttpSecurity http, Driver005Bridge bridge,
            UpmsService service, SecurityResponses responses, HttpSessionCsrfTokenRepository csrf,
            ApplicationContext context) throws Exception {
        bridge.rules().requireDatabase();
        http.securityMatcher(request -> request.getServletPath().equals(Driver005ErrorRenderer.BASE)
                || request.getServletPath().startsWith(Driver005ErrorRenderer.BASE + "/"));
        http.formLogin(form -> form.disable()).httpBasic(basic -> basic.disable()).logout(logout -> logout.disable());
        http.requestCache(cache -> cache.disable());
        http.securityContext(security -> security.securityContextRepository(new NullSecurityContextRepository()));
        http.sessionManagement(session -> session.requireExplicitAuthenticationStrategy(true));
        http.csrf(config -> config.csrfTokenRepository(csrf)
                .csrfTokenRequestHandler(new HeaderOnlyCsrfRequestHandler(request -> true)));
        http.exceptionHandling(errors -> errors
                .authenticationEntryPoint((request, response, failure) -> responses.error(request, response, 401,
                        "UNAUTHENTICATED", "登入已失效，請重新登入"))
                .accessDeniedHandler((request, response, failure) -> responses.error(request, response, 403,
                        failure instanceof CsrfException ? "CSRF_INVALID" : "FORBIDDEN", "無權操作或安全驗證已失效")));
        http.authorizeHttpRequests(auth -> auth.anyRequest().hasRole("DRIVER"));
        http.addFilterBefore(new UpmsAuthenticationFilter(service, context.getBean("clock", Clock.class), responses), CsrfFilter.class);
        http.addFilterBefore(new UpmsAccessFilter(responses), AuthorizationFilter.class);
        return http.build();
    }
}
