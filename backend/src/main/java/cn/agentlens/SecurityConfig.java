package cn.agentlens;

import org.springframework.context.annotation.*;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.http.HttpMethod;
import org.springframework.security.web.context.*;
import org.springframework.security.authentication.*;
import org.springframework.security.core.*;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
public class SecurityConfig {
    @Bean AuthenticationProvider credentialAuthentication(Accounts accounts) {
        return new AuthenticationProvider() {
            @Override public Authentication authenticate(Authentication authentication) {
                try {
                    var user=accounts.login(authentication.getName(),String.valueOf(authentication.getCredentials()));
                    return UsernamePasswordAuthenticationToken.authenticated(Json.str(user,"username"),null,
                        AuthorityUtils.createAuthorityList("ROLE_"+Json.str(user,"system_role")));
                } catch(ApiError error) { throw new BadCredentialsException("账号或密码错误"); }
            }
            @Override public boolean supports(Class<?> type) { return UsernamePasswordAuthenticationToken.class.isAssignableFrom(type); }
        };
    }
    @Bean SecurityFilterChain chain(HttpSecurity http,Accounts accounts) throws Exception {
        return http
            // Cookie-authenticated requests require CSRF. Existing CLI clients can still send
            // explicit Basic credentials without cookies; authorization remains enforced.
            .csrf(c->c.ignoringRequestMatchers(request -> request.getRequestURI().startsWith("/mock/") ||
                (request.getHeader("Cookie")==null && request.getHeader("Authorization")!=null && request.getHeader("Authorization").startsWith("Basic ")
                    && request.getContentType()!=null && request.getContentType().split(";")[0].trim().equalsIgnoreCase("application/json"))))
            .sessionManagement(s->s.sessionCreationPolicy(SessionCreationPolicy.IF_REQUIRED))
            .securityContext(s->s.securityContextRepository(new HttpSessionSecurityContextRepository()).requireExplicitSave(true))
            .addFilterAfter(new AccountSessionFilter(accounts),SecurityContextHolderFilter.class)
            .authorizeHttpRequests(a->a
                .requestMatchers(HttpMethod.POST,"/api/v1/auth/login","/api/v1/auth/register").permitAll()
                .requestMatchers(HttpMethod.GET,"/api/v1/auth/csrf","/api/v1/health","/","/index.html","/favicon.svg","/assets/**").permitAll()
                .requestMatchers("/mock/**").permitAll()
                .requestMatchers("/api/**").authenticated().anyRequest().denyAll())
            .exceptionHandling(e->e
                .authenticationEntryPoint((req,res,ex)->{res.setStatus(401);res.setContentType("application/json;charset=UTF-8");res.getWriter().write("{\"code\":\"UNAUTHENTICATED\",\"message\":\"登录已失效，请重新登录\"}");})
                .accessDeniedHandler((req,res,ex)->{res.setStatus(403);res.setContentType("application/json;charset=UTF-8");res.getWriter().write("{\"code\":\"ACCESS_DENIED\",\"message\":\"请求未获授权，请刷新页面后重试\"}");}))
            .httpBasic(b->b.authenticationEntryPoint((req,res,e)->{res.setStatus(401);res.setContentType("application/json;charset=UTF-8");res.getWriter().write("{\"code\":\"UNAUTHENTICATED\",\"message\":\"账号或密码错误，请重新登录\"}");}))
            .logout(l->l.disable())
            .headers(h->h.contentSecurityPolicy(c->c.policyDirectives("default-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data:; frame-src 'self' blob:; object-src 'none'; base-uri 'self'")))
            .build();
    }
}
