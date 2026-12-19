package com.seatwise.auth;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.seatwise.common.Auth;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 本地账号管理的数据访问；不读取业务明细。 */
@Repository
public class UserRepository {

    public record User(String id, String username,
            @JsonProperty("display_name") String displayName, Auth.Role role, boolean enabled) {
    }

    private final JdbcTemplate jdbc;

    public UserRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public List<User> list(int page, int size) {
        return jdbc.query("""
                SELECT id, username, display_name, role, enabled FROM auth_user
                ORDER BY username, id LIMIT ? OFFSET ?
                """, (rs, row) -> user(rs), size, (long) page * size);
    }

    public long count() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM auth_user", Long.class);
    }

    public List<User> lockAdmins() {
        return jdbc.query("""
                SELECT id, username, display_name, role, enabled FROM auth_user
                WHERE role = 'ADMIN' ORDER BY id FOR UPDATE
                """, (rs, row) -> user(rs));
    }

    public Optional<User> lock(String id) {
        return jdbc.query("""
                SELECT id, username, display_name, role, enabled FROM auth_user
                WHERE id = ? FOR UPDATE
                """, (rs, row) -> user(rs), id).stream().findFirst();
    }

    public void create(String id, String username, String displayName, String passwordHash) {
        jdbc.update("""
                INSERT INTO auth_user (id, username, display_name, role, password_hash)
                VALUES (?, ?, ?, 'STUDENT', ?)
                """, id, username, displayName, passwordHash);
    }

    public boolean passwordMatches(String id, String password) {
        return jdbc.query("SELECT password_hash FROM auth_user WHERE id = ?",
                (rs, row) -> PasswordHasher.verify(password, rs.getString(1)), id)
                .stream().findFirst().orElse(false);
    }

    public void setEnabled(String id, boolean enabled) {
        jdbc.update("UPDATE auth_user SET enabled = ? WHERE id = ?", enabled ? 1 : 0, id);
        if (!enabled) {
            jdbc.update("DELETE FROM auth_session WHERE user_id = ?", id);
        }
    }

    private static User user(ResultSet rs) throws SQLException {
        return new User(rs.getString("id"), rs.getString("username"), rs.getString("display_name"),
                Auth.Role.valueOf(rs.getString("role")), rs.getBoolean("enabled"));
    }
}
