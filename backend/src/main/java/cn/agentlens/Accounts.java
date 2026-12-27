package cn.agentlens;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.*;
import static cn.agentlens.Json.*;

/** Accounts are independent of project membership and project administration. */
@Service
public class Accounts {
    private final Store store;
    private final BCryptPasswordEncoder passwords = new BCryptPasswordEncoder();
    private final String dummyHash = passwords.encode(UUID.randomUUID().toString());
    public Accounts(Store store) { this.store = store; }
    public String normalize(String username) { return username.trim().toLowerCase(Locale.ROOT); }
    public Optional<ObjectNode> find(String username) {
        return store.find("user-" + normalize(username)).filter(u -> str(u,"kind").equals("user"));
    }
    public boolean exists(String username) { return find(username).filter(u -> str(u,"status").equals("ACTIVE")).isPresent(); }
    public ObjectNode get(String username) {
        return find(username).orElseThrow(() -> new ApiError(401,"UNAUTHENTICATED","请重新登录"));
    }
    public ObjectNode publicUser(ObjectNode user) {
        return obj("username",str(user,"username"),"system_role",str(user,"system_role"),"status",str(user,"status"),"created_at",str(user,"created_at"));
    }
    public List<ObjectNode> list() { return store.all("user").stream().map(this::publicUser).toList(); }
    public void requireAdmin(String username) {
        check(str(get(username),"system_role").equals("ADMIN"),403,"ACCOUNT_ACCESS","仅平台管理员可以管理账号");
    }
    private void validatePassword(String password) {
        check(password.length()>=8 && password.length()<=64 && password.getBytes(StandardCharsets.UTF_8).length<=72,
            400,"PASSWORD","密码需为 8–64 个字符，且 UTF-8 编码不超过 72 字节");
    }
    public synchronized ObjectNode create(String username,String password,boolean admin) {
        username=normalize(username);
        check(username.matches("[a-z0-9_-]{3,32}"),400,"USERNAME","账号需为 3–32 位字母、数字、下划线或短横线");
        validatePassword(password);
        check(find(username).isEmpty(),409,"USERNAME_EXISTS","账号已存在，请更换账号或直接登录");
        return store.insert("user","",obj("id","user-"+username,"username",username,"password_hash",passwords.encode(password),
            "system_role",admin?"ADMIN":"USER","status","ACTIVE","password_version",1));
    }
    public synchronized void seed(String password) {
        for(String username:List.of("admin","developer","reviewer","outsider"))
            if(find(username).isEmpty()) create(username,password,username.equals("admin"));
    }
    public synchronized ObjectNode login(String username,String password) {
        username=normalize(username);
        check(username.length()<=32 && password.getBytes(StandardCharsets.UTF_8).length<=72,401,"UNAUTHENTICATED","账号或密码错误");
        String attemptId="login-"+hash(obj("username",username));
        ObjectNode attempt=store.find(attemptId).orElseGet(()->obj("id",attemptId,"failures",0,"window_until",0));
        long now=Instant.now().getEpochSecond();
        if(attempt.path("window_until").asLong()<=now) attempt.put("failures",0).put("window_until",now+900);
        check(attempt.path("failures").asInt()<5,429,"LOGIN_LOCKED","登录失败次数过多，请在 15 分钟后重试");
        Optional<ObjectNode> user=find(username);
        boolean matches=passwords.matches(password,user.map(u->str(u,"password_hash")).orElse(dummyHash));
        if(!matches || user.isEmpty() || !str(user.get(),"status").equals("ACTIVE")) {
            attempt.put("failures",attempt.path("failures").asInt()+1);
            if(attempt.path("failures").asInt()>=5) attempt.put("window_until",now+900);
            if(attempt.has("kind")) store.save(attempt); else store.insert("login_attempt","",attempt);
            throw new ApiError(401,"UNAUTHENTICATED","账号或密码错误");
        }
        if(attempt.has("kind")) { attempt.put("failures",0);store.save(attempt); }
        return user.get();
    }
    public synchronized void changePassword(String username,String oldPassword,String newPassword) {
        ObjectNode user=login(username,oldPassword);
        validatePassword(newPassword);
        check(!oldPassword.equals(newPassword),400,"PASSWORD","新密码不能与原密码相同");
        user.put("password_hash",passwords.encode(newPassword)).put("password_version",user.path("password_version").asInt()+1);
        store.save(user);
    }
}
