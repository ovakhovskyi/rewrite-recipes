package io.github.arazei.rewrite.recipes.migration.boot4;

import org.junit.jupiter.api.Test;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.Recipe;
import org.openrewrite.SourceFile;
import org.openrewrite.TreeVisitor;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenParser;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Scope;
import org.openrewrite.xml.XmlIsoVisitor;
import org.openrewrite.xml.tree.Xml;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManageUnmanagedDependenciesTest {
    private static final Path APP = Path.of("app/pom.xml");
    private static final Path PARENT = Path.of("parent/pom.xml");

    @Test
    void movesTheVersionAndPreservesDirectDependencyMetadata() {
        var ctx = context();
        var app = pom(APP, "example", "app", "1", dependencies("""
                <!-- Test fixture -->
                <dependency>
                    <groupId>example</groupId>
                    <artifactId>fixture</artifactId>
                    <version>2.7</version>
                    <scope>test</scope>
                    <optional>true</optional>
                    <exclusions>
                        <exclusion>
                            <groupId>example</groupId>
                            <artifactId>excluded</artifactId>
                        </exclusion>
                    </exclusions>
                </dependency>
                """));
        var fixture = pom(Path.of("fixture/pom.xml"), "example", "fixture", "2.7", "");
        var recipe = new ManageUnmanagedDependencies();
        Xml.Document after = rewriteApp(recipe, parse(ctx, false, app, fixture), ctx);
        Xml.Tag direct = entry(child(after.getRoot(), "dependencies"), "fixture");
        assertTrue(direct.getChild("version").isEmpty());
        assertEquals("test", value(direct, "scope"));
        assertEquals("true", value(direct, "optional"));
        assertTrue(direct.getChild("exclusions").isPresent());
        assertTrue(after.printAll().contains("        <!-- Test fixture -->\n        <dependency>"));

        Xml.Tag managed = entry(managed(after), "fixture");
        assertEquals("${fixture.version}", value(managed, "version"));
        assertEquals(List.of("groupId", "artifactId", "version"), managed.getChildren().stream().map(Xml.Tag::getName).toList());
        assertTrue(after.printAll().contains("    <properties>\n        <fixture.version>2.7</fixture.version>\n    </properties>"));
        var model = after.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
        assertEquals("2.7", model.findDependencies("example", "fixture", Scope.Test).getFirst().getVersion());
        var reparsed = parse(ctx, false, Parser.Input.fromString(APP, after.printAll()), fixture);
        assertTrue(recipe.run(new InMemoryLargeSourceSet(reparsed), ctx).getChangeset().getAllResults().isEmpty());
    }

    @Test
    void protectsVersionsCoveredByImportsAndInheritedManagement() {
        var ctx = context();
        var sources = parse(ctx, true,
                pom(APP, "example", "app", "1", parent()
                        + "<properties><dep.group>example</dep.group></properties>\n"
                        + management(bom("example", "local-bom", "1") + dependency("example", "local-managed", "1", ""))
                        + dependencies(dependency("${dep.group}", "local-covered", "2", "")
                        + dependency("example", "inherited-import", "2", "")
                        + dependency("example", "parent-managed", "2", "")
                        + dependency("example", "local-managed", "2", "")
                        + dependency("example", "unmanaged", "2", ""))),
                pom(PARENT, "example", "parent", "1", "<packaging>pom</packaging>\n"
                        + management(bom("example", "parent-bom", "1") + dependency("example", "parent-managed", "1", ""))),
                pom(Path.of("local-bom/pom.xml"), "example", "local-bom", "1", "<packaging>pom</packaging>\n"
                        + management(bom("example", "nested-bom", "1"))),
                pom(Path.of("nested-bom/pom.xml"), "example", "nested-bom", "1", "<packaging>pom</packaging>\n"
                        + management(dependency("example", "local-covered", "1", ""))),
                pom(Path.of("parent-bom/pom.xml"), "example", "parent-bom", "1", "<packaging>pom</packaging>\n"
                        + management(dependency("example", "inherited-import", "1", ""))));

        Xml.Document after = rewriteApp(new ManageUnmanagedDependencies(), sources, ctx);
        Xml.Tag direct = child(after.getRoot(), "dependencies");
        for (String artifact : List.of("local-covered", "inherited-import", "parent-managed", "local-managed")) {
            assertEquals("2", value(entry(direct, artifact), "version"));
        }
        assertTrue(entry(direct, "unmanaged").getChild("version").isEmpty());
        assertEquals("${unmanaged.version}", value(entry(managed(after), "unmanaged"), "version"));
        assertEquals(List.of("local-bom", "local-managed", "unmanaged"),
                managed(after).getChildren("dependency").stream().map(tag -> value(tag, "artifactId")).toList());
    }

    @Test
    void keepsExistingPropertiesAndMatchesManagementByTypeAndClassifier() {
        var ctx = context();
        String testJar = "<type>test-jar</type><classifier>tests</classifier><scope>test</scope>";
        var sources = parse(ctx, true, pom(APP, "example", "app", "1", """
                <properties>
                    <shared.version>existing</shared.version>
                    <example.shared.version>also-existing</example.shared.version>
                    <pinned.version>7</pinned.version>
                </properties>
                """ + management(dependency("example", "shared", "1", ""))
                + dependencies(dependency("example", "shared", "4", testJar)
                + dependency("another", "shared", "5", "")
                + dependency("example", "pinned", "${pinned.version}", ""))
                + "<profiles><profile><id>optional</id>"
                + dependencies(dependency("example", "profile-only", "3", ""))
                + "</profile></profiles>"));

        Xml.Document after = rewriteApp(new ManageUnmanagedDependencies(), sources, ctx);
        Xml.Tag properties = child(after.getRoot(), "properties");
        assertEquals("existing", value(properties, "shared.version"));
        assertEquals("also-existing", value(properties, "example.shared.version"));
        assertEquals("4", value(properties, "example.shared.version.2"));
        assertEquals("5", value(properties, "another.shared.version"));
        assertEquals("7", value(properties, "pinned.version"));
        assertEquals(5, properties.getChildren().size());
        var entries = managed(after).getChildren("dependency");
        var classified = entries.get(1);
        assertEquals("${example.shared.version.2}", value(classified, "version"));
        assertEquals("test-jar", value(classified, "type"));
        assertEquals("tests", value(classified, "classifier"));
        assertTrue(classified.getChild("scope").isEmpty());
        assertEquals("${pinned.version}", value(entry(managed(after), "pinned"), "version"));
        assertEquals("3", value(entry(child(child(child(after.getRoot(), "profiles"), "profile"), "dependencies"), "profile-only"), "version"));
    }

    @Test
    void waitsForTheCorporateBomAddedToAReactorParent() {
        var ctx = context();
        var sources = parse(ctx, true,
                pom(APP, "example", "app", "1", parent() + dependencies(dependency("example", "newly-managed", "2", "")
                        + dependency("example", "still-unmanaged", "2", ""))),
                pom(PARENT, "example", "parent", "1", "<packaging>pom</packaging>\n"),
                pom(Path.of("company-bom/pom.xml"), "ua.raiffeisen.myraif", "myraif-platform-dependencies", "4.1.3-v.1",
                        "<packaging>pom</packaging>\n" + management(dependency("example", "newly-managed", "1", ""))));

        Xml.Document after = rewriteApp(migrationWithNewManagement(), sources, ctx);
        Xml.Tag direct = child(after.getRoot(), "dependencies");
        assertEquals("2", value(entry(direct, "newly-managed"), "version"));
        assertTrue(entry(direct, "still-unmanaged").getChild("version").isEmpty());
        assertEquals(List.of("still-unmanaged"),
                managed(after).getChildren("dependency").stream().map(tag -> value(tag, "artifactId")).toList());
    }

    @Test
    void skipsTheChildWhenTheNewParentBomCannotBeResolved() {
        var ctx = context();
        var sources = parse(ctx, true,
                pom(APP, "example", "app", "1", parent() + dependencies(dependency("example", "maybe-managed", "2", ""))),
                pom(PARENT, "example", "parent", "1", "<packaging>pom</packaging>\n"));

        var results = migrationWithNewManagement().run(new InMemoryLargeSourceSet(sources), ctx).getChangeset().getAllResults();
        assertEquals(1, results.size());
        assertEquals(PARENT, results.getFirst().getAfter().getSourcePath());
        assertFalse(results.getFirst().getAfter().printAll().contains("maybe-managed"));
    }

    private static Recipe migrationWithNewManagement() {
        var migrateParent = new Recipe() {
            @Override
            public String getDisplayName() {
                return "Migrate the fixture parent";
            }

            @Override
            public String getDescription() {
                return "Add the company BOM to the fixture parent.";
            }

            @Override
            public TreeVisitor<?, ExecutionContext> getVisitor() {
                return new XmlIsoVisitor<ExecutionContext>() {
                    @Override
                    public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                        if (!PARENT.equals(document.getSourcePath())) {
                            return document;
                        }
                        var recipe = new MigrateCompanyDependencies();
                        return (Xml.Document) recipe.getVisitor(recipe.getInitialValue(ctx))
                                .visitNonNull(document, ctx, getCursor().getParentOrThrow());
                    }
                };
            }
        };
        return new Recipe() {
            @Override
            public String getDisplayName() {
                return "Migrate the fixture dependency management";
            }

            @Override
            public String getDescription() {
                return "Add a BOM and manage remaining direct versions.";
            }

            @Override
            public List<Recipe> getRecipeList() {
                return List.of(migrateParent, new ManageUnmanagedDependencies(true));
            }
        };
    }

    private static InMemoryExecutionContext context() {
        var ctx = new InMemoryExecutionContext(error -> { throw new AssertionError(error); });
        MavenExecutionContextView.view(ctx).setAddCentralRepository(false).setAddLocalRepository(false);
        return ctx;
    }

    private static List<SourceFile> parse(ExecutionContext ctx, boolean skipDependencyResolution, Parser.Input... inputs) {
        return MavenParser.builder().skipDependencyResolution(skipDependencyResolution).build()
                .parseInputs(List.of(inputs), null, ctx).toList();
    }

    private static Xml.Document rewriteApp(Recipe recipe, List<SourceFile> sources, ExecutionContext ctx) {
        return recipe.run(new InMemoryLargeSourceSet(sources), ctx).getChangeset().getAllResults().stream()
                .map(result -> (Xml.Document) result.getAfter())
                .filter(after -> APP.equals(after.getSourcePath()))
                .findFirst().orElseThrow();
    }

    private static Parser.Input pom(Path path, String group, String artifact, String version, String body) {
        return Parser.Input.fromString(path, """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>%s</groupId>
                    <artifactId>%s</artifactId>
                    <version>%s</version>
                %s</project>
                """.formatted(group, artifact, version, body.indent(4)));
    }

    private static String parent() {
        return """
                <parent>
                    <groupId>example</groupId>
                    <artifactId>parent</artifactId>
                    <version>1</version>
                    <relativePath>../parent/pom.xml</relativePath>
                </parent>
                """;
    }

    private static String dependency(String group, String artifact, String version, String extra) {
        return "<dependency><groupId>" + group + "</groupId><artifactId>" + artifact + "</artifactId><version>"
                + version + "</version>" + extra + "</dependency>\n";
    }

    private static String bom(String group, String artifact, String version) {
        return dependency(group, artifact, version, "<type>pom</type><scope>import</scope>");
    }

    private static String dependencies(String entries) {
        return "<dependencies>\n" + entries.indent(4) + "</dependencies>\n";
    }

    private static String management(String entries) {
        return "<dependencyManagement>\n" + dependencies(entries).indent(4) + "</dependencyManagement>\n";
    }

    private static Xml.Tag managed(Xml.Document pom) {
        return child(child(pom.getRoot(), "dependencyManagement"), "dependencies");
    }

    private static Xml.Tag entry(Xml.Tag dependencies, String artifact) {
        return dependencies.getChildren("dependency").stream().filter(tag -> artifact.equals(value(tag, "artifactId")))
                .findFirst().orElseThrow();
    }

    private static Xml.Tag child(Xml.Tag tag, String child) {
        return tag.getChild(child).orElseThrow();
    }

    private static String value(Xml.Tag tag, String child) {
        return tag.getChildValue(child).orElseThrow();
    }
}
