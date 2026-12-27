package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import jakarta.servlet.http.*;
import org.springframework.http.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import static cn.agentlens.Json.*;

@RestController
@RequestMapping("/api/v1")
public class AuthApi {
    private final Accounts accounts;
    private final Platform platform;
    private final HttpSessionSecurityContextRepository contexts=new HttpSessionSecurityContextRepository();
    public AuthApi(Accounts accounts,Platform platform) { this.accounts=accounts;this.platform=platform; }
    @GetMapping("/auth/csrf") ObjectNode csrf(CsrfToken token) { return obj("token",token.getToken(),"header_name",token.getHeaderName()); }
    @PostMapping("/auth/register") ResponseEntity<ObjectNode> register(@RequestBody JsonNode body,HttpServletRequest request,HttpServletResponse response) {
        ObjectNode user=accounts.create(required(body,"username"),str(body,"password"),false);
        platform.enrollDemoProject(str(user,"username"),"DEVELOPER");
        platform.audit("",str(user,"username"),"REGISTER",str(user,"username"));
        return ResponseEntity.status(201).body(signIn(user,request,response));
    }
    @PostMapping("/auth/login") ObjectNode login(@RequestBody JsonNode body,HttpServletRequest request,HttpServletResponse response) {
        ObjectNode user=accounts.login(required(body,"username"),str(body,"password"));
        platform.audit("",str(user,"username"),"LOGIN",str(user,"username"));
        return signIn(user,request,response);
    }
    private ObjectNode signIn(ObjectNode user,HttpServletRequest request,HttpServletResponse response) {
        // Rotate the session on authentication to prevent session fixation.
        if(request.getSession(false)!=null) request.getSession(false).invalidate();
        var authentication=UsernamePasswordAuthenticationToken.authenticated(str(user,"username"),null,
            AuthorityUtils.createAuthorityList("ROLE_"+str(user,"system_role")));
        var context=SecurityContextHolder.createEmptyContext();context.setAuthentication(authentication);
        SecurityContextHolder.setContext(context);
        request.getSession(true).setAttribute("password_version",user.path("password_version").asInt());
        contexts.saveContext(context,request,response);
        return obj("username",str(user,"username"),"system_role",str(user,"system_role"),"projects",platform.projects(authentication));
    }
    @PostMapping("/auth/logout") ResponseEntity<Void> logout(Authentication authentication,HttpServletRequest request,HttpServletResponse response) {
        platform.audit("",authentication.getName(),"LOGOUT",authentication.getName());
        clear(request,response);return ResponseEntity.noContent().build();
    }
    @PostMapping("/auth/password") ResponseEntity<Void> password(@RequestBody JsonNode body,Authentication authentication,HttpServletRequest request,HttpServletResponse response) {
        accounts.changePassword(authentication.getName(),str(body,"old_password"),str(body,"new_password"));
        platform.audit("",authentication.getName(),"PASSWORD_CHANGED",authentication.getName());
        clear(request,response);return ResponseEntity.noContent().build();
    }
    private void clear(HttpServletRequest request,HttpServletResponse response) {
        if(request.getSession(false)!=null) request.getSession(false).invalidate();
        SecurityContextHolder.clearContext();
        response.addHeader(HttpHeaders.SET_COOKIE,ResponseCookie.from("JSESSIONID","").path("/").httpOnly(true).secure(request.isSecure()).sameSite("Lax").maxAge(0).build().toString());
    }
    @GetMapping("/users") List<ObjectNode> users(Authentication authentication) {
        accounts.requireAdmin(authentication.getName());return accounts.list();
    }
    @PostMapping("/users") ResponseEntity<ObjectNode> createUser(@RequestBody JsonNode body,Authentication authentication) {
        accounts.requireAdmin(authentication.getName());
        ObjectNode user=accounts.create(required(body,"username"),str(body,"password"),false);
        platform.audit("",authentication.getName(),"USER_CREATED",str(user,"username"));
        return ResponseEntity.status(201).body(accounts.publicUser(user));
    }
}
