package io.github.arazei.rewrite.recipes.migration.boot4;

import com.fasterxml.jackson.core.io.JsonStringEncoder;
import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.ScanningRecipe;
import org.openrewrite.Tree;
import org.openrewrite.TreeVisitor;
import org.openrewrite.java.JavaIsoVisitor;
import org.openrewrite.java.JavaParser;
import org.openrewrite.java.JavaTemplate;
import org.openrewrite.java.marker.JavaSourceSet;
import org.openrewrite.java.tree.Expression;
import org.openrewrite.java.tree.J;
import org.openrewrite.java.tree.TypeUtils;
import org.openrewrite.maven.MavenIsoVisitor;
import org.openrewrite.maven.RemoveDependency;
import org.openrewrite.maven.UpdateMavenModel;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Scope;
import org.openrewrite.semver.Semver;
import org.openrewrite.semver.VersionComparator;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

public final class MigrateWireMockSpringBoot extends ScanningRecipe<MigrateWireMockSpringBoot.Scan> {
    private static final String LEGACY_PACKAGE = "org.springframework.cloud.contract.wiremock.";
    private static final String LEGACY = LEGACY_PACKAGE + "AutoConfigureWireMock";
    private static final String ENABLE = "org.wiremock.spring.EnableWireMock";
    private static final String CONFIGURE = "org.wiremock.spring.ConfigureWireMock";
    private static final MavenJarDependency INTEGRATION = new MavenJarDependency("org.wiremock.integrations", "wiremock-spring-boot");
    private static final MavenJarDependency STANDALONE = new MavenJarDependency("org.wiremock.integrations", "wiremock-spring-boot-standalone");
    private static final MavenJarDependency OLD_INTEGRATION = new MavenJarDependency("org.springframework.cloud", "spring-cloud-contract-wiremock");
    private static final String DEFAULT_VERSION = "4.4.3";
    private static final VersionComparator SUPPORTED = Objects.requireNonNull(Semver.validate("[" + DEFAULT_VERSION + ",)", null).getValue());
    private static final String UNSUPPORTED_FILES = MigrateWireMockSpringBoot.class.getName() + ".unsupportedFiles";
    private static final List<String> LEGACY_ATTRIBUTES = List.of("port", "httpsPort", "stubs", "files");

    private static final String MAPPINGS_LOADER = """
            public static final class %s implements com.github.tomakehurst.wiremock.extension.MappingsLoaderExtension {
                @Override
                public String getName() {
                    return "spring-cloud-contract-stubs";
                }

                @Override
                public void loadMappingsInto(com.github.tomakehurst.wiremock.stubbing.StubMappings mappings) {
                    var resolver = new org.springframework.core.io.support.PathMatchingResourcePatternResolver();
                    for (String location : locations()) {
                        if (location.isBlank()) {
                            continue;
                        }
                        String pattern = location.contains("*") ? location :
                                location + (location.endsWith("/") ? "" : "/") + "**/*.json";
                        try {
                            for (var resource : resolver.getResources(pattern)) {
                                try (var stream = resource.getInputStream()) {
                                    String json = new String(stream.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
                                    mappings.addMapping(com.github.tomakehurst.wiremock.stubbing.StubMapping.buildFrom(json));
                                }
                            }
                        } catch (java.io.IOException e) {
                            throw new java.io.UncheckedIOException("Could not load WireMock stubs from " + pattern, e);
                        }
                    }
                }

                private static String[] locations() {
                    return new String[] {%s};
                }
            }
            """;

    @Override
    public String getDisplayName() {
        return "Migrate Spring Cloud Contract WireMock tests";
    }

    @Override
    public String getDescription() {
        return "Migrate WireMock annotations and test dependencies to WireMock Spring Boot, preserving Spring resource patterns for stub mappings.";
    }

    @Override
    public Scan getInitialValue(ExecutionContext ctx) {
        return new Scan();
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(Scan scan) {
        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public Tree visit(Tree tree, ExecutionContext ctx) {
                if (tree instanceof Xml.Document pom && pom.getMarkers().findFirst(MavenResolutionResult.class).isPresent()) {
                    scan.poms.add(pom.getSourcePath());
                } else if (tree instanceof J.CompilationUnit java) {
                    scan.sources.put(java.getSourcePath(), inspect(java, ctx));
                }
                return tree;
            }
        };
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(Scan scan) {
        Map<Path, Scope> required = new HashMap<>();
        Set<Path> remainingLegacyApi = new HashSet<>();
        scan.sources.forEach((source, use) -> {
            Path pom = modulePom(source, scan.poms);
            if (pom != null && use.requiredScope != null) {
                required.merge(pom, use.requiredScope, (a, b) -> a == Scope.Compile ? a : b);
            }
            if (pom != null && use.otherLegacyApi) {
                remainingLegacyApi.add(pom);
            }
        });

        return new TreeVisitor<Tree, ExecutionContext>() {
            @Override
            public Tree visit(Tree tree, ExecutionContext ctx) {
                if (tree instanceof J.CompilationUnit java && scan.sources.getOrDefault(java.getSourcePath(), Usage.NONE).requiredScope != null) {
                    return new MigrateAnnotations().visit(java, ctx);
                }
                if (tree instanceof Xml.Document pom && required.containsKey(pom.getSourcePath())) {
                    Scope scope = required.get(pom.getSourcePath());
                    return new UpdateWireMockDependencies(scope, !remainingLegacyApi.contains(pom.getSourcePath())).visit(pom, ctx);
                }
                return tree;
            }
        };
    }

    @Override
    public void onComplete(ExecutionContext ctx) {
        Set<String> unsupported = ctx.pollMessage(UNSUPPORTED_FILES);
        if (unsupported != null) {
            throw new IllegalStateException("WireMock files must identify one literal classpath: or file: root. Review " +
                    String.join(", ", unsupported) + " before migrating WireMock.");
        }
    }

    private static Usage inspect(J.CompilationUnit java, ExecutionContext ctx) {
        var scanner = new JavaIsoVisitor<ExecutionContext>() {
            private boolean matches;

            @Override
            public J.Annotation visitAnnotation(J.Annotation annotation, ExecutionContext ctx) {
                var options = WireMockOptions.read(annotation, java);
                if (options != null) {
                    matches = true;
                    if (options.filesRoot() == null) {
                        ctx.<Set<String>>computeMessageIfAbsent(UNSUPPORTED_FILES, key -> new TreeSet<>())
                                .add(java.getSourcePath().toString());
                    }
                }
                return super.visitAnnotation(annotation, ctx);
            }
        };
        scanner.visit(java, ctx);
        boolean usesOtherApi = java.getTypesInUse().getTypesInUse().stream().map(TypeUtils::asFullyQualified)
                .anyMatch(type -> type != null && type.getFullyQualifiedName().startsWith(LEGACY_PACKAGE)
                        && !LEGACY.equals(type.getFullyQualifiedName()));
        return new Usage(scanner.matches ? scope(java) : null, usesOtherApi);
    }

    private static Scope scope(J.CompilationUnit java) {
        boolean test = java.getMarkers().findFirst(JavaSourceSet.class).map(set -> "test".equals(set.getName()))
                .orElseGet(() -> java.getSourcePath().toString().replace('\\', '/').matches("(?:.*/)?src/test/.*"));
        return test ? Scope.Test : Scope.Compile;
    }

    private static Path modulePom(Path path, Set<Path> poms) {
        for (Path current = path; current != null; current = current.getParent()) {
            Path candidate = current.resolveSibling("pom.xml");
            if (poms.contains(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    private static final class UpdateWireMockDependencies extends MavenIsoVisitor<ExecutionContext> {
        private final Scope scope;
        private final boolean removeLegacy;

        private UpdateWireMockDependencies(Scope scope, boolean removeLegacy) {
            this.scope = scope;
            this.removeLegacy = removeLegacy;
        }

        @Override
        public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
            Xml.Document updated = document;
            var model = getResolutionResult();
            var pom = model.getPom();
            var dependencies = MavenPomModels.directDependencies(document, model);
            var integration = INTEGRATION;
            var declared = integration.declaration(dependencies, pom);
            var standalone = STANDALONE.declaration(dependencies, pom);
            if (declared == null && (standalone != null || STANDALONE.resolvedVersion(model, scope) != null)) {
                integration = STANDALONE;
                declared = standalone;
            }
            if (!supported(integration.resolvedVersion(model, scope))) {
                String version = declared == null ? integration.resolvedVersion(model, null) : integration.version(declared, pom);
                if (!supported(version)) {
                    version = integration.managedVersion(pom);
                }
                Scope declarationScope = scope == Scope.Compile || declared == null ? scope : integration.scope(declared, pom);
                updated = integration.declare(updated, declared, supported(version) ? version : DEFAULT_VERSION, declarationScope,
                        getCursor().getParentOrThrow(), ctx);
                if (updated != document) {
                    updated = (Xml.Document) new UpdateMavenModel<>().visitNonNull(updated, ctx, getCursor().getParentOrThrow());
                }
            }
            if (removeLegacy && supported(integration.resolvedVersion(updated.getMarkers().findFirst(MavenResolutionResult.class)
                    .orElseThrow(), scope))) {
                updated = (Xml.Document) new RemoveDependency(OLD_INTEGRATION.groupId(), OLD_INTEGRATION.artifactId(), "test")
                        .getVisitor().visitNonNull(updated, ctx, getCursor().getParentOrThrow());
            }
            return updated;
        }

        private static boolean supported(String version) {
            return version != null && SUPPORTED.isValid(null, version);
        }
    }

    private static final class MigrateAnnotations extends JavaIsoVisitor<ExecutionContext> {
        @Override
        public J.ClassDeclaration visitClassDeclaration(J.ClassDeclaration declaration, ExecutionContext ctx) {
            J.ClassDeclaration updated = super.visitClassDeclaration(declaration, ctx);
            var java = getCursor().firstEnclosingOrThrow(J.CompilationUnit.class);
            for (J.Annotation annotation : updated.getLeadingAnnotations()) {
                WireMockOptions options = WireMockOptions.read(annotation, java);
                if (options == null || options.filesRoot() == null) {
                    continue;
                }
                String loader = null;
                if (!options.stubs().isEmpty()) {
                    loader = loaderName(updated);
                    String locations = String.join(", ", options.stubs().stream().map(this::print).toList());
                    updated = JavaTemplate.builder(MAPPINGS_LOADER.formatted(loader, locations)).contextSensitive().build()
                            .apply(updateCursor(updated), updated.getBody().getCoordinates().lastStatement());
                    J.Block body = updated.getBody();
                    if (body.getEnd().getWhitespace().isEmpty()) {
                        updated = updated.withBody(body.withEnd(body.getEnd().withWhitespace("\n")));
                    }
                }

                String replacement = replacement(options, loader == null ? null : updated.getSimpleName() + "." + loader);
                Cursor annotationCursor = new Cursor(updateCursor(updated), annotation);
                J.Annotation migrated = JavaTemplate.builder(replacement).contextSensitive().imports(ENABLE, CONFIGURE)
                        .javaParser(JavaParser.fromJavaVersion().dependsOn(
                                "package org.wiremock.spring; public @interface EnableWireMock { ConfigureWireMock[] value() default {}; }",
                                """
                                package org.wiremock.spring;
                                public @interface ConfigureWireMock {
                                    String name() default "wiremock";
                                    int port() default 0;
                                    int httpsPort() default -1;
                                    String[] httpsPortProperties() default {};
                                    boolean usePortFromPredefinedPropertyIfFound() default false;
                                    boolean registerSpringBean() default false;
                                    String[] filesUnderClasspath() default {};
                                    String[] filesUnderDirectory() default {};
                                    Class<?>[] extensions() default {};
                                }
                                """))
                        .build().apply(annotationCursor, annotation.getCoordinates().replace());

                List<J.Annotation> annotations = new ArrayList<>(updated.getLeadingAnnotations());
                annotations.replaceAll(original -> original.getId().equals(annotation.getId()) ? migrated : original);
                updated = updated.withLeadingAnnotations(annotations);
                maybeRemoveImport(LEGACY);
                maybeAddImport(ENABLE);
                maybeAddImport(CONFIGURE);
            }
            return maybeAutoFormat(declaration, updated, ctx);
        }

        private String replacement(WireMockOptions options, String loader) {
            List<String> parameters = new ArrayList<>();
            if (options.legacy() && options.port() == null) {
                parameters.add("port = 8080");
                if (options.httpsPort() == null) {
                    parameters.add("usePortFromPredefinedPropertyIfFound = true");
                }
            } else if (options.port() != null) {
                parameters.add("port = " + print(options.port()));
            }
            if (options.httpsPort() != null) {
                parameters.add("httpsPort = " + print(options.httpsPort()));
            }
            parameters.add("name = \"wireMockServer\"");
            parameters.add("registerSpringBean = true");
            parameters.add("httpsPortProperties = {\"wiremock.server.https-port\", \"wiremock.server.httpsPort\"}");
            parameters.addAll(options.filesRoot());
            if (loader != null) {
                parameters.add("extensions = " + loader + ".class");
            }
            return "@EnableWireMock(@ConfigureWireMock(\n    " + String.join(",\n    ", parameters) + "))";
        }

        private String print(Expression expression) {
            return expression.printTrimmed(getCursor());
        }

        private static String loaderName(J.ClassDeclaration declaration) {
            var names = new HashSet<String>();
            for (var statement : declaration.getBody().getStatements()) {
                if (statement instanceof J.ClassDeclaration nested) {
                    names.add(nested.getSimpleName());
                }
            }
            String name = "WireMockStubMappings";
            for (int suffix = 2; names.contains(name); suffix++) {
                name = "WireMockStubMappings" + suffix;
            }
            return name;
        }
    }

    private record WireMockOptions(boolean legacy, Expression port, Expression httpsPort,
                                   List<Expression> stubs, List<Expression> files) {
        static WireMockOptions read(J.Annotation annotation, J.CompilationUnit java) {
            boolean legacy = isType(annotation, java, LEGACY);
            if (!legacy && !isType(annotation, java, ENABLE)) {
                return null;
            }
            var attributes = new HashMap<String, Expression>();
            if (annotation.getArguments() != null) {
                for (Expression argument : annotation.getArguments()) {
                    if (argument instanceof J.Assignment assignment && assignment.getVariable() instanceof J.Identifier name) {
                        attributes.put(name.getSimpleName(), assignment.getAssignment());
                    } else if (!(argument instanceof J.Empty)) {
                        return null;
                    }
                }
            }
            if ((!legacy && attributes.isEmpty()) || !LEGACY_ATTRIBUTES.containsAll(attributes.keySet())) {
                return null;
            }
            return new WireMockOptions(legacy, attributes.get("port"), attributes.get("httpsPort"),
                    values(attributes.get("stubs")), values(attributes.get("files")));
        }

        List<String> filesRoot() {
            if (files.isEmpty() || (files.size() == 1 && files.getFirst() instanceof J.Literal literal
                    && literal.getValue() instanceof String value && value.isBlank())) {
                // Disable the Spring integration's extra search directories and use WireMock's default root.
                return List.of("filesUnderDirectory = {}");
            }
            if (files.size() != 1 || !(files.getFirst() instanceof J.Literal literal)
                    || !(literal.getValue() instanceof String value) || value.contains("*") || value.contains("?")) {
                return null;
            }
            if (value.startsWith("classpath:")) {
                String root = value.substring("classpath:".length()).replaceFirst("^/+", "");
                return List.of("filesUnderDirectory = {}", "filesUnderClasspath = " + stringLiteral(root));
            }
            if (value.startsWith("file:")) {
                return List.of("filesUnderDirectory = " + stringLiteral(value.substring("file:".length())));
            }
            return null;
        }

        private static String stringLiteral(String value) {
            return "\"" + new String(JsonStringEncoder.getInstance().quoteAsString(value)) + "\"";
        }

        private static List<Expression> values(Expression expression) {
            if (expression instanceof J.NewArray array) {
                return array.getInitializer() == null ? List.of() : array.getInitializer();
            }
            return expression == null ? List.of() : List.of(expression);
        }

        private static boolean isType(J.Annotation annotation, J.CompilationUnit java, String type) {
            if (TypeUtils.isOfClassType(annotation.getType(), type)) {
                return true;
            }
            if (TypeUtils.asFullyQualified(annotation.getType()) != null) {
                return false;
            }
            return annotation.getAnnotationType().toString().equals(type) ||
                    annotation.getSimpleName().equals(type.substring(type.lastIndexOf('.') + 1))
                            && java.getImports().stream().anyMatch(imported -> !imported.isStatic() && type.equals(imported.getTypeName()));
        }
    }

    static final class Scan {
        private final Set<Path> poms = new HashSet<>();
        private final Map<Path, Usage> sources = new HashMap<>();
    }

    private record Usage(Scope requiredScope, boolean otherLegacyApi) {
        private static final Usage NONE = new Usage(null, false);
    }
}
