package cn.agentlens;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import java.nio.file.Path;
import static cn.agentlens.Json.*;
import static org.assertj.core.api.Assertions.*;

class AccountPersistenceTest {
    @TempDir Path directory;
    @Test void accountAndChangedPasswordSurviveReopeningFileDatabase() {
        String url="jdbc:h2:file:"+directory.resolve("accounts").toString().replace('\\','/')+";MODE=MySQL";
        var initial=new DriverManagerDataSource(url,"sa","");
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(initial);
        var first=new Accounts(new Store(new JdbcTemplate(initial)));
        first.create("persistent_user","Original2026!",false);
        first.changePassword("persistent_user","Original2026!","Changed2026!");
        // DriverManagerDataSource closes each connection; reopening uses the file, not an in-memory pool.
        var reopened=new Accounts(new Store(new JdbcTemplate(new DriverManagerDataSource(url,"sa",""))));
        assertThat(str(reopened.login("persistent_user","Changed2026!"),"username")).isEqualTo("persistent_user");
        assertThatThrownBy(()->reopened.login("persistent_user","Original2026!")).isInstanceOf(ApiError.class);
        assertThat(directory.resolve("accounts.mv.db")).exists();
    }
}
