package io.github.arazei.rewrite.recipes.migration.boot4;

import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.internal.StringUtils;
import org.openrewrite.marker.Markers;
import org.openrewrite.yaml.JsonPathMatcher;
import org.openrewrite.yaml.YamlIsoVisitor;
import org.openrewrite.yaml.YamlParser;
import org.openrewrite.yaml.tree.Yaml;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

import static org.openrewrite.Tree.randomId;

public class ConfigureApplicationProperties extends Recipe {
    private static final Path MAIN_RESOURCES = Path.of("src", "main", "resources");
    private static final Path FEATURE_ENVIRONMENTS = Path.of("environments", "feature");
    private static final Set<String> APPLICATION_FILES = Set.of("application.yml", "application.yaml");
    private static final List<String> ZIPKIN_NAMESPACES = List.of("management.zipkin", "management.tracing.export.zipkin");
    private static final Pattern FLOW_ENTRY_SEPARATOR = Pattern.compile("(?m)^(\\h*),");
    private static final String NON_BLANK_LINE = "(?=[ \\t]*\\S)";
    private static final Pattern CONTENT_LINE_START = Pattern.compile("(?m)^" + NON_BLANK_LINE);
    private static final String TRANSPORT = "management.opentelemetry.tracing.export.otlp.transport";
    private static final String METRICS = "management.otlp.metrics.export.enabled";

    @Override
    public String getDisplayName() {
        return "Configure Spring Boot application telemetry";
    }

    @Override
    public String getDescription() {
        return "Remove Zipkin properties, set the OpenTelemetry tracing transport to GRPC, and disable OTLP metrics export in main application YAML and application YAML embedded in feature values.";
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return new YamlIsoVisitor<ExecutionContext>() {
            private final JsonPathMatcher blockConfig = new JsonPathMatcher("$.config.blockConfig");

            @Override
            public Yaml.Documents visitDocuments(Yaml.Documents documents, ExecutionContext ctx) {
                Path path = documents.getSourcePath();
                Path parent = path.getParent();
                if (parent == null) {
                    return documents;
                }
                String name = path.getFileName().toString();
                if (parent.endsWith(MAIN_RESOURCES) && APPLICATION_FILES.contains(name)) {
                    return configureApplication(documents, documents.printAll().contains("\r\n") ? "\r\n" : "\n");
                }
                if (parent.endsWith(FEATURE_ENVIRONMENTS) && (name.endsWith(".yml") || name.endsWith(".yaml"))) {
                    return super.visitDocuments(documents, ctx);
                }
                return documents;
            }

            @Override
            public Yaml.Mapping.Entry visitMappingEntry(Yaml.Mapping.Entry entry, ExecutionContext ctx) {
                if (entry.getKey().getValue().equals("blockConfig") && entry.getValue() instanceof Yaml.Mapping files
                        && blockConfig.matches(getCursor())) {
                    return entry.withValue(files.withEntries(ListUtils.map(files.getEntries(), file ->
                            APPLICATION_FILES.contains(file.getKey().getValue()) ? configureEmbeddedApplication(file) : file)));
                }
                return super.visitMappingEntry(entry, ctx);
            }
        };
    }

    private static Yaml.Mapping.Entry configureEmbeddedApplication(Yaml.Mapping.Entry file) {
        if (!(file.getValue() instanceof Yaml.Scalar scalar) || scalar.getStyle() != Yaml.Scalar.Style.LITERAL) {
            return file;
        }
        // A literal scalar includes the block header and indentation in its stored value.
        String value = scalar.getValue();
        int bodyStart = value.indexOf('\n') + 1;
        if (bodyStart == 0) {
            return file;
        }
        String body = value.substring(bodyStart);
        if (body.isBlank()) {
            return file;
        }
        String indent = " ".repeat(StringUtils.minCommonIndentLevel(body));
        String source = body.replaceAll("(?m)^" + indent + NON_BLANK_LINE, "");
        if (!(YamlParser.builder().build().parse(source).findFirst().orElse(null) instanceof Yaml.Documents embedded)) {
            return file;
        }
        String newline = bodyStart > 1 && value.charAt(bodyStart - 2) == '\r' ? "\r\n" : "\n";
        Yaml.Documents updated = configureApplication(embedded, newline);
        if (updated == embedded) {
            return file;
        }
        String content = CONTENT_LINE_START.matcher(updated.printAll()).replaceAll(indent);
        return file.withValue(scalar.withValue(value.substring(0, bodyStart) + content));
    }

    private static Yaml.Documents configureApplication(Yaml.Documents documents, String newline) {
        if (documents.getDocuments().isEmpty()) {
            return documents;
        }
        Yaml.Document main = documents.getDocuments().getFirst();
        Yaml.Block block = main.getBlock();
        Yaml.Mapping mapping;
        if (block instanceof Yaml.Mapping existing) {
            mapping = existing;
        } else if (block instanceof Yaml.Scalar scalar && scalar.getValue().isEmpty()) {
            mapping = mapping(false);
        } else {
            return documents;
        }
        if (hasProperty(mapping, "spring.config.activate.on-profile")
                || hasProperty(mapping, "spring.config.activate.on-cloud-platform")
                || hasProperty(mapping, "spring.profiles", value -> !(value instanceof Yaml.Mapping))) {
            return documents;
        }
        Yaml.Mapping updated = removeZipkinProperties(mapping, "");
        updated = set(updated, TRANSPORT, "GRPC", newline);
        updated = set(updated, METRICS, "false", newline);
        if (updated == block) {
            return documents;
        }
        var entries = new ArrayList<>(documents.getDocuments());
        entries.set(0, main.withBlock(updated));
        return documents.withDocuments(entries);
    }

    private static Yaml.Mapping removeZipkinProperties(Yaml.Mapping mapping, String prefix) {
        var entries = ListUtils.map(mapping.getEntries(), entry -> {
            String path = prefix + entry.getKey().getValue();
            if (ZIPKIN_NAMESPACES.stream().anyMatch(namespace -> path.equals(namespace) || path.startsWith(namespace + "."))) {
                return null;
            }
            if (entry.getValue() instanceof Yaml.Mapping child
                    && ZIPKIN_NAMESPACES.stream().anyMatch(namespace -> namespace.startsWith(path + "."))) {
                Yaml.Mapping updated = removeZipkinProperties(child, path + ".");
                return updated != child && updated.getEntries().isEmpty() ? null : entry.withValue(updated);
            }
            return entry;
        });
        if (!entries.isEmpty() && !entries.getFirst().getId().equals(mapping.getEntries().getFirst().getId())) {
            String originalFirstPrefix = mapping.getEntries().getFirst().getPrefix();
            entries = ListUtils.mapFirst(entries, first -> {
                String firstPrefix = first.getPrefix();
                if (mapping.getOpeningBracePrefix() != null) {
                    // The comma belongs to the entry that followed the removed first entry.
                    firstPrefix = FLOW_ENTRY_SEPARATOR.matcher(firstPrefix).replaceFirst("$1");
                }
                return first.withPrefix(firstPrefix.isBlank() && originalFirstPrefix.isBlank() ? originalFirstPrefix : firstPrefix);
            });
        }
        return mapping.withEntries(entries);
    }

    private static Yaml.Mapping set(Yaml.Mapping root, String path, String value, String newline) {
        if (!hasProperty(root, path)) {
            return insert(root, path, value, "", newline);
        }
        return visitProperty(root, path, entry -> {
            if (entry.getValue() instanceof Yaml.Scalar old) {
                if (old.getValue().equals(value) && old.getStyle() == Yaml.Scalar.Style.PLAIN && old.getTag() == null) {
                    return entry;
                }
                String prefix = old.getPrefix().isEmpty() ? " " : old.getPrefix();
                return entry.withValue(old.withPrefix(prefix).withStyle(Yaml.Scalar.Style.PLAIN).withTag(null).withValue(value));
            }
            return entry.withValue(scalar(" ", value));
        });
    }

    private static boolean hasProperty(Yaml.Mapping mapping, String path) {
        return hasProperty(mapping, path, value -> true);
    }

    private static boolean hasProperty(Yaml.Mapping mapping, String path, Predicate<Yaml.Block> matchesValue) {
        for (Yaml.Mapping.Entry entry : mapping.getEntries()) {
            String key = entry.getKey().getValue();
            if ((path.equals(key) && matchesValue.test(entry.getValue()))
                    || (path.startsWith(key + ".") && entry.getValue() instanceof Yaml.Mapping child
                    && hasProperty(child, path.substring(key.length() + 1), matchesValue))) {
                return true;
            }
        }
        return false;
    }

    private static Yaml.Mapping visitProperty(Yaml.Mapping mapping, String path, UnaryOperator<Yaml.Mapping.Entry> update) {
        return mapping.withEntries(ListUtils.map(mapping.getEntries(), entry -> {
            String key = entry.getKey().getValue();
            if (path.equals(key)) {
                return update.apply(entry);
            }
            if (path.startsWith(key + ".") && entry.getValue() instanceof Yaml.Mapping child) {
                return entry.withValue(visitProperty(child, path.substring(key.length() + 1), update));
            }
            return entry;
        }));
    }

    private static Yaml.Mapping insert(Yaml.Mapping mapping, String path, String value, String indent, String newline) {
        Yaml.Mapping.Entry parent = null;
        for (Yaml.Mapping.Entry entry : mapping.getEntries()) {
            String key = entry.getKey().getValue();
            if (entry.getValue() instanceof Yaml.Mapping && path.startsWith(key + ".")
                    && (parent == null || key.length() > parent.getKey().getValue().length())) {
                parent = entry;
            }
        }
        var entries = new ArrayList<>(mapping.getEntries());
        if (parent != null) {
            var child = (Yaml.Mapping) parent.getValue();
            String rest = path.substring(parent.getKey().getValue().length() + 1);
            entries.set(entries.indexOf(parent), parent.withValue(insert(child, rest, value, indent + "  ", newline)));
        } else {
            boolean flow = mapping.getOpeningBracePrefix() != null;
            String key = path.split("\\.", 2)[0];
            // A scalar at an intermediate path can coexist with Spring's dotted sub-properties.
            if (entries.stream().anyMatch(entry -> entry.getKey().getValue().equals(key))) {
                entries.add(entry(prefix(mapping, indent, newline), path, scalar(" ", value)));
            } else {
                Yaml.Block child = key.equals(path) ? scalar(" ", value)
                        : insert(mapping(flow), path.substring(key.length() + 1), value,
                                indentation(mapping, indent) + "  ", newline);
                entries.add(entry(prefix(mapping, indent, newline), key, child));
            }
        }
        return mapping.withEntries(entries);
    }

    private static String prefix(Yaml.Mapping mapping, String indent, String newline) {
        if (mapping.getOpeningBracePrefix() != null) {
            return mapping.getEntries().isEmpty() ? "" : ", ";
        }
        return mapping.getEntries().isEmpty() && indent.isEmpty() ? "" : newline + indentation(mapping, indent);
    }

    private static String indentation(Yaml.Mapping mapping, String fallback) {
        for (Yaml.Mapping.Entry entry : mapping.getEntries()) {
            String prefix = entry.getPrefix();
            int line = prefix.lastIndexOf('\n');
            if (line >= 0) {
                return prefix.substring(line + 1);
            }
        }
        return fallback;
    }

    private static Yaml.Mapping mapping(boolean flow) {
        return new Yaml.Mapping(randomId(), Markers.EMPTY, flow ? " " : null, List.of(), flow ? "" : null, null, null);
    }

    private static Yaml.Mapping.Entry entry(String prefix, String key, Yaml.Block value) {
        return new Yaml.Mapping.Entry(randomId(), prefix, Markers.EMPTY, scalar("", key), "", value);
    }

    private static Yaml.Scalar scalar(String prefix, String value) {
        return new Yaml.Scalar(randomId(), prefix, Markers.EMPTY, Yaml.Scalar.Style.PLAIN, null, null, value);
    }
}
