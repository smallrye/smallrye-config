package io.smallrye.config.source.yaml.test;

import static io.smallrye.config.SmallRyeConfig.SMALLRYE_CONFIG_LOCATIONS;
import static java.util.logging.Level.ALL;
import static java.util.stream.StreamSupport.stream;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;

import org.eclipse.microprofile.config.spi.ConfigSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import io.smallrye.config.ConfigSourceContext;
import io.smallrye.config.ConfigSourceFactory;
import io.smallrye.config.SmallRyeConfig;
import io.smallrye.config.SmallRyeConfigBuilder;
import io.smallrye.config.source.yaml.YamlConfigSource;
import io.smallrye.testing.logging.LogCapture;

class YamlLocationConfigSourceFactoryTest {
    @RegisterExtension
    static LogCapture logCapture = LogCapture.with(logRecord -> logRecord.getMessage().startsWith("SRCFG01005"), ALL);

    @BeforeEach
    void setUp() {
        logCapture.records().clear();
    }

    @Test
    void systemFile() {
        SmallRyeConfig config = buildConfig("./src/test/resources/additional.yml");

        assertEquals("1234", config.getConfigValue("my.prop").getValue());
        assertNull(config.getConfigValue("more.prop").getValue());
        assertEquals(1, countSources(config));
    }

    @Test
    void systemFolder() {
        SmallRyeConfig config = buildConfig("./src/test/resources");

        assertEquals("1234", config.getConfigValue("my.prop").getValue());
        assertEquals("5678", config.getConfigValue("more.prop").getValue());
        assertEquals(2, countSources(config));
    }

    @Test
    void webResource() {
        SmallRyeConfig config = buildConfig(
                "https://raw.githubusercontent.com/smallrye/smallrye-config/main/sources/yaml/src/test/resources/more.yml");

        assertEquals("5678", config.getConfigValue("more.prop").getValue());
        assertEquals(1, countSources(config));
    }

    @Test
    void classpath() {
        SmallRyeConfig config = buildConfig("additional.yml");

        assertEquals("1234", config.getConfigValue("my.prop").getValue());
        assertEquals(1, countSources(config));
    }

    @Test
    void all() {
        SmallRyeConfig config = buildConfig("./src/test/resources",
                "https://raw.githubusercontent.com/smallrye/smallrye-config/main/sources/yaml/src/test/resources/more.yml");

        assertEquals("1234", config.getConfigValue("my.prop").getValue());
        assertEquals("5678", config.getConfigValue("more.prop").getValue());
        assertEquals(3, countSources(config));
    }

    @Test
    void notFound() {
        SmallRyeConfig config = buildConfig("not.found");

        assertNull(config.getConfigValue("my.prop").getValue());
        assertEquals(0, countSources(config));
    }

    @Test
    void noPropertiesFile() {
        SmallRyeConfig config = buildConfig("./src/test/resources/random.properties");

        assertEquals(0, countSources(config));
    }

    @Test
    void invalidWebResource() {
        assertThrows(IllegalArgumentException.class,
                () -> buildConfig("https://raw.githubusercontent.com/smallrye/smallrye-config/notfound.yml"));
        buildConfig("https://github.com/smallrye/smallrye-config/blob/3cc4809734d7fbd03852a20b5870ca743a2427bc/pom.xml");
    }

    @Test
    void warningConfigLocationsNotFound() {
        buildConfig("not.found");

        assertEquals("SRCFG01005: Could not find sources with smallrye.config.locations in not.found",
                logCapture.records().get(0).getMessage());
    }

    @Test
    void warningNoMessageIfAnySourceFound() {
        buildConfig("additional.yml");

        assertTrue(logCapture.records().isEmpty());
    }

    @Test
    void missingFile() {
        assertThrows(IllegalArgumentException.class, () -> buildConfig("file:/not-found.yaml"));
    }

    @Test
    void locationsInFactoryContext(@TempDir Path tempDir) throws Exception {
        Files.writeString(tempDir.resolve("config.yml"), "factory:\n  url: location\n");

        ContextValueConfigSourceFactory factory = new ContextValueConfigSourceFactory();
        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withSources(factory)
                .withDefaultValue(SMALLRYE_CONFIG_LOCATIONS, tempDir.resolve("config.yml").toUri().toString())
                .build();

        assertEquals("location", config.getConfigValue("factory.url").getValue());
        assertEquals("location", factory.url);
    }

    @Test
    void locationsAsYamlList(@TempDir Path tempDir) throws Exception {
        Path extraA = Files.writeString(tempDir.resolve("extra-a.yml"), "greeting:\n  a: from extra-a\n");
        Path extraB = Files.writeString(tempDir.resolve("extra-b.yml"), "greeting:\n  b: from extra-b\n");

        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withSources(new YamlConfigSource("application.yaml",
                        "smallrye:\n" +
                                "  config:\n" +
                                "    locations:\n" +
                                "      - " + extraA.toUri() + "\n" +
                                "      - " + extraB.toUri() + "\n"))
                .build();

        assertEquals("from extra-a", config.getConfigValue("greeting.a").getValue());
        assertEquals("from extra-b", config.getConfigValue("greeting.b").getValue());
    }

    static class ContextValueConfigSourceFactory implements ConfigSourceFactory {
        String url;

        @Override
        public Iterable<ConfigSource> getConfigSources(final ConfigSourceContext context) {
            url = context.getValue("factory.url").getValue();
            return Collections.emptyList();
        }
    }

    private static SmallRyeConfig buildConfig(String... locations) {
        return new SmallRyeConfigBuilder()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withDefaultValue(SMALLRYE_CONFIG_LOCATIONS, String.join(",", locations))
                .build();
    }

    private static int countSources(SmallRyeConfig config) {
        return (int) stream(config.getConfigSources().spliterator(), false).filter(
                YamlConfigSource.class::isInstance).count();
    }
}
