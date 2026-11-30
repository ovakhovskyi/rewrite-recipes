package io.github.arazei.rewrite.recipes.migration.boot4;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openrewrite.ExecutionContext;
import org.openrewrite.InMemoryExecutionContext;
import org.openrewrite.Parser;
import org.openrewrite.PrintOutputCapture;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.config.CompositeRecipe;
import org.openrewrite.internal.InMemoryLargeSourceSet;
import org.openrewrite.marker.Markup;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenExecutionContextView;
import org.openrewrite.maven.MavenParser;
import org.openrewrite.maven.tree.MavenRepository;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Scope;
import org.openrewrite.xml.XPathMatcher;
import org.openrewrite.xml.XmlIsoVisitor;
import org.openrewrite.xml.XmlParser;
import org.openrewrite.xml.internal.XmlPrinter;
import org.openrewrite.xml.tree.Xml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.jar.JarOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MigrateCompanyDependenciesTest {
    private static final String OLD_GROUP = "ua.aval.myraif";
    private static final String COMPANY_GROUP = "ua.raiffeisen.myraif";
    private static final String BFF = "myraif-bff-error-handling-lib";
    private static final String BOM = "myraif-platform-dependencies";
    private static final String PROPERTY = "myraif.platform.dependencies.version";
    private static final String ALTERNATE_PROPERTY = "myraif-platform-dependencies.version";

    @TempDir
    Path repository;

    @Test
    void createsMissingSectionsAndIsIdempotent() {
        Xml.Document migrated = migrate(pom(""));
        assertBom(migrated);
        assertSame(migrated, migrate(migrated));
        Xml.Document reparsed = parse(migrated.printAll());
        assertSame(reparsed, migrate(reparsed));
    }

    @Test
    void fillsEmptySections() {
        assertBom(migrate(pom("<properties/><dependencyManagement/>")));
        assertBom(migrate(pom("<properties><myraif.platform.dependencies.version/></properties>" +
                "<dependencyManagement><dependencies/></dependencyManagement>")));
    }

    @Test
    void updatesExistingImportAndRelocatesBffWithoutAResolvedModel() {
        String managed = dependency("ua.aval.myraif.platform", "managed", "6");
        String unrelated = dependency("example.ua.aval.myraif", "external", "7");
        String alreadyManaged = dependency("ua.aval.myraif", "configured", null);
        String nestedDependency = dependency("ua.aval.myraif.profile", "nested", "8");
        String profiles = "<profiles><profile><id>test</id><dependencies>" + nestedDependency +
                "</dependencies></profile></profiles>";
        String build = "<build><plugins><plugin><artifactId>test-plugin</artifactId><dependencies>" +
                nestedDependency + "</dependencies></plugin></plugins></build>";
        String fields = "<!-- retain this comment --><scope>test</scope><classifier>tests</classifier>";
        String before = "<properties><other.version>1</other.version><" + PROPERTY + ">4.1.3-v.1-SNAPSHOT</" + PROPERTY + ">" +
                "</properties><dependencyManagement><dependencies>" + managed +
                dependency("ua.raiffeisen.myraif", "myraif-platform-dependencies", "3.5.16-v.4") +
                "</dependencies></dependencyManagement><dependencies>" +
                dependency(OLD_GROUP, BFF, "4.0.0-SNAPSHOT")
                        .replace("</dependency>", fields + "</dependency>") +
                dependency("ua.aval.myraif.extension", "extension", "${other.version}") +
                dependency("ua.aval.myraifcustom", "custom", "2") +
                dependency("ua.raiffeisen.myraif.services", "service", "3") +
                alreadyManaged + unrelated + "</dependencies>" + build + profiles;

        Xml.Document migrated = migrate(pom(before));
        assertBom(migrated);
        Xml.Tag root = migrated.getRoot();
        assertEquals("1", child(root, "properties").getChildValue("other.version").orElseThrow());
        var management = child(child(root, "dependencyManagement"), "dependencies").getChildren("dependency");
        assertEquals(2, management.size());
        assertEquals(managed, print(management.getFirst()));
        assertEquals("<dependencies>" + dependency(COMPANY_GROUP, BFF, "4.0.0-SNAPSHOT")
                        .replace("</dependency>", fields + "</dependency>") +
                        dependency("ua.aval.myraif.extension", "extension", "${other.version}") +
                        dependency("ua.aval.myraifcustom", "custom", "2") +
                        dependency("ua.raiffeisen.myraif.services", "service", "3") +
                        alreadyManaged + unrelated + "</dependencies>", print(child(root, "dependencies")));
        assertEquals(profiles, print(child(root, "profiles")));
        assertEquals(build, print(child(root, "build")));
        assertSame(migrated, migrate(migrated));
    }

    @Test
    void restoresVersionsLostFromTheOriginalParentAndBomAndCentralizesThem() throws IOException {
        String spotBugs = "com.github.spotbugs";
        String annotations = "spotbugs-annotations";
        String cloud = "org.springframework.cloud";
        String wireMock = "spring-cloud-contract-wiremock";
        publish("example", "parent", "3", "<packaging>pom</packaging>" + managed(dependency(spotBugs, annotations, "4.8.6")));
        publish("example", "parent", "4", "<packaging>pom</packaging>");
        publishBoms(dependency(cloud, wireMock, "4.3.4"), "");
        publish(spotBugs, annotations, "4.8.6", "");
        publish(cloud, wireMock, "4.3.4", "");

        var ctx = context();
        var before = parseMaven(pom("<parent><groupId>example</groupId><artifactId>parent</artifactId>"
                + "<version>3</version><relativePath/></parent>" + managed(bomImport())
                + "<dependencies>" + dependency(OLD_GROUP, BFF, null) + dependency(spotBugs, annotations, null)
                + dependency(cloud, wireMock, null).replace("</dependency>", "<scope>test</scope></dependency>")
                + "</dependencies>").printAll(), ctx);
        var recipe = new CompositeRecipe(List.of(upgradeFixtureParent(), new MigrateCompanyDependencies(),
                new ManageUnmanagedDependencies(true)));
        var after = rewrite(recipe, before, ctx);

        var dependencies = child(after.getRoot(), "dependencies");
        assertEquals(COMPANY_GROUP, entry(dependencies, BFF).getChildValue("groupId").orElseThrow());
        assertTrue(dependencies.getChildren("dependency").stream().allMatch(tag -> tag.getChild("version").isEmpty()));
        var management = child(child(after.getRoot(), "dependencyManagement"), "dependencies");
        assertEquals("${spotbugs-annotations.version}", entry(management, annotations).getChildValue("version").orElseThrow());
        assertEquals("${spring-cloud-contract-wiremock.version}", entry(management, wireMock).getChildValue("version").orElseThrow());

        var migratedModel = after.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
        assertEquals("4", migratedModel.findDependencies(COMPANY_GROUP, BFF, Scope.Compile).getFirst().getVersion());
        var reparsed = parseMaven(after.printAll(), ctx);
        var resolution = reparsed.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
        assertEquals("4", resolution.findDependencies(COMPANY_GROUP, BFF, Scope.Compile).getFirst().getVersion());
        assertEquals("4.8.6", resolution.findDependencies(spotBugs, annotations, Scope.Compile).getFirst().getVersion());
        assertEquals("4.3.4", resolution.findDependencies(cloud, wireMock, Scope.Test).getFirst().getVersion());
        assertTrue(recipe.run(new InMemoryLargeSourceSet(List.of(reparsed)), ctx).getChangeset().getAllResults().isEmpty());
    }

    @Test
    void keepsBffRelocationWhenAnotherDependencyCannotBeResolved() throws IOException {
        publishBoms(dependency("example", "other", "1"), dependency("example", "other", "2"));
        publish("example", "other", "1", "");
        var ctx = context();
        var before = parseMaven(pom(managed(bomImport()) + "<dependencies>" + dependency(OLD_GROUP, BFF, "3")
                + dependency("example", "other", null) + "</dependencies>").printAll(), ctx);

        var after = rewrite(new MigrateCompanyDependencies(), before, ctx);
        var dependencies = child(after.getRoot(), "dependencies");
        var relocated = entry(dependencies, BFF);
        assertEquals(COMPANY_GROUP, relocated.getChildValue("groupId").orElseThrow());
        assertTrue(relocated.getChild("version").isEmpty());
        assertTrue(entry(dependencies, "other").getMarkers().findFirst(Markup.Warn.class).isPresent());
        var resolution = after.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
        assertEquals("4", resolution.getPom().getManagedVersion(COMPANY_GROUP, BFF, "jar", null));
        assertTrue(resolution.getDependencies().isEmpty());
    }

    @Test
    void usesDeclaredHyphenatedPropertyForNewOrLiteralBomImports() {
        for (String management : new String[]{"", management("4.1.2-v.1")}) {
            var migrated = migrate(pom("<properties>" + property(ALTERNATE_PROPERTY, "4.1.2-v.1") +
                    "</properties>" + management));
            assertBom(migrated, ALTERNATE_PROPERTY);
            assertEquals(1, child(migrated.getRoot(), "properties").getChildren().size());
            var reparsed = parse(migrated.printAll());
            assertSame(reparsed, migrate(reparsed));
        }
    }

    @Test
    void prefersReferencedPropertyOverOtherDeclaredProperty() {
        String properties = "<properties>" + property(PROPERTY, "3.5.16-v.4") +
                property(ALTERNATE_PROPERTY, "4.1.2-v.1") + "</properties>";
        var migrated = migrate(pom(management("${" + ALTERNATE_PROPERTY + "}") + properties));
        assertBom(migrated, ALTERNATE_PROPERTY);
        assertEquals("3.5.16-v.4", child(migrated.getRoot(), "properties").getChildValue(PROPERTY).orElseThrow());

        var literal = migrate(pom(properties + management("4.1.2-v.1")));
        assertBom(literal);
        assertEquals("4.1.2-v.1", child(literal.getRoot(), "properties").getChildValue(ALTERNATE_PROPERTY).orElseThrow());
    }

    @Test
    void ignoresOtherXmlDocuments() {
        Xml.Document document = pom("").withSourcePath(Path.of("config.xml"));
        assertSame(document, migrate(document));
    }

    private static void assertBom(Xml.Document migrated) {
        assertBom(migrated, PROPERTY);
    }

    private static void assertBom(Xml.Document migrated, String property) {
        Xml.Tag root = migrated.getRoot();
        assertEquals("4.1.3-v.1", child(root, "properties").getChildValue(property).orElseThrow());
        var imports = child(child(root, "dependencyManagement"), "dependencies").getChildren("dependency").stream()
                .filter(tag -> tag.getChildValue("artifactId").orElse("").equals("myraif-platform-dependencies")).toList();
        assertEquals(1, imports.size());
        Xml.Tag bom = imports.getFirst();
        assertEquals("ua.raiffeisen.myraif", bom.getChildValue("groupId").orElseThrow());
        assertEquals("${" + property + "}", bom.getChildValue("version").orElseThrow());
        assertEquals("pom", bom.getChildValue("type").orElseThrow());
        assertEquals("import", bom.getChildValue("scope").orElseThrow());
    }

    private static String management(String version) {
        return managed(dependency(COMPANY_GROUP, BOM, version));
    }

    private static String managed(String entries) {
        return "<dependencyManagement><dependencies>" + entries + "</dependencies></dependencyManagement>";
    }

    private static String bomImport() {
        return dependency(COMPANY_GROUP, BOM, "3").replace("</dependency>", "<type>pom</type><scope>import</scope></dependency>");
    }

    private static String property(String name, String value) {
        return "<" + name + ">" + value + "</" + name + ">";
    }

    private static Xml.Tag child(Xml.Tag tag, String name) {
        return tag.getChild(name).orElseThrow();
    }

    private static Xml.Tag entry(Xml.Tag dependencies, String artifact) {
        return dependencies.getChildren("dependency").stream()
                .filter(tag -> artifact.equals(tag.getChildValue("artifactId").orElse(null))).findFirst().orElseThrow();
    }

    private static String print(Xml.Tag tag) {
        var output = new PrintOutputCapture<>(0);
        new XmlPrinter<Integer>().visit(tag, output);
        return output.getOut().strip();
    }

    private static String dependency(String group, String artifact, String version) {
        return "<dependency><groupId>" + group + "</groupId><artifactId>" + artifact + "</artifactId>" +
                (version == null ? "" : "<version>" + version + "</version>") + "</dependency>";
    }

    private static Xml.Document pom(String body) {
        return parse("""
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>example</groupId>
                    <artifactId>service</artifactId>
                    <version>1</version>
                """ + body + "\n</project>\n");
    }

    private static Xml.Document parse(String source) {
        return ((Xml.Document) XmlParser.builder().build().parse(source).findFirst().orElseThrow())
                .withSourcePath(Path.of("pom.xml"));
    }

    private static Xml.Document migrate(Xml.Document pom) {
        var recipe = new MigrateCompanyDependencies();
        var ctx = new InMemoryExecutionContext();
        return (Xml.Document) recipe.getVisitor(recipe.getInitialValue(ctx)).visit(pom, ctx);
    }

    private InMemoryExecutionContext context() {
        var ctx = new InMemoryExecutionContext(error -> { throw new AssertionError(error); });
        MavenExecutionContextView.view(ctx).setAddCentralRepository(false).setAddLocalRepository(false)
                .setRepositories(List.of(MavenRepository.builder().id("fixtures").uri(repository.toUri().toString()).releases(true).build()));
        return ctx;
    }

    private static Xml.Document parseMaven(String source, ExecutionContext ctx) {
        return (Xml.Document) MavenParser.builder().build().parseInputs(
                List.of(Parser.Input.fromString(Path.of("pom.xml"), source)), null, ctx).findFirst().orElseThrow();
    }

    private void publishBoms(String previousEntries, String currentEntries) throws IOException {
        publish(COMPANY_GROUP, BOM, "3", "<packaging>pom</packaging>" + managed(dependency(OLD_GROUP, BFF, "3") + previousEntries));
        publish(COMPANY_GROUP, BOM, "4.1.3-v.1", "<packaging>pom</packaging>" + managed(dependency(COMPANY_GROUP, BFF, "4") + currentEntries));
        publish(OLD_GROUP, BFF, "3", "");
        publish(COMPANY_GROUP, BFF, "4", "");
    }

    private void publish(String group, String artifact, String version, String body) throws IOException {
        Path directory = repository.resolve(group.replace('.', '/')).resolve(artifact).resolve(version);
        Files.createDirectories(directory);
        Files.writeString(directory.resolve(artifact + "-" + version + ".pom"), """
                <project xmlns="http://maven.apache.org/POM/4.0.0">
                    <modelVersion>4.0.0</modelVersion>
                    <groupId>%s</groupId><artifactId>%s</artifactId><version>%s</version>
                    %s
                </project>
                """.formatted(group, artifact, version, body));
        try (var jar = new JarOutputStream(Files.newOutputStream(directory.resolve(artifact + "-" + version + ".jar")))) {
            jar.finish();
        }
    }

    private static Xml.Document rewrite(Recipe recipe, Xml.Document before, InMemoryExecutionContext ctx) {
        var results = recipe.run(new InMemoryLargeSourceSet(List.of(before)), ctx).getChangeset().getAllResults();
        assertEquals(1, results.size());
        return (Xml.Document) results.getFirst().getAfter();
    }

    private static Recipe upgradeFixtureParent() {
        return new Recipe() {
            @Override
            public String getDisplayName() {
                return "Upgrade the fixture parent";
            }

            @Override
            public String getDescription() {
                return "Refresh dependency management after changing the fixture parent.";
            }

            @Override
            public TreeVisitor<?, ExecutionContext> getVisitor() {
                return new XmlIsoVisitor<ExecutionContext>() {
                    private final XPathMatcher parent = new XPathMatcher("/project/parent");

                    @Override
                    public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                        return parent.matches(getCursor()) && "3".equals(tag.getChildValue("version").orElse(null))
                                ? tag.withChildValue("version", "4") : super.visitTag(tag, ctx);
                    }

                    @Override
                    public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                        Xml.Document updated = super.visitDocument(document, ctx);
                        if (updated == document) {
                            return document;
                        }
                        var model = document.getMarkers().findFirst(MavenResolutionResult.class).orElseThrow();
                        try {
                            var pom = MavenPomModels.resolve(updated, model, MavenPomModels.reactor(model, Map.of()), ctx);
                            return updated.withMarkers(updated.getMarkers().setByType(model.withPom(pom).withDependencies(Map.of())));
                        } catch (MavenDownloadingException e) {
                            throw new AssertionError(e);
                        }
                    }
                };
            }
        };
    }
}
