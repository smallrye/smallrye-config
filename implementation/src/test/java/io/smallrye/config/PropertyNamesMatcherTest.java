package io.smallrye.config;

import static io.smallrye.config.ConfigMappings.ConfigClass.configClass;
import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

class PropertyNamesMatcherTest {
    @Test
    void conflicts() {
        PropertyNamesMatcher<String> matcher = new PropertyNamesMatcher<>();
        matcher.add(configClass(Another.class).getProperties());
        matcher.add(configClass(Conflicts.class).getProperties());

        assertTrue(matcher.matches("map.1.one"));
        assertTrue(matcher.matches("map.2.one.two"));
        assertEquals("one", matcher.get("map.1.one"));
        assertEquals("two", matcher.get("map.2.one.two"));

        assertTrue(matcher.matches("plain.one"));
        assertTrue(matcher.matches("plain.one.two"));
        assertTrue(matcher.matches("plain.one.value"));
        assertNull(matcher.get("plain.one"));
        assertNull(matcher.get("plain.one.two"));
        assertEquals("value", matcher.get("plain.one.value"));

        assertTrue(matcher.matches("map.one[1].one"));
        assertTrue(matcher.matches("map.one[1].two"));
        assertTrue(matcher.matches("map.one[1].one.two"));

        matcher = new PropertyNamesMatcher<>();
        matcher.add(configClass(ComposedNames.class).getProperties());
        assertNull(matcher.get("map.*.*"));

        matcher = new PropertyNamesMatcher<>();
        matcher.add(configClass(WithParentNameSingle.class).getProperties());
        assertNull(matcher.get("map.key.another"));
    }

    @Test
    void doubleStarGreedy() {
        PropertyNamesMatcher<String> matcher = new PropertyNamesMatcher<>();
        matcher.add("foo.**", "greedy");

        assertTrue(matcher.matches("foo.bar"));
        assertTrue(matcher.matches("foo.bar.baz"));
        assertTrue(matcher.matches("foo.bar.baz.qux"));
        assertFalse(matcher.matches("foo"));
        assertFalse(matcher.matches("bar.baz"));

        assertEquals("greedy", matcher.get("foo.bar"));
        assertEquals("greedy", matcher.get("foo.bar.baz"));
        assertEquals("greedy", matcher.get("foo.bar.baz.qux"));
        assertNull(matcher.get("foo"));
        assertNull(matcher.get("bar.baz"));
    }

    @Test
    void doubleStarWithSpecificMatch() {
        PropertyNamesMatcher<String> matcher = new PropertyNamesMatcher<>();
        matcher.add("foo.**", "greedy");
        matcher.add("foo.bar.baz", "exact");

        assertTrue(matcher.matches("foo.bar.baz"));
        assertTrue(matcher.matches("foo.bar.qux"));
        assertTrue(matcher.matches("foo.one.two.three"));

        assertEquals("exact", matcher.get("foo.bar.baz"));
        assertEquals("greedy", matcher.get("foo.bar.qux"));
        assertEquals("greedy", matcher.get("foo.one.two.three"));
    }

    @Test
    void doubleStarWithSingleStar() {
        PropertyNamesMatcher<String> matcher = new PropertyNamesMatcher<>();
        matcher.add("foo.*", "single");
        matcher.add("foo.**", "greedy");

        assertTrue(matcher.matches("foo.bar"));
        assertTrue(matcher.matches("foo.bar.baz"));

        assertEquals("single", matcher.get("foo.bar"));
        assertEquals("greedy", matcher.get("foo.bar.baz"));
    }

    @Test
    void doubleStarWithWildcardPath() {
        PropertyNamesMatcher<String> matcher = new PropertyNamesMatcher<>();
        matcher.add("foo.*.bar.**", "deep");

        assertTrue(matcher.matches("foo.one.bar.baz"));
        assertTrue(matcher.matches("foo.one.bar.baz.qux"));
        assertFalse(matcher.matches("foo.one.bar"));
        assertFalse(matcher.matches("foo.one.baz"));

        assertEquals("deep", matcher.get("foo.one.bar.baz"));
        assertEquals("deep", matcher.get("foo.one.bar.baz.qux"));
        assertNull(matcher.get("foo.one.bar"));
    }

    @Test
    void greedyAndCollections() {
        PropertyNamesMatcher<String> matcher = new PropertyNamesMatcher<>();
        matcher.add("map.*", "*");
        matcher.add("map.*[*]", "*[*]");
        assertTrue(matcher.matches("map.one"));
        assertTrue(matcher.matches("map.one[1]"));
        assertEquals("*", matcher.get("map.one"));
        assertEquals("*[*]", matcher.get("map.one[1]"));
    }

    @Test
    void fallbackWildcard() {
        PropertyNamesMatcher<String> matcher = new PropertyNamesMatcher<>();
        matcher.add("map.specific.key", null);
        matcher.add("map.*.key", "wildcard");
        assertEquals("wildcard", matcher.get("map.specific.key"));
    }

    @Test
    void allPaths() {
        PropertyNamesMatcher<?> matcher = new PropertyNamesMatcher<>();
        matcher.add("name.*");

        assertTrue(matcher.matches("name.one"));
    }

    @Test
    void quotedSegments() {
        PropertyNamesMatcher<String> matcher = new PropertyNamesMatcher<>();
        matcher.add("map.*.\"one\"", "one");
        matcher.add("map.*.\"one.two\"", "two");
        matcher.add("map.*.three", "three");

        assertTrue(matcher.matches("map.key.\"one\""));
        assertTrue(matcher.matches("map.key.one"));
        assertTrue(matcher.matches("map.key.\"one.two\""));
        assertTrue(matcher.matches("map.key.three"));
        assertTrue(matcher.matches("map.key.\"three\""));
        assertFalse(matcher.matches("map.key.one.two"));

        assertEquals("one", matcher.get("map.key.\"one\""));
        assertEquals("one", matcher.get("map.key.one"));
        assertEquals("two", matcher.get("map.key.\"one.two\""));
        assertEquals("three", matcher.get("map.key.three"));
        assertEquals("three", matcher.get("map.key.\"three\""));

        assertTrue(matcher.matches("map.\"key.one\".\"one.two\""));
        assertTrue(matcher.matches("map.\"key\".three"));
    }

    @ConfigMapping
    interface Conflicts {
        Map<String, Nested> map();

        Map<String, String> plain();

        interface Nested {
            @WithDefault("one")
            String one();

            @WithName("one.two")
            @WithDefault("two")
            String two();
        }
    }

    @ConfigMapping
    interface Another {
        Map<String, List<String>> map();

        Map<String, Nested> plain();

        interface Nested {
            @WithDefault("value")
            String value();
        }
    }

    @ConfigMapping
    interface ComposedNames {
        @WithParentName
        Map<String, Nested> parentMap();

        Map<String, Map<String, String>> map();

        interface Nested {
            @WithName("composed.name")
            @WithDefault("value")
            String value();
        }
    }

    @ConfigMapping
    interface WithParentNameSingle {
        Map<String, Nested> map();

        interface Nested {
            @WithParentName
            @WithDefault("value")
            String value();

            String another();
        }
    }

    @Test
    void exactNamesOnly() {
        PropertyNamesMatcher<String> matcher = new PropertyNamesMatcher<>();
        assertTrue(matcher.isEmpty());
        assertFalse(matcher.matches("my.prop"));
        assertNull(matcher.get("my.prop"));

        matcher.add("my.prop", "value");
        matcher.add("my.other", null);
        assertFalse(matcher.isEmpty());

        assertTrue(matcher.matches("my.prop"));
        assertTrue(matcher.matches("my.other"));
        assertEquals("value", matcher.get("my.prop"));
        assertNull(matcher.get("my.other"));

        assertFalse(matcher.matches("my.prop.nested"));
        assertFalse(matcher.matches("my"));
        assertFalse(matcher.matches("*"));
        assertFalse(matcher.matches(""));
        assertNull(matcher.get("my.prop.nested"));
        assertNull(matcher.get("*"));

        // a wildcard turns the trie on
        matcher.add("map.*.value", "map");
        assertTrue(matcher.matches("map.key.value"));
        assertEquals("map", matcher.get("map.key.value"));
        assertFalse(matcher.matches("my.prop.nested"));
    }

    @Test
    void wildcardsInSameQuotedSegment() {
        PropertyNamesMatcher<String> matcher = new PropertyNamesMatcher<>();
        matcher.add("map.\"quoted.key\".*.one", "1");
        matcher.add("map.\"quoted.key\".*.two", "2");

        assertEquals("1", matcher.get("map.\"quoted.key\".nested.one"));
        assertEquals("2", matcher.get("map.\"quoted.key\".nested.two"));
        assertTrue(matcher.matches("map.\"quoted.key\".nested.one"));
        assertTrue(matcher.matches("map.\"quoted.key\".nested.two"));
    }

    @Test
    void wildcardsInSameEscapedSegment() {
        PropertyNamesMatcher<String> matcher = new PropertyNamesMatcher<>();
        matcher.add("map.escaped\\.key.*.one", "1");
        matcher.add("map.escaped\\.key.*.two", "2");

        assertEquals("1", matcher.get("map.escaped\\.key.nested.one"));
        assertEquals("2", matcher.get("map.escaped\\.key.nested.two"));
    }

    @Test
    void wildcardsInSameSegmentQuotedAndUnquoted() {
        PropertyNamesMatcher<String> matcher = new PropertyNamesMatcher<>();
        matcher.add("map.\"key\".*.one", "1");
        matcher.add("map.key.*.two", "2");

        assertEquals("1", matcher.get("map.key.nested.one"));
        assertEquals("2", matcher.get("map.key.nested.two"));
        assertEquals("1", matcher.get("map.\"key\".nested.one"));
        assertEquals("2", matcher.get("map.\"key\".nested.two"));
    }

    @Test
    void wildcardsInSameQuotedSegmentWithStar() {
        PropertyNamesMatcher<String> matcher = new PropertyNamesMatcher<>();
        matcher.add("map.\"a*\".*.one", "1");
        matcher.add("map.\"a*\".*.two", "2");
        matcher.add("star.\"*\".literal", "literal");
        matcher.add("star.*.wildcard", "wildcard");

        assertEquals("1", matcher.get("map.\"a*\".nested.one"));
        assertEquals("2", matcher.get("map.\"a*\".nested.two"));
        assertEquals("literal", matcher.get("star.\"*\".literal"));
        assertEquals("wildcard", matcher.get("star.any.wildcard"));
    }

    @Test
    void quotedStarIsWildcard() {
        PropertyNamesMatcher<String> matcher = new PropertyNamesMatcher<>();
        matcher.add("map.named.*", "named");
        matcher.add("map.\"*\".value", "wildcard");

        assertEquals("wildcard", matcher.get("map.any.value"));
        assertEquals("wildcard", matcher.get("map.*.value"));
        assertEquals("wildcard", matcher.get("map.\"*\".value"));
        assertEquals("named", matcher.get("map.named.value"));
    }
}
