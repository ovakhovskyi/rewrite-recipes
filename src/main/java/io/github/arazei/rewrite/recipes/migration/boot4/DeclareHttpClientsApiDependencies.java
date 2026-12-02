package io.github.arazei.rewrite.recipes.migration.boot4;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.Option;
import org.openrewrite.ScanningRecipe;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.java.tree.JavaSourceFile;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenDownloadingExceptions;
import org.openrewrite.maven.MavenIsoVisitor;
import org.openrewrite.maven.internal.MavenParsingException;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.Scope;
import org.openrewrite.xml.tree.Xml;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

public final class DeclareHttpClientsApiDependencies extends ScanningRecipe<DeclareHttpClientsApiDependencies.Scan> {
    private static final String STARTER = "myraif-http-clients-starter";
    private static final String FOLLOW_UP = DeclareHttpClientsApiDependencies.class.getName() + ".followUp";

    @Option(displayName = "Run after POM and Java migrations",
            description = "Scan from the second cycle so the imports and dependency management reflect the preceding migration steps.",
            required = false)
    private final Boolean afterPomMigrations;

    private final transient UnresolvedApiDependencies unresolved = new UnresolvedApiDependencies(this);

    public DeclareHttpClientsApiDependencies() {
        this(null);
    }

    @JsonCreator
    public DeclareHttpClientsApiDependencies(@JsonProperty("afterPomMigrations") Boolean afterPomMigrations) {
        this.afterPomMigrations = afterPomMigrations;
    }

    @Override
    public String getDisplayName() {
        return "Declare direct API dependencies for the MyRaif HTTP clients starter";
    }

    @Override
    public String getDescription() {
        return "Declare Swagger annotations, Jackson annotations and databind, and Jakarta Validation where the HTTP clients starter uses their types in main Java sources.";
    }

    @Override
    public boolean causesAnotherCycle() {
        return true;
    }

    @Override
    public Scan getInitialValue(ExecutionContext ctx) {
        return new Scan(new ConcurrentHashMap<>(), new ConcurrentHashMap<>());
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Scan scan) {
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public Tree visit(Tree tree, ExecutionContext ctx) {
                if (waitingForMigrations(ctx)) {
                    return tree;
                }
                if (tree instanceof Xml.Document pom) {
                    pom.getMarkers().findFirst(MavenResolutionResult.class)
                            .ifPresent(model -> scan.poms().put(pom.getSourcePath(), MavenPomModels.read(pom, model)));
                } else if (tree instanceof JavaSourceFile java && isMainSource(java)) {
                    var uses = EnumSet.noneOf(Api.class);
                    java.getImports().forEach(imported -> recordUse(uses, imported.getTypeName()));
                    java.getTypesInUse().getTypesInUse().forEach(type -> {
                        var named = TypeUtils.asFullyQualified(type);
                        if (named != null) {
                            recordUse(uses, named.getFullyQualifiedName());
                        }
                    });
                    if (!uses.isEmpty()) {
                        scan.sources().put(java.getSourcePath(), uses);
                    }
                }
                return tree;
            }
        };
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Scan scan) {
        return new MavenIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                var model = getResolutionResult();
                if (!STARTER.equals(model.getPom().getArtifactId()) || "pom".equals(model.getPom().getPackaging())) {
                    return document;
                }
                if (waitingForMigrations(ctx)) {
                    ctx.putMessage(FOLLOW_UP, true);
                    return document;
                }

                Path path = document.getSourcePath();
                var uses = EnumSet.noneOf(Api.class);
                scan.sources().forEach((source, required) -> {
                    if (path.equals(modulePom(source, scan.poms()))) {
                        uses.addAll(required);
                    }
                });
                var reactor = MavenPomModels.reactor(model, scan.poms());
                var issues = new ArrayList<UnresolvedApiDependencies.Row>();
                for (Api api : uses) {
                    document = declare(document, api, reactor, issues, getCursor().getParentOrThrow(), ctx);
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

    private boolean waitingForMigrations(ExecutionContext ctx) {
        return Boolean.TRUE.equals(afterPomMigrations) && ctx.getCycle() == 1;
    }

    private static Xml.Document declare(Xml.Document document, Api api, Map<Path, Pom> reactor,
                                        List<UnresolvedApiDependencies.Row> issues, Cursor parent, ExecutionContext ctx) {
        var model = document.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
        if (hasDirectDependency(model, api)) {
            return document;
        }

        MavenJarDependency dependency = api.dependency;
        var pom = model.getPom();
        var declaration = dependency.declaration(MavenPomModels.directDependencies(document, model), pom);
        var existing = model.findDependencies(dep -> dependency.matches(dep) && api.compatible(dep.getVersion()), null);
        String version = Stream.concat(Stream.of(dependency.managedVersion(pom),
                        declaration == null ? null : dependency.version(declaration, pom)),
                        existing.stream().map(dep -> dep.getVersion()))
                .filter(api::compatible).findFirst().orElse(null);
        String reason;
        if (version == null) {
            reason = "No compatible version is managed or resolved for this module.";
        } else {
            try {
                Xml.Document updated = dependency.declare(document, declaration, version, Scope.Compile, parent, ctx);
                updated = MavenPomModels.refresh(updated, reactor, ctx);
                if (hasDirectDependency(updated.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow(), api)) {
                    return updated;
                }
                reason = "The dependency is unavailable as a direct compile dependency.";
            } catch (MavenDownloadingException | MavenDownloadingExceptions | MavenParsingException | UncheckedIOException e) {
                reason = "Maven could not resolve the dependency graph with version " + version + ".";
            }
        }
        issues.add(new UnresolvedApiDependencies.Row(document.getSourcePath().toString(),
                dependency.groupId() + ":" + dependency.artifactId(), reason));
        return document;
    }

    private static boolean hasDirectDependency(MavenResolutionResult model, Api api) {
        return !model.findDependencies(dep -> dep.isDirect() && api.dependency.matches(dep)
                && api.compatible(dep.getVersion()), Scope.Compile).isEmpty();
    }

    private static boolean isMainSource(JavaSourceFile java) {
        var sourceSet = java.getMarkers().findFirst(JavaSourceSet.class).orElse(null);
        if (sourceSet != null) {
            return "main".equals(sourceSet.getName());
        }
        Path path = java.getSourcePath().normalize();
        PathMatcher nestedMain = path.getFileSystem().getPathMatcher("glob:**/src/main/java/**");
        return path.startsWith("src/main/java") || nestedMain.matches(path);
    }

    private static Path modulePom(Path source, Map<Path, Pom> poms) {
        for (Path path = source; path != null && path.getFileName() != null; path = path.getParent()) {
            Path candidate = path.resolveSibling("pom.xml");
            if (poms.containsKey(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static void recordUse(Set<Api> uses, String type) {
        for (Api api : Api.values()) {
            if (type.startsWith(api.packagePrefix)) {
                uses.add(api);
            }
        }
    }

    record Scan(Map<Path, Pom> poms, Map<Path, EnumSet<Api>> sources) {
    }

    private enum Api {
        SWAGGER(MigrateSwaggerDependencies.ANNOTATIONS, "io.swagger.v3.oas.annotations.", "3."),
        JACKSON_ANNOTATIONS(new MavenJarDependency("com.fasterxml.jackson.core", "jackson-annotations"),
                "com.fasterxml.jackson.annotation.", "2."),
        VALIDATION(new MavenJarDependency("jakarta.validation", "jakarta.validation-api"), "jakarta.validation.", "3."),
        JACKSON_DATABIND(new MavenJarDependency("tools.jackson.core", "jackson-databind"), "tools.jackson.databind.", "3.");

        final MavenJarDependency dependency;
        final String packagePrefix;
        final String major;

        Api(MavenJarDependency dependency, String packagePrefix, String major) {
            this.dependency = dependency;
            this.packagePrefix = packagePrefix;
            this.major = major;
        }

        boolean compatible(String version) {
            return version != null && version.startsWith(major) && !version.contains("${");
        }
    }
}
