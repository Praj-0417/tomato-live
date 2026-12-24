package com.tomato.live.common;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JacksonModule;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.deser.jdk.StringDeserializer;
import tools.jackson.databind.module.SimpleModule;

/**
 * Rejects the NUL character ({@code \u0000}) in any JSON string of a request body. Postgres
 * cannot store it in text or jsonb, so without this an item name or a status reason
 * containing it became a 500 at insert time (QA BUG-08); now it is a 400 MALFORMED_JSON.
 */
@Configuration
public class NoNulStrings {

    @Bean
    JacksonModule noNulStringsModule() {
        return new SimpleModule("no-nul-strings").addDeserializer(String.class, new ValueDeserializer<String>() {
            @Override
            public String deserialize(JsonParser p, DeserializationContext ctxt) {
                String s = StringDeserializer.instance.deserialize(p, ctxt);
                if (s != null && s.indexOf('\0') >= 0) {
                    return ctxt.reportInputMismatch(String.class, "strings must not contain the NUL character");
                }
                return s;
            }
        });
    }

    /** For bodies read as a tree (the payment webhook): true if any string in it contains NUL. */
    public static boolean containsNul(tools.jackson.databind.JsonNode node) {
        if (node == null) {
            return false;
        }
        if (node.isString()) {
            return node.asString().indexOf('\0') >= 0;
        }
        for (var child : node) {
            if (containsNul(child)) {
                return true;
            }
        }
        if (node.isObject()) {
            for (String name : node.propertyNames()) {
                if (name.indexOf('\0') >= 0) {
                    return true;
                }
            }
        }
        return false;
    }
}
