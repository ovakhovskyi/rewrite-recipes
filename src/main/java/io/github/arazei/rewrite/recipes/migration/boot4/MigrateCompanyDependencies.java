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
import org.openrewrite.maven.internal.MavenParsingException;
import org.openrewrite.maven.tree.MavenResolutionResult;
import org.openrewrite.maven.tree.Pom;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.ResolvedPom;
import org.openrewrite.xml.AddToTagVisitor;
import org.openrewrite.xml.XPathMatcher;
import org.openrewrite.xml.XmlIsoVisitor;
import org.openrewrite.xml.tree.Xml;

import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

public final class MigrateCompanyDependencies extends ScanningRecipe<MigrateCompanyDependencies.ProjectPoms> {
    private static final String OLD_GROUP = "ua.aval.myraif";
    private static final String COMPANY_GROUP = "ua.raiffeisen.myraif";
    private static final String BOM_ARTIFACT = "myraif-platform-dependencies";
    private static final String BFF_ARTIFACT = "myraif-bff-error-handling-lib";
    private static final String BOM_PROPERTY = "myraif.platform.dependencies.version";
    private static final String ALTERNATE_BOM_PROPERTY = "myraif-platform-dependencies.version";
    private static final String SELECTED_PROPERTY = "myraif.bom.selectedProperty";
    private static final String BOM_VERSION = "4.1.3-v.2";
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
        return "Relocate the BFF error handling library, import the MyRaif platform BOM, and retain versions lost from dependency management.";
    }

    @Override
    public boolean causesAnotherCycle() {
        // A child POM can only see the rewritten reactor parents in the next scan.
        return true;
    }

    @Override
    public ProjectPoms getInitialValue(ExecutionContext ctx) {
        return new ProjectPoms(new ConcurrentHashMap<>(), new ConcurrentHashMap<>());
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getScanner(ProjectPoms projectPoms) {
        return new MavenIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                MavenResolutionResult model = getResolutionResult();
                projectPoms.requested().put(document.getSourcePath(), MavenPomModels.read(document, model));
                projectPoms.original().put(document.getSourcePath(), model);
                return document;
            }
        };
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor(ProjectPoms projectPoms) {
        return new XmlIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                if (!document.getSourcePath().endsWith("pom.xml")) {
                    return document;
                }
                getCursor().putMessage(SELECTED_PROPERTY, selectBomProperty(document.getRoot()));
                Xml.Document migrated = super.visitDocument(document, ctx);
                var model = document.getMarkers().findFirst(MavenResolutionResult.class).orElse(null);
                if (model == null) {
                    return migrated;
                }

                var original = projectPoms.original().getOrDefault(document.getSourcePath(), model);
                var reactor = MavenPomModels.reactor(model, projectPoms.requested());
                var updatedModel = model;
                try {
                    ResolvedPom pom = MavenPomModels.resolve(migrated, model, reactor, ctx);
                    Xml.Document withVersions = migrateDependencyVersions(migrated, pom, original, ctx);
                    if (withVersions != migrated) {
                        migrated = withVersions;
                        pom = MavenPomModels.resolve(migrated, model, reactor, ctx);
                    }
                    updatedModel = model.withPom(pom);
                    if (!model.getDependencies().isEmpty() || !original.getDependencies().isEmpty()) {
                        updatedModel = updatedModel.resolveDependencies(MavenPomModels.downloader(model, reactor, ctx), ctx);
                    }
                    if (pom == model.getPom() && updatedModel.getDependencies().equals(model.getDependencies())) {
                        return migrated;
                    }
                    return migrated.withMarkers(migrated.getMarkers().setByType(updatedModel));
                } catch (MavenDownloadingException e) {
                    return e.warn(migrated);
                } catch (MavenDownloadingExceptions e) {
                    // The new POM is resolved even though its dependency graph is unavailable.
                    return e.warn(migrated.withMarkers(migrated.getMarkers().setByType(updatedModel.withDependencies(Map.of()))));
                } catch (MavenParsingException | UncheckedIOException e) {
                    return Markup.warn(migrated, e);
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
                } else if (DIRECT_DEPENDENCY.matches(getCursor())) {
                    var model = getCursor().firstEnclosingOrThrow(Xml.Document.class).getMarkers()
                            .findFirst(MavenResolutionResult.class).orElse(null);
                    ResolvedPom pom = model == null ? null : model.getPom();
                    if (OLD_GROUP.equals(resolvedValue(t, "groupId", pom)) && BFF_ARTIFACT.equals(resolvedValue(t, "artifactId", pom))) {
                        t = t.withChildValue("groupId", COMPANY_GROUP);
                    }
                }
                return t;
            }

            private Xml.Tag setValue(Xml.Tag parent, String name, String value, ExecutionContext ctx) {
                return parent.getChild(name).map(child -> child.getValue().filter(value::equals).isPresent()
                        ? parent : parent.withChildValue(name, value)).orElseGet(() -> add(parent, wrap(name, value), ctx));
            }

            private Xml.Tag add(Xml.Tag parent, String child, ExecutionContext ctx) {
                return addTag(parent, Xml.Tag.build(child), getCursor().getParentOrThrow(), ctx);
            }
        };
    }

    private static Xml.Document migrateDependencyVersions(Xml.Document document, ResolvedPom pom,
                                                          MavenResolutionResult original, ExecutionContext ctx) {
        return (Xml.Document) new XmlIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Tag visitTag(Xml.Tag tag, ExecutionContext ctx) {
                if (DIRECT_DEPENDENCY.matches(getCursor())) {
                    return migrateDependencyVersion(tag, pom, original, getCursor().getParentOrThrow(), ctx);
                }
                return super.visitTag(tag, ctx);
            }
        }.visitNonNull(document, ctx);
    }

    private static Xml.Tag migrateDependencyVersion(Xml.Tag dependency, ResolvedPom pom, MavenResolutionResult original,
                                                    Cursor parent, ExecutionContext ctx) {
        String group = resolvedValue(dependency, "groupId", pom);
        String artifact = resolvedValue(dependency, "artifactId", pom);
        if (!isResolvedValue(group) || !isResolvedValue(artifact)) {
            return dependency;
        }
        String type = Objects.requireNonNullElse(resolvedValue(dependency, "type", pom), "jar");
        String classifier = resolvedValue(dependency, "classifier", pom);

        Xml.Tag version = dependency.getChild("version").orElse(null);
        if (version != null) {
            if ((group.startsWith(OLD_GROUP) || group.startsWith(COMPANY_GROUP))
                    && managedByCompanyBom(pom, group, artifact, type, classifier)) {
                return dependency.withContent(ListUtils.map(dependency.getContent(), child -> child == version ? null : child));
            }
            return dependency;
        }
        if (isResolvedValue(pom.getManagedVersion(group, artifact, type, classifier))) {
            return dependency;
        }
        String originalVersion = original.findDependencies(resolved -> resolved.isDirect() && group.equals(resolved.getGroupId())
                        && artifact.equals(resolved.getArtifactId()) && type.equals(resolved.getType())
                        && Objects.equals(classifier, resolved.getClassifier()), null).stream()
                .map(ResolvedDependency::getVersion).filter(MigrateCompanyDependencies::isResolvedValue).findFirst()
                .orElseGet(() -> original.getPom().getManagedVersion(group, artifact, type, classifier));
        if (isResolvedValue(originalVersion)) {
            return addTag(dependency, Xml.Tag.build("<version/>").withValue(originalVersion), parent, ctx);
        }
        return dependency;
    }

    private static Xml.Tag addTag(Xml.Tag parent, Xml.Tag child, Cursor parentCursor, ExecutionContext ctx) {
        var order = "project".equals(parent.getName()) ? new MavenTagInsertionComparator(parent.getContent()) : null;
        Xml.Tag updated = (Xml.Tag) new AddToTagVisitor<ExecutionContext>(parent, child, order)
                .visitNonNull(parent, ctx, parentCursor);
        // AddToTagVisitor expands inline sections; align their new closing line with the opening tag.
        String prefix = parent.getPrefix();
        int lineStart = prefix.lastIndexOf('\n');
        if (lineStart >= 0 && updated.getClosing() != null && "\n".equals(updated.getClosing().getPrefix())) {
            int lineEndingStart = lineStart > 0 && prefix.charAt(lineStart - 1) == '\r' ? lineStart - 1 : lineStart;
            return updated.withClosing(updated.getClosing().withPrefix(prefix.substring(lineEndingStart)));
        }
        return updated;
    }

    private static boolean managedByCompanyBom(ResolvedPom pom, String group, String artifact, String type, String classifier) {
        var managed = pom.getManagedDependency(group, artifact, type, classifier);
        if (managed == null || !isResolvedValue(pom.getValue(managed.getVersion()))) {
            return false;
        }
        var bom = managed.getBomGav();
        return bom != null && COMPANY_GROUP.equals(bom.getGroupId()) && BOM_ARTIFACT.equals(bom.getArtifactId());
    }

    private static boolean isResolvedValue(String value) {
        return value != null && !value.isBlank() && !value.contains("${");
    }

    private static String resolvedValue(Xml.Tag dependency, String name, ResolvedPom pom) {
        String value = dependency.getChildValue(name).map(String::strip).orElse(null);
        return pom == null ? value : pom.getValue(value);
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

    record ProjectPoms(Map<Path, Pom> requested, Map<Path, MavenResolutionResult> original) {
    }
}
