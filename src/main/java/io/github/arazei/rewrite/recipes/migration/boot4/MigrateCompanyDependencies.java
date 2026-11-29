package io.github.arazei.rewrite.recipes.migration.boot4;

import org.openrewrite.Cursor;
import org.openrewrite.ExecutionContext;
import org.openrewrite.ScanningRecipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.internal.ListUtils;
import org.openrewrite.marker.Markup;
import org.openrewrite.maven.MavenDownloadingException;
import org.openrewrite.maven.MavenDownloadingExceptions;
import org.openrewrite.maven.MavenIsoVisitor;
import org.openrewrite.maven.MavenTagInsertionComparator;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedPom;
import org.openrewrite.xml.AddToTagVisitor;
import org.openrewrite.xml.XPathMatcher;
import org.openrewrite.xml.XmlIsoVisitor;
import org.openrewrite.xml.tree.Xml;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

public final class MigrateCompanyDependencies extends ScanningRecipe<Map<Path, Pom>> {
    private static final String OLD_GROUP = "ua.aval.myraif";
    private static final String COMPANY_GROUP = "ua.raiffeisen.myraif";
    private static final String BOM_ARTIFACT = "myraif-platform-dependencies";
    private static final String BFF_ARTIFACT = "myraif-bff-error-handling-lib";
    private static final String BOM_PROPERTY = "myraif.platform.dependencies.version";
    private static final String ALTERNATE_BOM_PROPERTY = "myraif-platform-dependencies.version";
    private static final String SELECTED_PROPERTY = "myraif.bom.selectedProperty";
    private static final String BOM_VERSION = "4.1.3-v.1";
    private static final String BOM = """
            <dependency>
                <groupId>%s</groupId>
                <artifactId>%s</artifactId>
                <version>%s</version>
                <type>pom</type>
                <scope>import</scope>
            </dependency>""";

    private static final XPathMatcher PROJECT = new XPathMatcher("/project");
    private static final XPathMatcher PROPERTIES = new XPathMatcher("/project/properties");
    private static final XPathMatcher MANAGEMENT = new XPathMatcher("/project/dependencyManagement");
    private static final XPathMatcher MANAGED_DEPENDENCIES = new XPathMatcher("/project/dependencyManagement/dependencies");
    private static final XPathMatcher MANAGED_DEPENDENCY = new XPathMatcher("/project/dependencyManagement/dependencies/dependency");
    private static final XPathMatcher DIRECT_DEPENDENCY = new XPathMatcher("/project/dependencies/dependency");

    @Override
    public String getDisplayName() {
        return "Migrate MyRaif Maven dependencies to the Boot 4 platform";
    }

    @Override
    public String getDescription() {
        return "Import the MyRaif platform BOM and let it manage direct MyRaif dependencies, including the relocated BFF error handling library.";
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
        return new XmlIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                if (!document.getSourcePath().endsWith("pom.xml")) {
                    return document;
                }
                getCursor().putMessage(SELECTED_PROPERTY, selectBomProperty(document.getRoot()));
                Xml.Document withBom = super.visitDocument(document, ctx);
                var model = document.getMarkers().findFirst(MavenResolutionResult.class).orElse(null);
                if (model == null) {
                    return withBom;
                }

                var reactor = MavenPomModels.reactor(model, projectPoms);
                try {
                    ResolvedPom pom = MavenPomModels.resolve(withBom, model, reactor, ctx);
                    Xml.Document migrated = migrateDirectDependencies(withBom, pom, model.getPom(), ctx);
                    if (migrated != withBom) {
                        pom = MavenPomModels.resolve(migrated, model, reactor, ctx);
                    }
                    var updatedModel = model.withPom(pom);
                    if (!model.getDependencies().isEmpty()) {
                        updatedModel = updatedModel.resolveDependencies(MavenPomModels.downloader(model, reactor, ctx), ctx);
                    }
                    if (pom == model.getPom() && updatedModel.getDependencies().equals(model.getDependencies())) {
                        return migrated;
                    }
                    return migrated.withMarkers(migrated.getMarkers().setByType(updatedModel));
                } catch (MavenDownloadingException e) {
                    return e.warn(withBom);
                } catch (MavenDownloadingExceptions e) {
                    return e.warn(withBom);
                } catch (UncheckedIOException e) {
                    return Markup.warn(withBom, e);
                }
            }

            @Override
            public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                Xml.Tag t = super.visitTag(tag, ctx);
                String property = getCursor().getNearestMessage(SELECTED_PROPERTY);
                if (PROJECT.matches(getCursor())) {
                    if (t.getChild("properties").isEmpty()) {
                        t = add(t, wrap("properties", wrap(property, BOM_VERSION)), ctx);
                    }
                    if (t.getChild("dependencyManagement").isEmpty()) {
                        t = add(t, wrap("dependencyManagement", wrap("dependencies", bom(property))), ctx);
                    }
                } else if (PROPERTIES.matches(getCursor())) {
                    t = setValue(t, property, BOM_VERSION, ctx);
                } else if (MANAGEMENT.matches(getCursor()) && t.getChild("dependencies").isEmpty()) {
                    t = add(t, wrap("dependencies", bom(property)), ctx);
                } else if (MANAGED_DEPENDENCIES.matches(getCursor()) &&
                        t.getChildren("dependency").stream().noneMatch(MigrateCompanyDependencies::isCompanyBom)) {
                    t = add(t, bom(property), ctx);
                } else if (MANAGED_DEPENDENCY.matches(getCursor()) && isCompanyBom(t)) {
                    t = setValue(t, "version", reference(property), ctx);
                    t = setValue(t, "type", "pom", ctx);
                    t = setValue(t, "scope", "import", ctx);
                }
                return t;
            }

            private Xml.Tag setValue(Xml.Tag parent, String name, String value, ExecutionContext ctx) {
                return parent.getChild(name).map(child -> child.getValue().filter(value::equals).isPresent()
                        ? parent : parent.withChildValue(name, value)).orElseGet(() -> add(parent, wrap(name, value), ctx));
            }

            private Xml.Tag add(Xml.Tag parent, String child, ExecutionContext ctx) {
                Xml.Tag updated = (Xml.Tag) new AddToTagVisitor<ExecutionContext>(parent, Xml.Tag.build(child),
                        PROJECT.matches(getCursor()) ? new MavenTagInsertionComparator(parent.getContent()) : null)
                        .visitNonNull(parent, ctx, getCursor().getParentOrThrow());
                // AddToTagVisitor expands inline sections; align their new closing line with the opening tag.
                String prefix = parent.getPrefix();
                int lineStart = prefix.lastIndexOf('\n');
                if (lineStart >= 0 && updated.getClosing() != null && "\n".equals(updated.getClosing().getPrefix())) {
                    int lineEndingStart = lineStart > 0 && prefix.charAt(lineStart - 1) == '\r' ? lineStart - 1 : lineStart;
                    updated = updated.withClosing(updated.getClosing().withPrefix(prefix.substring(lineEndingStart)));
                }
                return updated;
            }
        };
    }

    private static Xml.Document migrateDirectDependencies(Xml.Document document, ResolvedPom pom,
                                                         ResolvedPom originalPom, ExecutionContext ctx) {
        return (Xml.Document) new XmlIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                if (DIRECT_DEPENDENCY.matches(getCursor())) {
                    return migrateDependency(tag, pom, originalPom, getCursor().getParentOrThrow(), ctx);
                }
                return super.visitTag(tag, ctx);
            }
        }.visitNonNull(document, ctx);
    }

    private static Xml.Tag migrateDependency(Xml.Tag dependency, ResolvedPom pom, ResolvedPom originalPom,
                                             Cursor parent, ExecutionContext ctx) {
        String group = resolvedValue(dependency, "groupId", pom);
        String artifact = resolvedValue(dependency, "artifactId", pom);
        if (group == null || artifact == null || !(group.startsWith(OLD_GROUP) || group.startsWith(COMPANY_GROUP))) {
            return dependency;
        }
        String type = resolvedValue(dependency, "type", pom);
        String classifier = resolvedValue(dependency, "classifier", pom);

        boolean relocateBff = OLD_GROUP.equals(group) && BFF_ARTIFACT.equals(artifact)
                && managedByCompanyBom(pom, COMPANY_GROUP, artifact, type, classifier);
        Xml.Tag migrated = relocateBff ? dependency.withChildValue("groupId", COMPANY_GROUP) : dependency;
        Xml.Tag version = dependency.getChild("version").orElse(null);
        if (version != null && (relocateBff || managedByCompanyBom(pom, group, artifact, type, classifier))) {
            return migrated.withContent(ListUtils.map(migrated.getContent(), child -> child == version ? null : child));
        }
        if (version == null && !relocateBff && !isResolvedVersion(pom.getManagedVersion(group, artifact, type, classifier))) {
            String originalVersion = originalPom.getManagedVersion(group, artifact, type, classifier);
            if (isResolvedVersion(originalVersion)) {
                return (Xml.Tag) new AddToTagVisitor<ExecutionContext>(migrated, Xml.Tag.build(wrap("version", originalVersion)))
                        .visitNonNull(migrated, ctx, parent);
            }
        }
        return migrated;
    }

    private static boolean managedByCompanyBom(ResolvedPom pom, String group, String artifact, String type, String classifier) {
        var managed = pom.getManagedDependency(group, artifact, type, classifier);
        if (managed == null || !isResolvedVersion(pom.getValue(managed.getVersion()))) {
            return false;
        }
        var bom = managed.getBomGav();
        return bom != null && COMPANY_GROUP.equals(bom.getGroupId()) && BOM_ARTIFACT.equals(bom.getArtifactId());
    }

    private static boolean isResolvedVersion(String version) {
        return version != null && !version.isBlank() && !version.contains("${");
    }

    private static String resolvedValue(Xml.Tag dependency, String name, ResolvedPom pom) {
        return pom.getValue(dependency.getChildValue(name).map(String::strip).orElse(null));
    }

    private static String selectBomProperty(Xml.Tag project) {
        String version = project.getChild("dependencyManagement")
                .flatMap(management -> management.getChild("dependencies"))
                .flatMap(dependencies -> dependencies.getChildren("dependency").stream()
                        .filter(MigrateCompanyDependencies::isCompanyBom).findFirst())
                .flatMap(bom -> bom.getChildValue("version"))
                .map(String::strip)
                .orElse("");
        if (reference(ALTERNATE_BOM_PROPERTY).equals(version)) {
            return ALTERNATE_BOM_PROPERTY;
        }
        if (reference(BOM_PROPERTY).equals(version)) {
            return BOM_PROPERTY;
        }
        return project.getChild("properties")
                .filter(properties -> properties.getChild(BOM_PROPERTY).isEmpty())
                .filter(properties -> properties.getChild(ALTERNATE_BOM_PROPERTY).isPresent())
                .map(properties -> ALTERNATE_BOM_PROPERTY)
                .orElse(BOM_PROPERTY);
    }

    private static String reference(String property) {
        return "${" + property + "}";
    }

    private static String bom(String property) {
        return BOM.formatted(COMPANY_GROUP, BOM_ARTIFACT, reference(property));
    }

    private static boolean isCompanyBom(Xml.Tag tag) {
        return hasValue(tag, "groupId", COMPANY_GROUP) && hasValue(tag, "artifactId", BOM_ARTIFACT);
    }

    private static boolean hasValue(Xml.Tag tag, String child, String value) {
        return tag.getChildValue(child).map(String::strip).filter(value::equals).isPresent();
    }

    private static String wrap(String name, String content) {
        return "<" + name + ">" + content + "</" + name + ">";
    }
}
