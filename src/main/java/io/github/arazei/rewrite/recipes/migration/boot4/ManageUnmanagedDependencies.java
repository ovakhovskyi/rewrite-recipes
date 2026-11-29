package io.github.arazei.rewrite.recipes.migration.boot4;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Option;
import org.openrewrite.ScanningRecipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenDownloadingExceptions;
import org.openrewrite.maven.MavenIsoVisitor;
import org.openrewrite.maven.MavenTagInsertionComparator;
import org.openrewrite.maven.internal.MavenPomDownloader;
import org.openrewrite.maven.internal.RawPom;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedPom;
import org.openrewrite.xml.AddToTagVisitor;
import org.openrewrite.xml.tree.Xml;

import java.io.ByteArrayInputStream;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

public final class ManageUnmanagedDependencies extends ScanningRecipe<Map<Path, Pom>> {
    private static final String FOLLOW_UP = ManageUnmanagedDependencies.class.getName() + ".followUp";
    private static final Pattern PROPERTY_REFERENCE = Pattern.compile("\\$\\{[^{}]+}");

    @Option(displayName = "Run after POM migrations",
            description = "Start on the second cycle so the scan sees POM and BOM changes made by preceding migration recipes.",
            required = false)
    private final Boolean afterPomMigrations;

    public ManageUnmanagedDependencies() {
        this(null);
    }

    @JsonCreator
    public ManageUnmanagedDependencies(@JsonProperty("afterPomMigrations") Boolean afterPomMigrations) {
        this.afterPomMigrations = afterPomMigrations;
    }

    @Override
    public String getDisplayName() {
        return "Manage explicit versions of unmanaged Maven dependencies";
    }

    @Override
    public String getDescription() {
        return "Move explicit direct dependency versions into properties referenced by dependency management when no existing management entry applies.";
    }

    @Override
    public boolean causesAnotherCycle() {
        return Boolean.TRUE.equals(afterPomMigrations);
    }

    @Override
    public Map<Path, Pom> getInitialValue(ExecutionContext ctx) {
        return new ConcurrentHashMap<>();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Map<Path, Pom> projectPoms) {
        return new MavenIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                if (!waitingForMigrations(ctx)) {
                    projectPoms.put(document.getSourcePath(), readPom(document, getResolutionResult()));
                }
                return document;
            }
        };
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Map<Path, Pom> projectPoms) {
        return new MavenIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                var dependencies = document.getRoot().getChild("dependencies").orElse(null);
                if (dependencies == null || dependencies.getChildren("dependency").stream()
                        .noneMatch(dependency -> dependency.getChild("version").isPresent())) {
                    return document;
                }
                if (waitingForMigrations(ctx)) {
                    // Request a second cycle even if the other migration recipes found nothing to edit.
                    ctx.putMessage(FOLLOW_UP, true);
                    return document;
                }

                MavenResolutionResult model = getResolutionResult();
                Map<Path, Pom> reactor = new HashMap<>(model.getProjectPoms());
                reactor.putAll(projectPoms);
                try {
                    ResolvedPom pom = resolve(document, model, reactor, ctx);
                    Xml.Document updated = manageVersions(document, dependencies, pom, getCursor(), ctx);
                    if (updated == document) {
                        return document;
                    }

                    var updatedModel = model.withPom(resolve(updated, model, reactor, ctx));
                    if (!model.getDependencies().isEmpty()) {
                        updatedModel = updatedModel.resolveDependencies(downloader(model, reactor, ctx), ctx);
                    }
                    return updated.withMarkers(updated.getMarkers().setByType(updatedModel));
                } catch (MavenDownloadingException | MavenDownloadingExceptions | UncheckedIOException e) {
                    // An unresolved parent or BOM cannot establish that a dependency is unmanaged.
                    return document;
                }
            }
        };
    }

    private boolean waitingForMigrations(ExecutionContext ctx) {
        return Boolean.TRUE.equals(afterPomMigrations) && ctx.getCycle() == 1;
    }

    private static Pom readPom(Xml.Document document, MavenResolutionResult model) {
        var raw = RawPom.parse(new ByteArrayInputStream(document.printAllAsBytes()), null)
                .toPom(document.getSourcePath(), model.getPom().getRequested().getRepository());
        var properties = new LinkedHashMap<>(raw.getProperties());
        properties.putAll(model.getUserProperties());
        return raw.withProperties(properties);
    }

    private static ResolvedPom resolve(Xml.Document document, MavenResolutionResult model, Map<Path, Pom> reactor,
                                       ExecutionContext ctx) throws MavenDownloadingException {
        Pom current = readPom(document, model);
        reactor.put(document.getSourcePath(), current);
        return current.resolve(model.getActiveProfiles(), downloader(model, reactor, ctx),
                model.getPom().getInitialRepositories(), ctx);
    }

    private static MavenPomDownloader downloader(MavenResolutionResult model, Map<Path, Pom> reactor, ExecutionContext ctx) {
        return new MavenPomDownloader(reactor, ctx, model.getMavenSettings(), model.getActiveProfiles());
    }

    private static Xml.Document manageVersions(Xml.Document document, Xml.Tag dependencies, ResolvedPom pom,
                                               Cursor documentCursor, ExecutionContext ctx) {
        Map<Coordinates, List<Xml.Tag>> declarations = new LinkedHashMap<>();
        for (Xml.Tag dependency : dependencies.getChildren("dependency")) {
            Coordinates key = Coordinates.resolve(dependency, pom);
            if (key != null) {
                declarations.computeIfAbsent(key, ignored -> new ArrayList<>()).add(dependency);
            }
        }

        Set<String> propertyNames = new HashSet<>(pom.getProperties().keySet());
        propertyNames.addAll(System.getProperties().stringPropertyNames());
        pom.getRequested().getProfiles().forEach(profile -> propertyNames.addAll(profile.getProperties().keySet()));
        List<Xml.Tag> properties = new ArrayList<>();
        List<Xml.Tag> managed = new ArrayList<>();
        Map<UUID, Xml.Tag> rewritten = new HashMap<>();
        for (var declaration : declarations.entrySet()) {
            Coordinates key = declaration.getKey();
            var tags = declaration.getValue();
            if (tags.size() != 1 || pom.getManagedDependency(key.groupId(), key.artifactId(), key.type(), key.classifier()) != null) {
                continue;
            }

            Xml.Tag dependency = tags.getFirst();
            Xml.Tag versionTag = dependency.getChild("version").orElse(null);
            String version = value(dependency, "version", "");
            String resolvedVersion = pom.getValue(version);
            if (versionTag == null || resolvedVersion == null || resolvedVersion.isBlank() || resolvedVersion.contains("${")) {
                continue;
            }

            Xml.Tag managedVersion = versionTag;
            if (!PROPERTY_REFERENCE.matcher(version).matches()) {
                String property = reservePropertyName(key, propertyNames);
                properties.add(versionTag.withName(property));
                managedVersion = textTag("version", "${" + property + "}");
            }
            managed.add(managedDependency(dependency, managedVersion));
            rewritten.put(dependency.getId(), dependency.withContent(ListUtils.map(dependency.getContent(),
                    child -> child == versionTag ? null : child)));
        }
        if (managed.isEmpty()) {
            return document;
        }

        var dependencyContent = dependencies.getContent().stream()
                .map(child -> child instanceof Xml.Tag tag ? rewritten.getOrDefault(tag.getId(), tag) : child)
                .toList();
        Xml.Tag root = replaceChild(document.getRoot(), dependencies, dependencies.withContent(dependencyContent));
        if (!properties.isEmpty()) {
            root = addToSection(root, documentCursor, "properties", properties, ctx);
        }

        var management = root.getChild("dependencyManagement").orElse(null);
        if (management == null) {
            root = addTags(root, documentCursor, List.of(section("dependencyManagement", List.of(section("dependencies", managed)))), ctx);
        } else {
            var updated = addToSection(management, new Cursor(documentCursor, root), "dependencies", managed, ctx);
            root = replaceChild(root, management, updated);
        }
        return document.withRoot(root);
    }

    private static String reservePropertyName(Coordinates key, Set<String> propertyNames) {
        String preferred = propertyName(key.artifactId());
        if (propertyNames.add(preferred)) {
            return preferred;
        }
        String qualified = propertyName(key.groupId() + "." + key.artifactId());
        String candidate = qualified;
        for (int suffix = 2; !propertyNames.add(candidate); suffix++) {
            candidate = qualified + "." + suffix;
        }
        return candidate;
    }

    private static String propertyName(String stem) {
        String name = stem.replaceAll("[^A-Za-z0-9_.-]", "-") + ".version";
        char start = name.charAt(0);
        return Character.isLetter(start) || start == '_' ? name : "dependency." + name;
    }

    private static Xml.Tag managedDependency(Xml.Tag dependency, Xml.Tag version) {
        List<Xml.Tag> fields = new ArrayList<>(List.of(
                textTag("groupId", value(dependency, "groupId", "")),
                textTag("artifactId", value(dependency, "artifactId", "")), version));
        for (String field : List.of("type", "classifier")) {
            dependency.getChildValue(field).ifPresent(value -> fields.add(textTag(field, value)));
        }
        return section("dependency", fields);
    }

    private static String value(Xml.Tag tag, String child, String fallback) {
        return tag.getChildValue(child).map(String::strip).orElse(fallback);
    }

    private static Xml.Tag textTag(String name, String text) {
        return Xml.Tag.build("<" + name + "/>").withValue(text);
    }

    private static Xml.Tag section(String name, List<Xml.Tag> children) {
        return Xml.Tag.build("<" + name + ">\n</" + name + ">").withContent(
                children.stream().map(child -> child.withPrefix("\n")).toList());
    }

    private static Xml.Tag replaceChild(Xml.Tag parent, Xml.Tag child, Xml.Tag replacement) {
        return parent.withContent(parent.getContent().stream().map(content -> content == child ? replacement : content).toList());
    }

    private static Xml.Tag addToSection(Xml.Tag parent, Cursor parentCursor, String name, List<Xml.Tag> children,
                                        ExecutionContext ctx) {
        var existing = parent.getChild(name).orElse(null);
        if (existing == null) {
            return addTags(parent, parentCursor, List.of(section(name, children)), ctx);
        }
        var updated = addTags(existing, new Cursor(parentCursor, parent), children, ctx);
        return replaceChild(parent, existing, updated);
    }

    private static Xml.Tag addTags(Xml.Tag parent, Cursor parentCursor, List<Xml.Tag> children, ExecutionContext ctx) {
        for (Xml.Tag child : children) {
            var order = "project".equals(parent.getName()) ? new MavenTagInsertionComparator(parent.getContent()) : null;
            parent = (Xml.Tag) new AddToTagVisitor<ExecutionContext>(parent, child, order).visitNonNull(parent, ctx, parentCursor);
        }
        return parent;
    }

    private record Coordinates(String groupId, String artifactId, String type, String classifier) {
        private static Coordinates resolve(Xml.Tag dependency, ResolvedPom pom) {
            String group = pom.getValue(value(dependency, "groupId", ""));
            String artifact = pom.getValue(value(dependency, "artifactId", ""));
            String type = pom.getValue(value(dependency, "type", "jar"));
            String classifier = pom.getValue(value(dependency, "classifier", ""));
            if (group == null || group.isBlank() || artifact == null || artifact.isBlank() || type == null || type.isBlank()
                    || classifier == null || group.contains("${") || artifact.contains("${") || type.contains("${") || classifier.contains("${")) {
                return null;
            }
            return new Coordinates(group, artifact, type, classifier.isEmpty() ? null : classifier);
        }
    }
}
