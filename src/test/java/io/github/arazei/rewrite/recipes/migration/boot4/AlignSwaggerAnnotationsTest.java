package io.github.arazei.rewrite.recipes.migration.boot4;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.Recipe;
import org.openrewrite.SourceFile;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.maven.ChangePropertyValue;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenParser;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Scope;
import org.openrewrite.xml.tree.Xml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AlignSwaggerAnnotationsTest {
    private static final Path APP = Path.of("app/pom.xml");
    private static final String SWAGGER = "io.swagger.core.v3";
    private static final String CORE_VERSION = "3.0.2";

    @TempDir
    Path repository;

    @BeforeEach
    void publishFixtures() throws IOException {
        publish("org.springdoc", "springdoc-openapi-starter-webmvc-ui", "2.8.0", dependencies(
                dependency(SWAGGER, "swagger-core", "2.2.52", "")));
        publish("org.springdoc", "springdoc-openapi-starter-webmvc-ui", "3.2.1", dependencies(
                dependency("org.springdoc", "springdoc-openapi-starter-common", "3.2.1", "")));
        publish("org.springdoc", "springdoc-openapi-starter-common", "3.2.1", dependencies(
                dependency(SWAGGER, "swagger-core", CORE_VERSION, "")));
        publish(SWAGGER, "swagger-core", CORE_VERSION, dependencies(dependency(SWAGGER, "swagger-annotations", CORE_VERSION, "")));
        publish(SWAGGER, "swagger-core", "2.2.52", dependencies(dependency(SWAGGER, "swagger-annotations-jakarta", "2.2.52", "")));
        publish(SWAGGER, "swagger-annotations", CORE_VERSION, "");
        publish(SWAGGER, "swagger-annotations", "2.1.10", "");
        publish(SWAGGER, "swagger-annotations-jakarta", "2.2.52", "");
        publish("io.confluent", "kafka-avro-serializer", "7.7.7", dependencies(
                dependency("io.confluent", "kafka-schema-registry-client", "7.7.7", "")));
        publish("io.confluent", "kafka-schema-registry-client", "7.7.7", dependencies(
                dependency(SWAGGER, "swagger-annotations", "2.1.10", "")));
        publish("example", "http-clients-starter", "4.0.0", dependencies(
                dependency(SWAGGER, "swagger-annotations-jakarta", "2.2.52", "")));
    }

    @Test
    void fixesTheDependencyGraphAfterUpgradingSpringdocInTheSameRun() {
        var ctx = context();
        String app = """
                <properties><springdoc.version>2.8.0</springdoc.version></properties>
                """ + dependencies(springdoc("${springdoc.version}")
                + dependency("io.confluent", "kafka-avro-serializer", "7.7.7", "")
                + dependency("example", "http-clients-starter", "4.0.0", """
                        <exclusions>
                            <exclusion><groupId>example</groupId><artifactId>existing</artifactId></exclusion>
                        </exclusions>
                        """));
        var migration = new Recipe() {
            @Override
            public String getDisplayName() {
                return "Upgrade Springdoc and align Swagger annotations";
            }

            @Override
            public String getDescription() {
                return "Exercise the order of the Swagger Annotations recipe in the Boot upgrade.";
            }

            @Override
            public List<Recipe> getRecipeList() {
                return List.of(new ChangePropertyValue("springdoc.version", "3.2.1", false, false), new AlignSwaggerAnnotations());
            }
        };

        Xml.Document after = rewriteApp(migration, parse(ctx, app), ctx);

        assertEquals(CORE_VERSION, direct(after, "swagger-annotations").getChildValue("version").orElseThrow());
        assertTrue(direct(after, "kafka-avro-serializer").getChild("exclusions").isEmpty());
        assertEquals(List.of("existing", "swagger-annotations-jakarta"), direct(after, "http-clients-starter")
                .getChild("exclusions").orElseThrow().getChildren("exclusion").stream()
                .map(exclusion -> exclusion.getChildValue("artifactId").orElseThrow()).toList());
        assertResolvedAnnotations(after);
        assertNoChanges(new AlignSwaggerAnnotations(), parseProject(ctx, Parser.Input.fromString(APP, after.printAll())), ctx);
    }

    @Test
    void alignsAnExistingDirectVersionWithoutAddingAnotherDeclaration() {
        var ctx = context();
        Xml.Document after = rewriteApp(new AlignSwaggerAnnotations(), parse(ctx, dependencies(springdoc("3.2.1")
                + dependency(SWAGGER, "swagger-annotations", "2.1.10", ""))), ctx);

        assertEquals(CORE_VERSION, direct(after, "swagger-annotations").getChildValue("version").orElseThrow());
        assertResolvedAnnotations(after);
    }

    @Test
    void reusesMatchingManagementAndRemovesADirectJakartaDuplicate() {
        var ctx = context();
        String app = "<dependencyManagement>" + dependencies(dependency(SWAGGER, "swagger-annotations", CORE_VERSION, ""))
                + "</dependencyManagement>\n" + dependencies(springdoc("3.2.1")
                + dependency(SWAGGER, "swagger-annotations-jakarta", "2.2.52", ""));
        Xml.Document after = rewriteApp(new AlignSwaggerAnnotations(), parse(ctx, app), ctx);

        assertTrue(direct(after, "swagger-annotations").getChild("version").isEmpty());
        assertEquals(List.of(), directDependencies(after, "swagger-annotations-jakarta"));
        assertResolvedAnnotations(after);
    }

    @Test
    void skipsOldSwaggerAndAlreadyAlignedDependencies() {
        var ctx = context();
        var recipe = new AlignSwaggerAnnotations();
        assertNoChanges(recipe, parse(ctx, dependencies(springdoc("2.8.0"))), ctx);
        assertNoChanges(recipe, parse(ctx, dependencies(springdoc("3.2.1"))), ctx);
    }

    private InMemoryExecutionContext context() {
        var ctx = new InMemoryExecutionContext(error -> { throw new AssertionError(error); });
        MavenExecutionContextView.view(ctx).setAddCentralRepository(false).setAddLocalRepository(false)
                .setRepositories(List.of(MavenRepository.builder().id("fixtures").uri(repository.toUri().toString()).releases(true).build()));
        return ctx;
    }

    private static List<SourceFile> parse(InMemoryExecutionContext ctx, String app) {
        return parseProject(ctx, Parser.Input.fromString(APP, pom("example", "app", "1", app)));
    }

    private static List<SourceFile> parseProject(InMemoryExecutionContext ctx, Parser.Input app) {
        return MavenParser.builder().build().parseInputs(List.of(app), null, ctx).toList();
    }

    private void publish(String group, String artifact, String version, String body) throws IOException {
        Path directory = repository.resolve(group.replace('.', '/')).resolve(artifact).resolve(version);
        Files.createDirectories(directory);
        Files.writeString(directory.resolve(artifact + "-" + version + ".pom"), pom(group, artifact, version, body));
        try (var jar = new JarOutputStream(Files.newOutputStream(directory.resolve(artifact + "-" + version + ".jar")))) {
            jar.finish();
        }
    }

    private static String pom(String group, String artifact, String version, String body) {
        return """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>%s</groupId>
                    <artifactId>%s</artifactId>
                    <version>%s</version>
                %s</project>
                """.formatted(group, artifact, version, body.indent(4));
    }

    private static String springdoc(String version) {
        return dependency("org.springdoc", "springdoc-openapi-starter-webmvc-ui", version, "");
    }

    private static String dependency(String group, String artifact, String version, String extra) {
        return "<dependency><groupId>" + group + "</groupId><artifactId>" + artifact + "</artifactId><version>"
                + version + "</version>" + extra + "</dependency>\n";
    }

    private static String dependencies(String entries) {
        return "<dependencies>\n" + entries.indent(4) + "</dependencies>\n";
    }

    private static Xml.Document rewriteApp(Recipe recipe, List<SourceFile> files, InMemoryExecutionContext ctx) {
        var results = recipe.run(new InMemoryLargeSourceSet(files), ctx, 1).getChangeset().getAllResults();
        assertEquals(1, results.size());
        assertEquals(APP, results.getFirst().getAfter().getSourcePath());
        return (Xml.Document) results.getFirst().getAfter();
    }

    private static void assertNoChanges(Recipe recipe, List<SourceFile> files, InMemoryExecutionContext ctx) {
        assertTrue(recipe.run(new InMemoryLargeSourceSet(files), ctx).getChangeset().getAllResults().isEmpty());
    }

    private static Xml.Tag direct(Xml.Document document, String artifact) {
        var tags = directDependencies(document, artifact);
        assertEquals(1, tags.size());
        return tags.getFirst();
    }

    private static List<Xml.Tag> directDependencies(Xml.Document document, String artifact) {
        return document.getRoot().getChild("dependencies").orElseThrow().getChildren("dependency").stream()
                .filter(tag -> artifact.equals(tag.getChildValue("artifactId").orElse(null))).toList();
    }

    private static void assertResolvedAnnotations(Xml.Document document) {
        var model = document.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
        assertEquals(CORE_VERSION, model.findDependencies(SWAGGER, "swagger-annotations", Scope.Compile).getFirst().getVersion());
        assertTrue(model.findDependencies(SWAGGER, "swagger-annotations-jakarta", Scope.Compile).isEmpty());
    }
}
