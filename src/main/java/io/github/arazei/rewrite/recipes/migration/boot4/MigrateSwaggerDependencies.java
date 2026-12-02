package io.github.arazei.rewrite.recipes.migration.boot4;

import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.ScanningRecipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenDownloadingExceptions;
import org.openrewrite.maven.MavenIsoVisitor;
import org.openrewrite.maven.internal.MavenParsingException;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.ResolvedPom;
import org.openrewrite.maven.tree.Scope;
import org.openrewrite.xml.AddToTagVisitor;
import org.openrewrite.xml.RemoveContentVisitor;
import org.openrewrite.xml.XmlIsoVisitor;
import org.openrewrite.xml.tree.Xml;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.Stream;

public class MigrateSwaggerDependencies extends ScanningRecipe<Map<Path, Pom>> {
    static final String GROUP = "io.swagger.core.v3";
    static final MavenJarDependency ANNOTATIONS = new MavenJarDependency(GROUP, "swagger-annotations");
    private static final MavenJarDependency CORE = new MavenJarDependency(GROUP, "swagger-core");
    private static final MavenJarDependency MODELS = new MavenJarDependency(GROUP, "swagger-models");
    private static final List<MavenJarDependency> SWAGGER = List.of(CORE, MODELS, ANNOTATIONS);
    private static final List<Scope> CLASSPATHS = List.of(Scope.Compile, Scope.Runtime, Scope.Provided, Scope.Test);

    private final transient List<MavenJarDependency> artifacts;
    private final transient UnresolvedApiDependencies unresolved = new UnresolvedApiDependencies(this);

    public MigrateSwaggerDependencies() {
        this(SWAGGER);
    }

    MigrateSwaggerDependencies(List<MavenJarDependency> artifacts) {
        this.artifacts = artifacts;
    }

    @Override
    public String getDisplayName() {
        return "Migrate Swagger dependencies to Swagger 3";
    }

    @Override
    public String getDescription() {
        return "Replace legacy Jakarta Swagger jars and align Swagger 3 dependencies using the effective Maven model.";
    }

    @Override
    public boolean causesAnotherCycle() {
        // A reactor module may supply the replacement or its version on the next scan.
        return true;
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
                projectPoms.put(document.getSourcePath(), MavenPomModels.read(document, getResolutionResult()));
                return document;
            }
        };
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Map<Path, Pom> projectPoms) {
        return new MavenIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                var reactor = MavenPomModels.reactor(getResolutionResult(), projectPoms);
                var parent = getCursor().getParentOrThrow();
                var issues = new ArrayList<UnresolvedApiDependencies.Row>();
                for (var artifact : artifacts) {
                    document = migrate(document, artifact, reactor, issues, parent, ctx);
                }
                unresolved.record(ctx, document.getSourcePath(), issues);
                return document;
            }
        };
    }

    @Override
    public void onComplete(ExecutionContext ctx) {
        unresolved.publish(ctx);
    }

    private static Xml.Document migrate(Xml.Document document, MavenJarDependency replacement, Map<Path, Pom> reactor,
                                        List<UnresolvedApiDependencies.Row> issues, Cursor parent, ExecutionContext ctx) {
        var model = resolution(document);
        var pom = model.getPom();
        var legacy = new MavenJarDependency(GROUP, replacement.artifactId() + "-jakarta");
        var declarations = MavenPomModels.directDependencies(document, model);
        var oldDeclaration = legacy.declaration(declarations, pom);
        var newDeclaration = replacement.declaration(declarations, pom);
        var required = legacyClasspaths(model, legacy);
        String coreVersion = swagger3(CORE.resolvedVersion(model, Scope.Compile));
        String compileVersion = replacement.resolvedVersion(model, Scope.Compile);
        boolean alignAnnotations = replacement.equals(ANNOTATIONS) && coreVersion != null
                && (!coreVersion.equals(compileVersion) || required.contains(Scope.Compile));
        boolean alignModels = replacement.equals(MODELS) && coreVersion != null
                && compileVersion != null && !coreVersion.equals(compileVersion);
        boolean align = alignAnnotations || alignModels;
        if (oldDeclaration == null && !align && (required.isEmpty() || resolvedSwagger3(model, replacement) == null)) {
            return document;
        }

        Scope oldScope = oldDeclaration == null ? null : legacy.scope(oldDeclaration, pom);
        Scope newScope = newDeclaration == null ? null : replacement.scope(newDeclaration, pom);
        if ((oldScope != null && !CLASSPATHS.contains(oldScope)) || (newScope != null && !CLASSPATHS.contains(newScope))) {
            return report(document, replacement, issues, "The existing Swagger declaration uses an unsupported Maven scope.");
        }
        if (oldScope != null) {
            required.add(oldScope);
        }
        if (align) {
            required.add(Scope.Compile);
        }
        String version = Stream.of(coreVersion, swagger3(replacement.managedVersion(pom)), resolvedSwagger3(model, replacement))
                .filter(Objects::nonNull).findFirst().orElseGet(() -> SWAGGER.stream()
                        .map(artifact -> resolvedSwagger3(model, artifact)).filter(Objects::nonNull).findFirst().orElse(null));
        if (version == null) {
            return report(document, replacement, issues, "No Swagger 3 version is managed or resolved for this module.");
        }

        try {
            Xml.Document updated = document;
            Scope requiredScope = align ? Scope.Compile : oldScope;
            boolean alreadyAvailable = available(model, replacement, version, required);
            if (align || oldDeclaration != null && (!alreadyAvailable || replacement.equals(ANNOTATIONS))) {
                Scope scope = mergeScopes(newScope, Objects.requireNonNull(requiredScope));
                Xml.Tag declaration = newDeclaration == null ? oldDeclaration : newDeclaration;
                updated = replacement.declare(document, declaration, version, scope, parent, ctx);
                if (oldDeclaration != null && newDeclaration != null) {
                    updated = remove(updated, oldDeclaration, parent, ctx);
                }
            } else if (oldDeclaration != null) {
                updated = remove(document, oldDeclaration, parent, ctx);
            }
            if (updated != document) {
                updated = MavenPomModels.refresh(updated, reactor, ctx);
            }
            // Removing a legacy declaration can also remove the only transitive path to its replacement.
            if (oldDeclaration != null && newDeclaration == null && alreadyAvailable
                    && !available(resolution(updated), replacement, version, required)) {
                updated = replacement.declare(document, oldDeclaration, version, Objects.requireNonNull(requiredScope), parent, ctx);
                updated = MavenPomModels.refresh(updated, reactor, ctx);
            }
            if (!available(resolution(updated), replacement, version, required)) {
                return report(document, replacement, issues, "The Swagger 3 replacement is unavailable on a required Maven classpath.");
            }

            updated = excludeLegacy(updated, legacy, replacement, version, required, reactor, parent, ctx);
            if (!legacyClasspaths(resolution(updated), legacy).isEmpty()) {
                report(updated, replacement, issues, "A legacy Jakarta jar remains on a classpath where no safe exclusion could be applied.");
            }
            return updated;
        } catch (MavenDownloadingException | MavenDownloadingExceptions | MavenParsingException | UncheckedIOException e) {
            return report(document, replacement, issues, "Maven could not resolve the dependency graph with Swagger " + version + ".");
        }
    }

    private static Xml.Document excludeLegacy(Xml.Document document, MavenJarDependency legacy, MavenJarDependency replacement,
                                              String version, Set<Scope> required, Map<Path, Pom> reactor, Cursor parent,
                                              ExecutionContext ctx) throws MavenDownloadingException, MavenDownloadingExceptions {
        // Maven can expose another path to the same jar after the first path has been excluded.
        while (true) {
            var model = resolution(document);
            var scopes = legacyClasspaths(model, legacy);
            if (scopes.isEmpty() || !available(model, replacement, version, scopes)) {
                return document;
            }
            var declarations = MavenPomModels.directDependencies(document, model);
            var carriers = scopes.stream().flatMap(scope -> model.findDependencies(
                    root -> root.isDirect() && !legacy.matches(root)
                            && root.findDependencies(legacy.groupId(), legacy.artifactId()).stream().anyMatch(legacy::matches),
                    scope).stream())
                    .flatMap(carrier -> declarations.stream().filter(tag -> declares(tag, carrier, model.getPom())).limit(1))
                    .collect(Collectors.toSet());
            var updated = (Xml.Document) new XmlIsoVisitor<ExecutionContext>() {
                @Override
                public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                    if (carriers.contains(tag)) {
                        return addExclusion(tag, legacy, getCursor().getParentOrThrow(), ctx);
                    }
                    return super.visitTag(tag, ctx);
                }
            }.visitNonNull(document, ctx, parent);
            if (updated == document) {
                return document;
            }
            updated = MavenPomModels.refresh(updated, reactor, ctx);
            if (!available(resolution(updated), replacement, version, required)) {
                return document;
            }
            document = updated;
        }
    }

    private static boolean declares(Xml.Tag tag, ResolvedDependency dependency, ResolvedPom pom) {
        return dependency.getGroupId().equals(MavenJarDependency.value(tag, "groupId", pom.getGroupId(), pom))
                && dependency.getArtifactId().equals(MavenJarDependency.value(tag, "artifactId", "", pom))
                && dependency.getType().equals(MavenJarDependency.value(tag, "type", "jar", pom))
                && Objects.requireNonNullElse(dependency.getClassifier(), "").equals(MavenJarDependency.value(tag, "classifier", "", pom));
    }

    private static Xml.Tag addExclusion(Xml.Tag dependency, MavenJarDependency target, Cursor parent, ExecutionContext ctx) {
        var exclusions = dependency.getChild("exclusions").orElse(null);
        var exclude = """
                <exclusion>
                    <groupId>%s</groupId>
                    <artifactId>%s</artifactId>
                </exclusion>""".formatted(target.groupId(), target.artifactId());
        if (exclusions == null) {
            return (Xml.Tag) new AddToTagVisitor<ExecutionContext>(dependency, Xml.Tag.build("<exclusions>\n" + exclude + "\n</exclusions>"))
                    .visitNonNull(dependency, ctx, parent);
        }
        if (exclusions.getChildren("exclusion").stream().anyMatch(tag ->
                target.groupId().equals(tag.getChildValue("groupId").orElse(null))
                        && target.artifactId().equals(tag.getChildValue("artifactId").orElse(null)))) {
            return dependency;
        }
        return (Xml.Tag) new AddToTagVisitor<ExecutionContext>(exclusions, Xml.Tag.build(exclude))
                .visitNonNull(dependency, ctx, parent);
    }

    private static Xml.Document remove(Xml.Document document, Xml.Tag declaration, Cursor parent, ExecutionContext ctx) {
        return (Xml.Document) new RemoveContentVisitor<ExecutionContext>(declaration, true, true).visitNonNull(document, ctx, parent);
    }

    private static Scope mergeScopes(Scope existing, Scope required) {
        if (existing == null || existing.transitiveOf(required) != required) {
            return existing == null || required.transitiveOf(existing) == existing ? required : Scope.Compile;
        }
        return existing;
    }

    private static EnumSet<Scope> legacyClasspaths(MavenResolutionResult model, MavenJarDependency legacy) {
        var scopes = EnumSet.noneOf(Scope.class);
        CLASSPATHS.stream().filter(scope -> legacy.resolvedVersion(model, scope) != null).forEach(scopes::add);
        return scopes;
    }

    private static boolean available(MavenResolutionResult model, MavenJarDependency artifact, String version, Set<Scope> scopes) {
        return scopes.stream().allMatch(scope -> version.equals(artifact.resolvedVersion(model, scope)));
    }

    private static String resolvedSwagger3(MavenResolutionResult model, MavenJarDependency artifact) {
        return CLASSPATHS.stream().map(scope -> swagger3(artifact.resolvedVersion(model, scope)))
                .filter(Objects::nonNull).findFirst().orElse(null);
    }

    private static String swagger3(String version) {
        return version != null && version.startsWith("3.") && !version.contains("${") ? version : null;
    }

    private static MavenResolutionResult resolution(Xml.Document document) {
        return document.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
    }

    private static Xml.Document report(Xml.Document document, MavenJarDependency artifact, List<UnresolvedApiDependencies.Row> issues,
                                       String reason) {
        issues.add(new UnresolvedApiDependencies.Row(document.getSourcePath().toString(),
                artifact.groupId() + ":" + artifact.artifactId(), reason));
        return document;
    }
}
