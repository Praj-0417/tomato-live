package com.tomato.live.auth;

import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import java.sql.ResultSet;
import java.sql.SQLException;

/** Users, restaurants and riders rows. */
@Repository
public class UserRepository {

    public record UserRow(UUID id, Role role, String name, String email, String passwordHash, Double homeLat,
                          Double homeLng) {
    }

    private final JdbcTemplate jdbc;

    public UserRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insertUser(UUID id, Role role, String name, String email, String passwordHash, Double homeLat,
                           Double homeLng) {
        jdbc.update("""
                INSERT INTO users (id, role, name, email, password_hash, home_lat, home_lng)
                VALUES (?, ?, ?, ?, ?, ?, ?)""", id, role.name(), name, email, passwordHash, homeLat, homeLng);
    }

    public void insertRestaurant(UUID id, String name, double lat, double lng) {
        jdbc.update("INSERT INTO restaurants (id, name, lat, lng) VALUES (?, ?, ?, ?)", id, name, lat, lng);
    }

    public void insertRider(UUID id, int capacity) {
        jdbc.update("INSERT INTO riders (id, capacity) VALUES (?, ?)", id, capacity);
    }

    public Optional<UserRow> findByEmail(String email) {
        return jdbc.query("SELECT * FROM users WHERE email = ?", (rs, i) -> map(rs), email).stream().findFirst();
    }

    public Optional<UserRow> findById(UUID id) {
        return jdbc.query("SELECT * FROM users WHERE id = ?", (rs, i) -> map(rs), id).stream().findFirst();
    }

    private static UserRow map(ResultSet rs) throws SQLException {
        return new UserRow(rs.getObject("id", UUID.class), Role.valueOf(rs.getString("role")), rs.getString("name"),
                rs.getString("email"), rs.getString("password_hash"), (Double) rs.getObject("home_lat"),
                (Double) rs.getObject("home_lng"));
    }
}
