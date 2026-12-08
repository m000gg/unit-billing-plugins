package com.m000gg.plugins.servicesubscription.ui;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

import static com.m000gg.plugins.servicesubscription.ui.HtmlSupport.escape;

/**
 * Renders HTML templates from {@code templates/} on the plugin classpath.
 * Supports {@code [[var]]} (HTML-escaped), {@code [[raw:var]]} (unescaped i18n keys),
 * {@code [[#if flag]]...[[else]]...[[/if]]}, and {@code [[#each list]]...[[/each]]}
 * while leaving {@code {{i18n:...}}} markers intact for the host localizer.
 */
final class HtmlTemplates {

    private static final String TEMPLATE_PREFIX = "templates/";
    private static final String RAW_PREFIX = "raw:";
    private static final ConcurrentMap<String, List<Node>> CACHE = new ConcurrentHashMap<>();

    private HtmlTemplates() {
    }

    static String render(String templatePath, Map<String, ?> model) {
        Objects.requireNonNull(templatePath, "templatePath");
        Objects.requireNonNull(model, "model");

        List<Node> nodes = CACHE.computeIfAbsent(templatePath, HtmlTemplates::loadAndParse);
        List<Map<String, ?>> scopes = new ArrayList<>(4);
        scopes.add(model);

        StringBuilder out = new StringBuilder(1024);
        evaluate(nodes, scopes, templatePath, out);
        return out.toString();
    }

    private static List<Node> loadAndParse(String templatePath) {
        String resourcePath = templatePath.startsWith(TEMPLATE_PREFIX)
                ? templatePath
                : TEMPLATE_PREFIX + templatePath;
        String template;
        try (InputStream in = HtmlTemplates.class.getClassLoader().getResourceAsStream(resourcePath)) {
            if (in == null) {
                throw new IllegalStateException("Template not found: " + resourcePath);
            }
            template = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to load template: " + resourcePath, e);
        }
        return parseBlock(template, 0, Set.of()).nodes();
    }

    private static ParseResult parseBlock(String template, int startCursor, Set<String> stopTags) {
        List<Node> nodes = new ArrayList<>();
        int cursor = startCursor;

        while (cursor < template.length()) {
            int open = template.indexOf("[[", cursor);
            if (open < 0) {
                nodes.add(new TextNode(template.substring(cursor)));
                return new ParseResult(nodes, null, template.length());
            }
            if (open > cursor) {
                nodes.add(new TextNode(template.substring(cursor, open)));
            }

            int close = template.indexOf("]]", open + 2);
            if (close < 0) {
                throw new IllegalStateException("Unclosed '[[' in template");
            }

            String token = template.substring(open + 2, close).trim();
            cursor = close + 2;

            if (stopTags.contains(token)) {
                return new ParseResult(nodes, token, cursor);
            }
            if ("else".equals(token) || "/if".equals(token) || "/each".equals(token)) {
                throw new IllegalStateException("Unexpected template directive: [[" + token + "]]");
            }

            if (token.startsWith("#if ")) {
                String condition = token.substring(4).trim();
                ParseResult thenPart = parseBlock(template, cursor, Set.of("else", "/if"));
                if (thenPart.stopTag() == null) {
                    throw new IllegalStateException("Unclosed [[#if " + condition + "]]");
                }
                if ("else".equals(thenPart.stopTag())) {
                    ParseResult elsePart = parseBlock(template, thenPart.nextCursor(), Set.of("/if"));
                    if (elsePart.stopTag() == null) {
                        throw new IllegalStateException("Unclosed [[#if " + condition + "]]");
                    }
                    nodes.add(new IfNode(condition, thenPart.nodes(), elsePart.nodes()));
                    cursor = elsePart.nextCursor();
                } else {
                    nodes.add(new IfNode(condition, thenPart.nodes(), List.of()));
                    cursor = thenPart.nextCursor();
                }
            } else if (token.startsWith("#each ")) {
                String collectionKey = token.substring(6).trim();
                ParseResult bodyPart = parseBlock(template, cursor, Set.of("/each"));
                if (bodyPart.stopTag() == null) {
                    throw new IllegalStateException("Unclosed [[#each " + collectionKey + "]]");
                }
                nodes.add(new EachNode(collectionKey, bodyPart.nodes()));
                cursor = bodyPart.nextCursor();
            } else {
                boolean raw = token.startsWith(RAW_PREFIX);
                String key = raw ? token.substring(RAW_PREFIX.length()).trim() : token;
                nodes.add(new VarNode(key, raw));
            }
        }

        return new ParseResult(nodes, null, template.length());
    }

    private static void evaluate(
            List<Node> nodes,
            List<Map<String, ?>> scopes,
            String templatePath,
            StringBuilder out
    ) {
        for (Node node : nodes) {
            switch (node) {
                case TextNode text -> out.append(text.text());
                case VarNode var -> {
                    Object value = resolve(scopes, var.key(), templatePath);
                    String str = value == null ? "" : String.valueOf(value);
                    out.append(var.raw() ? str : escape(str));
                }
                case IfNode cond -> {
                    boolean negated = cond.condition().startsWith("!");
                    String key = negated ? cond.condition().substring(1).trim() : cond.condition();
                    boolean matches = isTruthy(resolve(scopes, key, templatePath)) ^ negated;
                    evaluate(matches ? cond.thenBranch() : cond.elseBranch(), scopes, templatePath, out);
                }
                case EachNode each -> {
                    Object value = resolve(scopes, each.collectionKey(), templatePath);
                    if (value == null) {
                        continue;
                    }
                    if (!(value instanceof Iterable<?> items)) {
                        throw new IllegalArgumentException(
                                "Expected Iterable for '" + each.collectionKey() + "' in '" + templatePath + "'");
                    }
                    for (Object item : items) {
                        if (!(item instanceof Map<?, ?> rawMap)) {
                            throw new IllegalArgumentException(
                                    "Expected Map item in '" + each.collectionKey() + "' for '" + templatePath + "'");
                        }
                        @SuppressWarnings("unchecked")
                        Map<String, ?> itemScope = (Map<String, ?>) rawMap;
                        scopes.add(itemScope);
                        try {
                            evaluate(each.body(), scopes, templatePath, out);
                        } finally {
                            scopes.removeLast();
                        }
                    }
                }
            }
        }
    }

    private static Object resolve(List<Map<String, ?>> scopes, String key, String templatePath) {
        for (int i = scopes.size() - 1; i >= 0; i--) {
            Map<String, ?> scope = scopes.get(i);
            if (scope.containsKey(key)) {
                return scope.get(key);
            }
        }
        throw new IllegalArgumentException(
                "Missing template variable '" + key + "' for '" + templatePath + "'");
    }

    private static boolean isTruthy(Object value) {
        return switch (value) {
            case null -> false;
            case Boolean b -> b;
            case Collection<?> c -> !c.isEmpty();
            case Map<?, ?> m -> !m.isEmpty();
            case String s -> !s.isBlank();
            case BigDecimal bd -> bd.signum() != 0;
            case Number n -> n.longValue() != 0L || n.doubleValue() != 0.0d;
            default -> true;
        };
    }

    private record ParseResult(List<Node> nodes, String stopTag, int nextCursor) {
    }

    private sealed interface Node permits TextNode, VarNode, IfNode, EachNode {
    }

    private record TextNode(String text) implements Node {
    }

    private record VarNode(String key, boolean raw) implements Node {
    }

    private record IfNode(String condition, List<Node> thenBranch, List<Node> elseBranch) implements Node {
    }

    private record EachNode(String collectionKey, List<Node> body) implements Node {
    }
}
