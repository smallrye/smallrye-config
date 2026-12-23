package io.smallrye.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;

import io.smallrye.config.DefaultValuesConfigSource.Defaults;

class DefaultValuesConfigSourceTest {
    @Test
    void wildcardNames() {
        Map<String, String> wildcards = new HashMap<>();
        wildcards.put("a.wildcard.*", "value");

        Defaults defaults = new Defaults();
        defaults.put(wildcards);

        DefaultValuesConfigSource defaultValuesConfigSource = new DefaultValuesConfigSource(defaults);
        assertTrue(defaultValuesConfigSource.getPropertyNames().isEmpty());

        defaultValuesConfigSource = new DefaultValuesConfigSource(wildcards, "Defaults", 100);
        assertTrue(defaultValuesConfigSource.getPropertyNames().isEmpty());
    }

    @Test
    void namesWithoutValues() {
        Map<String, String> properties = new HashMap<>();
        properties.put("a.name", null);
        properties.put("a.wildcard.*", null);
        properties.put("a.default", "value");

        Defaults defaults = new Defaults();
        defaults.add(properties);
        assertEquals(Set.of("a.default"), defaults.getProperties().keySet());
        assertTrue(defaults.matches("a.wildcard.any"));

        defaults.add("a.name", "value");
        assertEquals("value", defaults.get("a.name"));
    }
}
