package io.smallrye.config;

import static io.smallrye.common.expression.Expression.Flag.DOUBLE_COLON;
import static io.smallrye.common.expression.Expression.Flag.ESCAPES;
import static io.smallrye.common.expression.Expression.Flag.LENIENT_SYNTAX;
import static io.smallrye.common.expression.Expression.Flag.NO_$$;
import static io.smallrye.common.expression.Expression.Flag.NO_SMART_BRACES;
import static io.smallrye.common.expression.Expression.Flag.NO_TRIM;
import static io.smallrye.config._private.ConfigMessages.msg;

import java.io.Serial;
import java.util.Collections;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

import jakarta.annotation.Priority;

import io.smallrye.common.expression.Expression;
import io.smallrye.common.expression.ResolveContext;
import io.smallrye.config.ConfigValidationException.Problem;
import io.smallrye.config._private.ConfigMessages;

@Priority(Priorities.LIBRARY + 300)
public class ExpressionConfigSourceInterceptor implements ConfigSourceInterceptor {
    @Serial
    private static final long serialVersionUID = -539336551011916218L;

    private static final int MAX_DEPTH = 32;

    private final boolean enabled;
    private final Map<String, SecretKeysHandler> handlers = new HashMap<>();

    public ExpressionConfigSourceInterceptor() {
        this(true, Collections.emptyList());
    }

    public ExpressionConfigSourceInterceptor(final boolean enabled, final List<SecretKeysHandler> handlers) {
        this.enabled = enabled;
        for (SecretKeysHandler handler : handlers) {
            this.handlers.put(handler.getName(), handler);
        }
    }

    @Override
    public ConfigValue getValue(final ConfigSourceInterceptorContext context, final String name) {
        return getValue(context, name, 1);
    }

    private ConfigValue getValue(final ConfigSourceInterceptorContext context, final String name, final int depth) {
        if (depth >= MAX_DEPTH) {
            throw msg.expressionExpansionTooDepth(name);
        }

        ConfigValue configValue = context.proceed(name);

        if (!Expressions.isEnabled() || !enabled) {
            return configValue;
        }

        if (configValue == null || configValue.getValue() == null) {
            return null;
        }

        return expand(context, name, configValue, depth);
    }

    ConfigValue expand(final ConfigSourceInterceptorContext context, final ConfigValue configValue) {
        if (!Expressions.isEnabled() || !enabled || configValue.getValue() == null) {
            return configValue;
        }
        return expand(context, configValue.getName(), configValue, 1);
    }

    private ConfigValue expand(
            final ConfigSourceInterceptorContext context,
            final String name,
            final ConfigValue configValue,
            final int depth) {

        // Avoid extra StringBuilder allocations from Expression
        if (!configValue.getValue().contains("${")) {
            return configValue;
        }

        ConfigValue.ConfigValueBuilder valueBuilder = configValue.from();
        Expression expression = Expression.compile(configValue.getValue(),
                ESCAPES, LENIENT_SYNTAX, DOUBLE_COLON, NO_TRIM, NO_SMART_BRACES, NO_$$);
        String expanded = expression.evaluate(new BiConsumer<ResolveContext<RuntimeException>, StringBuilder>() {
            @Override
            public void accept(ResolveContext<RuntimeException> resolveContext, StringBuilder stringBuilder) {
                String key = resolveContext.getKey();

                // Requires a handler lookup
                int index = key.indexOf("::");
                if (index != -1) {
                    // a value decoded by a secret handler is a secret
                    valueBuilder.withSecret(true);
                    stringBuilder.append(getHandler(key.substring(0, index), context).decode(key.substring(index + 2)));
                    return;
                }

                // Expression lookup
                ConfigValue resolve = getValue(context, key, depth + 1);
                if (resolve != null) {
                    // the expanded value contains a secret, so it must be treated as a secret as well
                    if (resolve.isSecret()) {
                        valueBuilder.withSecret(true);
                    }
                    if (!resolve.hasProblems()) {
                        stringBuilder.append(resolve.getValue());
                    } else {
                        valueBuilder.withProblems(resolve.getProblems());
                    }
                } else if (resolveContext.hasDefault()) {
                    resolveContext.expandDefault();
                } else {
                    valueBuilder.addProblem(new Problem(msg.expandingElementNotFound(key, name)));
                }
            }
        });

        return valueBuilder.withValue(expanded).build();
    }

    private SecretKeysHandler getHandler(final String handlerName, final ConfigSourceInterceptorContext context) {
        SecretKeysHandler handler = handlers.get(handlerName);
        if (handler == null) {
            throw ConfigMessages.msg.secretKeyHandlerNotFound(handlerName);
        }

        if (handler instanceof SecretKeysHandlerFactory.LazySecretKeysHandler) {
            handler = ((SecretKeysHandlerFactory.LazySecretKeysHandler) handler).get(new ConfigSourceContext() {
                @Override
                public ConfigValue getValue(final String name) {
                    return new ExpressionConfigSourceInterceptor().getValue(context, name);
                }

                @Override
                public Iterator<String> iterateNames() {
                    return context.iterateNames();
                }
            });
        }
        return handler;
    }
}
