package cn.agentlens;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import java.net.*;
import java.net.http.*;
import java.util.*;
import static cn.agentlens.Json.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "spring.datasource.url=jdbc:h2:mem:accounts;MODE=MySQL;DB_CLOSE_DELAY=-1","agentlens.worker-enabled=false"})
class AccountIntegrationTest {
    @LocalServerPort int port;
    @Autowired Accounts accounts;
    @Autowired Store store;
    private static final String PASSWORD="Testing2026!";
    private HttpClient browser() { return HttpClient.newBuilder().cookieHandler(new CookieManager(null,CookiePolicy.ACCEPT_ALL)).build(); }
    private String name() { return "test_"+UUID.randomUUID().toString().substring(0,8); }
    private HttpResponse<String> request(HttpClient client,String method,String path,JsonNode body,boolean csrf)throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/v1"+path)).header("Content-Type","application/json");
        if(csrf) {
            var token=parse(request(client,"GET","/auth/csrf",null,false).body());
            request.header(str(token,"header_name"),str(token,"token"));
        }
        return client.send(request.method(method,body==null?HttpRequest.BodyPublishers.noBody():HttpRequest.BodyPublishers.ofString(body.toString())).build(),HttpResponse.BodyHandlers.ofString());
    }
    private JsonNode ok(HttpResponse<String> response) {
        assertThat(response.statusCode()).as(response.body()).isBetween(200,299);
        return response.statusCode()==204?obj():parse(response.body());
    }
    private JsonNode register(HttpClient browser,String username)throws Exception {
        var response=request(browser,"POST","/auth/register",obj("username",username,"password",PASSWORD,"system_role","ADMIN"),true);
        assertThat(response.statusCode()).isEqualTo(201);return ok(response);
    }
    private HttpClient admin()throws Exception {
        HttpClient browser=browser();ok(request(browser,"POST","/auth/login",obj("username","admin","password","Demo2026!"),true));return browser;
    }
    @Test void registrationSessionRefreshLogoutAndPasswordPrivacy()throws Exception {
        HttpClient browser=browser();String username=name();
        assertThat(request(browser,"GET","/projects",null,false).statusCode()).isEqualTo(401);
        var registered=register(browser,username);
        // 演示环境：注册即自动加入 project-demo，避免注册成功后看到空白工作区
        // 生产环境应改为邀请制或管理员审核后入组（见 AuthApi.register 中的 enrollDemoProject）
        assertThat(registered.path("projects").size()).isEqualTo(1);
        assertThat(registered.path("projects").path(0).path("id").asText()).isEqualTo("project-demo");
        assertThat(str(registered,"system_role")).isEqualTo("USER");
        assertThat(ok(request(browser,"GET","/me",null,false)).path("username").asText()).isEqualTo(username);
        assertThat(ok(request(browser,"GET","/me",null,false)).path("username").asText()).isEqualTo(username);
        assertThat(request(browser,"GET","/datasets?project_id=project-demo",null,false).statusCode()).isEqualTo(200);
        var stored=accounts.get(username);
        assertThat(str(stored,"password_hash")).startsWith("$2").doesNotContain(PASSWORD);
        assertThat(registered.toString()).doesNotContain("password_hash",PASSWORD);
        var cookieManager=(CookieManager)browser.cookieHandler().orElseThrow();
        var cookies=cookieManager.getCookieStore().getCookies();
        assertThat(cookies).anySatisfy(c->{assertThat(c.getName()).isEqualTo("JSESSIONID");assertThat(c.isHttpOnly()).isTrue();});
        String oldSession=cookies.stream().filter(c->c.getName().equals("JSESSIONID")).findFirst().orElseThrow().getValue();
        assertThat(request(browser,"POST","/auth/logout",null,true).statusCode()).isEqualTo(204);
        assertThat(request(browser,"GET","/me",null,false).statusCode()).isEqualTo(401);
        var replay=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/v1/me")).header("Cookie","JSESSIONID="+oldSession).GET().build();
        assertThat(HttpClient.newHttpClient().send(replay,HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);
    }
    @Test void cookieMutationsAndLoginRequireCsrf()throws Exception {
        HttpClient browser=browser();
        assertThat(request(browser,"POST","/auth/register",obj("username",name(),"password",PASSWORD),false).statusCode()).isEqualTo(403);
        assertThat(request(browser,"POST","/auth/login",obj("username","admin","password","Demo2026!"),false).statusCode()).isEqualTo(403);
        register(browser,name());
        assertThat(request(browser,"POST","/projects",obj("name","forbidden"),false).statusCode()).isEqualTo(403);
        assertThat(request(browser,"POST","/auth/logout",null,false).statusCode()).isEqualTo(403);
        // Browser form submissions cannot use cached Basic credentials as a CSRF exemption.
        var form=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/v1/projects"))
            .header("Authorization","Basic "+Base64.getEncoder().encodeToString("admin:Demo2026!".getBytes(java.nio.charset.StandardCharsets.UTF_8)))
            .header("Content-Type","application/x-www-form-urlencoded")
            .POST(HttpRequest.BodyPublishers.ofString("name=unwanted")).build();
        assertThat(HttpClient.newHttpClient().send(form,HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(403);
    }
    @Test void ownProjectDoesNotGrantPlatformAdminAndMembershipCanBeRevoked()throws Exception {
        HttpClient owner=browser(),member=browser();String ownerName=name(),memberName=name();
        register(owner,ownerName);register(member,memberName);
        String project=str(ok(request(owner,"POST","/projects",obj("name","独立项目"),true)),"id");
        assertThat(request(owner,"GET","/users",null,false).statusCode()).isEqualTo(403);
        assertThat(request(owner,"POST","/users",obj("username",name(),"password",PASSWORD),true).statusCode()).isEqualTo(403);
        assertThat(request(member,"GET","/datasets?project_id="+project,null,false).statusCode()).isEqualTo(403);
        ok(request(owner,"POST","/projects/"+project+"/members",obj("username",memberName,"role","REVIEWER"),true));
        ok(request(member,"GET","/datasets?project_id="+project,null,false));
        assertThat(request(member,"POST","/projects/"+project+"/members",obj("username",memberName,"role","ADMIN"),true).statusCode()).isEqualTo(403);
        assertThat(request(owner,"DELETE","/projects/"+project+"/members/"+ownerName,null,true).statusCode()).isEqualTo(409);
        assertThat(request(owner,"POST","/projects/"+project+"/members",obj("username",ownerName,"role","VIEWER"),true).statusCode()).isEqualTo(409);
        ok(request(owner,"DELETE","/projects/"+project+"/members/"+memberName,null,true));
        assertThat(request(member,"GET","/datasets?project_id="+project,null,false).statusCode()).isEqualTo(403);
    }
    @Test void administratorCreatesAccountWithoutGrantingProjectAccess()throws Exception {
        HttpClient admin=admin(),user=browser();String username=name();
        var created=ok(request(admin,"POST","/users",obj("username",username,"password",PASSWORD),true));
        assertThat(created.toString()).doesNotContain("password_hash",PASSWORD);
        assertThat(request(admin,"POST","/users",obj("username",username.toUpperCase(Locale.ROOT),"password",PASSWORD),true).statusCode()).isEqualTo(409);
        var signedIn=ok(request(user,"POST","/auth/login",obj("username",username,"password",PASSWORD),true));
        assertThat(signedIn.path("projects").size()).isZero();
        ok(request(admin,"POST","/projects/project-demo/members",obj("username",username,"role","DEVELOPER"),true));
        assertThat(ok(request(user,"GET","/me",null,false)).path("projects").size()).isEqualTo(1);
        assertThat(ok(request(admin,"GET","/users",null,false)).toString()).doesNotContain("password_hash",PASSWORD);
    }
    @Test void passwordChangeRevokesOtherBrowsersAndLogoutDoesNot()throws Exception {
        String username=name();HttpClient first=browser(),second=browser();register(first,username);
        ok(request(second,"POST","/auth/login",obj("username",username,"password",PASSWORD),true));
        ok(request(first,"POST","/auth/logout",null,true));
        ok(request(second,"GET","/me",null,false));
        ok(request(first,"POST","/auth/login",obj("username",username,"password",PASSWORD),true));
        assertThat(request(first,"POST","/auth/password",obj("old_password","wrong-password","new_password","Changed2026!"),true).statusCode()).isEqualTo(401);
        ok(request(first,"POST","/auth/password",obj("old_password",PASSWORD,"new_password","Changed2026!"),true));
        assertThat(request(first,"GET","/me",null,false).statusCode()).isEqualTo(401);
        assertThat(request(second,"GET","/me",null,false).statusCode()).isEqualTo(401);
        assertThat(request(first,"POST","/auth/login",obj("username",username,"password",PASSWORD),true).statusCode()).isEqualTo(401);
        ok(request(first,"POST","/auth/login",obj("username",username,"password","Changed2026!"),true));
    }
    @Test void validationLockoutAndSessionRotation()throws Exception {
        HttpClient browser=browser();String username=name();
        assertThat(request(browser,"POST","/auth/register",obj("username","x!","password",PASSWORD),true).statusCode()).isEqualTo(400);
        assertThat(request(browser,"POST","/auth/register",obj("username",username,"password","short"),true).statusCode()).isEqualTo(400);
        ok(request(browser,"GET","/auth/csrf",null,false));
        var cookies=((CookieManager)browser.cookieHandler().orElseThrow()).getCookieStore();
        String before=cookies.getCookies().get(0).getValue();
        register(browser,username);
        assertThat(cookies.getCookies().get(0).getValue()).isNotEqualTo(before);
        for(int i=0;i<5;i++) assertThat(request(browser,"POST","/auth/login",obj("username",username,"password","bad-password"),true).statusCode()).isEqualTo(401);
        assertThat(request(browser,"POST","/auth/login",obj("username",username,"password",PASSWORD),true).statusCode()).isEqualTo(429);
        // Verify the compatibility Basic API cannot bypass the same account lockout.
        var basic=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+"/api/v1/me"))
            .header("Authorization","Basic "+Base64.getEncoder().encodeToString((username+":"+PASSWORD).getBytes(java.nio.charset.StandardCharsets.UTF_8))).GET().build();
        assertThat(HttpClient.newHttpClient().send(basic,HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(401);
    }
    @Test void reseedingDoesNotResetExistingPasswords()throws Exception {
        String username=name();accounts.create(username,PASSWORD,false);
        accounts.seed("Different2026!");
        assertThat(str(accounts.login("admin","Demo2026!"),"username")).isEqualTo("admin");
        assertThat(str(accounts.login(username,PASSWORD),"username")).isEqualTo(username);
    }
}
