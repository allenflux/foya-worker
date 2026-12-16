package com.foya.worker.web;

import com.foya.worker.Json;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;

@Configuration(proxyBeanMethods = false)
@Import(LoginPage.class)
public class SecurityModule {
    @Bean
    InMemoryUserDetailsManager administrators(@Value("${foya.admin.username}") String user,
                                              @Value("${foya.admin.password}") String password) {
        if (user.isBlank() || password.isBlank() || password.length() < 12
                || password.getBytes(StandardCharsets.UTF_8).length > 72)
            throw new IllegalStateException("请设置 FOYA_ADMIN_USER 和 FOYA_ADMIN_PASSWORD，密码至少 12 个字符且不超过 72 字节。");
        String hash = new BCryptPasswordEncoder().encode(password);
        return new InMemoryUserDetailsManager(User.withUsername(user).password("{bcrypt}" + hash).roles("ADMIN").build());
    }

    @Bean
    SecurityFilterChain httpSecurity(HttpSecurity http) throws Exception {
        // Login uses Spring's CSRF token. Legacy JSON writes require X-Requested-With and
        // same-origin validation in RequestPolicy before entering the security filter chain.
        http.csrf(csrf -> csrf.ignoringRequestMatchers("/api/**"))
                .requestCache(cache -> cache.disable())
                .formLogin(login -> login.loginPage("/login").defaultSuccessUrl("/", true)
                        .failureUrl("/login?error").permitAll())
                .logout(logout -> logout.logoutUrl("/api/logout")
                        .logoutSuccessHandler((req, res, auth) -> res.setStatus(204)))
                .httpBasic(Customizer.withDefaults())
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers(HttpMethod.GET, "/health", "/login.css", "/api/report", "/api/mappings",
                                "/api/task-workflows", "/api/task-workflows/details", "/api/tasks", "/api/tasks/statistics",
                                "/api/tasks/diagnostics", "/api/bernini/hourly", "/api/bernini/execution").permitAll()
                        .requestMatchers(HttpMethod.POST, "/api/tasks/lookup").permitAll()
                        .anyRequest().hasRole("ADMIN"))
                .exceptionHandling(errors -> errors.accessDeniedHandler((request, response, error) -> {
                    response.setStatus(403);
                    response.setContentType("application/json;charset=UTF-8");
                    Json.MAPPER.writeValue(response.getOutputStream(), RequestPolicy.error(request, 403, "登录信息已失效，请刷新页面后重试。"));
                }).authenticationEntryPoint((request, response, error) -> {
                    String path = request.getServletPath();
                    if (path.equals("/") || path.equals("/index.html")) {
                        response.sendRedirect("/login");
                        return;
                    }
                    response.setStatus(401);
                    response.setContentType("application/json;charset=UTF-8");
                    Json.MAPPER.writeValue(response.getOutputStream(), RequestPolicy.error(request, 401, "请先登录管理后台。"));
                }));
        return http.build();
    }
}
