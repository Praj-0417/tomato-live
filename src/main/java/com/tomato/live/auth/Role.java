package com.tomato.live.auth;

import java.util.Locale;

/** The four roles from the brief. Stored and signed in upper case. */
public enum Role {
    CUSTOMER, RESTAURANT, RIDER, ADMIN;

    /** Lenient parse: "customer", "Customer" and "CUSTOMER" are the same role. */
    public static Role parse(String value) {
        return Role.valueOf(value.trim().toUpperCase(Locale.ROOT));
    }
}
