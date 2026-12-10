package com.btctech.mailapp.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;

import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.core.Ordered;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;

import java.util.Arrays;
import java.util.List;

@Slf4j
@Configuration
@EnableWebSecurity
@RequiredArgsConstructor
public class SecurityConfig {

    private final JwtFilter jwtFilter;

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .csrf(csrf -> csrf.disable())
                .cors(cors -> cors.configurationSource(corsConfigurationSource()))
                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
                .authorizeHttpRequests(auth -> auth
                        // CORS preflight OPTIONS requests must always be permitted
                        .requestMatchers(org.springframework.http.HttpMethod.OPTIONS, "/**").permitAll()
                        // Public endpoints (no authentication)
                        .requestMatchers("/api/users/profile-picture/**").permitAll()
                        .requestMatchers("/api/auth/register", "/api/auth/login", "/api/auth/login/**", "/api/auth/refresh", "/api/auth/forgot-password/**", "/api/auth/reset-password", "/api/auth/username-suggestions", "/api/auth/child/**", "/api/auth/system-status", "/api/auth/appeal", "/api/auth/verify-business", "/api/auth/send-mobile-otp", "/api/auth/verify-mobile-otp", "/api/auth/fetch-gstins").permitAll()
                        .requestMatchers("/api/verification/status/**", "/api/verification/webhook").permitAll()
                        .requestMatchers("/api/oauth/token", "/api/oauth/check-session", "/api/oauth/introspect", "/api/oauth/revoke", "/api/oauth/events", "/api/oauth/client/**").permitAll() // ✅ OAuth endpoints
                        .requestMatchers("/api/webhooks/incoming-mail").permitAll() // ✅ Webhook
                        .requestMatchers("/api/mail/read-receipt/*/status").permitAll() // Read receipt delivery status update
                        .requestMatchers("/api/mail/public/send", "/api/mail/public/schedule", "/api/mail/public/schedule/**").permitAll() // ✅ Public email sending/scheduling
                        .requestMatchers("/", "/index.html", "/error").permitAll()
                        .requestMatchers(
                                "/swagger-ui/**",
                                "/v3/api-docs/**",
                                "/swagger-resources/**",
                                "/webjars/**",
                                "/ws",
                                "/ws/**"
                        ).permitAll()

                        // Protected endpoints (require JWT)
                        .requestMatchers("/api/admin/**").authenticated() // ✅ Admin API
                        .requestMatchers("/api/oauth/authorize").authenticated() // ✅ Protected authorize
                        .requestMatchers("/api/emails/**").authenticated()
                        .requestMatchers("/api/mail/**").authenticated()
                        .requestMatchers("/api/chat/**").authenticated() // ✅ Added for chat system
                        .requestMatchers("/api/templates/**").authenticated() // ✅ Added for custom email templates
                        .requestMatchers("/api/blocked-contacts/**").authenticated() // ✅ Blocked contacts API
                        .requestMatchers("/api/casbox/**").authenticated()
                        .requestMatchers("/api/contact-aliases/**").authenticated()
                        .requestMatchers("/api/connections/**").authenticated()
                        .requestMatchers("/api/labels/**").authenticated()

                        // Any other request requires authentication
                        .anyRequest().authenticated())
                .exceptionHandling(ex -> ex
                        .authenticationEntryPoint((request, response, authException) -> {
                            boolean hasAuth = request.getHeader("Authorization") != null || request.getHeader("authorization") != null;
                            log.error("[AUTH DIAGNOSTIC] ✗ 401 UNAUTHORIZED for URI: {} | Method: {} | Auth Header Present: {} | Message: {}", 
                                    request.getRequestURI(), request.getMethod(), hasAuth, authException.getMessage());
                            
                            // Explicitly set CORS headers so browser clients receive proper CORS headers on 401 rejection
                            String origin = request.getHeader("Origin");
                            if (origin != null && !origin.trim().isEmpty()) {
                                response.setHeader("Access-Control-Allow-Origin", origin);
                                response.setHeader("Access-Control-Allow-Credentials", "true");
                                response.setHeader("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, PATCH, OPTIONS");
                                response.setHeader("Access-Control-Allow-Headers", "*");
                            }

                            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                            response.setContentType("application/json");
                            response.setCharacterEncoding("UTF-8");
                            String cleanMsg = authException.getMessage() != null ? authException.getMessage().replace("\"", "\\\"") : "Authentication required";
                            response.getWriter().write("{\"success\":false,\"message\":\"Unauthorized: " + cleanMsg + "\"}");
                            response.getWriter().flush();
                        })
                        .accessDeniedHandler((request, response, accessDeniedException) -> {
                            log.error("[AUTH DIAGNOSTIC] ✗ 403 ACCESS DENIED for URI: {} | Message: {}", 
                                    request.getRequestURI(), accessDeniedException.getMessage());
                            
                            String origin = request.getHeader("Origin");
                            if (origin != null && !origin.trim().isEmpty()) {
                                response.setHeader("Access-Control-Allow-Origin", origin);
                                response.setHeader("Access-Control-Allow-Credentials", "true");
                                response.setHeader("Access-Control-Allow-Methods", "GET, POST, PUT, DELETE, PATCH, OPTIONS");
                                response.setHeader("Access-Control-Allow-Headers", "*");
                            }

                            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
                            response.setContentType("application/json");
                            response.setCharacterEncoding("UTF-8");
                            String cleanMsg = accessDeniedException.getMessage() != null ? accessDeniedException.getMessage().replace("\"", "\\\"") : "Access denied";
                            response.getWriter().write("{\"success\":false,\"message\":\"Access Denied: " + cleanMsg + "\"}");
                            response.getWriter().flush();
                        })
                )
                .addFilterBefore(jwtFilter, UsernamePasswordAuthenticationFilter.class);

        return http.build();
    }

    @Bean
    public CorsConfigurationSource corsConfigurationSource() {
        CorsConfiguration configuration = new CorsConfiguration();

        // ✅ Explicit allowed origin patterns for production and local development
        configuration.setAllowedOriginPatterns(List.of(
            "https://www.bnxmail.com",
            "https://bnxmail.com",
            "https://api.bnxmail.com",
            "https://admin.bnxmail.com",
            "https://www.b2auth.com",
            "https://b2auth.com",
            "https://cliks.beta-softnet.com",
            "https://www.cliks.beta-softnet.com",
            "http://cliks.beta-softnet.com",
            "https://test-cliks.beta-softnet.com",
            "http://test-cliks.beta-softnet.com",
            "https://cliksbusiness.com",
            "https://www.cliksbusiness.com",
            "https://test.cliksbusiness.com",
            "http://test.cliksbusiness.com",
            "http://cliksbusiness.com",
            "http://www.cliksbusiness.com",
            "https://*.cliksbusiness.com",
            "http://*.cliksbusiness.com",
            "https://account.beta-softnet.com",
            "https://accounts.beta-softnet.com",
            "https://fmvoaakg7zuldeooykytuirq.151.185.41.212.sslip.io",
            "http://fmvoaakg7zuldeooykytuirq.151.185.41.212.sslip.io",
            "https://t2da8odkjkrmgtktzvcjidwy.151.185.41.212.sslip.io",
            "http://t2da8odkjkrmgtktzvcjidwy.151.185.41.212.sslip.io",
            "https://z8m99lkvh7u6ncfsumfwcrdl.151.185.32.189.sslip.io",
            "http://z8m99lkvh7u6ncfsumfwcrdl.151.185.32.189.sslip.io",
            "https://y1qey7udat8pp09olovg98bu.151.185.41.212.sslip.io",
            "http://y1qey7udat8pp09olovg98bu.151.185.41.212.sslip.io",
            "https://www.beta-softnet.com",
            "https://beta-softnet.com",
            "https://bit-tool.com",
            "https://www.bit-tool.com",
            "https://app2.bit-tool.com",
            "http://app2.bit-tool.com",
            "https://storage.beta-softnet.com",
            "https://www.kinsword.com",
            "https://kinsword.com",
            "https://*.kinsword.com",
            "http://*.kinsword.com",
            "https://*.bnxmail.com",
            "https://*.bit-tool.com",
            "http://*.bit-tool.com",
            "https://*.beta-softnet.com",
            "https://*.sslip.io",
            "http://*.sslip.io",
            "https://*.151.185.41.212.sslip.io",
            "http://*.151.185.41.212.sslip.io",
            "https://*.151.185.32.189.sslip.io",
            "http://*.151.185.32.189.sslip.io",
            "http://localhost:3000",
            "http://localhost:5173",
            "http://localhost:[*]",
            "https://localhost:[*]",
            "http://127.0.0.1:[*]",
            "https://127.0.0.1:[*]"
        ));

        configuration.setAllowedMethods(Arrays.asList("GET", "POST", "PUT", "DELETE", "PATCH", "OPTIONS"));
        configuration.setAllowedHeaders(List.of("*"));
        configuration.setExposedHeaders(Arrays.asList("Authorization", "Content-Disposition", "X-Total-Count", "Link"));
        configuration.setAllowCredentials(true);
        configuration.setMaxAge(3600L);

        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        source.registerCorsConfiguration("/**", configuration);
        return source;
    }

    @Bean
    public FilterRegistrationBean<CorsFilter> corsFilterRegistrationBean() {
        FilterRegistrationBean<CorsFilter> bean = new FilterRegistrationBean<>(new CorsFilter(corsConfigurationSource()));
        bean.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return bean;
    }
}