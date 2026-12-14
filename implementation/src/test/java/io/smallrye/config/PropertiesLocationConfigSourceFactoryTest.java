package io.smallrye.config;

import static io.smallrye.config.KeyValuesConfigSource.config;
import static io.smallrye.config.SmallRyeConfig.SMALLRYE_CONFIG_LOCATIONS;
import static java.util.logging.Level.ALL;
import static java.util.stream.StreamSupport.stream;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.StringWriter;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URL;
import java.net.URLConnection;
import java.net.URLStreamHandler;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

import org.eclipse.microprofile.config.spi.ConfigSource;
import org.eclipse.microprofile.config.spi.ConfigSourceProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

import com.sun.net.httpserver.HttpServer;

import io.smallrye.config.common.MapBackedConfigSource;
import io.smallrye.testing.logging.LogCapture;

class PropertiesLocationConfigSourceFactoryTest {
    @RegisterExtension
    static LogCapture logCapture = LogCapture.with(logRecord -> logRecord.getMessage().startsWith("SRCFG01005"), ALL);

    @BeforeEach
    void setUp() {
        logCapture.records().clear();
    }

    @Test
    void systemFile() {
        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withProfile("dev")
                .withDefaultValue(SMALLRYE_CONFIG_LOCATIONS, "./src/test/resources/additional.properties")
                .build();

        assertEquals("1234", config.getConfigValue("my.prop").getValue());
        assertNull(config.getConfigValue("more.prop").getValue());
        assertEquals(1, countSources(config));

        config = new SmallRyeConfigBuilder()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withProfile("dev")
                .withDefaultValue(SMALLRYE_CONFIG_LOCATIONS,
                        Paths.get(System.getProperty("user.dir"), "src", "test", "resources", "additional.properties").toUri()
                                .toString())
                .build();

        assertEquals("1234", config.getConfigValue("my.prop").getValue());
        assertNull(config.getConfigValue("more.prop").getValue());
        assertEquals(1, countSources(config));
    }

    @Test
    void systemFolder() {
        SmallRyeConfig config = buildConfig("./src/test/resources");

        assertEquals("1234", config.getConfigValue("my.prop").getValue());
        assertEquals("5678", config.getConfigValue("more.prop").getValue());
        assertEquals(4, countSources(config));
    }

    @Test
    void http() {
        SmallRyeConfig config = buildConfig(
                "https://raw.githubusercontent.com/smallrye/smallrye-config/main/implementation/src/test/resources/config-values.properties");

        assertEquals("abc", config.getConfigValue("my.prop").getValue());
        assertEquals(1, countSources(config));
    }

    @Test
    void classpath() {
        SmallRyeConfig config = buildConfig("additional.properties");

        assertEquals("1234", config.getConfigValue("my.prop").getValue());
        assertEquals(1, countSources(config));
        assertEquals(500, config.getConfigSources().iterator().next().getOrdinal());
    }

    @Test
    void nullClassLoader() {
        List<ConfigSource> sources = PropertiesConfigSourceLoader.inClassPath("additional.properties", 100, null);
        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .withSources(sources)
                .addDefaultInterceptors()
                .withProfile("dev")
                .build();

        assertEquals("1234", config.getConfigValue("my.prop").getValue());
    }

    @Test
    void providerNotFoundFallback() throws Exception {
        URLStreamHandler handler = new URLStreamHandler() {
            @Override
            protected URLConnection openConnection(URL u) {
                return new URLConnection(u) {
                    @Override
                    public void connect() {
                    }

                    @Override
                    public InputStream getInputStream() {
                        return new ByteArrayInputStream("my.prop=1234\n".getBytes(StandardCharsets.UTF_8));
                    }
                };
            }
        };

        URL url = new URL("custom", null, -1, "test.properties", handler);

        ClassLoader classLoader = new ClassLoader() {
            @Override
            public Enumeration<URL> getResources(String name) {
                if (name.equals("META-INF/microprofile-config.properties")) {
                    return Collections.enumeration(List.of(url));
                }
                return Collections.emptyEnumeration();
            }

            @Override
            public URL getResource(String name) {
                if (name.equals("META-INF/microprofile-config.properties")) {
                    return url;
                }
                return null;
            }
        };

        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .forClassLoader(classLoader)
                .addDefaultSources()
                .build();

        assertEquals("1234", config.getConfigValue("my.prop").getValue());
    }

    @Test
    void providerNotFoundExceptionFallback() {
        AbstractLocationConfigSourceLoader loader = new AbstractLocationConfigSourceLoader() {
            @Override
            protected String[] getFileExtensions() {
                return new String[] { "properties" };
            }

            @Override
            protected ConfigSource loadConfigSource(final URL url, final int ordinal) throws IOException {
                return new PropertiesConfigSource(url, ordinal);
            }

            @Override
            protected List<ConfigSource> fallbackToUnknownProtocol(final URI uri, final int ordinal,
                    final ClassLoader classLoader) {
                return List.of(new MapBackedConfigSource("test", Map.of("key", "value"), ordinal) {
                });
            }
        };

        ClassLoader classLoader = new ClassLoader() {
            @Override
            public Enumeration<URL> getResources(String name) {
                throw new java.nio.file.ProviderNotFoundException("Provider jar not found");
            }
        };

        List<ConfigSource> sources = loader.loadConfigSources(new String[] { "META-INF/microprofile-config.properties" }, 100,
                classLoader);
        assertEquals(1, sources.size());
        assertEquals("value", sources.get(0).getValue("key"));
    }

    @Test
    void all() {
        SmallRyeConfig config = buildConfig("./src/test/resources",
                "https://raw.githubusercontent.com/smallrye/smallrye-config/main/implementation/src/test/resources/config-values.properties");

        assertEquals("1234", config.getConfigValue("my.prop").getValue());
        assertEquals("5678", config.getConfigValue("more.prop").getValue());
        assertEquals(5, countSources(config));
    }

    @Test
    void notFound() {
        SmallRyeConfig config = buildConfig("not.found");

        assertNull(config.getConfigValue("my.prop").getValue());
        assertEquals(0, countSources(config));

        assertThrows(IllegalArgumentException.class, () -> buildConfig("file:/not/found/not-found.properties"),
                "Failed to load resource file:/not/found/not-found.properties");
        assertThrows(IllegalArgumentException.class, () -> buildConfig("http://not.found/not-found-properties"),
                "Failed to load resource http://not.found/not-found-properties");
        assertThrows(IllegalArgumentException.class, () -> buildConfig("jar:file:/resources-one.jar!/"),
                "Failed to load resource jar:file:/resources-one.jar!/");
    }

    @Test
    void noPropertiesFile() {
        SmallRyeConfig config = buildConfig("./src/test/resources/random.yml");

        assertEquals(0, countSources(config));
    }

    @Test
    void invalidHttp() {
        assertThrows(IllegalArgumentException.class,
                () -> buildConfig("https://raw.githubusercontent.com/smallrye/smallrye-config/notfound.properties"));
        buildConfig("https://github.com/smallrye/smallrye-config/blob/3cc4809734d7fbd03852a20b5870ca743a2427bc/pom.xml");
    }

    @Test
    void profiles(@TempDir Path tempDir) throws Exception {
        Properties mainProperties = new Properties();
        mainProperties.setProperty("config_ordinal", "150");
        mainProperties.setProperty("my.prop.main", "main");
        mainProperties.setProperty("my.prop.common", "main");
        mainProperties.setProperty("my.prop.profile", "main");
        try (FileOutputStream out = new FileOutputStream(tempDir.resolve("config.properties").toFile())) {
            mainProperties.store(out, null);
        }

        Properties commonProperties = new Properties();
        commonProperties.setProperty("my.prop.common", "common");
        commonProperties.setProperty("my.prop.profile", "common");
        try (FileOutputStream out = new FileOutputStream(tempDir.resolve("config-common.properties").toFile())) {
            commonProperties.store(out, null);
        }

        Properties devProperties = new Properties();
        devProperties.setProperty("my.prop.dev", "dev");
        devProperties.setProperty("my.prop.profile", "dev");
        try (FileOutputStream out = new FileOutputStream(tempDir.resolve("config-dev.properties").toFile())) {
            devProperties.store(out, null);
        }

        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDefaultSources()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withProfile("common,dev")
                .withDefaultValue(SMALLRYE_CONFIG_LOCATIONS, tempDir.resolve("config.properties").toUri().toString())
                .build();

        assertEquals("main", config.getConfigValue("my.prop.main").getValue());
        assertEquals("common", config.getConfigValue("my.prop.common").getValue());
        assertEquals("dev", config.getConfigValue("my.prop.profile").getValue());
    }

    @Test
    void onlyProfileFile(@TempDir Path tempDir) throws Exception {
        Properties devProperties = new Properties();
        devProperties.setProperty("my.prop.dev", "dev");
        devProperties.setProperty("my.prop.profile", "dev");
        try (FileOutputStream out = new FileOutputStream(tempDir.resolve("config-dev.properties").toFile())) {
            devProperties.store(out, null);
        }

        SmallRyeConfigBuilder builder = new SmallRyeConfigBuilder()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withProfile("common,dev")
                .withDefaultValue(SMALLRYE_CONFIG_LOCATIONS, tempDir.resolve("config.properties").toUri().toString());

        assertThrows(IllegalArgumentException.class, builder::build);
    }

    @Test
    void indexedLocations(@TempDir Path tempDir) throws Exception {
        Properties extraA = new Properties();
        extraA.setProperty("greeting.a", "from extra-a");
        try (FileOutputStream out = new FileOutputStream(tempDir.resolve("extra-a.properties").toFile())) {
            extraA.store(out, null);
        }

        Properties extraB = new Properties();
        extraB.setProperty("greeting.b", "from extra-b");
        try (FileOutputStream out = new FileOutputStream(tempDir.resolve("extra-b.properties").toFile())) {
            extraB.store(out, null);
        }

        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withSources(config(
                        SMALLRYE_CONFIG_LOCATIONS + "[0]", tempDir.resolve("extra-a.properties").toUri().toString(),
                        SMALLRYE_CONFIG_LOCATIONS + "[1]", tempDir.resolve("extra-b.properties").toUri().toString()))
                .build();

        assertEquals("from extra-a", config.getConfigValue("greeting.a").getValue());
        assertEquals("from extra-b", config.getConfigValue("greeting.b").getValue());
    }

    @Test
    void indexedLocationWithComma(@TempDir Path tempDir) throws Exception {
        Path dir = Files.createDirectory(tempDir.resolve("with,comma"));
        Path extraA = writeProperties(dir.resolve("extra-a.properties"), "greeting.a", "from extra-a");
        Path extraB = writeProperties(tempDir.resolve("extra-b.properties"), "greeting.b", "from extra-b");

        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withSources(config(
                        SMALLRYE_CONFIG_LOCATIONS + "[0]", extraA.toUri().toString(),
                        SMALLRYE_CONFIG_LOCATIONS + "[1]", extraB.toUri().toString()))
                .build();

        assertEquals("from extra-a", config.getConfigValue("greeting.a").getValue());
        assertEquals("from extra-b", config.getConfigValue("greeting.b").getValue());
    }

    @Test
    void commaSeparatedLocationsInHigherOrdinalOverrideIndexed(@TempDir Path tempDir) throws Exception {
        Path extraA = writeProperties(tempDir.resolve("extra-a.properties"), "greeting.a", "from extra-a");
        Path extraB = writeProperties(tempDir.resolve("extra-b.properties"), "greeting.b", "from extra-b");

        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withSources(new PropertiesConfigSource(
                        Map.of(SMALLRYE_CONFIG_LOCATIONS + "[0]", extraA.toUri().toString()), "indexed", 100))
                .withSources(new PropertiesConfigSource(
                        Map.of(SMALLRYE_CONFIG_LOCATIONS, extraB.toUri().toString()), "comma", 200))
                .build();

        assertNull(config.getConfigValue("greeting.a").getValue());
        ConfigValue greetingB = config.getConfigValue("greeting.b");
        assertEquals("from extra-b", greetingB.getValue());
        assertEquals(200, greetingB.getConfigSourceOrdinal());
    }

    @Test
    void indexedLocationsInHigherOrdinalOverrideCommaSeparated(@TempDir Path tempDir) throws Exception {
        Path extraA = writeProperties(tempDir.resolve("extra-a.properties"), "greeting.a", "from extra-a");
        Path extraB = writeProperties(tempDir.resolve("extra-b.properties"), "greeting.b", "from extra-b");

        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withSources(new PropertiesConfigSource(
                        Map.of(SMALLRYE_CONFIG_LOCATIONS + "[0]", extraA.toUri().toString()), "indexed", 200))
                .withSources(new PropertiesConfigSource(
                        Map.of(SMALLRYE_CONFIG_LOCATIONS, extraB.toUri().toString()), "comma", 100))
                .build();

        ConfigValue greetingA = config.getConfigValue("greeting.a");
        assertEquals("from extra-a", greetingA.getValue());
        assertEquals(200, greetingA.getConfigSourceOrdinal());
        assertNull(config.getConfigValue("greeting.b").getValue());
    }

    @Test
    void indexedLocationsStopAtFirstMissingIndex(@TempDir Path tempDir) throws Exception {
        Path extraA = writeProperties(tempDir.resolve("extra-a.properties"), "greeting.a", "from extra-a");
        Path extraC = writeProperties(tempDir.resolve("extra-c.properties"), "greeting.c", "from extra-c");

        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withSources(config(
                        SMALLRYE_CONFIG_LOCATIONS + "[0]", extraA.toUri().toString(),
                        SMALLRYE_CONFIG_LOCATIONS + "[2]", extraC.toUri().toString()))
                .build();

        assertEquals("from extra-a", config.getConfigValue("greeting.a").getValue());
        assertNull(config.getConfigValue("greeting.c").getValue());
    }

    @Test
    void profileIndexedLocations(@TempDir Path tempDir) throws Exception {
        Path extraA = writeProperties(tempDir.resolve("extra-a.properties"), "greeting.a", "from extra-a");
        Path extraB = writeProperties(tempDir.resolve("extra-b.properties"), "greeting.b", "from extra-b");

        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withProfile("dev")
                .withSources(config(
                        "%dev." + SMALLRYE_CONFIG_LOCATIONS + "[0]", extraA.toUri().toString(),
                        "%prod." + SMALLRYE_CONFIG_LOCATIONS + "[0]", extraB.toUri().toString()))
                .build();

        assertEquals("from extra-a", config.getConfigValue("greeting.a").getValue());
        assertNull(config.getConfigValue("greeting.b").getValue());
    }

    @Test
    void profilesHttp() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(0), 0);
        server.createContext("/config.properties", exchange -> {
            Properties mainProperties = new Properties();
            mainProperties.setProperty("config_ordinal", "150");
            mainProperties.setProperty("my.prop.main", "main");
            mainProperties.setProperty("my.prop.common", "main");
            mainProperties.setProperty("my.prop.profile", "main");
            StringWriter writer = new StringWriter();
            mainProperties.store(writer, null);
            byte[] bytes = writer.toString().getBytes();
            exchange.sendResponseHeaders(200, writer.toString().length());
            exchange.getResponseBody().write(bytes);
            exchange.getResponseBody().flush();
            exchange.getResponseBody().close();
        });

        server.createContext("/config-common.properties", exchange -> {
            Properties commonProperties = new Properties();
            commonProperties.setProperty("my.prop.common", "common");
            commonProperties.setProperty("my.prop.profile", "common");
            StringWriter writer = new StringWriter();
            commonProperties.store(writer, null);
            byte[] bytes = writer.toString().getBytes();
            exchange.sendResponseHeaders(200, writer.toString().length());
            exchange.getResponseBody().write(bytes);
            exchange.getResponseBody().flush();
            exchange.getResponseBody().close();
        });

        server.createContext("/config-dev.properties", exchange -> {
            Properties devProperties = new Properties();
            devProperties.setProperty("my.prop.dev", "dev");
            devProperties.setProperty("my.prop.profile", "dev");
            StringWriter writer = new StringWriter();
            devProperties.store(writer, null);
            byte[] bytes = writer.toString().getBytes();
            exchange.sendResponseHeaders(200, writer.toString().length());
            exchange.getResponseBody().write(bytes);
            exchange.getResponseBody().flush();
            exchange.getResponseBody().close();
        });

        server.start();

        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDefaultSources()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withProfile("common,dev,unknown")
                .withDefaultValue(SMALLRYE_CONFIG_LOCATIONS,
                        "http://localhost:" + server.getAddress().getPort() + "/config.properties")
                .build();

        assertEquals("main", config.getConfigValue("my.prop.main").getValue());
        assertEquals("common", config.getConfigValue("my.prop.common").getValue());
        assertEquals("dev", config.getConfigValue("my.prop.profile").getValue());

        server.stop(0);
    }

    @Test
    void fallbackWithProfiles() throws Exception {
        URLStreamHandler handler = new URLStreamHandler() {
            @Override
            protected URLConnection openConnection(URL u) {
                return new URLConnection(u) {
                    @Override
                    public void connect() {
                    }

                    @Override
                    public InputStream getInputStream() {
                        if (u.getFile().contains("-prod.properties")) {
                            return new ByteArrayInputStream("my.prop=prod\n".getBytes(StandardCharsets.UTF_8));
                        }
                        return new ByteArrayInputStream("my.prop=default\n".getBytes(StandardCharsets.UTF_8));
                    }
                };
            }
        };

        URL mainUrl = new URL("custom", null, -1, "META-INF/microprofile-config.properties", handler);
        URL prodUrl = new URL("custom", null, -1, "META-INF/microprofile-config-prod.properties", handler);

        ClassLoader classLoader = new ClassLoader() {
            @Override
            public Enumeration<URL> getResources(String name) {
                if (name.equals("META-INF/microprofile-config.properties")) {
                    return Collections.enumeration(List.of(mainUrl));
                }
                if (name.equals("META-INF/microprofile-config-prod.properties")) {
                    return Collections.enumeration(List.of(prodUrl));
                }
                return Collections.emptyEnumeration();
            }

            @Override
            public URL getResource(String name) {
                if (name.equals("META-INF/microprofile-config.properties")) {
                    return mainUrl;
                }
                if (name.equals("META-INF/microprofile-config-prod.properties")) {
                    return prodUrl;
                }
                return null;
            }
        };

        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .forClassLoader(classLoader)
                .addDefaultSources()
                .addDefaultInterceptors()
                .withProfile("prod")
                .build();

        assertEquals("prod", config.getConfigValue("my.prop").getValue());
    }

    @Test
    void ordinal() {
        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withSources(config(SMALLRYE_CONFIG_LOCATIONS, "more.properties", "config_ordinal", "1000"))
                .build();

        assertEquals("5678", config.getConfigValue("more.prop").getValue());
        assertEquals(1000, config.getConfigValue("more.prop").getConfigSourceOrdinal());
    }

    @Test
    void warningConfigLocationsNotFound() {
        new SmallRyeConfigBuilder()
                .addDiscoveredSources()
                .withSources(config(SMALLRYE_CONFIG_LOCATIONS, "not.found"))
                .build();

        assertEquals("SRCFG01005: Could not find sources with smallrye.config.locations in not.found",
                logCapture.records().get(0).getMessage());
    }

    @Test
    void warningConfigLocationsNotFoundFromExisting() {
        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDiscoveredSources()
                .withSources(config(SMALLRYE_CONFIG_LOCATIONS, "more.properties", "config_ordinal", "1000"))
                .build();

        assertEquals("5678", config.getConfigValue("more.prop").getValue());
        assertTrue(logCapture.records().isEmpty());

        SmallRyeConfigBuilder builder = new SmallRyeConfigBuilder().addDefaultInterceptors();
        for (ConfigSource configSource : config.getConfigSources()) {
            builder.withSources(configSource);
        }
        builder.build();
        assertTrue(logCapture.records().isEmpty());
    }

    @Test
    void profileSourcesInContext(@TempDir Path tempDir) throws Exception {
        Properties mainProperties = new Properties();
        mainProperties.setProperty("config_ordinal", "150");
        mainProperties.setProperty("my.prop.main", "main");
        try (FileOutputStream out = new FileOutputStream(tempDir.resolve("config.properties").toFile())) {
            mainProperties.store(out, null);
        }

        Properties devProperties = new Properties();
        devProperties.setProperty("my.prop.dev", "dev");
        try (FileOutputStream out = new FileOutputStream(tempDir.resolve("config-dev.properties").toFile())) {
            devProperties.store(out, null);
        }

        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDefaultSources()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withProfile("dev")
                .withSources(new ConfigSourceProvider() {
                    @Override
                    public Iterable<ConfigSource> getConfigSources(final ClassLoader forClassLoader) {
                        AbstractLocationConfigSourceLoader configSourceLoader = new AbstractLocationConfigSourceLoader() {
                            @Override
                            protected String[] getFileExtensions() {
                                return new String[] { "properties" };
                            }

                            @Override
                            protected ConfigSource loadConfigSource(final URL url, final int ordinal) throws IOException {
                                return new PropertiesConfigSource(url, ordinal);
                            }
                        };

                        return configSourceLoader.loadConfigSources(tempDir.resolve("config.properties").toUri().toString(),
                                250);
                    }
                })
                .withSources(new ConfigSourceFactory() {
                    @Override
                    public Iterable<ConfigSource> getConfigSources(final ConfigSourceContext context) {
                        Map<String, String> values = new HashMap<>();
                        values.put("context.main", context.getValue("my.prop.main").getRawValue());
                        values.put("context.dev", context.getValue("my.prop.dev").getRawValue());
                        return Collections.singletonList(new MapBackedConfigSource("map", values) {
                        });
                    }
                })
                .build();

        assertEquals("main", config.getConfigValue("my.prop.main").getValue());
        assertEquals("dev", config.getConfigValue("my.prop.dev").getValue());
        assertEquals("main", config.getConfigValue("context.main").getValue());
        assertEquals("dev", config.getConfigValue("context.dev").getValue());
    }

    @Test
    void missingFile() {
        assertThrows(IllegalArgumentException.class, () -> buildConfig("file:/not-found.properties"));
    }

    @Test
    void multipleProfilesAndFiles(@TempDir Path tempDir) throws Exception {
        Properties mainProperties = new Properties();
        mainProperties.setProperty("my.prop", "main");
        mainProperties.setProperty("only-in-unprofiled", "unprofiled");
        try (FileOutputStream out = new FileOutputStream(tempDir.resolve("application.properties").toFile())) {
            mainProperties.store(out, null);
        }

        Properties baseProperties = new Properties();
        baseProperties.setProperty("my.prop", "base");
        baseProperties.setProperty("only-in-base", "base");
        try (FileOutputStream out = new FileOutputStream(tempDir.resolve("application-base.properties").toFile())) {
            baseProperties.store(out, null);
        }

        Properties prodProperties = new Properties();
        prodProperties.setProperty("my.prop", "prod");
        prodProperties.setProperty("only-in-prod", "prod");
        try (FileOutputStream out = new FileOutputStream(tempDir.resolve("application-prod.properties").toFile())) {
            prodProperties.store(out, null);
        }

        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withDefaultValue(SMALLRYE_CONFIG_LOCATIONS, tempDir.resolve("application.properties").toUri().toString())
                .withProfiles(List.of("base", "prod"))
                .build();

        assertTrue(config.getProfiles().contains("base"));
        assertTrue(config.getProfiles().contains("prod"));
        assertEquals("unprofiled", config.getConfigValue("only-in-unprofiled").getValue());
        assertEquals("base", config.getConfigValue("only-in-base").getValue());
        assertEquals("prod", config.getConfigValue("only-in-prod").getValue());
        assertEquals("prod", config.getConfigValue("my.prop").getValue());
    }

    @Test
    void locationsOverrideInFactoryContext(@TempDir Path tempDir) throws Exception {
        Properties properties = new Properties();
        properties.setProperty("config_ordinal", "1000");
        properties.setProperty("factory.url", "location");
        try (FileOutputStream out = new FileOutputStream(tempDir.resolve("config.properties").toFile())) {
            properties.store(out, null);
        }

        ContextValueConfigSourceFactory factory = new ContextValueConfigSourceFactory();
        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withSources(config("factory.url", "main"))
                .withSources(factory)
                .withDefaultValue(SMALLRYE_CONFIG_LOCATIONS, tempDir.resolve("config.properties").toUri().toString())
                .build();

        assertEquals("location", config.getConfigValue("factory.url").getValue());
        assertEquals(config.getConfigValue("factory.url").getValue(), factory.url);
    }

    @Test
    void locationsInConfigurableFactoryContext(@TempDir Path tempDir) throws Exception {
        Properties properties = new Properties();
        properties.setProperty("factory.url", "location");
        try (FileOutputStream out = new FileOutputStream(tempDir.resolve("config.properties").toFile())) {
            properties.store(out, null);
        }

        MappingValueConfigSourceFactory factory = new MappingValueConfigSourceFactory();
        SmallRyeConfig config = new SmallRyeConfigBuilder()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withSources(factory)
                .withDefaultValue(SMALLRYE_CONFIG_LOCATIONS, tempDir.resolve("config.properties").toUri().toString())
                .build();

        assertEquals("location", config.getConfigValue("factory.url").getValue());
        assertEquals("location", factory.url);
    }

    static class ContextValueConfigSourceFactory implements ConfigSourceFactory {
        String url;

        @Override
        public Iterable<ConfigSource> getConfigSources(final ConfigSourceContext context) {
            url = context.getValue("factory.url").getValue();
            return Collections.emptyList();
        }
    }

    @ConfigMapping(prefix = "factory")
    interface FactoryConfig {
        Optional<String> url();
    }

    static class MappingValueConfigSourceFactory implements ConfigSourceFactory.ConfigurableConfigSourceFactory<FactoryConfig> {
        String url;

        @Override
        public Iterable<ConfigSource> getConfigSources(final ConfigSourceContext context, final FactoryConfig config) {
            url = config.url().orElse(null);
            return Collections.emptyList();
        }
    }

    private static Path writeProperties(Path file, String key, String value) throws IOException {
        Properties properties = new Properties();
        properties.setProperty(key, value);
        try (FileOutputStream out = new FileOutputStream(file.toFile())) {
            properties.store(out, null);
        }
        return file;
    }

    private static SmallRyeConfig buildConfig(String... locations) {
        return new SmallRyeConfigBuilder()
                .addDiscoveredSources()
                .addDefaultInterceptors()
                .withDefaultValue(SMALLRYE_CONFIG_LOCATIONS, String.join(",", locations))
                .build();
    }

    private static int countSources(SmallRyeConfig config) {
        return (int) stream(config.getConfigSources().spliterator(), false).filter(PropertiesConfigSource.class::isInstance)
                .count();
    }
}
