package cn.agentlens;

import jakarta.servlet.*;
import jakarta.servlet.http.*;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;
import java.io.IOException;
import static cn.agentlens.Json.*;

/** Password changes invalidate every browser session on its next request. */
final class AccountSessionFilter extends OncePerRequestFilter {
    private final Accounts accounts;
    AccountSessionFilter(Accounts accounts) { this.accounts=accounts; }
    @Override protected void doFilterInternal(HttpServletRequest request,HttpServletResponse response,FilterChain chain)throws ServletException,IOException {
        var auth=SecurityContextHolder.getContext().getAuthentication();
        var session=request.getSession(false);
        if(auth!=null && session!=null) {
            var user=accounts.find(auth.getName());
            if(user.isEmpty() || !str(user.get(),"status").equals("ACTIVE") ||
                !Integer.valueOf(user.get().path("password_version").asInt()).equals(session.getAttribute("password_version"))) {
                session.invalidate();SecurityContextHolder.clearContext();
            }
        }
        chain.doFilter(request,response);
    }
}
