package io.github.arazei.rewrite.recipes.migration.boot4;

import org.openrewrite.ExecutionContext;
import org.openrewrite.Recipe;
import org.openrewrite.TreeVisitor;
import org.openrewrite.maven.ExcludeDependency;
import org.openrewrite.maven.MavenIsoVisitor;
import org.openrewrite.maven.MavenTagInsertionComparator;
import org.openrewrite.maven.RemoveDependency;
import org.openrewrite.maven.internal.InsertDependencyComparator;
import org.openrewrite.maven.tree.ResolvedDependency;
import org.openrewrite.maven.tree.ResolvedPom;
import org.openrewrite.maven.tree.Scope;
import org.openrewrite.xml.AddToTagVisitor;
import org.openrewrite.xml.ChangeTagValueVisitor;
import org.openrewrite.xml.tree.Xml;

import java.util.List;

public final class AlignSwaggerAnnotations extends Recipe {
    private static final String GROUP = "io.swagger.core.v3";
    private static final String ANNOTATIONS = "swagger-annotations";
    private static final String LEGACY_ANNOTATIONS = "swagger-annotations-jakarta";

    @Override
    public String getDisplayName() {
        return "Align Swagger annotations with Swagger Core 3";
    }

    @Override
    public String getDescription() {
        return "Resolve Swagger annotation conflicts by matching the Swagger Core 3 version and removing Jakarta annotation duplicates from the compile classpath.";
    }

    @Override
    public TreeVisitor<?, ExecutionContext> getVisitor() {
        return new MavenIsoVisitor<ExecutionContext>() {
            @Override
            public Xml.Document visitDocument(Xml.Document document, ExecutionContext ctx) {
                var model = getResolutionResult();
                String version = model.findDependencies(GROUP, "swagger-core", Scope.Compile).stream()
                        .filter(AlignSwaggerAnnotations::isMainJar)
                        .map(ResolvedDependency::getVersion)
                        .filter(candidate -> candidate.startsWith("3."))
                        .findFirst().orElse(null);
                if (version == null) {
                    return document;
                }

                boolean jakarta = model.findDependencies(GROUP, LEGACY_ANNOTATIONS, Scope.Compile).stream()
                        .anyMatch(AlignSwaggerAnnotations::isMainJar);
                boolean aligned = model.findDependencies(GROUP, ANNOTATIONS, Scope.Compile).stream()
                        .filter(AlignSwaggerAnnotations::isMainJar)
                        .anyMatch(dependency -> version.equals(dependency.getVersion()));
                if (aligned && !jakarta) {
                    return document;
                }

                alignDependency(document.getRoot(), model.getPom(), version);
                if (jakarta) {
                    doAfterVisit(new RemoveDependency(GROUP, LEGACY_ANNOTATIONS, "compile").getVisitor());
                    doAfterVisit(new ExcludeDependency(GROUP, LEGACY_ANNOTATIONS, "compile").getVisitor());
                }
                return document;
            }

            private void alignDependency(Xml.Tag root, ResolvedPom pom, String version) {
                String managedVersion = pom.getManagedVersion(GROUP, ANNOTATIONS, "jar", null);
                Scope managedScope = pom.getManagedScope(GROUP, ANNOTATIONS, "jar", null);
                Xml.Tag dependencies = root.getChild("dependencies").orElse(null);
                Xml.Tag declaration = dependencies == null ? null : dependencies.getChildren("dependency").stream()
                        .filter(tag -> GROUP.equals(value(tag, "groupId", null, pom)))
                        .filter(tag -> ANNOTATIONS.equals(value(tag, "artifactId", null, pom)))
                        .filter(tag -> "jar".equals(value(tag, "type", "jar", pom)) && "".equals(value(tag, "classifier", "", pom)))
                        .findFirst().orElse(null);
                if (declaration == null) {
                    addDependency(root, dependencies, version.equals(managedVersion) ? null : version, managedScope);
                    maybeUpdateModel();
                    return;
                }

                String implicitScope = managedScope == null ? "compile" : managedScope.name();
                boolean changeVersion = !version.equals(value(declaration, "version", managedVersion, pom));
                boolean changeScope = Scope.fromName(value(declaration, "scope", implicitScope, pom)) != Scope.Compile;
                if (changeVersion) {
                    setValue(declaration, "version", version);
                }
                if (changeScope) {
                    setValue(declaration, "scope", "compile");
                }
                if (changeVersion || changeScope) {
                    maybeUpdateModel();
                }
            }

            private void addDependency(Xml.Tag root, Xml.Tag dependencies, String version, Scope managedScope) {
                String versionTag = version == null ? "" : "<version>" + version + "</version>\n";
                String scopeTag = managedScope == null || managedScope == Scope.Compile ? "" : "<scope>compile</scope>\n";
                String declaration = "<dependency>\n<groupId>" + GROUP + "</groupId>\n<artifactId>" + ANNOTATIONS
                        + "</artifactId>\n" + versionTag + scopeTag + "</dependency>";
                if (dependencies == null) {
                    Xml.Tag section = Xml.Tag.build("<dependencies>\n" + declaration + "\n</dependencies>");
                    doAfterVisit(new AddToTagVisitor<>(root, section, new MavenTagInsertionComparator(root.getContent())));
                } else {
                    Xml.Tag dependency = Xml.Tag.build(declaration);
                    var comparator = new InsertDependencyComparator(dependencies.getContent() == null ? List.of() : dependencies.getContent(), dependency);
                    doAfterVisit(new AddToTagVisitor<>(dependencies, dependency, comparator));
                }
            }

            private void setValue(Xml.Tag dependency, String name, String value) {
                Xml.Tag child = dependency.getChild(name).orElse(null);
                if (child == null) {
                    doAfterVisit(new AddToTagVisitor<>(dependency, Xml.Tag.build("<" + name + ">" + value + "</" + name + ">")));
                } else {
                    doAfterVisit(new ChangeTagValueVisitor<>(child, value));
                }
            }
        };
    }

    private static String value(Xml.Tag tag, String name, String defaultValue, ResolvedPom pom) {
        return pom.getValue(tag.getChildValue(name).orElse(defaultValue));
    }

    private static boolean isMainJar(ResolvedDependency dependency) {
        return "jar".equals(dependency.getType()) && (dependency.getClassifier() == null || dependency.getClassifier().isEmpty());
    }
}
