package com.tomato.live.common;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

/**
 * Idempotency-Key handling, race-safe by construction.
 *
 * <p>The key row, the business write and the stored response commit in ONE
 * transaction. A concurrent request with the same (user, key) blocks on the primary
 * key in {@code INSERT ... ON CONFLICT DO NOTHING} until the first transaction ends:
 * if it committed, the loser reads the stored response; if it rolled back, the loser
 * inserts and runs the action itself. No "in progress" state is ever visible, so
 * 20 parallel requests with one key create exactly one order.
 */
@Service
public class IdempotencyService {

    public static final int MAX_KEY_LENGTH = 255;

    public record Result(int status, JsonNode body, boolean replayed) {
    }

    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Json json;

    public IdempotencyService(JdbcTemplate jdbc, TransactionTemplate tx, Json json) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.json = json;
    }

    /**
     * Runs {@code action} at most once per (user, key). The action runs inside the
     * same transaction as the key row; it must not open its own.
     */
    public Result execute(UUID userId, String key, Object request, int successStatus, Supplier<Object> action) {
        validateKey(key);
        String hash = hash(json.write(request));
        return tx.execute(status -> {
            int inserted = jdbc.update("""
                    INSERT INTO idempotency_keys (user_id, idem_key, request_hash) VALUES (?, ?, ?)
                    ON CONFLICT (user_id, idem_key) DO NOTHING""", userId, key, hash);
            if (inserted == 1) {
                JsonNode body = json.tree(action.get());
                jdbc.update("UPDATE idempotency_keys SET response_status = ?, response_body = ?::jsonb WHERE user_id = ? AND idem_key = ?",
                        successStatus, json.write(body), userId, key);
                return new Result(successStatus, body, false);
            }
            Map<String, Object> row = jdbc.queryForMap(
                    "SELECT request_hash, response_status, response_body::text AS body FROM idempotency_keys WHERE user_id = ? AND idem_key = ?",
                    userId, key);
            if (!hash.equals(row.get("request_hash"))) {
                throw new ApiException(HttpStatus.UNPROCESSABLE_CONTENT, "IDEMPOTENCY_KEY_REUSED",
                        "This Idempotency-Key was already used with a different request body");
            }
            if (row.get("response_status") == null) {
                // unreachable with the single-transaction design; kept as a safe answer
                throw ApiException.conflict("IDEMPOTENCY_IN_PROGRESS", "A request with this key is still running");
            }
            return new Result((Integer) row.get("response_status"), json.read((String) row.get("body")), true);
        });
    }

    private static void validateKey(String key) {
        if (key == null || key.isBlank()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_REQUIRED",
                    "Send an Idempotency-Key header (any unique string, e.g. a UUID)");
        }
        if (key.length() > MAX_KEY_LENGTH) {
            throw ApiException.badRequest("VALIDATION_ERROR", "Idempotency-Key must be at most 255 characters");
        }
    }

    static String hash(String canonicalJson) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(canonicalJson.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(d);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
