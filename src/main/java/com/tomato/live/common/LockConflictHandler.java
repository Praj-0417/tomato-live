package com.tomato.live.common;

import java.util.Map;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.PessimisticLockingFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Postgres aborts one side of a rare lock cycle (e.g. a cancel racing an accept on
 * the same order). Nothing was written, so the honest answer is 409 "retry", not 500.
 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class LockConflictHandler {

    @ExceptionHandler({PessimisticLockingFailureException.class, CannotAcquireLockException.class})
    ResponseEntity<ErrorResponse> lockConflict(RuntimeException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(ErrorResponse.of("CONCURRENT_UPDATE",
                "Another request changed this resource at the same moment; nothing was saved, please retry", Map.of()));
    }
}
