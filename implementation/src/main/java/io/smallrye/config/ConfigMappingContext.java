package io.smallrye.config;

import static io.smallrye.config.ConfigMappingHandler.Handlers.find;
import static io.smallrye.config.ConfigValidationException.Problem;
import static io.smallrye.config.Converters.createCollectionFactory;
import static io.smallrye.config.Converters.newOptionalConverter;
import static io.smallrye.config.Converters.newSecretConverter;
import static io.smallrye.config.common.utils.StringUtil.unindexed;
import static io.smallrye.config.common.utils.StringUtil.unquoted;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.UndeclaredThrowableException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Supplier;

import org.eclipse.microprofile.config.spi.Converter;

import io.smallrye.config.ConfigMapping.BeanStyleGetters;
import io.smallrye.config.ConfigMapping.NamingStrategy;
import io.smallrye.config.ConfigMappingLoader.ConfigClassImplementation;
import io.smallrye.config.ConfigMappings.ConfigClass;
import io.smallrye.config.SmallRyeConfigBuilder.MappingBuilder;
import io.smallrye.config._private.ConfigLogging;
import io.smallrye.config._private.ConfigMessages;

/**
 * A mapping context. This is used by generated classes during configuration mapping, and is released once the configuration
 * mapping has completed.
 */
public final class ConfigMappingContext {
    private final SmallRyeConfig config;
    private final List<String> sortedPropertyNames;
    private final Map<Class<?>, Map<String, Object>> mappings = new IdentityHashMap<>();
    private final Map<Class<?>, Converter<?>> converterInstances = new IdentityHashMap<>();

    private final StringBuilder nameBuilder = new StringBuilder();
    private final Map<String, String> nameAliases = new HashMap<>();
    private final Map<String, Set<String>> pathAliases = new HashMap<>();
    private final Set<String> usedProperties = new HashSet<>();
    private final List<Problem> problems = new ArrayList<>();

    private NamingStrategy namingStrategy = NamingStrategy.KEBAB_CASE;
    private BeanStyleGetters beanStyleGetters = BeanStyleGetters.DISABLED;
    private boolean resolvedNonDefault = false;

    public ConfigMappingContext(
            final SmallRyeConfig config,
            final MappingBuilder mappingBuilder) {

        this.config = config;
        // unfortunately config.getPropertyNames() returns an Iterable so we can't size the list in advance
        List<String> sorted = new ArrayList<>();
        for (String name : config.getPropertyNames()) {
            sorted.add(name);
        }
        Collections.sort(sorted);
        this.sortedPropertyNames = sorted;

        for (Map.Entry<ConfigClass, Object> entry : mappingBuilder.getMappingsInstances().entrySet()) {
            Class<?> type = entry.getKey().getType();
            String prefix = entry.getKey().getPrefix();
            Object instance = entry.getValue();
            this.mappings.computeIfAbsent(type, k -> new HashMap<>(4)).put(prefix, instance);
        }

        for (ConfigClass configClass : mappingBuilder.getMappings()) {
            Class<?> type = configClass.getType();
            String prefix = configClass.getPrefix();
            applyPrefix(configClass.getPrefix());
            Object instance = constructMapping(type, mappingBuilder.getMappingsTemplates().get(configClass));
            this.mappings.computeIfAbsent(type, k -> new HashMap<>(4)).put(prefix, instance);
        }
    }

    Map<Class<?>, Map<String, Object>> getMappings() {
        return mappings;
    }

    /**
     * @param interfaceType the mapping interface or configuration class
     * @param template the instance of the configuration class to populate, or {@code null} to create a new instance
     */
    @SuppressWarnings("unchecked")
    <T> T constructMapping(Class<T> interfaceType, Object template) {
        int problemsCount = problems.size();
        Object mappingObject = constructGroup(interfaceType);
        if (problemsCount != problems.size()) {
            return (T) mappingObject;
        }
        try {
            ConfigValidator validator = config.getConfigValidator();
            if (mappingObject instanceof ConfigMappingClass.Mapper mapper) {
                if (template != null) {
                    mappingObject = mapper.map(template);
                } else if (ConfigMappingClass.hasNoArgsConstructor(interfaceType)) {
                    mappingObject = mapper.map();
                } else {
                    throw ConfigMessages.msg.mappingClassRequiresTemplate(interfaceType);
                }
                if (!validator.equals(ConfigValidator.EMPTY)) {
                    config.getConfigValidator()
                            .validateMapping(ConfigMappingClass.get(interfaceType, find(interfaceType)), mappingObject);
                }
            } else {
                if (!validator.equals(ConfigValidator.EMPTY)) {
                    config.getConfigValidator()
                            .validateMapping(ConfigMappingInterface.get(interfaceType, find(interfaceType)), mappingObject);
                }
            }
        } catch (ConfigValidationException e) {
            problems.addAll(Arrays.asList(e.getProblems()));
        }
        return (T) mappingObject;
    }

    <T> T constructGroup(Class<T> interfaceType) {
        // Save the current naming / style, because the nested / child element may override it
        NamingStrategy namingStrategy = this.namingStrategy;
        BeanStyleGetters beanStyleGetters = this.beanStyleGetters;
        T mappingObject = ConfigClassImplementation.get(interfaceType).newInstance(this);
        // restore the naming / style
        applyNamingStrategy(namingStrategy);
        applyBeanStyleGetters(beanStyleGetters);
        return mappingObject;
    }

    @SuppressWarnings("unchecked")
    <T> T constructGroup(Supplier<T> groupSupplier) {
        // Save the current naming / style, because the nested / child element may override it
        NamingStrategy namingStrategy = this.namingStrategy;
        BeanStyleGetters beanStyleGetters = this.beanStyleGetters;
        T mappingObject = groupSupplier.get();
        // restore the naming / style
        applyNamingStrategy(namingStrategy);
        applyBeanStyleGetters(beanStyleGetters);
        // Nested elements may have to be unwrapped
        if (mappingObject instanceof ConfigMappingClass.Mapper) {
            mappingObject = (T) ((ConfigMappingClass.Mapper) mappingObject).map();
        }
        return mappingObject;
    }

    @SuppressWarnings("unchecked")
    <T> Converter<T> getConverterInstance(Class<? extends Converter<? extends T>> converterType) {
        return (Converter<T>) converterInstances.computeIfAbsent(converterType, t -> {
            try {
                return (Converter<T>) t.getConstructor().newInstance();
            } catch (InstantiationException e) {
                throw new InstantiationError(e.getMessage());
            } catch (IllegalAccessException e) {
                throw new IllegalAccessError(e.getMessage());
            } catch (InvocationTargetException e) {
                try {
                    throw e.getCause();
                } catch (RuntimeException | Error e2) {
                    throw e2;
                } catch (Throwable t2) {
                    throw new UndeclaredThrowableException(t2);
                }
            } catch (NoSuchMethodException e) {
                throw new NoSuchMethodError(e.getMessage());
            }
        });
    }

    public void applyPrefix(final String prefix) {
        this.nameBuilder.replace(0, nameBuilder.length(), prefix);
    }

    public void applyNamingStrategy(final NamingStrategy namingStrategy) {
        if (namingStrategy != null) {
            this.namingStrategy = namingStrategy;
        }
    }

    public void applyBeanStyleGetters(final BeanStyleGetters beanStyleGetters) {
        if (beanStyleGetters != null) {
            this.beanStyleGetters = beanStyleGetters;
        }
    }

    /**
     * Applies the bean-style getter rule and then the naming strategy. The two are applied directly rather than through
     * {@code beanStyleGetters.andThen(namingStrategy)}, which allocates a new composed function for each property name.
     */
    private String applyNaming(final String name) {
        return namingStrategy.apply(beanStyleGetters.apply(name));
    }

    private String toPropertyName(final String name, final boolean applyNamingStrategy) {
        if (name.isEmpty()) {
            return nameBuilder.toString();
        }

        int length = nameBuilder.length();
        if (!nameBuilder.isEmpty()) {
            nameBuilder.append('.');
        }

        if (applyNamingStrategy) {
            nameBuilder.append(applyNaming(name));
        } else {
            nameBuilder.append(name);
        }
        String propertyName = nameBuilder.toString();
        nameBuilder.setLength(length);
        return propertyName;
    }

    private <V> Converter<V> getConverter(final Class<V> rawType, final Class<? extends Converter<V>> convertWith) {
        return convertWith == null ? config.requireConverter(rawType) : getConverterInstance(convertWith);
    }

    @SuppressWarnings("unused")
    public void problem(RuntimeException problem) {
        problems.add(new Problem(problem.toString()));
    }

    List<Problem> getProblems() {
        return problems;
    }

    /**
     * @param ignores the names to exclude from the validation
     * @param reporter the reporter to hand off unused names, and to set how the validation reports an unknown name
     */
    void reportUnknown(final PropertyNamesMatcher<?> ignores, final ConfigUnknownReporter reporter) {
        boolean warn = reporter.mode() == ConfigUnknownReporter.Mode.WARN;
        Set<String> prefixes = new HashSet<>();
        for (Map<String, Object> value : this.mappings.values()) {
            // we could also filter prefixes here but it doesn't seem necessary considering the cardinality
            prefixes.addAll(value.keySet());
        }
        if (prefixes.contains("")) {
            prefixes.clear();
        }

        for (String propertyName : config.getPropertyNames()) {
            if (usedProperties.contains(propertyName)) {
                continue;
            }

            if (reporter.accepts(propertyName)) {
                ConfigValue configValue = config.getConfigValue(propertyName);
                if (!isEnv(configValue)) {
                    reporter.report(propertyName, configValue);
                }
                continue;
            }

            for (String prefix : prefixes) {
                if (isPropertyInRoot(propertyName, prefix)) {
                    // Most names are not in a root, so only match the ignores for the ones that are
                    if (ignores.matches(propertyName)) {
                        break;
                    }
                    ConfigValue configValue = config.getConfigValue(propertyName);
                    if (!isEnv(configValue)) {
                        if (warn) {
                            ConfigLogging.log.propertyDoesNotMapToAnyRoot(propertyName, configValue.getLocation());
                        } else {
                            problems.add(new Problem(
                                    ConfigMessages.msg.propertyDoesNotMapToAnyRoot(propertyName, configValue.getLocation())));
                        }
                    }
                    // Prefixes may overlap, so stop to report the name only once
                    break;
                }
            }
        }
    }

    private static boolean isEnv(final ConfigValue configValue) {
        // TODO - https://github.com/quarkusio/quarkus/issues/38479
        return configValue.getSourceName() != null && configValue.getSourceName().startsWith(EnvConfigSource.NAME);
    }

    private static boolean isPropertyInRoot(final String property, final String root) {
        if (property.equals(root)) {
            return true;
        }

        // if property is less than the root no way to match
        if (property.length() <= root.length()) {
            return false;
        }

        // foo.bar
        // foo.bar."baz"
        // foo.bar[0]
        char c = property.charAt(root.length());
        if ((c == '.') || c == '[') {
            return property.startsWith(root);
        }

        return false;
    }

    private String resolveName(final String propertyName) {
        return nameAliases.getOrDefault(propertyName, propertyName);
    }

    private Set<String> resolvePaths(final String path) {
        Set<String> paths = pathAliases.get(path);
        return paths != null ? paths : Set.of(path);
    }

    @SuppressWarnings("unchecked")
    public class ObjectCreator<T> {
        private T root;
        private List<Consumer<Function<String, Object>>> creators;

        public ObjectCreator(final String path) {
            this(path, true);
        }

        public ObjectCreator(final String path, final boolean applyNamingStrategy) {
            this.creators = List.of(new Consumer<Function<String, Object>>() {
                @Override
                public void accept(Function<String, Object> get) {
                    int length = nameBuilder.length();
                    if (!path.isEmpty()) {
                        if (!nameBuilder.isEmpty()) {
                            nameBuilder.append('.');
                        }
                        if (applyNamingStrategy) {
                            nameBuilder.append(applyNaming(path));
                        } else {
                            nameBuilder.append(path);
                        }
                    }
                    root = (T) get.apply(nameBuilder.toString());
                    nameBuilder.setLength(length);
                }
            });
        }

        public <K> ObjectCreator<T> map(
                final Class<K> keyRawType,
                final Class<? extends Converter<K>> keyConvertWith) {
            return map(keyRawType, keyConvertWith, null, null);
        }

        public <K> ObjectCreator<T> map(
                final Class<K> keyRawType,
                final Class<? extends Converter<K>> keyConvertWith,
                final String unnamedKey,
                final Iterable<String> keys) {
            return map(keyRawType, keyConvertWith, unnamedKey, true, keys, null, null);
        }

        public <K, V> ObjectCreator<T> map(
                final Class<K> keyRawType,
                final Class<? extends Converter<K>> keyConvertWith,
                final String unnamedKey,
                final Iterable<String> keys,
                final Supplier<V> defaultValue) {
            return map(keyRawType, keyConvertWith, unnamedKey, true, keys, defaultValue, null);
        }

        public <K, V> ObjectCreator<T> map(
                final Class<K> keyRawType,
                final Class<? extends Converter<K>> keyConvertWith,
                final String unnamedKey,
                final boolean unnamedEager,
                final Iterable<String> keys,
                final Supplier<V> defaultValue,
                final Supplier<V> unnamedDefaultSupplier) {
            Converter<K> keyConverter = keyConvertWith == null ? config.requireConverter(keyRawType)
                    : getConverterInstance(keyConvertWith);
            List<Consumer<Function<String, Object>>> nestedCreators = new ArrayList<>();
            for (Consumer<Function<String, Object>> creator : this.creators) {
                creator.accept(new Function<String, Object>() {
                    @Override
                    public Object apply(final String path) {
                        V defaultInstance = null;
                        if (defaultValue != null) {
                            int length = nameBuilder.length();
                            nameBuilder.append(".*");
                            defaultInstance = constructGroup(defaultValue);
                            nameBuilder.setLength(length);
                        }
                        Map<K, V> map = defaultInstance != null ? new MapWithDefault<>(defaultInstance) : new HashMap<>();

                        if (unnamedKey != null) {
                            if (unnamedEager) {
                                nestedCreators.add(new Consumer<>() {
                                    @Override
                                    public void accept(Function<String, Object> get) {
                                        V value = (V) get.apply(path);
                                        if (value != null) {
                                            map.put(unnamedKey.isEmpty() ? null : keyConverter.convert(unnamedKey), value);
                                        }
                                    }
                                });
                            } else {
                                V unnamedDefault = defaultInstance;
                                if (unnamedDefault == null && unnamedDefaultSupplier != null) {
                                    int problemsBefore = problems.size();
                                    int length = nameBuilder.length();
                                    nameBuilder.append(".*");
                                    unnamedDefault = constructGroup(unnamedDefaultSupplier);
                                    nameBuilder.setLength(length);
                                    if (problems.size() > problemsBefore) {
                                        problems.subList(problemsBefore, problems.size()).clear();
                                        unnamedDefault = null;
                                    }
                                }
                                final V unnamedDefaultInstance = unnamedDefault;
                                nestedCreators.add(new Consumer<>() {
                                    @Override
                                    public void accept(Function<String, Object> get) {
                                        resolvedNonDefault = false;
                                        V value = (V) get.apply(path);
                                        if (value != null && (resolvedNonDefault || !value.equals(unnamedDefaultInstance))) {
                                            map.put(unnamedKey.isEmpty() ? null : keyConverter.convert(unnamedKey), value);
                                        }
                                    }
                                });
                            }
                        }

                        // raw map keys (quoted, unquoted, or multi) to all property names that share that key.
                        // used to determine whether a named key's properties were already consumed by the unnamed creator.
                        Map<String, List<String>> mapKeyProperties = new HashMap<>();

                        if (keys != null) {
                            for (String key : keys) {
                                mapKeyProperties.putIfAbsent(quoted(key), new ArrayList<>());
                            }
                        }
                        // no keys provider, or the provider supplied no keys, so discover them from the property names
                        if (mapKeyProperties.isEmpty()) {
                            // the map may be under a path with aliases
                            for (String mapPath : resolvePaths(path)) {
                                // the names under the map path are contiguous in the sorted names
                                int idx = Collections.binarySearch(sortedPropertyNames, mapPath);
                                for (int i = idx >= 0 ? idx : -(idx + 1); i < sortedPropertyNames.size(); i++) {
                                    String propertyName = sortedPropertyNames.get(i);
                                    if (!propertyName.startsWith(mapPath)) {
                                        break;
                                    }
                                    if (propertyName.length() > mapPath.length() + 1 // only consider properties bigger than the map path
                                            && (mapPath.isEmpty() || propertyName.charAt(mapPath.length()) == '.')) { // next char must be a dot (for the key)

                                        // start at the map root path
                                        NameIterator mapProperty = !mapPath.isEmpty()
                                                ? new NameIterator(propertyName, mapPath.length())
                                                : new NameIterator(propertyName);
                                        // raw map key used to build the full map path
                                        String mapKey = unindexed(
                                                propertyName.substring(mapProperty.getPosition() + 1,
                                                        mapProperty.getNextEnd()));
                                        // group all property names under the same raw map key
                                        mapKeyProperties.computeIfAbsent(mapKey, key -> new ArrayList<>()).add(propertyName);
                                    }
                                }
                            }
                        }

                        // deduplicate map keys. single segment keys quoted or unquoted are the same key
                        Set<String> mapKeys = new HashSet<>(mapKeyProperties.size());
                        for (String mapKey : mapKeyProperties.keySet()) {
                            String unquotedKey = unquoted(mapKey);
                            String quotedKey = "\"" + unquotedKey + "\"";
                            // if we find both the quoted and unquoted map key, prefer the quoted and look up the
                            // properties that are only set with the unquoted key
                            if (mapKeys.contains(unquotedKey) || mapKeys.contains(quotedKey)) {
                                mapKeys.remove(unquotedKey);
                                mapKeys.add(quotedKey);
                                addAliases(path, quotedKey, unquotedKey, mapKeyProperties.get(quotedKey),
                                        mapKeyProperties.get(unquotedKey));
                                // merge the property list of the losing key into the winner
                                mapKeyProperties.get(quotedKey).addAll(mapKeyProperties.get(unquotedKey));
                            } else {
                                mapKeys.add(mapKey);
                            }
                        }

                        for (String mapKey : mapKeys) {
                            nestedCreators.add(new Consumer<>() {
                                @Override
                                public void accept(Function<String, Object> get) {
                                    // When we use the unnamed key and nested elements, we don't know if
                                    // properties reference a nested element name or a named key. Since unnamed key
                                    // creator runs first, we know which property names were used and skip those.
                                    if (unnamedKey != null && !unnamedKey.isEmpty()) {
                                        // mapKeyProperties is keyed by the raw map key, matching mapKey directly.
                                        // The list is empty for keys provided via @WithKeys (no scanned properties).
                                        List<String> properties = mapKeyProperties.get(mapKey);
                                        if (!properties.isEmpty()) {
                                            boolean allUsed = true;
                                            for (String mapProperty : properties) {
                                                if (!usedProperties.contains(mapProperty)) {
                                                    allUsed = false;
                                                    break;
                                                }
                                            }
                                            if (allUsed) {
                                                return;
                                            }
                                        }
                                    }

                                    // This is the full path plus the map key
                                    String pathMapKey = path.isEmpty() ? mapKey : mapKey.isEmpty() ? path : path + "." + mapKey;
                                    V value = (V) get.apply(pathMapKey);
                                    if (value != null) {
                                        map.put(keyConverter.convert(unquoted(mapKey)), value);
                                    }
                                }
                            });
                        }
                        return map;
                    }
                });
            }
            this.creators = nestedCreators;
            return this;
        }

        public <V, C extends Collection<V>> ObjectCreator<T> collection(final Class<C> collectionRawType) {
            List<Consumer<Function<String, Object>>> nestedCreators = new ArrayList<>();
            IntFunction<? extends Collection<V>> collectionFactory = createCollectionFactory(collectionRawType);
            for (Consumer<Function<String, Object>> creator : this.creators) {
                creator.accept(new Function<String, Object>() {
                    @Override
                    public Object apply(final String path) {
                        // This is ordered, so it shouldn't require a set by index
                        List<Integer> indexes = getIndexes(path);
                        Collection<V> collection = collectionFactory.apply(indexes.size());
                        for (Integer index : indexes) {
                            nestedCreators.add(new Consumer<Function<String, Object>>() {
                                @Override
                                public void accept(final Function<String, Object> get) {
                                    collection.add((V) get.apply(path + "[" + index + "]"));
                                }
                            });
                        }
                        return collection;
                    }
                });
            }
            this.creators = nestedCreators;
            return this;
        }

        public <V, C extends Collection<V>> ObjectCreator<T> optionalCollection(
                final Class<C> collectionRawType) {
            List<Consumer<Function<String, Object>>> nestedCreators = new ArrayList<>();
            IntFunction<? extends Collection<V>> collectionFactory = createCollectionFactory(collectionRawType);
            for (Consumer<Function<String, Object>> creator : this.creators) {
                creator.accept(new Function<String, Object>() {
                    @Override
                    public Object apply(final String path) {
                        // This is ordered, so it shouldn't require a set by index
                        List<Integer> indexes = getIndexes(path);
                        Collection<V> collection = collectionFactory.apply(0);
                        for (Integer index : indexes) {
                            nestedCreators.add(new Consumer<Function<String, Object>>() {
                                @Override
                                public void accept(final Function<String, Object> get) {
                                    collection.add((V) get.apply(path + "[" + index + "]"));
                                }
                            });
                        }
                        return indexes.isEmpty() ? Optional.empty() : Optional.of(collection);
                    }
                });
            }
            this.creators = nestedCreators;
            return this;
        }

        public <G> ObjectCreator<T> group(final Supplier<G> groupSupplier) {
            for (Consumer<Function<String, Object>> creator : this.creators) {
                creator.accept(new Function<String, Object>() {
                    @Override
                    public G apply(final String path) {
                        StringBuilder sb = ConfigMappingContext.this.nameBuilder;
                        int length = sb.length();
                        // we either append or keep it because this can be a standalone group (append),
                        // or a map group, which uses the key as the path to the group
                        sb.append(path, length, path.length());
                        G group = constructGroup(groupSupplier);
                        sb.setLength(length);
                        return group;
                    }
                });
            }
            return this;
        }

        public <G> ObjectCreator<T> lazyGroup(final Class<G> groupType, final Supplier<G> groupSupplier) {
            for (Consumer<Function<String, Object>> creator : this.creators) {
                creator.accept(new Function<String, Object>() {
                    @Override
                    public G apply(final String path) {
                        if (createRequired(groupType, path)) {
                            StringBuilder sb = ConfigMappingContext.this.nameBuilder;
                            int length = sb.length();
                            // we either append or keep it because this can be a standalone group (append),
                            // or a map group, which uses the key as the path to the group
                            sb.append(path, length, path.length());
                            G group = constructGroup(groupSupplier);
                            sb.setLength(length);
                            return group;
                        } else {
                            return null;
                        }
                    }
                });
            }
            return this;
        }

        public <G> ObjectCreator<T> optionalGroup(final Class<G> groupType, final Supplier<G> groupSupplier) {
            for (Consumer<Function<String, Object>> creator : this.creators) {
                creator.accept(new Function<String, Object>() {
                    @Override
                    public Optional<G> apply(final String path) {
                        if (createRequired(groupType, path)) {
                            StringBuilder sb = ConfigMappingContext.this.nameBuilder;
                            int length = sb.length();
                            // we either append or keep it because this can be a standalone group (append),
                            // or a map group, which uses the key as the path to the group
                            sb.append(path, length, path.length());
                            G group = constructGroup(groupSupplier);
                            sb.setLength(length);
                            return Optional.of(group);
                        } else {
                            return Optional.empty();
                        }
                    }
                });
            }
            return this;
        }

        public static <V> V value(
                final ConfigMappingContext context,
                final boolean applyNamingStrategy,
                final String name,
                final Class<V> valueRawType,
                final Class<? extends Converter<V>> valueConvertWith) {
            String propertyName = context.toPropertyName(name, applyNamingStrategy);
            Converter<V> converter = context.getConverter(valueRawType, valueConvertWith);
            return convertValue(context, propertyName, converter);
        }

        @SuppressWarnings("unused")
        public static String stringValue(
                final ConfigMappingContext context,
                final boolean applyNamingStrategy,
                final String propertyName) {
            return value(context, applyNamingStrategy, propertyName, String.class, null);
        }

        @SuppressWarnings("unused")
        public static Integer integerValue(
                final ConfigMappingContext context,
                final boolean applyNamingStrategy,
                final String propertyName) {
            return value(context, applyNamingStrategy, propertyName, Integer.class, null);
        }

        @SuppressWarnings("unused")
        public static int intValue(
                final ConfigMappingContext context,
                final boolean applyNamingStrategy,
                final String propertyName) {
            return value(context, applyNamingStrategy, propertyName, int.class, null);
        }

        @SuppressWarnings("unused")
        public static Boolean booleanValue(
                final ConfigMappingContext context,
                final boolean applyNamingStrategy,
                final String propertyName) {
            return value(context, applyNamingStrategy, propertyName, Boolean.class, null);
        }

        @SuppressWarnings("unused")
        public static boolean boolValue(
                final ConfigMappingContext context,
                final boolean applyNamingStrategy,
                final String propertyName) {
            return value(context, applyNamingStrategy, propertyName, boolean.class, null);
        }

        @SuppressWarnings("unused")
        public static <V> Secret<V> secretValue(
                final ConfigMappingContext context,
                final boolean applyNamingStrategy,
                final String name,
                final Class<V> valueRawType,
                final Class<? extends Converter<V>> valueConvertWith) {
            String propertyName = context.toPropertyName(name, applyNamingStrategy);
            Converter<Secret<V>> converter = newSecretConverter(context.getConverter(valueRawType, valueConvertWith));
            return convertValue(context, propertyName, converter);
        }

        private static <V> V convertValue(
                final ConfigMappingContext context,
                final String propertyName,
                final Converter<V> valueConverter) {
            String lookupName = context.resolveName(propertyName);
            context.usedProperties.add(lookupName);
            ConfigValue configValue = context.config.getConfigValue(lookupName);
            if (configValue.getValue() != null && !configValue.isDefault()) {
                context.resolvedNonDefault = true;
            }
            if (Converters.CONFIG_VALUE_CONVERTER.equals(valueConverter)) {
                return (V) configValue.noProblems();
            }
            return context.config.convertValue(configValue, valueConverter);
        }

        public ObjectCreator<T> value(
                final Class<T> valueRawType,
                final Class<? extends Converter<T>> valueConvertWith) {
            for (Consumer<Function<String, Object>> creator : creators) {
                creator.accept(new Function<String, Object>() {
                    @Override
                    public Object apply(final String propertyName) {
                        ConfigMappingContext context = ConfigMappingContext.this;
                        Converter<T> converter = context.getConverter(valueRawType, valueConvertWith);
                        return convertValue(context, propertyName, converter);
                    }
                });
            }
            return this;
        }

        public static <V> Optional<V> optionalValue(
                final ConfigMappingContext context,
                final boolean applyNamingStrategy,
                final String name,
                final Class<V> valueRawType,
                final Class<? extends Converter<V>> valueConvertWith) {
            String propertyName = context.toPropertyName(name, applyNamingStrategy);
            Converter<V> converter = context.getConverter(valueRawType, valueConvertWith);
            return convertOptionalValue(context, propertyName, converter);
        }

        @SuppressWarnings("unused")
        public static Optional<String> optionalStringValue(
                final ConfigMappingContext context,
                final boolean applyNamingStrategy,
                final String propertyName) {
            return optionalValue(context, applyNamingStrategy, propertyName, String.class, null);
        }

        @SuppressWarnings("unused")
        public static <V> Optional<Secret<V>> optionalSecretValue(
                final ConfigMappingContext context,
                final boolean applyNamingStrategy,
                final String name,
                final Class<V> valueRawType,
                final Class<? extends Converter<V>> valueConvertWith) {
            String propertyName = context.toPropertyName(name, applyNamingStrategy);
            Converter<Secret<V>> converter = newSecretConverter(context.getConverter(valueRawType, valueConvertWith));
            return convertOptionalValue(context, propertyName, converter);
        }

        private static <V> Optional<V> convertOptionalValue(
                final ConfigMappingContext context,
                final String propertyName,
                final Converter<V> valueConverter) {
            String lookupName = context.resolveName(propertyName);
            context.usedProperties.add(lookupName);
            ConfigValue configValue = context.config.getConfigValue(lookupName);
            if (configValue.getValue() != null && !configValue.isDefault()) {
                context.resolvedNonDefault = true;
            }
            return context.config.convertValue(configValue, newOptionalConverter(valueConverter));
        }

        public <V> ObjectCreator<T> optionalValue(
                final Class<V> valueRawType,
                final Class<? extends Converter<V>> valueConvertWith) {
            for (Consumer<Function<String, Object>> creator : creators) {
                creator.accept(new Function<String, Object>() {
                    @Override
                    public Optional<V> apply(final String propertyName) {
                        ConfigMappingContext context = ConfigMappingContext.this;
                        Converter<V> converter = context.getConverter(valueRawType, valueConvertWith);
                        return convertOptionalValue(context, propertyName, converter);
                    }
                });
            }
            return this;
        }

        public static <V, C extends Collection<V>> C values(
                final ConfigMappingContext context,
                final boolean applyNamingStrategy,
                final String name,
                final Class<V> itemRawType,
                final Class<? extends Converter<V>> itemConvertWith,
                final Class<C> collectionRawType) {
            String propertyName = context.toPropertyName(name, applyNamingStrategy);
            Converter<V> itemConverter = context.getConverter(itemRawType, itemConvertWith);
            return convertValues(context, propertyName, itemConverter, collectionRawType);
        }

        @SuppressWarnings("unused")
        public static <V, C extends Collection<Secret<V>>> C secretValues(
                final ConfigMappingContext context,
                final boolean applyNamingStrategy,
                final String name,
                final Class<V> itemRawType,
                final Class<? extends Converter<V>> itemConvertWith,
                final Class<C> collectionRawType) {
            String propertyName = context.toPropertyName(name, applyNamingStrategy);
            Converter<Secret<V>> itemConverter = newSecretConverter(context.getConverter(itemRawType, itemConvertWith));
            return convertValues(context, propertyName, itemConverter, collectionRawType);
        }

        private static <V, C extends Collection<V>> C convertValues(
                final ConfigMappingContext context,
                final String name,
                final Converter<V> itemConverter,
                final Class<C> collectionRawType) {
            // the collection may be set with an alias
            String propertyName = context.resolveName(name);
            context.usedProperties.add(propertyName);
            context.usedProperties.addAll(context.config.getIndexedProperties(propertyName));
            IntFunction<C> collectionFactory = (IntFunction<C>) createCollectionFactory(collectionRawType);
            return context.config.getValues(propertyName, itemConverter, collectionFactory);
        }

        public <V, C extends Collection<V>> ObjectCreator<T> values(
                final Class<V> itemRawType,
                final Class<? extends Converter<V>> itemConvertWith,
                final Class<C> collectionRawType) {
            for (Consumer<Function<String, Object>> creator : creators) {
                creator.accept(new Function<String, Object>() {
                    @Override
                    public Object apply(final String propertyName) {
                        ConfigMappingContext context = ConfigMappingContext.this;
                        Converter<V> itemConverter = context.getConverter(itemRawType, itemConvertWith);
                        return convertValues(context, propertyName, itemConverter, collectionRawType);
                    }
                });
            }
            return this;
        }

        @SuppressWarnings("unused")
        public static <V, C extends Collection<V>> Optional<C> optionalValues(
                final ConfigMappingContext context,
                final boolean applyNamingStrategy,
                final String name,
                final Class<V> itemRawType,
                final Class<? extends Converter<V>> itemConvertWith,
                final Class<C> collectionRawType) {
            String propertyName = context.toPropertyName(name, applyNamingStrategy);
            Converter<V> itemConverter = context.getConverter(itemRawType, itemConvertWith);
            return convertOptionalValues(context, propertyName, itemConverter, collectionRawType);
        }

        @SuppressWarnings("unused")
        public static <V, C extends Collection<Secret<V>>> Optional<C> optionalSecretValues(
                final ConfigMappingContext context,
                final boolean applyNamingStrategy,
                final String name,
                final Class<V> itemRawType,
                final Class<? extends Converter<V>> itemConvertWith,
                final Class<C> collectionRawType) {
            String propertyName = context.toPropertyName(name, applyNamingStrategy);
            Converter<Secret<V>> itemConverter = newSecretConverter(context.getConverter(itemRawType, itemConvertWith));
            return convertOptionalValues(context, propertyName, itemConverter, collectionRawType);
        }

        public static <V, C extends Collection<V>> Optional<C> convertOptionalValues(
                final ConfigMappingContext context,
                final String name,
                final Converter<V> itemConverter,
                final Class<C> collectionRawType) {
            // the collection may be set with an alias
            String propertyName = context.resolveName(name);
            context.usedProperties.add(propertyName);
            context.usedProperties.addAll(context.config.getIndexedProperties(propertyName));
            IntFunction<C> collectionFactory = (IntFunction<C>) createCollectionFactory(collectionRawType);
            return context.config.getOptionalValues(propertyName, itemConverter, collectionFactory);
        }

        public <V, C extends Collection<V>> ObjectCreator<T> optionalValues(
                final Class<V> itemRawType,
                final Class<? extends Converter<V>> itemConvertWith,
                final Class<C> collectionRawType) {
            for (Consumer<Function<String, Object>> creator : creators) {
                creator.accept(new Function<String, Object>() {
                    @Override
                    public Object apply(final String propertyName) {
                        ConfigMappingContext context = ConfigMappingContext.this;
                        Converter<V> itemConverter = context.getConverter(itemRawType, itemConvertWith);
                        return convertOptionalValues(context, propertyName, itemConverter, collectionRawType);
                    }
                });
            }
            return this;
        }

        public static <K, V> Map<K, V> values(
                final ConfigMappingContext context,
                final boolean applyNamingStrategy,
                final String name,
                final Class<K> keyRawType,
                final Class<? extends Converter<K>> keyConvertWith,
                final boolean valueOptional,
                final Class<V> valueRawType,
                final Class<? extends Converter<V>> valueConvertWith,
                final Iterable<String> keys,
                final String defaultValue) {
            String propertyName = context.toPropertyName(name, applyNamingStrategy);
            Converter<K> keyConverter = context.getConverter(keyRawType, keyConvertWith);
            Converter<V> valueConverter = context.getConverter(valueRawType, valueConvertWith);
            valueConverter = valueOptional ? (Converter<V>) newOptionalConverter(valueConverter) : valueConverter;
            return convertValues(context, propertyName, keyConverter, valueConverter, keys, defaultValue);
        }

        @SuppressWarnings("unused")
        public static <K, V> Map<K, Secret<V>> secretValues(
                final ConfigMappingContext context,
                final boolean applyNamingStrategy,
                final String name,
                final Class<K> keyRawType,
                final Class<? extends Converter<K>> keyConvertWith,
                final boolean valueOptional,
                final Class<V> valueRawType,
                final Class<? extends Converter<V>> valueConvertWith,
                final Iterable<String> keys,
                final String defaultValue) {
            String propertyName = context.toPropertyName(name, applyNamingStrategy);
            Converter<K> keyConverter = context.getConverter(keyRawType, keyConvertWith);
            Converter<Secret<V>> valueConverter = newSecretConverter(context.getConverter(valueRawType, valueConvertWith));
            return convertValues(context, propertyName, keyConverter, valueConverter, keys, defaultValue);
        }

        public static <K, V> Map<K, V> convertValues(
                final ConfigMappingContext context,
                final String propertyName,
                final Converter<K> keyConverter,
                final Converter<V> valueConverter,
                final Iterable<String> keys,
                final String defaultValue) {

            Map<String, String> mapKeys = new HashMap<>();
            if (keys != null) {
                for (String key : keys) {
                    mapKeys.put(key, propertyName + "." + quoted(key));
                }
            }
            if (mapKeys.isEmpty()) {
                mapKeys = getMapKeys(context, propertyName, context.config::getMapKeys);
            }
            // the keys may be set with an alias
            if (!context.nameAliases.isEmpty()) {
                mapKeys.replaceAll((key, mapKey) -> context.resolveName(mapKey));
            }

            IntFunction<Map<K, V>> mapFactory;
            if (defaultValue != null) {
                mapFactory = new IntFunction<>() {
                    @Override
                    public Map<K, V> apply(final int value) {
                        return new MapWithDefault<>(valueConverter.convert(defaultValue));
                    }
                };
            } else {
                mapFactory = new IntFunction<Map<K, V>>() {
                    @Override
                    public Map<K, V> apply(final int size) {
                        return new HashMap<>(size);
                    }
                };
            }

            context.usedProperties.add(propertyName);
            context.usedProperties.addAll(mapKeys.values());
            return context.config.getMapValues(mapKeys, keyConverter, valueConverter, mapFactory);
        }

        public <K, V> ObjectCreator<T> values(
                final Class<K> keyRawType,
                final Class<? extends Converter<K>> keyConvertWith,
                final Class<V> valueRawType,
                final Class<? extends Converter<V>> valueConvertWith,
                final Iterable<String> keys,
                final String defaultValue) {
            for (Consumer<Function<String, Object>> creator : creators) {
                creator.accept(new Function<String, Object>() {
                    @Override
                    public Object apply(final String propertyName) {
                        ConfigMappingContext context = ConfigMappingContext.this;
                        Converter<K> keyConverter = context.getConverter(keyRawType, keyConvertWith);
                        Converter<V> valueConverter = context.getConverter(valueRawType, valueConvertWith);
                        return convertValues(context, propertyName, keyConverter, valueConverter, keys, defaultValue);
                    }
                });
            }
            return this;
        }

        public static <K, V, C extends Collection<V>> Map<K, C> values(
                final ConfigMappingContext context,
                final boolean applyNamingStrategy,
                final String name,
                final Class<K> keyRawType,
                final Class<? extends Converter<K>> keyConvertWith,
                final Class<V> valueRawType,
                final Class<? extends Converter<V>> valueConvertWith,
                final Class<C> collectionRawType,
                final Iterable<String> keys,
                final String defaultValue) {
            String propertyName = context.toPropertyName(name, applyNamingStrategy);
            Converter<K> keyConverter = context.getConverter(keyRawType, keyConvertWith);
            Converter<V> valueConverter = context.getConverter(valueRawType, valueConvertWith);
            return convertValues(context, propertyName, keyConverter, valueConverter, collectionRawType, keys, defaultValue);
        }

        @SuppressWarnings("unused")
        public static <K, V, C extends Collection<Secret<V>>> Map<K, C> secretValues(
                final ConfigMappingContext context,
                final boolean applyNamingStrategy,
                final String name,
                final Class<K> keyRawType,
                final Class<? extends Converter<K>> keyConvertWith,
                final Class<V> valueRawType,
                final Class<? extends Converter<V>> valueConvertWith,
                final Class<C> collectionRawType,
                final Iterable<String> keys,
                final String defaultValue) {
            String propertyName = context.toPropertyName(name, applyNamingStrategy);
            Converter<K> keyConverter = context.getConverter(keyRawType, keyConvertWith);
            Converter<Secret<V>> valueConverter = newSecretConverter(context.getConverter(valueRawType, valueConvertWith));
            return convertValues(context, propertyName, keyConverter, valueConverter, collectionRawType, keys, defaultValue);
        }

        public static <K, V, C extends Collection<V>> Map<K, C> convertValues(
                final ConfigMappingContext context,
                final String propertyName,
                final Converter<K> keyConverter,
                final Converter<V> valueConverter,
                final Class<C> collectionRawType,
                final Iterable<String> keys,
                final String defaultValue) {

            Map<String, String> mapKeys = new HashMap<>();
            if (keys != null) {
                for (String key : keys) {
                    mapKeys.put(key, propertyName + "." + quoted(key));
                }
            }
            if (mapKeys.isEmpty()) {
                mapKeys = getMapKeys(context, propertyName, context.config::getMapIndexedKeys);
            }
            // the keys may be set with an alias
            if (!context.nameAliases.isEmpty()) {
                mapKeys.replaceAll((key, mapKey) -> context.resolveName(mapKey));
            }

            IntFunction<C> collectionFactory = (IntFunction<C>) createCollectionFactory(collectionRawType);
            IntFunction<Map<K, C>> mapFactory;
            if (defaultValue != null) {
                mapFactory = new IntFunction<>() {
                    @Override
                    public Map<K, C> apply(final int value) {
                        return new MapWithDefault<>(
                                Converters.newCollectionConverter(valueConverter, collectionFactory)
                                        .convert(defaultValue));
                    }
                };
            } else {
                mapFactory = new IntFunction<Map<K, C>>() {
                    @Override
                    public Map<K, C> apply(final int size) {
                        return new HashMap<>(size);
                    }
                };
            }

            context.usedProperties.add(propertyName);
            context.usedProperties.addAll(mapKeys.values());
            // map keys can be indexed or unindexed, so we need to find which ones exist to mark them as used
            for (String mapKey : mapKeys.values()) {
                context.usedProperties.addAll(context.config.getIndexedProperties(mapKey));
            }
            return context.config.getMapIndexedValues(mapKeys, keyConverter, valueConverter, mapFactory, collectionFactory);
        }

        public <K, V, C extends Collection<V>> ObjectCreator<T> values(
                final Class<K> keyRawType,
                final Class<? extends Converter<K>> keyConvertWith,
                final Class<V> valueRawType,
                final Class<? extends Converter<V>> valueConvertWith,
                final Class<C> collectionRawType,
                final Iterable<String> keys,
                final String defaultValue) {
            for (Consumer<Function<String, Object>> creator : creators) {
                creator.accept(new Function<String, Object>() {
                    @Override
                    public Object apply(final String propertyName) {
                        ConfigMappingContext context = ConfigMappingContext.this;
                        Converter<K> keyConverter = context.getConverter(keyRawType, keyConvertWith);
                        Converter<V> valueConverter = context.getConverter(valueRawType, valueConvertWith);
                        return convertValues(context, propertyName, keyConverter, valueConverter, collectionRawType, keys,
                                defaultValue);
                    }
                });
            }
            return this;
        }

        public T get() {
            return root;
        }

        /**
         * Matches that at least one runtime configuration name is in relative path of a mapping class. This is
         * required to trigger the construction of lazy mapping objects like <code>Optional</code> or <code>Map</code>.
         *
         * @param groupType the class of the mapping
         * @param path the relative path to the mapping
         * @return <code>true</code> if a runtime config name exits in the mapping names or <code>false</code> otherwise
         */
        private <G> boolean createRequired(final Class<G> groupType, final String path) {
            // the group may be under a path with aliases, which are the same group
            for (String alias : resolvePaths(path)) {
                if (createRequiredInPath(groupType, alias)) {
                    return true;
                }
            }
            return false;
        }

        private <G> boolean createRequiredInPath(final Class<G> groupType, final String path) {
            int idx = Collections.binarySearch(sortedPropertyNames, path);
            int startIdx = idx >= 0 ? idx : -(idx + 1);
            if (startIdx >= sortedPropertyNames.size() || !sortedPropertyNames.get(startIdx).startsWith(path)) {
                return false;
            }

            // the candidates and the mapped names must be compared with the same naming strategy. The group may
            // declare its own strategy in its @ConfigMapping, so the mapped names are not necessarily in kebab-case
            // and both sides are normalized to kebab-case, which is the fixed point for all naming strategies.
            boolean normalize = !namingStrategy.equals(NamingStrategy.KEBAB_CASE);
            List<String> candidates = new ArrayList<>();
            int pathLength = path.length();
            for (int i = startIdx; i < sortedPropertyNames.size(); i++) {
                String name = sortedPropertyNames.get(i);
                if (!name.startsWith(path)) {
                    break;
                }
                String candidate = name.length() > pathLength && name.charAt(pathLength) == '.'
                        ? name.substring(pathLength + 1)
                        : name.substring(pathLength);
                candidates.add(normalize ? NamingStrategy.KEBAB_CASE.apply(candidate) : candidate);
            }

            if (!candidates.isEmpty()) {
                Map<String, String> properties = ConfigClassImplementation.get(groupType).getProperties();
                for (String mappedProperty : properties.keySet()) {
                    String mapped = normalize ? NamingStrategy.KEBAB_CASE.apply(mappedProperty) : mappedProperty;
                    for (String candidate : candidates) {
                        if (PropertyName.equals(candidate, mapped)) {
                            return true;
                        }
                    }
                }
            }

            return false;
        }

        @SuppressWarnings("unused")
        public static <T> T requireValue(final String name, final T value) {
            if (value == null) {
                throw ConfigMessages.msg.propertyNotSet(name);
            }
            return value;
        }

        private static Map<String, String> getMapKeys(
                final ConfigMappingContext context,
                final String path,
                final Function<String, Map<String, String>> keys) {

            Set<String> paths = context.pathAliases.get(path);
            if (paths == null) {
                return keys.apply(path);
            }
            Map<String, String> mapKeys = new HashMap<>();
            for (String name : paths) {
                for (Map.Entry<String, String> mapKey : keys.apply(name).entrySet()) {
                    mapKeys.putIfAbsent(mapKey.getKey(), path + mapKey.getValue().substring(name.length()));
                }
            }
            return mapKeys;
        }

        private List<Integer> getIndexes(final String path) {
            Set<String> paths = pathAliases.get(path);
            if (paths == null) {
                return config.getIndexedPropertiesIndexes(path);
            }
            Set<Integer> indexes = new TreeSet<>();
            for (String name : paths) {
                indexes.addAll(config.getIndexedPropertiesIndexes(name));
            }
            return List.copyOf(indexes);
        }

        private void addAliases(
                final String path,
                final String quotedKey,
                final String unquotedKey,
                final Collection<String> quotedNames,
                final Collection<String> unquotedNames) {

            String quotedPath = path.isEmpty() ? quotedKey : path + "." + quotedKey;
            // the names set with the quoted key. a collection of values is a single property
            Set<String> quoted = new HashSet<>();
            for (String name : quotedNames) {
                quoted.add(unindexed(name));
            }
            // the map may be under a path with aliases
            for (String mapPath : resolvePaths(path)) {
                String unquotedPath = mapPath.isEmpty() ? unquotedKey : mapPath + "." + unquotedKey;
                for (String name : unquotedNames) {
                    if (!isPropertyInRoot(name, unquotedPath)) {
                        continue;
                    }
                    // the paths to the name. a dot in a quoted segment adds a path that is never looked up
                    for (int end = unquotedPath.length(); end < name.length(); end++) {
                        char c = name.charAt(end);
                        if (c == '.' || c == '[') {
                            pathAliases
                                    .computeIfAbsent(quotedPath + name.substring(unquotedPath.length(), end),
                                            key -> new HashSet<>(Set.of(key)))
                                    .add(name.substring(0, end));
                        }
                    }
                    String alias = unindexed(name);
                    if (alias.length() < unquotedPath.length()) {
                        continue;
                    }
                    // the name is the alias if not set with the quoted key, or with another alias
                    String propertyName = quotedPath + alias.substring(unquotedPath.length());
                    String current = quoted.contains(propertyName) ? propertyName
                            : nameAliases.putIfAbsent(propertyName, alias);
                    if (current != null && !current.equals(alias)) {
                        // the discarded property is consumed, even if it is not used
                        if (usedProperties.add(alias)) {
                            ConfigLogging.log.mappingMapKeysAmbiguous(current, alias);
                        }
                        usedProperties.add(name);
                    }
                }
            }
        }

        private static String quoted(final String key) {
            NameIterator keyIterator = new NameIterator(key);
            keyIterator.next();
            return keyIterator.hasNext() ? "\"" + key + "\"" : key;
        }

        public static class MapWithDefault<K, V> extends HashMap<K, V> {
            @java.io.Serial
            private static final long serialVersionUID = 1390928078837140814L;
            private final V defaultValue;

            public MapWithDefault(final V defaultValue) {
                this.defaultValue = defaultValue;
            }

            @Override
            public V get(final Object key) {
                return getOrDefault(key, defaultValue);
            }
        }
    }
}
