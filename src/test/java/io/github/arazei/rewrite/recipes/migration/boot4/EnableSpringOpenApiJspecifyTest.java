package io.github.arazei.rewrite.recipes.migration.boot4;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.Recipe;
import org.openrewrite.SourceFile;
import org.openrewrite.config.CompositeRecipe;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenParser;
import org.openrewrite.maven.UpgradePluginVersion;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.xml.tree.Xml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class EnableSpringOpenApiJspecifyTest {
    private static final String GROUP = "org.openapitools";
    private static final String ARTIFACT = "openapi-generator-maven-plugin";
    private static final Recipe ENABLE = new EnableSpringOpenApiJspecify();
    private static final Path APP = Path.of("app/pom.xml");

    @Test
    void enablesThePluginConfigurationAndRefreshesTheMavenModel() {
        var ctx = context();
        var app = pom("app", """
                <properties><generator.version>7.28.0</generator.version></properties>
                """ + build("""
                <plugin><artifactId>maven-compiler-plugin</artifactId></plugin>
                """ + plugin("<version>${generator.version}</version>", """
                <configuration>
                    <generatorName>spring</generatorName>
                    <configOptions>
                        <useSpringBoot4>true</useSpringBoot4>
                        <useJackson3>true</useJackson3>
                        <openApiNullable>false</openApiNullable>
                    </configOptions>
                </configuration>
                """)));

        var after = rewrite(ENABLE, ctx, input(APP, app));

        assertEquals("maven-compiler-plugin", after.getRoot().getChild("build").orElseThrow().getChild("plugins")
                .orElseThrow().getChildren("plugin").getFirst().getChildValue("artifactId").orElseThrow());
        var options = options(generator(after));
        assertEquals("true", options.getChildValue("useSpringBoot4").orElseThrow());
        assertEquals("true", options.getChildValue("useJackson3").orElseThrow());
        assertEquals("false", options.getChildValue("openApiNullable").orElseThrow());
        assertEquals("true", options.getChildValue("useJspecify").orElseThrow());
        var model = after.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
        var resolvedPlugin = model.getPom().getPlugins().stream().filter(plugin -> ARTIFACT.equals(plugin.getArtifactId()))
                .findFirst().orElseThrow();
        assertEquals("true", resolvedPlugin.getConfigurationStringValue("configOptions.useJspecify"));
        assertNoChanges(ctx, input(APP, after.printAll()));
    }

    @Test
    void scopesTheFlagToSpringGenerationExecutionsAndPreservesMavenProperties() {
        var ctx = context();
        var app = pom("app", """
                <properties><generator.name>spring</generator.name><jspecify.enabled>false</jspecify.enabled></properties>
                """ + build(plugin("<version>7.29.0</version>", """
                <configuration><generatorName>${generator.name}</generatorName></configuration>
                <executions>
                    <execution><id>spring-first</id><goals><goal>generate</goal></goals></execution>
                    <execution><id>java-client</id><goals><goal>generate</goal></goals>
                        <configuration><generatorName>java</generatorName></configuration>
                    </execution>
                    <execution><id>spring-second</id><goals><goal>generate</goal></goals>
                        <configuration><configOptions><reactive>true</reactive></configOptions></configuration>
                    </execution>
                    <execution><id>override</id><goals><goal>generate</goal></goals>
                        <configuration><configOptions><useJspecify>${jspecify.enabled}</useJspecify></configOptions></configuration>
                    </execution>
                    <execution><id>validate</id><goals><goal>validate</goal></goals></execution>
                    <execution><id>disabled</id><phase>none</phase><goals><goal>generate</goal></goals></execution>
                </executions>
                """)));

        var after = rewrite(ENABLE, ctx, input(APP, app));
        var generator = generator(after);

        assertTrue(generator.getChild("configuration").orElseThrow().getChild("configOptions").isEmpty());
        assertEquals("true", options(execution(generator, "spring-first")).getChildValue("useJspecify").orElseThrow());
        assertEquals("true", options(execution(generator, "spring-second")).getChildValue("useJspecify").orElseThrow());
        assertEquals("true", options(execution(generator, "spring-second")).getChildValue("reactive").orElseThrow());
        assertEquals("${jspecify.enabled}", options(execution(generator, "override")).getChildValue("useJspecify").orElseThrow());
        assertTrue(execution(generator, "java-client").getChild("configuration").orElseThrow().getChild("configOptions").isEmpty());
        assertTrue(execution(generator, "validate").getChild("configuration").isEmpty());
        assertTrue(execution(generator, "disabled").getChild("configuration").isEmpty());
        assertNoChanges(ctx, input(APP, after.printAll()));
    }

    @Test
    void preservesAnExplicitFlagEvenWhenAChildAddsOtherConfigOptions() {
        var ctx = context();
        for (String value : List.of("true", "false", "${jspecify.enabled}")) {
            var parent = parent(plugin("<version>${generator.version}</version>", """
                    <configuration><generatorName>spring</generatorName>
                        <configOptions><useJspecify>%s</useJspecify></configOptions>
                    </configuration>
                    """.formatted(value)));
            var app = child(plugin("", """
                    <configuration><configOptions><reactive>true</reactive></configOptions></configuration>
                    """));

            assertNoChanges(ctx, input(Path.of("pom.xml"), parent), input(APP, app));
        }
    }

    @Test
    void addsAConfigurationOverrideForAnExecutionManagedByTheParent() {
        var ctx = context();
        var parent = parent(plugin("<version>${generator.version}</version>", """
                <configuration><generatorName>spring</generatorName></configuration>
                <executions><execution><id>generate-api</id><goals><goal>generate</goal></goals></execution></executions>
                """));
        var app = child(plugin("", ""));

        var after = rewrite(ENABLE, ctx, input(Path.of("pom.xml"), parent), input(APP, app));
        var override = execution(generator(after), "generate-api");

        assertEquals("true", options(override).getChildValue("useJspecify").orElseThrow());
        assertTrue(override.getChild("goals").isEmpty());
        assertTrue(generator(after).getChild("version").isEmpty());
        assertNoChanges(ctx, input(Path.of("pom.xml"), parent), input(APP, after.printAll()));
    }

    @Test
    void keepsAnInheritedExecutionSpecificToSupportedSpringModules() {
        var ctx = context();
        var parent = pom("parent", """
                <packaging>pom</packaging><modules><module>app</module><module>client</module><module>legacy</module></modules>
                """
                + build(plugin("<version>7.28.0</version>", """
                <executions><execution><id>codegen</id><goals><goal>generate</goal></goals>
                    <configuration><generatorName>spring</generatorName></configuration>
                </execution></executions>
                """)));
        String parentReference = "<parent><groupId>example</groupId><artifactId>parent</artifactId><version>1</version></parent>";
        var app = pom("app", parentReference);
        var client = pom("client", parentReference + build(plugin("", """
                <executions><execution><id>codegen</id>
                    <configuration><generatorName>java</generatorName></configuration>
                </execution></executions>
                """)));
        var parentInput = input(Path.of("pom.xml"), parent);
        var clientInput = input(Path.of("client/pom.xml"), client);
        var legacy = input(Path.of("legacy/pom.xml"), pom("legacy", parentReference + build(plugin("<version>7.27.0</version>", ""))));

        var after = rewrite(ENABLE, ctx, parentInput, input(APP, app), clientInput, legacy);

        assertEquals("true", options(execution(generator(after), "codegen")).getChildValue("useJspecify").orElseThrow());
        assertNoChanges(ctx, parentInput, input(APP, after.printAll()), clientInput, legacy);
    }

    @Test
    void checksTheVersionAfterAnEarlierRecipeUpdatesItInTheSameCycle(@TempDir Path repository) throws IOException {
        var directory = repository.resolve("org/openapitools/openapi-generator-maven-plugin");
        Files.createDirectories(directory);
        Files.writeString(directory.resolve("maven-metadata-local.xml"), """
                <metadata><versioning><versions><version>7.28.0</version></versions></versioning></metadata>
                """);
        var app = pom("app", """
                <pluginRepositories><pluginRepository>
                    <id>fixture</id><url>%s</url>
                </pluginRepository></pluginRepositories>
                """.formatted(repository.toUri()) + build(plugin("<version>7.22.0</version>", """
                <configuration><generatorName>spring</generatorName></configuration>
                """)));
        var upgrade = new UpgradePluginVersion(GROUP, ARTIFACT, "7.28.0", null, null, null);
        var after = rewrite(new CompositeRecipe(List.of(upgrade, ENABLE)), context(), input(APP, app));

        assertEquals("7.28.0", generator(after).getChildValue("version").orElseThrow());
        assertEquals("true", options(generator(after)).getChildValue("useJspecify").orElseThrow());
    }

    @Test
    void skipsUnsupportedOrUnknownVersionsAndOtherGenerators() {
        var ctx = context();
        var spring = "<configuration><generatorName>spring</generatorName></configuration>";
        for (String version : List.of("", "<version>7.27.0</version>", "<version>${undefined}</version>")) {
            assertNoChanges(ctx, input(APP, pom("app", build(plugin(version, spring)))));
        }
        assertNoChanges(ctx, input(APP, pom("app", build(plugin("<version>7.28.0</version>",
                "<configuration><generatorName>java</generatorName></configuration>")))));
    }

    private static Xml.Document rewrite(Recipe recipe, InMemoryExecutionContext ctx, Parser.Input... poms) {
        var changes = recipe.run(new InMemoryLargeSourceSet(parse(ctx, poms)), ctx, 1).getChangeset().getAllResults();
        assertEquals(1, changes.size());
        var after = changes.getFirst().getAfter();
        assertEquals(APP, after.getSourcePath());
        return (Xml.Document) after;
    }

    private static void assertNoChanges(InMemoryExecutionContext ctx, Parser.Input... poms) {
        assertTrue(ENABLE.run(new InMemoryLargeSourceSet(parse(ctx, poms)), ctx, 2).getChangeset().getAllResults().isEmpty());
    }

    private static List<SourceFile> parse(InMemoryExecutionContext ctx, Parser.Input... poms) {
        return MavenParser.builder().build().parseInputs(List.of(poms), null, ctx).toList();
    }

    private static Parser.Input input(Path path, String pom) {
        return Parser.Input.fromString(path, pom);
    }

    private static InMemoryExecutionContext context() {
        var ctx = new InMemoryExecutionContext(error -> { throw new AssertionError(error); });
        MavenExecutionContextView.view(ctx).setAddCentralRepository(false).setAddLocalRepository(false);
        return ctx;
    }

    private static Xml.Tag generator(Xml.Document pom) {
        return pom.getRoot().getChild("build").orElseThrow().getChild("plugins").orElseThrow().getChildren("plugin").stream()
                .filter(plugin -> ARTIFACT.equals(plugin.getChildValue("artifactId").orElse(null))).findFirst().orElseThrow();
    }

    private static Xml.Tag execution(Xml.Tag plugin, String id) {
        return plugin.getChild("executions").orElseThrow().getChildren("execution").stream()
                .filter(execution -> id.equals(execution.getChildValue("id").orElse(null))).findFirst().orElseThrow();
    }

    private static Xml.Tag options(Xml.Tag scope) {
        return scope.getChild("configuration").orElseThrow().getChild("configOptions").orElseThrow();
    }

    private static String pom(String artifact, String body) {
        return """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>example</groupId><artifactId>%s</artifactId><version>1</version>
                %s</project>
                """.formatted(artifact, body.indent(4));
    }

    private static String build(String plugins) {
        return "<build><plugins>\n" + plugins.indent(4) + "</plugins></build>\n";
    }

    private static String plugin(String version, String configuration) {
        return """
                <plugin>
                    <groupId>org.openapitools</groupId>
                    <artifactId>openapi-generator-maven-plugin</artifactId>
                %s%s</plugin>
                """.formatted(version.isEmpty() ? "" : version.indent(4), configuration.isEmpty() ? "" : configuration.indent(4));
    }

    private static String parent(String managedPlugin) {
        return pom("parent", """
                <packaging>pom</packaging><modules><module>app</module></modules>
                <properties><generator.version>7.28.0</generator.version><jspecify.enabled>false</jspecify.enabled></properties>
                <build><pluginManagement><plugins>
                """ + managedPlugin + "</plugins></pluginManagement></build>\n");
    }

    private static String child(String plugin) {
        return pom("app", """
                <parent><groupId>example</groupId><artifactId>parent</artifactId><version>1</version></parent>
                """ + build(plugin));
    }
}
