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
import org.openrewrite.java.ChangePackage;
import org.openrewrite.java.JavaParser;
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
    private static final String LEGACY_VERSION = "2.2.52";
    private static final String JACKSON = "com.fasterxml.jackson.core";
    private static final String JACKSON_3 = "tools.jackson.core";
    private static final String VALIDATION = "jakarta.validation";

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
    void migratesAnnotationsInADtoModuleWithoutSwaggerCore() {
        var ctx = context();
        var recipe = new AlignSwaggerAnnotations();
        String app = managed(dependency(SWAGGER, "swagger-annotations", CORE_VERSION, ""))
                + dependencies(dependency(SWAGGER, "swagger-annotations-jakarta", LEGACY_VERSION, "<optional>true</optional>"));
        Xml.Document after = rewriteApp(recipe, parse(ctx, app), ctx);

        assertTrue(direct(after, "swagger-annotations").getChild("version").isEmpty());
        assertEquals("true", direct(after, "swagger-annotations").getChildValue("optional").orElseThrow());
        assertTrue(directDependencies(after, "swagger-annotations-jakarta").isEmpty());
        assertTrue(resolution(after).findDependencies(SWAGGER, "swagger-core", Scope.Compile).isEmpty());
        assertResolvedAnnotations(after);
        assertNoChanges(recipe, parseProject(ctx, Parser.Input.fromString(APP, after.printAll())), ctx);
    }

    @Test
    void reportsMissingOrUnavailableSwagger3VersionWithoutRemovingLegacyAnnotations() {
        String legacy = dependencies(dependency(SWAGGER, "swagger-annotations-jakarta", LEGACY_VERSION, ""));
        for (String management : List.of("", managed(dependency(SWAGGER, "swagger-annotations", "3.0.999", "")))) {
            var ctx = context();
            var run = new AlignSwaggerAnnotations().run(new InMemoryLargeSourceSet(parse(ctx, management + legacy)), ctx);
            assertTrue(run.getChangeset().getAllResults().isEmpty());
            List<UnresolvedApiDependencies.Row> rows = run.getDataTableRows(UnresolvedApiDependencies.class.getName());
            assertEquals(1, rows.size());
            assertEquals(SWAGGER + ":swagger-annotations", rows.getFirst().dependency());
        }
    }

    @Test
    void migratesTheActiveProfileAndKeepsTheInactiveProfileValid() {
        var ctx = context();
        String old = dependencies(dependency(SWAGGER, "swagger-annotations-jakarta", null, ""));
        String app = managed(dependency(SWAGGER, "swagger-annotations", CORE_VERSION, "")
                + dependency(SWAGGER, "swagger-annotations-jakarta", LEGACY_VERSION, "")) + """
                <profiles>
                    <profile>
                        <id>default</id>
                        <activation><activeByDefault>true</activeByDefault></activation>
                %s    </profile>
                    <profile><id>other</id>%s</profile>
                </profiles>
                """.formatted(old.indent(8), old);

        Xml.Document after = rewriteApp(new AlignSwaggerAnnotations(), parse(ctx, app), ctx);
        assertTrue(after.getRoot().getChild("dependencies").isEmpty());
        var profiles = after.getRoot().getChild("profiles").orElseThrow().getChildren("profile");
        assertEquals("swagger-annotations", profiles.getFirst().getChild("dependencies").orElseThrow()
                .getChildren("dependency").getFirst().getChildValue("artifactId").orElseThrow());
        assertEquals("swagger-annotations-jakarta", profiles.getLast().getChild("dependencies").orElseThrow()
                .getChildren("dependency").getFirst().getChildValue("artifactId").orElseThrow());
        assertResolvedAnnotations(after);
    }

    @Test
    void changesDirectCoreAndModelsCoordinatesWhenTheBomSuppliesSwagger3() throws IOException {
        publishLegacySwagger();
        var ctx = context();
        var recipe = new MigrateSwaggerDependencies();
        String app = managed(dependency(SWAGGER, "swagger-core", CORE_VERSION, "")
                + dependency(SWAGGER, "swagger-models", CORE_VERSION, ""))
                + dependencies(dependency(SWAGGER, "swagger-core-jakarta", LEGACY_VERSION, "<scope>test</scope>")
                + dependency(SWAGGER, "swagger-models-jakarta", LEGACY_VERSION, "<scope>test</scope>"));

        Xml.Document after = rewriteApp(recipe, parse(ctx, app), ctx);

        assertTrue(direct(after, "swagger-core").getChild("version").isEmpty());
        assertEquals("test", direct(after, "swagger-core").getChildValue("scope").orElseThrow());
        assertTrue(resolution(after).findDependencies(SWAGGER, "swagger-core", Scope.Compile).isEmpty());
        assertEquals(CORE_VERSION, resolution(after).findDependencies(SWAGGER, "swagger-models", Scope.Test).getFirst().getVersion());
        for (String artifact : List.of("swagger-core-jakarta", "swagger-models-jakarta", "swagger-annotations-jakarta")) {
            assertTrue(resolution(after).findDependencies(SWAGGER, artifact, null).isEmpty(), artifact);
        }
        assertNoChanges(recipe, parseProject(ctx, Parser.Input.fromString(APP, after.printAll())), ctx);
    }

    @Test
    void removesLegacySwaggerOnlyAfterSpringdocRestoresTheReplacements() throws IOException {
        publishLegacySwagger();
        String oldCore = dependency(SWAGGER, "swagger-core-jakarta", LEGACY_VERSION, "");
        publish("example", "first-legacy-swagger", "1", dependencies(oldCore));
        publish("example", "second-legacy-swagger", "1", dependencies(oldCore));
        var ctx = context();
        var recipe = new CompositeRecipe(List.of(new EnableSpringOpenApiJspecify(), new RestoreSpringdocForOpenApi(),
                new MigrateSwaggerDependencies()));
        var before = parse(ctx, openApiGenerator("<useSpringBoot4>true</useSpringBoot4>", "") + dependencies(oldCore
                + dependency(SWAGGER, "swagger-models-jakarta", LEGACY_VERSION, "")
                + dependency("example", "first-legacy-swagger", "1", "")
                + dependency("example", "second-legacy-swagger", "1", "")));

        Xml.Document after = rewriteApp(recipe, before, ctx);

        assertTrue(after.printAll().contains("<useJspecify>true</useJspecify>"));
        assertEquals("3.2.1", direct(after, SPRINGDOC_UI).getChildValue("version").orElseThrow());
        for (String artifact : List.of("swagger-core", "swagger-models", "swagger-annotations")) {
            assertEquals(CORE_VERSION, resolution(after).findDependencies(SWAGGER, artifact, Scope.Compile).getFirst().getVersion());
            assertTrue(resolution(after).findDependencies(SWAGGER, artifact + "-jakarta", null).isEmpty(), artifact);
        }
        assertTrue(directDependencies(after, "swagger-core").isEmpty());
        assertTrue(directDependencies(after, "swagger-models").isEmpty());
        for (String carrier : List.of("first-legacy-swagger", "second-legacy-swagger")) {
            var exclusions = direct(after, carrier).getChild("exclusions").orElseThrow();
            assertEquals("swagger-core-jakarta", exclusions.getChildren("exclusion").getFirst()
                    .getChildValue("artifactId").orElseThrow());
        }
        assertNoChanges(recipe, parseProject(ctx, Parser.Input.fromString(APP, after.printAll())), ctx);
    }

    @Test
    void enablesJspecifyWithoutMaskingInheritedSpringdocSettings() throws IOException {
        publish("example", "openapi-parent", "1", "<packaging>pom</packaging>\n" + openApiGenerator("", """
                <useSpringBoot4>true</useSpringBoot4>
                <useSwaggerUI>false</useSwaggerUI>
                """));
        var ctx = context();
        var recipe = new CompositeRecipe(List.of(new EnableSpringOpenApiJspecify(), new RestoreSpringdocForOpenApi()));
        var before = parse(ctx, """
                <parent>
                    <groupId>example</groupId><artifactId>openapi-parent</artifactId><version>1</version><relativePath/>
                </parent>
                """);

        var after = rewriteApp(recipe, before, ctx);

        assertTrue(after.printAll().contains("<useJspecify>true</useJspecify>"));
        assertEquals("3.2.1", direct(after, SPRINGDOC_API).getChildValue("version").orElseThrow());
        assertTrue(directDependencies(after, SPRINGDOC_UI).isEmpty());
        assertNoChanges(recipe, parseProject(ctx, Parser.Input.fromString(APP, after.printAll())), ctx);
    }

    @Test
    void declaresStarterApisAfterJacksonAndThePlatformBomAndBeforeFinalVersionManagement() throws IOException {
        String company = "ua.raiffeisen.myraif";
        String bom = "myraif-platform-dependencies";
        publish(company, bom, "3", "<packaging>pom</packaging>");
        publish(company, bom, "4.1.3-v.2", "<packaging>pom</packaging>" + managed(
                dependency(SWAGGER, "swagger-annotations", CORE_VERSION, "")
                        + dependency(VALIDATION, "jakarta.validation-api", "3.1.1", "")
                        + dependency(JACKSON_3, "jackson-databind", "3.1.8", "")));
        publish(JACKSON, "jackson-annotations", "2.21", "");
        publish(JACKSON_3, "jackson-databind", "3.1.8", "");
        publish(VALIDATION, "jakarta.validation-api", "3.1.1", "");
        publish("example", "shared-json", "1", dependencies(dependency(JACKSON, "jackson-annotations", "2.21", "")));

        var ctx = context();
        var files = new ArrayList<>(parseProject(ctx, Parser.Input.fromString(APP, pom("example", "myraif-http-clients-starter", "1",
                managed(dependency(company, bom, "3", "<type>pom</type><scope>import</scope>"))
                        + dependencies(dependency("example", "shared-json", "1", "")
                        + dependency(SWAGGER, "swagger-annotations-jakarta", LEGACY_VERSION, ""))))));
        var dto = JavaParser.fromJavaVersion().dependsOn(
                "package com.fasterxml.jackson.databind.annotation; public @interface JsonNaming {}",
                "package jakarta.validation; public @interface Valid {}").build().parse(ctx, """
                package example;
                import com.fasterxml.jackson.annotation.JsonProperty;
                import com.fasterxml.jackson.databind.annotation.JsonNaming;
                import io.swagger.v3.oas.annotations.media.Schema;
                @JsonNaming @Schema
                class Dto {
                    @jakarta.validation.Valid @JsonProperty String value;
                }
                """).findFirst().orElseThrow().withSourcePath(Path.of("app/src/main/java/example/Dto.java"));
        files.add(dto);
        var migration = new CompositeRecipe(List.of(
                new ChangePackage("com.fasterxml.jackson.databind", "tools.jackson.databind", true),
                new MigrateCompanyDependencies(), new MigrateSwaggerDependencies(),
                new DeclareHttpClientsApiDependencies(true), new ManageUnmanagedDependencies(true)));

        var run = migration.run(new InMemoryLargeSourceSet(files), ctx);
        var changed = run.getChangeset().getAllResults().stream().map(result -> result.getAfter()).toList();
        var after = (Xml.Document) changed.stream().filter(file -> file.getSourcePath().equals(APP)).findFirst().orElseThrow();
        var migratedDto = changed.stream().filter(file -> file.getSourcePath().equals(dto.getSourcePath())).findFirst().orElseThrow();
        assertTrue(migratedDto.printAll().contains("import tools.jackson.databind.annotation.JsonNaming;"));
        assertTrue(after.printAll().contains("<jackson-annotations.version>2.21</jackson-annotations.version>"));
        for (String artifact : List.of("swagger-annotations", "jackson-annotations", "jakarta.validation-api", "jackson-databind")) {
            assertTrue(direct(after, artifact).getChild("version").isEmpty(), artifact);
        }
        assertResolvedAnnotations(after);
        assertTrue(run.getDataTableRows(UnresolvedApiDependencies.class.getName()).isEmpty());
        var reparsed = new ArrayList<>(parseProject(ctx, Parser.Input.fromString(APP, after.printAll())));
        reparsed.add(migratedDto);
        assertNoChanges(migration, reparsed, ctx);
    }

    @Test
    void addsOnlyApiDependenciesUsedByTheStarterMainSources() throws IOException {
        publish(JACKSON, "jackson-annotations", "2.21", "");
        publish(JACKSON_3, "jackson-databind", "3.1.8", "");
        var ctx = context();
        var recipe = new DeclareHttpClientsApiDependencies();
        String management = managed(dependency(JACKSON, "jackson-annotations", "2.21", "")
                + dependency(JACKSON_3, "jackson-databind", "3.1.8", ""));
        var files = new ArrayList<>(parseProject(ctx,
                Parser.Input.fromString(APP, pom("example", "myraif-http-clients-starter", "1", management)),
                Parser.Input.fromString(Path.of("other/pom.xml"), pom("example", "unrelated", "1", management))));
        for (String source : List.of("app/src/main/java/example/Dto.java", "other/src/main/java/example/Dto.java")) {
            files.add(JavaParser.fromJavaVersion().build().parse(ctx, """
                    package example;
                    import com.fasterxml.jackson.annotation.JsonProperty;
                    class Dto { @JsonProperty String value; }
                    """).findFirst().orElseThrow().withSourcePath(Path.of(source)));
        }
        files.add(JavaParser.fromJavaVersion().build().parse(ctx, """
                package example;
                import tools.jackson.databind.ObjectMapper;
                class JsonTest { ObjectMapper mapper; }
                """).findFirst().orElseThrow().withSourcePath(Path.of("app/src/test/java/example/JsonTest.java")));

        Xml.Document after = rewriteApp(recipe, files, ctx);
        assertTrue(direct(after, "jackson-annotations").getChild("version").isEmpty());
        assertTrue(directDependencies(after, "jackson-databind").isEmpty());
    }

    @Test
    void excludesTransitiveLegacyAnnotationsInTheSameRunWhenTheStarterAddsSwagger3() {
        var ctx = context();
        var migration = new CompositeRecipe(List.of(new MigrateSwaggerDependencies(), new DeclareHttpClientsApiDependencies(true)));
        var before = new ArrayList<>(parseProject(ctx, Parser.Input.fromString(APP, pom("example", "myraif-http-clients-starter",
                "1", managed(dependency(SWAGGER, "swagger-annotations", CORE_VERSION, ""))
                        + dependencies(dependency("example", "http-clients-starter", "4.0.0", ""))))));
        var dto = JavaParser.fromJavaVersion().build().parse(ctx, """
                package example;
                import io.swagger.v3.oas.annotations.media.Schema;
                @Schema class Dto {}
                """).findFirst().orElseThrow().withSourcePath(Path.of("app/src/main/java/example/Dto.java"));
        before.add(dto);

        var results = migration.run(new InMemoryLargeSourceSet(before), ctx).getChangeset().getAllResults();
        assertEquals(1, results.size());
        var after = (Xml.Document) results.getFirst().getAfter();
        assertResolvedAnnotations(after);
        assertTrue(direct(after, "http-clients-starter").getChild("exclusions").isPresent());
        var reparsed = new ArrayList<>(parseProject(ctx, Parser.Input.fromString(APP, after.printAll())));
        reparsed.add(dto);
        assertNoChanges(migration, reparsed, ctx);
    }

    @Test
    void restoresSwaggerModelAndAnnotationJarsWhenTheNewBffStopsBringingSpringdoc() throws IOException {
        String oldCompany = "ua.aval.myraif";
        String company = "ua.raiffeisen.myraif";
        String bff = "myraif-bff-error-handling-lib";
        String bom = "myraif-platform-dependencies";
        publish(oldCompany, bff, "3", dependencies(springdoc("2.8.0")));
        publish(company, bff, "4", "");
        publish(company, bom, "4.1.3-v.2", "<packaging>pom</packaging><dependencyManagement>"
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
        String boot4Integration = "resilience4j-spring-boot4";
        publish("org.apache.avro", "avro", "1.12.1", "");
        publish("org.apache.avro", "avro", "1.12.2", "");
        publish(resilience, boot3Integration, "1", "");
        publish(resilience, boot4Integration, "2.4.0", "");
        publish(oldCompany, bff, "3", dependencies(dependency("org.apache.avro", "avro", "1.12.1", "")));
        publish(company, bff, "4", dependencies(dependency("org.apache.avro", "avro", "1.12.2", "")
                + dependency(SWAGGER, "swagger-core", CORE_VERSION, "")
                + dependency(SWAGGER, "swagger-annotations-jakarta", "2.2.52", "")
                + dependency(resilience, boot3Integration, "1", "")));
        publish(company, "extra", "7", "");
        publish(company, "legacy-only", "6", "");
        publish(company, bom, "3", "<packaging>pom</packaging>" + "<dependencyManagement>"
                + dependencies(dependency(company, "legacy-only", "6", "")) + "</dependencyManagement>");
        publish(company, bom, "4.1.3-v.2", "<packaging>pom</packaging>"
                + "<dependencyManagement>" + dependencies(dependency(company, bff, "4", "")) + "</dependencyManagement>");

        var ctx = context();
        String management = "<dependencyManagement>" + dependencies(dependency(company, bom, "3", "<type>pom</type><scope>import</scope>"))
                + "</dependencyManagement>";
        var files = new ArrayList<>(parse(ctx, management + dependencies(dependency(oldCompany, bff, "3", "")
                + dependency(company, "extra", "7", "") + dependency(company, "legacy-only", null, "")
                + dependency(resilience, boot3Integration, "1", ""))));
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
                new MigrateResilience4jSpringBoot4(),
                new ConfigureAvroTrust(null, List.of("example.events"), true)));

        var results = migration.run(new InMemoryLargeSourceSet(files), ctx).getChangeset().getAllResults();
        var after = results.stream().map(result -> result.getAfter()).filter(file -> APP.equals(file.getSourcePath()))
                .map(Xml.Document.class::cast).findFirst().orElseThrow();
        assertEquals(company, direct(after, bff).getChildValue("groupId").orElseThrow());
        assertTrue(direct(after, bff).getChild("version").isEmpty());
        assertEquals("7", direct(after, "extra").getChildValue("version").orElseThrow());
        assertEquals("6", direct(after, "legacy-only").getChildValue("version").orElseThrow());
        assertEquals("2.4.0", direct(after, boot4Integration).getChildValue("version").orElseThrow());
        assertTrue(direct(after, bff).getChild("exclusions").orElseThrow().getChildren("exclusion").stream()
                .anyMatch(exclusion -> exclusion.getChildValue("artifactId").orElseThrow().equals(boot3Integration)));
        assertResolvedAnnotations(after);
        var model = after.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
        assertTrue(model.findDependencies(resilience, boot3Integration, null).isEmpty());
        assertTrue(results.stream().anyMatch(result -> result.getBefore() == null && result.getAfter().getSourcePath()
                .endsWith("example/config/AvroTrustInitializer.java")));
        assertTrue(results.stream().anyMatch(result -> result.getBefore() == null && result.getAfter().getSourcePath()
                .endsWith("META-INF/spring.factories")));
    }

    @Test
    void replacesTransitiveResilience4jAndKeepsItsRuntimeScope() throws IOException {
        String resilience = "io.github.resilience4j";
        String boot3Integration = "resilience4j-spring-boot3";
        String boot4Integration = "resilience4j-spring-boot4";
        String starter = "spring-cloud-starter-circuitbreaker-resilience4j";
        publish(resilience, boot3Integration, "2.4.0", "");
        publish(resilience, boot4Integration, "2.4.0", "");
        publish("org.springframework.cloud", starter, "5.0.3", dependencies(dependency(resilience, boot3Integration, "2.4.0", "")));

        var ctx = context();
        var recipe = new MigrateResilience4jSpringBoot4();
        var app = dependencies(dependency("org.springframework.cloud", starter, "5.0.3", "<scope>runtime</scope>"));
        var after = rewriteApp(recipe, parse(ctx, app), ctx);

        assertEquals("runtime", direct(after, boot4Integration).getChildValue("scope").orElseThrow());
        assertEquals(boot3Integration, direct(after, starter).getChild("exclusions").orElseThrow()
                .getChild("exclusion").orElseThrow().getChildValue("artifactId").orElseThrow());
        var model = after.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
        assertTrue(model.findDependencies(resilience, boot3Integration, null).isEmpty());
        assertTrue(model.findDependencies(resilience, boot4Integration, Scope.Compile).isEmpty());
        assertNoChanges(recipe, parseProject(ctx, Parser.Input.fromString(APP, after.printAll())), ctx);
    }

    @Test
    void reusesAnExistingBoot4IntegrationWhenBoot3StillAppearsInTheGraph() throws IOException {
        String resilience = "io.github.resilience4j";
        String boot3Integration = "resilience4j-spring-boot3";
        String boot4Integration = "resilience4j-spring-boot4";
        publish(resilience, boot3Integration, "2.4.0", "");
        publish(resilience, boot4Integration, "2.4.0", "");

        var ctx = context();
        var recipe = new MigrateResilience4jSpringBoot4();
        var app = dependencies(dependency(resilience, boot3Integration, "2.4.0", "")
                + dependency(resilience, boot4Integration, "2.4.0", "<scope>test</scope>"));
        var after = rewriteApp(recipe, parse(ctx, app), ctx);

        assertEquals(1, after.getRoot().getChild("dependencies").orElseThrow().getChildren("dependency").size());
        var model = after.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
        assertTrue(model.findDependencies(resilience, boot3Integration, null).isEmpty());
        assertEquals(1, model.findDependencies(resilience, boot4Integration, Scope.Compile).size());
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

    private static List<SourceFile> parseProject(InMemoryExecutionContext ctx, Parser.Input... poms) {
        return MavenParser.builder().build().parseInputs(List.of(poms), null, ctx).toList();
    }

    private void publishLegacySwagger() throws IOException {
        publish(SWAGGER, "swagger-models-jakarta", LEGACY_VERSION, "");
        publish(SWAGGER, "swagger-core-jakarta", LEGACY_VERSION,
                dependencies(dependency(SWAGGER, "swagger-models-jakarta", LEGACY_VERSION, "")
                        + dependency(SWAGGER, "swagger-annotations-jakarta", LEGACY_VERSION, "")));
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

    private static String managed(String entries) {
        return "<dependencyManagement>" + dependencies(entries) + "</dependencyManagement>";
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
        var model = resolution(document);
        assertEquals(CORE_VERSION, model.findDependencies(SWAGGER, "swagger-annotations", Scope.Compile).getFirst().getVersion());
        assertTrue(model.findDependencies(SWAGGER, "swagger-annotations-jakarta", Scope.Compile).isEmpty());
    }

    private static MavenResolutionResult resolution(Xml.Document document) {
        return document.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
    }
}
