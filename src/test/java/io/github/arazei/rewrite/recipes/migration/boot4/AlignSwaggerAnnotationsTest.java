package io.github.arazei.rewrite.recipes.migration.boot4;

import io.github.arazei.rewrite.recipes.ConfigureAvroTrust;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.Recipe;
import org.openrewrite.SourceFile;
import org.openrewrite.config.CompositeRecipe;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.java.JavaParser;
import org.openrewrite.maven.ChangePropertyValue;
import org.openrewrite.maven.ExcludeDependency;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenParser;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Scope;
import org.openrewrite.xml.tree.Xml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AlignSwaggerAnnotationsTest {
    private static final Path APP = Path.of("app/pom.xml");
    private static final String SPRINGDOC = "org.springdoc";
    private static final String SPRINGDOC_UI = "springdoc-openapi-starter-webmvc-ui";
    private static final String SPRINGDOC_API = "springdoc-openapi-starter-webmvc-api";
    private static final String SWAGGER = "io.swagger.core.v3";
    private static final String CORE_VERSION = "3.0.2";

    @TempDir
    Path repository;

    @BeforeEach
    void publishFixtures() throws IOException {
        publish(SPRINGDOC, SPRINGDOC_UI, "2.8.0", dependencies(
                dependency(SWAGGER, "swagger-core", "2.2.52", "")));
        publish(SPRINGDOC, SPRINGDOC_UI, "3.2.1", dependencies(dependency(SPRINGDOC, SPRINGDOC_API, "3.2.1", "")));
        publish(SPRINGDOC, SPRINGDOC_API, "3.2.1", dependencies(
                dependency(SPRINGDOC, "springdoc-openapi-starter-common", "3.2.1", "")));
        publish(SPRINGDOC, "springdoc-openapi-starter-common", "3.2.1", dependencies(
                dependency(SWAGGER, "swagger-core", CORE_VERSION, "")));
        publish(SWAGGER, "swagger-core", CORE_VERSION, dependencies(dependency(SWAGGER, "swagger-annotations", CORE_VERSION, "")
                + dependency(SWAGGER, "swagger-models", CORE_VERSION, "")));
        publish(SWAGGER, "swagger-core", "2.2.52", dependencies(dependency(SWAGGER, "swagger-annotations-jakarta", "2.2.52", "")));
        publish(SWAGGER, "swagger-annotations", CORE_VERSION, "");
        publish(SWAGGER, "swagger-annotations", "2.1.10", "");
        publish(SWAGGER, "swagger-annotations-jakarta", "2.2.52", "");
        publish(SWAGGER, "swagger-models", CORE_VERSION, "");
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

    @Test
    void restoresSwaggerModelAndAnnotationJarsWhenTheNewBffStopsBringingSpringdoc() throws IOException {
        String oldCompany = "ua.aval.myraif";
        String company = "ua.raiffeisen.myraif";
        String bff = "myraif-bff-error-handling-lib";
        String bom = "myraif-platform-dependencies";
        publish(oldCompany, bff, "3", dependencies(springdoc("2.8.0")));
        publish(company, bff, "4", "");
        publish(company, bom, "4.1.3-v.1", "<packaging>pom</packaging><dependencyManagement>"
                + dependencies(dependency(company, bff, "4", "")) + "</dependencyManagement>");

        var ctx = context();
        var files = parse(ctx, openApiGenerator("<useSpringBoot4>true</useSpringBoot4>", "")
                + dependencies(dependency(oldCompany, bff, "3", "")));
        var migration = new CompositeRecipe(List.of(new MigrateCompanyDependencies(),
                new RestoreSpringdocForOpenApi(), new AlignSwaggerAnnotations()));

        Xml.Document after = rewriteApp(migration, files, ctx);
        assertEquals(company, direct(after, bff).getChildValue("groupId").orElseThrow());
        assertTrue(direct(after, bff).getChild("version").isEmpty());
        assertEquals("3.2.1", direct(after, SPRINGDOC_UI).getChildValue("version").orElseThrow());
        assertResolvedAnnotations(after);
        var model = after.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
        assertEquals(CORE_VERSION, model.findDependencies(SWAGGER, "swagger-models", Scope.Compile).getFirst().getVersion());
        assertNoChanges(migration, parseProject(ctx, Parser.Input.fromString(APP, after.printAll())), ctx);
    }

    @Test
    void reusesManagedSpringdocAndPromotesAnExistingTestDependency() {
        var ctx = context();
        String app = openApiGenerator("<useSpringBoot4>true</useSpringBoot4>", "")
                + "<dependencyManagement>" + dependencies(springdoc("3.2.1")) + "</dependencyManagement>"
                + dependencies(dependency(SPRINGDOC, SPRINGDOC_UI, "2.8.0", "<scope>test</scope><optional>true</optional>"));
        var recipe = new RestoreSpringdocForOpenApi();

        Xml.Document after = rewriteApp(recipe, parse(ctx, app), ctx);
        var starter = direct(after, SPRINGDOC_UI);
        assertTrue(starter.getChild("version").isEmpty());
        assertEquals("compile", starter.getChildValue("scope").orElseThrow());
        assertEquals("true", starter.getChildValue("optional").orElseThrow());
        assertResolvedAnnotations(after);
        assertNoChanges(recipe, parseProject(ctx, Parser.Input.fromString(APP, after.printAll())), ctx);
    }

    @Test
    void usesExecutionOptionsForApiOnlyAndSkipsOtherGeneratorConfigurations() {
        var ctx = context();
        var recipe = new RestoreSpringdocForOpenApi();
        String boot4 = "<useSpringBoot4>true</useSpringBoot4>";
        Xml.Document after = rewriteApp(recipe, parse(ctx, openApiGenerator("", boot4 + "<useSwaggerUI>false</useSwaggerUI>")), ctx);
        assertEquals("3.2.1", direct(after, SPRINGDOC_API).getChildValue("version").orElseThrow());
        assertTrue(directDependencies(after, SPRINGDOC_UI).isEmpty());
        assertResolvedAnnotations(after);

        for (String options : List.of("<documentationProvider>none</documentationProvider>", "<reactive>true</reactive>",
                "<library>spring-cloud</library>", "<useSpringBoot4>false</useSpringBoot4>")) {
            assertNoChanges(recipe, parse(ctx, openApiGenerator(boot4, options)), ctx);
        }
        assertNoChanges(recipe, parse(ctx, openApiGenerator(boot4, "") + dependencies(springdoc("3.2.1"))), ctx);
    }

    @Test
    void reloadsTheCompanyBomForSwaggerResilienceAndAvroInOneRun() throws IOException {
        String oldCompany = "ua.aval.myraif";
        String company = "ua.raiffeisen.myraif";
        String bff = "myraif-bff-error-handling-lib";
        String bom = "myraif-platform-dependencies";
        String resilience = "io.github.resilience4j";
        String boot3Integration = "resilience4j-spring-boot3";
        publish("org.apache.avro", "avro", "1.12.1", "");
        publish("org.apache.avro", "avro", "1.12.2", "");
        publish(resilience, boot3Integration, "1", "");
        publish(oldCompany, bff, "3", dependencies(dependency("org.apache.avro", "avro", "1.12.1", "")));
        publish(company, bff, "4", dependencies(dependency("org.apache.avro", "avro", "1.12.2", "")
                + dependency(SWAGGER, "swagger-core", CORE_VERSION, "")
                + dependency(SWAGGER, "swagger-annotations-jakarta", "2.2.52", "")
                + dependency(resilience, boot3Integration, "1", "")));
        publish(company, "extra", "7", "");
        publish(company, "legacy-only", "6", "");
        publish(company, bom, "3", "<packaging>pom</packaging>" + "<dependencyManagement>"
                + dependencies(dependency(company, "legacy-only", "6", "")) + "</dependencyManagement>");
        publish(company, bom, "4.1.3-v.1", "<packaging>pom</packaging>"
                + "<dependencyManagement>" + dependencies(dependency(company, bff, "4", "")) + "</dependencyManagement>");

        var ctx = context();
        String management = "<dependencyManagement>" + dependencies(dependency(company, bom, "3", "<type>pom</type><scope>import</scope>"))
                + "</dependencyManagement>";
        var files = new ArrayList<>(parse(ctx, management + dependencies(dependency(oldCompany, bff, "3", "")
                + dependency(company, "extra", "7", "") + dependency(company, "legacy-only", null, ""))));
        var app = JavaParser.fromJavaVersion().dependsOn("""
                package org.springframework.boot.autoconfigure;
                public @interface SpringBootApplication {}
                """).build().parse(ctx, """
                package example;
                import org.springframework.boot.autoconfigure.SpringBootApplication;
                @SpringBootApplication
                class App {}
                """).findFirst().orElseThrow();
        files.add(app.withSourcePath(Path.of("app/src/main/java/example/App.java")));
        var migration = new CompositeRecipe(List.of(new MigrateCompanyDependencies(), new AlignSwaggerAnnotations(),
                new ExcludeDependency(resilience, boot3Integration, null),
                new ConfigureAvroTrust(null, List.of("example.events"), true)));

        var results = migration.run(new InMemoryLargeSourceSet(files), ctx).getChangeset().getAllResults();
        var after = results.stream().map(result -> result.getAfter()).filter(file -> APP.equals(file.getSourcePath()))
                .map(Xml.Document.class::cast).findFirst().orElseThrow();
        assertEquals(company, direct(after, bff).getChildValue("groupId").orElseThrow());
        assertTrue(direct(after, bff).getChild("version").isEmpty());
        assertEquals("7", direct(after, "extra").getChildValue("version").orElseThrow());
        assertEquals("6", direct(after, "legacy-only").getChildValue("version").orElseThrow());
        assertResolvedAnnotations(after);
        var model = after.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
        assertTrue(model.findDependencies(resilience, boot3Integration, Scope.Compile).isEmpty());
        assertTrue(results.stream().anyMatch(result -> result.getBefore() == null && result.getAfter().getSourcePath()
                .endsWith("example/config/AvroTrustInitializer.java")));
        assertTrue(results.stream().anyMatch(result -> result.getBefore() == null && result.getAfter().getSourcePath()
                .endsWith("META-INF/spring.factories")));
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
        return dependency(SPRINGDOC, SPRINGDOC_UI, version, "");
    }

    private static String openApiGenerator(String pluginOptions, String executionOptions) {
        return """
                <build>
                    <plugins>
                        <plugin>
                            <groupId>org.openapitools</groupId>
                            <artifactId>openapi-generator-maven-plugin</artifactId>
                            <version>7.28.0</version>
                            <configuration>
                                <generatorName>spring</generatorName>
                                <configOptions>%s</configOptions>
                            </configuration>
                            <executions>
                                <execution>
                                    <id>generate</id>
                                    <goals><goal>generate</goal></goals>
                                    <configuration><configOptions>%s</configOptions></configuration>
                                </execution>
                            </executions>
                        </plugin>
                    </plugins>
                </build>
                """.formatted(pluginOptions, executionOptions);
    }

    private static String dependency(String group, String artifact, String version, String extra) {
        String versionTag = version == null ? "" : "<version>" + version + "</version>";
        return "<dependency><groupId>" + group + "</groupId><artifactId>" + artifact + "</artifactId>"
                + versionTag + extra + "</dependency>\n";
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
